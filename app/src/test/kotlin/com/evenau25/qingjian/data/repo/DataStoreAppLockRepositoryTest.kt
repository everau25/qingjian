/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.repo

import android.content.SharedPreferences
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.emptyPreferences
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.prefs.PreferencesCorruptionRecoveryGate
import com.evenau25.qingjian.domain.model.AppLockStorageException
import com.evenau25.qingjian.domain.model.AppLockStorageFailureKind
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import com.evenau25.qingjian.domain.usecase.CorruptionRecoveryResult
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.ui.lock.isAppLockedForGate
import com.evenau25.qingjian.ui.lock.shouldShowInAppModal
import com.evenau25.qingjian.ui.lock.shouldShowLockDialog
import com.evenau25.qingjian.ui.nav.AppLockUiGate
import com.evenau25.qingjian.ui.nav.resolveAppLockUiGate
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit & real-file DataStore tests for `B02`:
 * - [DataStoreAppLockRepository] fails closed on [IOException] / [CorruptionException] with typed
 *   [AppLockStorageException] while rethrowing non-IO & [CancellationException] untouched.
 * - Real `PreferenceDataStoreFactory` temp-file corruption stays fail-closed across repeated reads
 *   without wiping the file, rejects unauthenticated recovery when biometrics exist, atomically
 *   repairs on authorized recovery, and never touches healthy files.
 * - Transient `IOException` recovers to the true persisted config (`enabled=true` -> `LOCKED`,
 *   `enabled=false` -> `UNLOCKED`) and revives [AppPreferencesRepository] without poisoning `syncMirror`.
 */
class DataStoreAppLockRepositoryTest {

