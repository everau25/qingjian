/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.data.db.enumValueOrDefault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.IOException

val Context.qingJianPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = AppPreferencesRepository.STORE_NAME,
)

/**
 * DataStore-backed preferences repository (`qingjian_prefs.preferences_pb`) with eager async
 * warm-up into an in-memory [StateFlow] snapshot so Compose never blocks on disk IO during
 * composition. Use [awaitLoaded] from cold-started background receivers before reading flags.
 */
class AppPreferencesRepository(
    val dataStore: DataStore<Preferences>,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val _state = MutableStateFlow(AppPreferences())
    val state: StateFlow<AppPreferences> = _state.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { error ->
                    if (error is IOException) emit(emptyPreferences()) else throw error
                }
                .map(::toSnapshot)
                .collect { snapshot ->
                    _state.value = snapshot
                    _isLoaded.value = true
                }
        }
    }

    /** Current in-memory snapshot (non-blocking, safe on hot capture & Compose paths). */
    val current: AppPreferences
        get() = _state.value

    /** Suspends until the first persisted DataStore snapshot has been read from disk. */
    suspend fun awaitLoaded(): AppPreferences {
        if (_isLoaded.value) return _state.value
        val snapshot = dataStore.data
            .catch { error ->
                if (error is IOException) emit(emptyPreferences()) else throw error
            }
            .map(::toSnapshot)
            .first()
        _state.value = snapshot
        _isLoaded.value = true
        return snapshot
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { it[KEY_THEME_MODE] = mode.name }
    }

    suspend fun setPrivacyMaskEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_PRIVACY_MASK] = enabled }
    }

    suspend fun setWeekStartDay(day: WeekStartDay) {
        dataStore.edit { it[KEY_WEEK_START_DAY] = day.name }
    }

    suspend fun setActiveLedgerId(ledgerId: Long) {
        dataStore.edit { it[KEY_ACTIVE_LEDGER_ID] = ledgerId.coerceAtLeast(0L) }
    }

    suspend fun setAutoBookkeepingEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_AUTO_BOOKKEEPING] = enabled }
    }

    suspend fun setEnabledPaymentApps(packageNames: Set<String>) {
        val allowed = packageNames.filterTo(LinkedHashSet()) { it in PaymentApps.allPackageNames }
        dataStore.edit { it[KEY_ENABLED_PAYMENT_APPS] = allowed }
    }

    suspend fun setPaymentAppEnabled(packageName: String, enabled: Boolean) {
        if (packageName !in PaymentApps.allPackageNames) return
        dataStore.edit { prefs ->
            val currentSet = readEnabledPaymentApps(prefs).toMutableSet()
            if (enabled) currentSet += packageName else currentSet -= packageName
            prefs[KEY_ENABLED_PAYMENT_APPS] = currentSet
        }
    }

    suspend fun setShakeEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_SHAKE_ENABLED] = enabled }
    }

    suspend fun setShakeSensitivity(sensitivity: ShakeSensitivity) {
        dataStore.edit { it[KEY_SHAKE_SENSITIVITY] = sensitivity.name }
    }

    suspend fun setBootAutoRestoreEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_BOOT_AUTO_RESTORE] = enabled }
    }

    suspend fun setOverlayCountdownSec(seconds: Int) {
        val safe = AppPreferences.normalizeCountdownSec(seconds)
        dataStore.edit { it[KEY_OVERLAY_COUNTDOWN_SEC] = safe }
    }

    suspend fun setFeedbackStyle(style: FeedbackStyle) {
        dataStore.edit { it[KEY_FEEDBACK_STYLE] = style.name }
    }

    suspend fun setAutoCaptureLedgerId(ledgerId: Long) {
        dataStore.edit { it[KEY_AUTO_CAPTURE_LEDGER_ID] = ledgerId.coerceAtLeast(0L) }
    }

    suspend fun setDailyReminder(enabled: Boolean, hour: Int, minute: Int) {
        val safeHour = hour.coerceIn(0, 23)
        val safeMinute = minute.coerceIn(0, 59)
        dataStore.edit {
            it[KEY_DAILY_REMINDER_ENABLED] = enabled
            it[KEY_DAILY_REMINDER_HOUR] = safeHour
            it[KEY_DAILY_REMINDER_MINUTE] = safeMinute
        }
    }

    suspend fun setDailyReminderEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_DAILY_REMINDER_ENABLED] = enabled }
    }

    suspend fun setDailyReminderTime(hour: Int, minute: Int) {
        dataStore.edit {
            it[KEY_DAILY_REMINDER_HOUR] = hour.coerceIn(0, 23)
            it[KEY_DAILY_REMINDER_MINUTE] = minute.coerceIn(0, 59)
        }
    }

    suspend fun setBiometricLockEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_BIOMETRIC_LOCK_ENABLED] = enabled }
    }

    private fun toSnapshot(prefs: Preferences): AppPreferences = AppPreferences(
        themeMode = enumValueOrDefault(prefs[KEY_THEME_MODE].orEmpty(), ThemeMode.SYSTEM),
        privacyMaskEnabled = prefs[KEY_PRIVACY_MASK] ?: false,
        weekStartDay = enumValueOrDefault(prefs[KEY_WEEK_START_DAY].orEmpty(), WeekStartDay.MONDAY),
        activeLedgerId = (prefs[KEY_ACTIVE_LEDGER_ID] ?: 0L).coerceAtLeast(0L),
        autoBookkeepingEnabled = prefs[KEY_AUTO_BOOKKEEPING] ?: false,
        enabledPaymentApps = readEnabledPaymentApps(prefs),
        shakeEnabled = prefs[KEY_SHAKE_ENABLED] ?: false,
        shakeSensitivity = enumValueOrDefault(
            prefs[KEY_SHAKE_SENSITIVITY].orEmpty(),
            ShakeSensitivity.MEDIUM,
        ),
        bootAutoRestoreEnabled = prefs[KEY_BOOT_AUTO_RESTORE] ?: true,
        overlayCountdownSec = AppPreferences.normalizeCountdownSec(
            prefs[KEY_OVERLAY_COUNTDOWN_SEC] ?: AppPreferences.DEFAULT_OVERLAY_COUNTDOWN_SEC,
        ),
        feedbackStyle = enumValueOrDefault(
            prefs[KEY_FEEDBACK_STYLE].orEmpty(),
            FeedbackStyle.OVERLAY_AND_LIVE,
        ),
        autoCaptureLedgerId = (prefs[KEY_AUTO_CAPTURE_LEDGER_ID] ?: 0L).coerceAtLeast(0L),
        dailyReminderEnabled = prefs[KEY_DAILY_REMINDER_ENABLED] ?: false,
        dailyReminderHour = (prefs[KEY_DAILY_REMINDER_HOUR] ?: AppPreferences.DEFAULT_DAILY_REMINDER_HOUR)
            .coerceIn(0, 23),
        dailyReminderMinute = (prefs[KEY_DAILY_REMINDER_MINUTE] ?: AppPreferences.DEFAULT_DAILY_REMINDER_MINUTE)
            .coerceIn(0, 59),
        biometricLockEnabled = prefs[KEY_BIOMETRIC_LOCK_ENABLED] ?: false,
    )

    private fun readEnabledPaymentApps(prefs: Preferences): Set<String> {
        val stored = prefs[KEY_ENABLED_PAYMENT_APPS] ?: return AppPreferences.DEFAULT_ENABLED_PAYMENT_APPS
        return stored.filterTo(LinkedHashSet()) { it in PaymentApps.allPackageNames }
    }

    companion object {
        const val STORE_NAME: String = "qingjian_prefs"

        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_PRIVACY_MASK = booleanPreferencesKey("privacy_mask_enabled")
        private val KEY_WEEK_START_DAY = stringPreferencesKey("week_start_day")
        private val KEY_ACTIVE_LEDGER_ID = longPreferencesKey("active_ledger_id")
        private val KEY_AUTO_BOOKKEEPING = booleanPreferencesKey("auto_bookkeeping_enabled")
        private val KEY_ENABLED_PAYMENT_APPS = stringSetPreferencesKey("enabled_payment_apps")
        private val KEY_SHAKE_ENABLED = booleanPreferencesKey("shake_enabled")
        private val KEY_SHAKE_SENSITIVITY = stringPreferencesKey("shake_sensitivity")
        private val KEY_BOOT_AUTO_RESTORE = booleanPreferencesKey("boot_auto_restore_enabled")
        private val KEY_OVERLAY_COUNTDOWN_SEC = intPreferencesKey("overlay_countdown_sec")
        private val KEY_FEEDBACK_STYLE = stringPreferencesKey("feedback_style")
        private val KEY_AUTO_CAPTURE_LEDGER_ID = longPreferencesKey("auto_capture_ledger_id")
        private val KEY_DAILY_REMINDER_ENABLED = booleanPreferencesKey("daily_reminder_enabled")
        private val KEY_DAILY_REMINDER_HOUR = intPreferencesKey("daily_reminder_hour")
        private val KEY_DAILY_REMINDER_MINUTE = intPreferencesKey("daily_reminder_minute")
        private val KEY_BIOMETRIC_LOCK_ENABLED = booleanPreferencesKey("biometric_lock_enabled")

        fun create(context: Context, scope: CoroutineScope): AppPreferencesRepository =
            AppPreferencesRepository(context.applicationContext.qingJianPreferencesDataStore, scope)
    }
}
