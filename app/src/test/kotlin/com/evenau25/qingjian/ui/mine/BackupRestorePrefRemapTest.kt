/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Unit tests for `P0-4`: remapping `activeLedgerId` and `autoCaptureLedgerId` by stable ledger UID
 * after a full backup restore reassigns SQLite AUTOINCREMENT primary keys.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackupRestorePrefRemapTest {

    private class InMemoryDataStore : DataStore<Preferences> {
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

    private class FakeLedgerRepo(initial: List<Ledger>) : LedgerRepositoryPort {
        private val rows = initial.associateBy { it.id }.toMutableMap()
        override fun observeAll(): Flow<List<Ledger>> = MutableStateFlow(rows.values.toList())
        override suspend fun getAll(): List<Ledger> = rows.values.toList()
        override suspend fun getById(id: Long): Ledger? = rows[id]
        override suspend fun getByUid(uid: String): Ledger? = rows.values.firstOrNull { it.uid == uid }
        override suspend fun getDefault(): Ledger? = rows.values.firstOrNull { it.isDefault }
        override suspend fun upsert(ledger: Ledger): Long {
            rows[ledger.id] = ledger
            return ledger.id
        }
        override suspend fun deleteById(id: Long) {
            rows.remove(id)
        }
        override suspend fun clearAll() {
            rows.clear()
        }
    }

    @Test
    fun `P0-4 remaps activeLedgerId and autoCaptureLedgerId to new AUTOINCREMENT IDs matching UID`() = runTest {
        val prefsRepo = AppPreferencesRepository(dataStore = InMemoryDataStore(), scope = backgroundScope)
        runCurrent()

        // Before restore: activeLedgerId = 2 (uid_travel), autoCaptureLedgerId = 3 (uid_work).
        prefsRepo.setActiveLedgerId(2L)
        prefsRepo.setAutoCaptureLedgerId(3L)
        runCurrent()
        prefsRepo.current.activeLedgerId shouldBe 2L
        prefsRepo.current.autoCaptureLedgerId shouldBe 3L

        // After restore: SQLite AUTOINCREMENT assigned fresh IDs 101, 102, 103.
        val restoredLedgers = FakeLedgerRepo(
            listOf(
                Ledger(id = 101L, uid = "uid_default", name = "日常账本", isDefault = true),
                Ledger(id = 102L, uid = "uid_travel", name = "旅行账本", isDefault = false),
                Ledger(id = 103L, uid = "uid_work", name = "报销账本", isDefault = false),
            ),
        )

        DataBackupImportActions.remapLedgerPreferencesAfterRestore(
            preferencesRepository = prefsRepo,
            ledgerRepository = restoredLedgers,
            previousActiveLedgerUid = "uid_travel",
            previousAutoCaptureLedgerUid = "uid_work",
        )
        runCurrent()

        prefsRepo.current.activeLedgerId shouldBe 102L
        prefsRepo.current.autoCaptureLedgerId shouldBe 103L
    }

    @Test
    fun `P0-4 resets activeLedgerId and autoCaptureLedgerId to 0L when previous UID is absent in restored snapshot`() =
        runTest {
            val prefsRepo = AppPreferencesRepository(dataStore = InMemoryDataStore(), scope = backgroundScope)
            runCurrent()

            prefsRepo.setActiveLedgerId(5L)
            prefsRepo.setAutoCaptureLedgerId(6L)
            runCurrent()

            val restoredLedgers = FakeLedgerRepo(
                listOf(
                    Ledger(id = 201L, uid = "uid_default", name = "日常账本", isDefault = true),
                ),
            )

            DataBackupImportActions.remapLedgerPreferencesAfterRestore(
                preferencesRepository = prefsRepo,
                ledgerRepository = restoredLedgers,
                previousActiveLedgerUid = "uid_deleted_before_backup",
                previousAutoCaptureLedgerUid = "uid_another_missing",
            )
            runCurrent()

            prefsRepo.current.activeLedgerId shouldBe 0L
            prefsRepo.current.autoCaptureLedgerId shouldBe 0L
        }

    @Test
    fun `P0-4 handles partial match where one ledger UID survives and the other resets to 0L`() = runTest {
        val prefsRepo = AppPreferencesRepository(dataStore = InMemoryDataStore(), scope = backgroundScope)
        runCurrent()

        prefsRepo.setActiveLedgerId(7L)
        prefsRepo.setAutoCaptureLedgerId(8L)
        runCurrent()

        val restoredLedgers = FakeLedgerRepo(
            listOf(
                Ledger(id = 301L, uid = "uid_default", name = "日常账本", isDefault = true),
                Ledger(id = 302L, uid = "uid_work", name = "报销账本", isDefault = false),
            ),
        )

        DataBackupImportActions.remapLedgerPreferencesAfterRestore(
            preferencesRepository = prefsRepo,
            ledgerRepository = restoredLedgers,
            previousActiveLedgerUid = null,
            previousAutoCaptureLedgerUid = "uid_work",
        )
        runCurrent()

        prefsRepo.current.activeLedgerId shouldBe 0L
        prefsRepo.current.autoCaptureLedgerId shouldBe 302L
    }
}