    private class FailingReadDataStore(private val failure: Throwable) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw failure }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            throw failure
    }

    private class SwitchableDataStore : DataStore<Preferences> {
        private val mutex = Mutex()
        private val backing = MutableStateFlow(emptyPreferences())
        val activeFailure = AtomicReference<Throwable?>(null)

        override val data: Flow<Preferences> = flow {
            val err = activeFailure.get()
            if (err != null) throw err
            backing.collect { emit(it) }
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock {
                val err = activeFailure.get()
                if (err != null) throw err
                val updated = transform(backing.value)
                backing.value = updated
                updated
            }
    }

    private class InMemoryPreferencesDataStore : DataStore<Preferences> {
        private val mutex = Mutex()
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock {
                val updated = transform(state.value)
                state.value = updated
                updated
            }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val values = LinkedHashMap<String, Any?>()

        @Synchronized
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        @Synchronized
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        @Synchronized
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        @Synchronized
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        @Synchronized
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        @Synchronized
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        @Synchronized
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        @Synchronized
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                synchronized(this@InMemorySharedPreferences) {
                    if (clearAll) values.clear()
                    for ((k, v) in pending) {
                        if (v == null) values.remove(k) else values[k] = v
                    }
                }
            }
        }
    }

    private object FixedClock : ClockPort {
        override fun nowMillis(): Long = 1_760_000_000_000L
        override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(nowMillis()).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId = ZoneId.of("UTC")
        override fun elapsedRealtimeMs(): Long = 50_000L
    }

    @Test
    fun `B02 DataStoreAppLockRepository fails closed on IOException and CorruptionException and preserves non-IO and cancellation errors`() =
        runTest {
            val cases = listOf(
                IOException("disk I/O failure") to AppLockStorageFailureKind.IO_ERROR,
                CorruptionException("corrupt protobuf") to AppLockStorageFailureKind.CORRUPTED,
            )
            for ((ioError, expectedKind) in cases) {
                val repo = DataStoreAppLockRepository(
                    dataStore = FailingReadDataStore(ioError),
                    computeDispatcher = Dispatchers.Unconfined,
                )

                shouldThrow<AppLockStorageException> { repo.isLockEnabled() }.kind shouldBe expectedKind
                shouldThrow<AppLockStorageException> { repo.getFailedAttempts() }.kind shouldBe expectedKind
                shouldThrow<AppLockStorageException> { repo.getLockoutUntilMs() }.kind shouldBe expectedKind
                shouldThrow<AppLockStorageException> { repo.getLockoutUntilElapsedMs() }.kind shouldBe expectedKind
                shouldThrow<AppLockStorageException> { repo.hasPin() }.kind shouldBe expectedKind
                shouldThrow<AppLockStorageException> { repo.verifyPin("1234") }.kind shouldBe expectedKind
                shouldThrow<AppLockStorageException> { repo.readSnapshot() }.kind shouldBe expectedKind
            }

            // Non-IO and cancellation exceptions must NEVER be silently swallowed.
            val brokenRepo = DataStoreAppLockRepository(
                dataStore = FailingReadDataStore(IllegalStateException("unexpected bug")),
                computeDispatcher = Dispatchers.Unconfined,
            )
            shouldThrow<IllegalStateException> { brokenRepo.isLockEnabled() }
            shouldThrow<IllegalStateException> { brokenRepo.hasPin() }
            shouldThrow<IllegalStateException> { brokenRepo.verifyPin("1234") }

            val cancelledRepo = DataStoreAppLockRepository(
                dataStore = FailingReadDataStore(CancellationException("cancelled")),
                computeDispatcher = Dispatchers.Unconfined,
            )
            shouldThrow<CancellationException> { cancelledRepo.isLockEnabled() }

            // Happy-path regression: normal DataStore still persists PIN and lock flags properly.
            val normalRepo = DataStoreAppLockRepository(
                dataStore = InMemoryPreferencesDataStore(),
                computeDispatcher = Dispatchers.Unconfined,
            )
            normalRepo.isLockEnabled().shouldBeFalse()
            normalRepo.hasPin().shouldBeFalse()

            normalRepo.setPin("2468", enableLock = true)
            normalRepo.isLockEnabled().shouldBeTrue()
            normalRepo.hasPin().shouldBeTrue()
            normalRepo.verifyPin("2468").shouldBeTrue()
            normalRepo.verifyPin("0000").shouldBeFalse()

            normalRepo.setLockEnabled(false)
            normalRepo.isLockEnabled().shouldBeFalse()
            normalRepo.hasPin().shouldBeTrue()

            normalRepo.clearPin()
            normalRepo.hasPin().shouldBeFalse()
        }

    @Test
    fun `B02 IOException and CorruptionException keep UI lock veil up and block deep links and in-app modals`() =
        runTest {
            val cases = listOf(
                IOException("disk busy") to AppLockStorageFailureKind.IO_ERROR,
                CorruptionException("truncated proto") to AppLockStorageFailureKind.CORRUPTED,
            )
            for ((ioError, expectedKind) in cases) {
                val repo = DataStoreAppLockRepository(
                    dataStore = FailingReadDataStore(ioError),
                    computeDispatcher = Dispatchers.Unconfined,
                )
                val useCase = AppLockUseCase(repo = repo, clock = FixedClock)
                val state = useCase.currentState()

                state.isEnabled.shouldBeTrue()
                state.isLocked.shouldBeTrue()
                state.storageFailure shouldBe expectedKind

                val gate = resolveAppLockUiGate(
                    lockState = state,
                    hasLockUseCase = true,
                    relockPending = false,
                    lockSettingEnabled = false,
                )
                gate shouldBe AppLockUiGate.CONFIG_ERROR
                isAppLockedForGate(gate).shouldBeTrue()
                shouldShowLockDialog(gate).shouldBeTrue()
                shouldShowInAppModal(appLocked = isAppLockedForGate(gate), requested = true).shouldBeFalse()
            }
        }

    @Test
    fun `B02 transient IOException retry recovers to true persisted config and revives AppPreferencesRepository without mirror poisoning`(): Unit =
        runBlocking {
            // Case A: real persisted config has AppLock ENABLED + PIN -> retry MUST move to LOCKED (not UNLOCKED!).
            val storeA = SwitchableDataStore()
            val mirrorA = InMemorySharedPreferences()
            val repoA = DataStoreAppLockRepository(
                dataStore = storeA,
                computeDispatcher = Dispatchers.Unconfined,
                corruptionRecoveryGate = PreferencesCorruptionRecoveryGate(),
            )
            val prefsJobA = SupervisorJob()
            val prefsScopeA = CoroutineScope(prefsJobA + Dispatchers.IO)
            try {
                repoA.setPin("2468", enableLock = true)
                val prePrefs = AppPreferencesRepository(storeA, scope = prefsScopeA, syncMirror = mirrorA)
                prePrefs.setAutoBookkeepingEnabled(true)
                prePrefs.current.biometricLockEnabled.shouldBeTrue()
                mirrorA.getBoolean("biometric_lock_enabled", false).shouldBeTrue()
                mirrorA.getBoolean("auto_bookkeeping_enabled", false).shouldBeTrue()

                // Simulate cold-start transient IOException.
                storeA.activeFailure.set(IOException("transient storage contention"))
                val coldPrefs = AppPreferencesRepository(storeA, scope = prefsScopeA, syncMirror = mirrorA)
                val coldUseCase = AppLockUseCase(repo = repoA, clock = FixedClock)

                val failedState = coldUseCase.currentState()
                failedState.storageFailure shouldBe AppLockStorageFailureKind.IO_ERROR
                resolveAppLockUiGate(failedState, hasLockUseCase = true) shouldBe AppLockUiGate.CONFIG_ERROR

                // Mirror must NOT be poisoned with defaults during transient IOException.
                coldPrefs.awaitLoaded()
                coldPrefs.current.biometricLockEnabled.shouldBeTrue()
                coldPrefs.current.autoBookkeepingEnabled.shouldBeTrue()
                mirrorA.getBoolean("biometric_lock_enabled", false).shouldBeTrue()
                mirrorA.getBoolean("auto_bookkeeping_enabled", false).shouldBeTrue()

                // Corruption recovery must fail closed on IO_ERROR and never unlock.
                coldUseCase.recoverFromCorruptedStorage(systemAuthVerified = true, canUseBiometric = true)
                    .shouldBeInstanceOf<CorruptionRecoveryResult.Failed>()
                    .failure shouldBe AppLockStorageFailureKind.IO_ERROR

                // Transient I/O resolves -> retry evaluates true config (LOCKED until PIN entered!).
                storeA.activeFailure.set(null)
                val recoveredState = coldUseCase.currentState()
                recoveredState.storageFailure shouldBe null
                recoveredState.isEnabled.shouldBeTrue()
                recoveredState.isLocked.shouldBeTrue()
                recoveredState.hasPin.shouldBeTrue()
                resolveAppLockUiGate(recoveredState, hasLockUseCase = true) shouldBe AppLockUiGate.LOCKED

                // Reviving AppPreferencesRepository restores live sync for external DataStore writes.
                coldPrefs.refreshFromStorage().shouldBeTrue()
                repoA.setLockEnabled(false)
                withTimeout(3_000L) { coldPrefs.state.first { !it.biometricLockEnabled } }
                coldPrefs.current.biometricLockEnabled.shouldBeFalse()
            } finally {
                prefsJobA.cancelAndJoin()
            }

            // Case B: real persisted config has AppLock DISABLED -> retry moves to UNLOCKED.
            val storeB = SwitchableDataStore()
            val repoB = DataStoreAppLockRepository(storeB, computeDispatcher = Dispatchers.Unconfined)
            val useCaseB = AppLockUseCase(repo = repoB, clock = FixedClock)
            storeB.activeFailure.set(IOException("temporary I/O error"))
            resolveAppLockUiGate(useCaseB.currentState(), hasLockUseCase = true) shouldBe AppLockUiGate.CONFIG_ERROR

            storeB.activeFailure.set(null)
            val unlockedState = useCaseB.currentState()
            unlockedState.storageFailure shouldBe null
            unlockedState.isEnabled.shouldBeFalse()
            unlockedState.isLocked.shouldBeFalse()
            resolveAppLockUiGate(unlockedState, hasLockUseCase = true) shouldBe AppLockUiGate.UNLOCKED
        }

    private fun createRealTempPreferencesDataStore(
        file: File,
        gate: PreferencesCorruptionRecoveryGate,
        scope: CoroutineScope,
    ): DataStore<Preferences> = PreferenceDataStoreFactory.create(
        storage = OkioStorage(
            fileSystem = FileSystem.SYSTEM,
            serializer = PreferencesSerializer,
            producePath = { file.absolutePath.toPath() },
        ),
        corruptionHandler = gate.asCorruptionHandler(),
        scope = scope,
    )

    @Test
    fun `B02 real PreferenceDataStoreFactory corruption stays fail-closed, repairs only on authorized recovery, and never wipes healthy files`(): Unit =
        runBlocking {
            val tempDir = Files.createTempDirectory("qingjian_b02_test").toFile()
            try {
                // --- Part 1: Real file corruption E2E ---
                val corruptFile = File(tempDir, "corrupt_prefs.preferences_pb")
                val mirror = InMemorySharedPreferences()

                val writerJob = SupervisorJob()
                val writerScope = CoroutineScope(writerJob + Dispatchers.IO)
                try {
                    val writerGate = PreferencesCorruptionRecoveryGate()
                    val writerStore = createRealTempPreferencesDataStore(corruptFile, writerGate, writerScope)
                    val writerRepo = DataStoreAppLockRepository(writerStore, Dispatchers.Unconfined, writerGate)
                    val writerPrefs = AppPreferencesRepository(writerStore, writerScope, mirror, writerGate)
                    writerRepo.setPin("2468", enableLock = true)
                    writerPrefs.setAutoBookkeepingEnabled(true)
                    withTimeout(3_000L) { writerPrefs.state.first { it.biometricLockEnabled && it.autoBookkeepingEnabled } }
                } finally {
                    writerJob.cancelAndJoin()
                }

                // Corrupt the persisted protobuf file on disk with invalid bytes.
                val garbageBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x7F, 0x80.toByte(), 0x01)
                corruptFile.writeBytes(garbageBytes)

                // Fresh cold-start DataStore against the corrupted file.
                val readerJob = SupervisorJob()
                val readerScope = CoroutineScope(readerJob + Dispatchers.IO)
                try {
                    val readerGate = PreferencesCorruptionRecoveryGate()
                    val readerStore = createRealTempPreferencesDataStore(corruptFile, readerGate, readerScope)
                    val readerRepo = DataStoreAppLockRepository(readerStore, Dispatchers.Unconfined, readerGate)
                    val readerPrefs = AppPreferencesRepository(readerStore, readerScope, mirror, readerGate)
                    val readerUseCase = AppLockUseCase(repo = readerRepo, clock = FixedClock)

                    // Repeated reads MUST throw CORRUPTED and NEVER silently wipe the file!
                    repeat(3) {
                        shouldThrow<AppLockStorageException> { readerRepo.readSnapshot() }
                            .kind shouldBe AppLockStorageFailureKind.CORRUPTED
                    }
                    corruptFile.readBytes().contentEquals(garbageBytes).shouldBeTrue()

                    val errState = readerUseCase.currentState()
                    errState.storageFailure shouldBe AppLockStorageFailureKind.CORRUPTED
                    resolveAppLockUiGate(errState, hasLockUseCase = true) shouldBe AppLockUiGate.CONFIG_ERROR

                    // AppPreferencesRepository preserves syncMirror (FLAG_SECURE + auto capture stay intact).
                    readerPrefs.awaitLoaded()
                    mirror.getBoolean("biometric_lock_enabled", false).shouldBeTrue()
                    mirror.getBoolean("auto_bookkeeping_enabled", false).shouldBeTrue()

                    // Unauthenticated recovery on a biometric-capable device MUST be rejected; file remains corrupted!
                    readerUseCase.recoverFromCorruptedStorage(
                        systemAuthVerified = false,
                        canUseBiometric = true,
                    ) shouldBe CorruptionRecoveryResult.RequiresSystemAuth
                    corruptFile.readBytes().contentEquals(garbageBytes).shouldBeTrue()

                    // Authorized recovery atomically replaces corrupted file with clean defaults.
                    val recovered = readerUseCase.recoverFromCorruptedStorage(
                        systemAuthVerified = true,
                        canUseBiometric = true,
                    ).shouldBeInstanceOf<CorruptionRecoveryResult.Recovered>()
                    recovered.state.storageFailure shouldBe null
                    recovered.state.isEnabled.shouldBeFalse()
                    recovered.state.isLocked.shouldBeFalse()
                    resolveAppLockUiGate(recovered.state, hasLockUseCase = true) shouldBe AppLockUiGate.UNLOCKED

                    // AppPreferencesRepository refreshes cleanly and resumes observing external lock writes.
                    readerPrefs.refreshFromStorage().shouldBeTrue()
                    readerPrefs.current.biometricLockEnabled.shouldBeFalse()
                    readerRepo.setPin("5678", enableLock = true)
                    withTimeout(3_000L) { readerPrefs.state.first { it.biometricLockEnabled } }
                    readerPrefs.current.biometricLockEnabled.shouldBeTrue()
                } finally {
                    readerJob.cancelAndJoin()
                }

                // --- Part 2: Anti-bypass on a HEALTHY real file ---
                val healthyFile = File(tempDir, "healthy_prefs.preferences_pb")
                val healthyJob = SupervisorJob()
                val healthyScope = CoroutineScope(healthyJob + Dispatchers.IO)
                try {
                    val healthyGate = PreferencesCorruptionRecoveryGate()
                    val healthyStore = createRealTempPreferencesDataStore(healthyFile, healthyGate, healthyScope)
                    val healthyRepo = DataStoreAppLockRepository(healthyStore, Dispatchers.Unconfined, healthyGate)
                    val healthyUseCase = AppLockUseCase(repo = healthyRepo, clock = FixedClock)
                    healthyRepo.setPin("2468", enableLock = true)

                    // Direct resetCorruptedStorage() AND recoverFromCorruptedStorage() MUST NOT wipe healthy storage!
                    healthyRepo.resetCorruptedStorage().shouldBeFalse()
                    healthyUseCase.recoverFromCorruptedStorage(
                        systemAuthVerified = true,
                        canUseBiometric = true,
                    ).shouldBeInstanceOf<CorruptionRecoveryResult.NotCorrupted>().state.isLocked.shouldBeTrue()
                    healthyUseCase.recoverFromCorruptedStorage(
                        systemAuthVerified = false,
                        canUseBiometric = false,
                    ).shouldBeInstanceOf<CorruptionRecoveryResult.NotCorrupted>().state.isLocked.shouldBeTrue()

                    // PIN and lock remain 100% intact.
                    healthyRepo.isLockEnabled().shouldBeTrue()
                    healthyRepo.hasPin().shouldBeTrue()
                    healthyRepo.verifyPin("2468").shouldBeTrue()
                    healthyUseCase.currentState().isLocked.shouldBeTrue()
                    (healthyUseCase.verifyPin("2468") is PinVerifyResult.Unlocked).shouldBeTrue()
                } finally {
                    healthyJob.cancelAndJoin()
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }
}
