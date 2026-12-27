/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.repo

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

/**
 * Unit tests for `P0-2`: [DataStoreAppLockRepository] tolerates [IOException] /
 * [CorruptionException] on DataStore reads by falling back to empty defaults while rethrowing
 * non-IO errors, and preserves normal PIN/lock persistence semantics.
 */
class DataStoreAppLockRepositoryTest {

    private class FailingReadDataStore(private val failure: Throwable) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw failure }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            throw failure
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

    @Test
    fun `P0-2 DataStoreAppLockRepository falls back safely on IOException and CorruptionException and rethrows non-IO errors`() =
        runTest {
            for (ioError in listOf(IOException("disk I/O failure"), CorruptionException("corrupt protobuf"))) {
                val repo = DataStoreAppLockRepository(
                    dataStore = FailingReadDataStore(ioError),
                    computeDispatcher = Dispatchers.Unconfined,
                )

                repo.isLockEnabled().shouldBeFalse()
                repo.getFailedAttempts() shouldBe 0
                repo.getLockoutUntilMs() shouldBe 0L
                repo.getLockoutUntilElapsedMs() shouldBe 0L
                repo.hasPin().shouldBeFalse()
                repo.verifyPin("1234").shouldBeFalse()
            }

            // Non-IO exceptions must NEVER be silently swallowed.
            val brokenRepo = DataStoreAppLockRepository(
                dataStore = FailingReadDataStore(IllegalStateException("unexpected bug")),
                computeDispatcher = Dispatchers.Unconfined,
            )
            shouldThrow<IllegalStateException> { brokenRepo.isLockEnabled() }
            shouldThrow<IllegalStateException> { brokenRepo.hasPin() }
            shouldThrow<IllegalStateException> { brokenRepo.verifyPin("1234") }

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
}
