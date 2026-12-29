/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.repo

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.evenau25.qingjian.data.prefs.PreferencesCorruptionRecoveryGate
import com.evenau25.qingjian.domain.model.AppLockStorageException
import com.evenau25.qingjian.domain.model.AppLockStorageFailureKind
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.port.AppLockStorageSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * DataStore-backed implementation of [AppLockRepositoryPort].
 * Stores only a random-salted PBKDF2-HMAC-SHA256 digest of the optional PIN (never plaintext),
 * compared in constant time via [MessageDigest.isEqual].
 *
 * Fails closed on all DataStore [IOException] / [CorruptionException] failures by throwing a
 * typed [AppLockStorageException] rather than falling back to empty defaults.
 */
class DataStoreAppLockRepository(
    private val dataStore: DataStore<Preferences>,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val corruptionRecoveryGate: PreferencesCorruptionRecoveryGate? = null,
) : AppLockRepositoryPort {
    private val secureRandom = SecureRandom()

    private suspend inline fun <T> runStorageIo(block: suspend () -> T): T = try {
        block()
    } catch (error: CorruptionException) {
        throw AppLockStorageException(
            kind = AppLockStorageFailureKind.CORRUPTED,
            message = "应用锁配置文件已损坏，无法读取",
            cause = error,
        )
    } catch (error: IOException) {
        if (error is AppLockStorageException) throw error
        throw AppLockStorageException(
            kind = AppLockStorageFailureKind.IO_ERROR,
            message = "读写应用锁配置文件时发生 I/O 异常",
            cause = error,
        )
    }

    private suspend fun readPreferences(): Preferences = runStorageIo {
        dataStore.data.first()
    }

    private suspend fun editPreferences(transform: suspend (MutablePreferences) -> Unit) {
        runStorageIo {
            dataStore.edit(transform)
        }
    }

    override suspend fun readSnapshot(): AppLockStorageSnapshot {
        val prefs = readPreferences()
        return AppLockStorageSnapshot(
            isEnabled = prefs[KEY_LOCK_ENABLED] == true,
            hasPin = !prefs[KEY_PIN_HASH].isNullOrEmpty() && !prefs[KEY_PIN_SALT].isNullOrEmpty(),
            failedAttempts = (prefs[KEY_FAILED_ATTEMPTS] ?: 0).coerceAtLeast(0),
            lockoutUntilMs = (prefs[KEY_LOCKOUT_UNTIL_MS] ?: 0L).coerceAtLeast(0L),
            lockoutUntilElapsedMs = (prefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] ?: 0L).coerceAtLeast(0L),
        )
    }

    override suspend fun isLockEnabled(): Boolean {
        val prefs = readPreferences()
        return prefs[KEY_LOCK_ENABLED] == true
    }

    override suspend fun getFailedAttempts(): Int =
        (readPreferences()[KEY_FAILED_ATTEMPTS] ?: 0).coerceAtLeast(0)

    override suspend fun getLockoutUntilMs(): Long =
        (readPreferences()[KEY_LOCKOUT_UNTIL_MS] ?: 0L).coerceAtLeast(0L)

    override suspend fun getLockoutUntilElapsedMs(): Long =
        (readPreferences()[KEY_LOCKOUT_UNTIL_ELAPSED_MS] ?: 0L).coerceAtLeast(0L)

    override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) {
        saveFailureState(failedAttempts, lockoutUntilMs, 0L)
    }

    override suspend fun saveFailureState(
        failedAttempts: Int,
        lockoutUntilMs: Long,
        lockoutUntilElapsedMs: Long,
    ) {
        editPreferences { prefs ->
            prefs[KEY_FAILED_ATTEMPTS] = failedAttempts.coerceAtLeast(0)
            prefs[KEY_LOCKOUT_UNTIL_MS] = lockoutUntilMs.coerceAtLeast(0L)
            prefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] = lockoutUntilElapsedMs.coerceAtLeast(0L)
        }
    }

    override suspend fun resetFailures() {
        editPreferences { prefs ->
            prefs[KEY_FAILED_ATTEMPTS] = 0
            prefs[KEY_LOCKOUT_UNTIL_MS] = 0L
            prefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] = 0L
        }
    }

    override suspend fun verifyPin(pin: String): Boolean {
        val prefs = readPreferences()
        if (pin.isEmpty()) return false
        val encodedSalt = prefs[KEY_PIN_SALT] ?: return false
        val encodedHash = prefs[KEY_PIN_HASH] ?: return false
        val salt = runCatching { Base64.getDecoder().decode(encodedSalt) }.getOrNull() ?: return false
        val expected = runCatching { Base64.getDecoder().decode(encodedHash) }.getOrNull() ?: return false
        if (salt.isEmpty() || expected.isEmpty()) return false
        val actual = withContext(computeDispatcher) { deriveHash(pin, salt) }
        return MessageDigest.isEqual(expected, actual)
    }

    override suspend fun hasPin(): Boolean {
        val prefs = readPreferences()
        return !prefs[KEY_PIN_HASH].isNullOrEmpty() && !prefs[KEY_PIN_SALT].isNullOrEmpty()
    }

    override suspend fun resetCorruptedStorage(): Boolean {
        val gate = corruptionRecoveryGate ?: return false
        return runStorageIo {
            gate.resetIfCorrupted(dataStore)
        }
    }

    suspend fun setPin(pin: String, enableLock: Boolean = true) {
        require(pin.isNotEmpty()) { "PIN must not be empty" }
        val salt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
        val hash = withContext(computeDispatcher) { deriveHash(pin, salt) }
        val encoder = Base64.getEncoder()
        editPreferences { prefs ->
            prefs[KEY_PIN_SALT] = encoder.encodeToString(salt)
            prefs[KEY_PIN_HASH] = encoder.encodeToString(hash)
            prefs[KEY_LOCK_ENABLED] = enableLock
            prefs[KEY_FAILED_ATTEMPTS] = 0
            prefs[KEY_LOCKOUT_UNTIL_MS] = 0L
            prefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] = 0L
        }
    }

    override suspend fun setLockEnabled(enabled: Boolean) {
        editPreferences { prefs ->
            prefs[KEY_LOCK_ENABLED] = enabled
            if (!enabled) {
                prefs[KEY_FAILED_ATTEMPTS] = 0
                prefs[KEY_LOCKOUT_UNTIL_MS] = 0L
                prefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] = 0L
            }
        }
    }

    suspend fun clearPin() {
        editPreferences { prefs ->
            prefs.remove(KEY_PIN_SALT)
            prefs.remove(KEY_PIN_HASH)
            prefs[KEY_FAILED_ATTEMPTS] = 0
            prefs[KEY_LOCKOUT_UNTIL_MS] = 0L
            prefs[KEY_LOCKOUT_UNTIL_ELAPSED_MS] = 0L
        }
    }

    private fun deriveHash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, PBKDF2_ITERATIONS, HASH_BITS)
        return try {
            SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
        private const val PBKDF2_ITERATIONS = 120_000
        private const val SALT_BYTES = 16
        private const val HASH_BITS = 256

        private val KEY_LOCK_ENABLED = booleanPreferencesKey("biometric_lock_enabled")
        private val KEY_FAILED_ATTEMPTS = intPreferencesKey("app_lock_failed_attempts")
        private val KEY_LOCKOUT_UNTIL_MS = longPreferencesKey("app_lock_lockout_until_ms")
        private val KEY_LOCKOUT_UNTIL_ELAPSED_MS = longPreferencesKey("app_lock_lockout_until_elapsed_ms")
        private val KEY_PIN_SALT = stringPreferencesKey("app_lock_pin_salt")
        private val KEY_PIN_HASH = stringPreferencesKey("app_lock_pin_hash")
    }
}
