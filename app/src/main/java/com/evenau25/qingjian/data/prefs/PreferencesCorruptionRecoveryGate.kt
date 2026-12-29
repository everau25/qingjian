/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.prefs

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Fail-closed corruption gate for `qingjian_prefs.preferences_pb`:
 * - By default (unarmed), [asCorruptionHandler] ALWAYS rethrows [CorruptionException] so DataStore
 *   never silently wipes AppLock configuration on read failure.
 * - During an explicit, user-authorized corruption recovery ([resetIfCorrupted]), arms a single
 *   mutex-serialized session and executes `dataStore.updateData { current -> current }`:
 *   - If the backing file is genuinely corrupted, DataStore invokes our handler under its write
 *     lock, marks `corruptionHandled = true`, and atomically replaces the corrupted file with
 *     [emptyPreferences].
 *   - If the backing file is actually healthy (readable), our handler is NEVER invoked, `updateData`
 *     returns `current` untouched without modifying disk, and [resetIfCorrupted] returns `false`.
 *   - If a transient non-corruption `IOException` occurs, our handler is not invoked and the
 *     `IOException` propagates so the caller stays fail-closed.
 */
class PreferencesCorruptionRecoveryGate {

    private class ResetSession {
        val corruptionHandled = AtomicBoolean(false)
    }

    private val resetMutex = Mutex()
    private val activeSession = AtomicReference<ResetSession?>(null)

    fun asCorruptionHandler(): ReplaceFileCorruptionHandler<Preferences> =
        ReplaceFileCorruptionHandler { ex: CorruptionException ->
            val session = activeSession.get() ?: throw ex
            session.corruptionHandled.set(true)
            emptyPreferences()
        }

    suspend fun resetIfCorrupted(dataStore: DataStore<Preferences>): Boolean = resetMutex.withLock {
        val session = ResetSession()
        activeSession.set(session)
        try {
            dataStore.updateData { current -> current }
            session.corruptionHandled.get()
        } finally {
            activeSession.compareAndSet(session, null)
        }
    }
}
