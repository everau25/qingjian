/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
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
import com.evenau25.qingjian.core.bank.BankNotificationApp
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
import kotlinx.coroutines.flow.update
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
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val syncMirror: SharedPreferences? = null,
) {
    private val _state = MutableStateFlow(readInitialMirror(syncMirror))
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
                    writeSyncMirror(snapshot)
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
        writeSyncMirror(snapshot)
        return snapshot
    }

    private fun writeSyncMirror(snapshot: AppPreferences) {
        syncMirror?.edit {
            putBoolean(MIRROR_AUTO, snapshot.autoBookkeepingEnabled)
            putBoolean(MIRROR_BANK_NOTIFY, snapshot.bankNotifyEnabled)
            putBoolean(MIRROR_BOOT_RESTORE, snapshot.bootAutoRestoreEnabled)
        }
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

    suspend fun setMonthBudgetStartDay(day: Int) {
        val safe = AppPreferences.normalizeMonthBudgetStartDay(day)
        dataStore.edit { it[KEY_MONTH_BUDGET_START_DAY] = safe }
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

    suspend fun setBootAutoRestoreEnabled(enabled: Boolean) {
        _state.update { it.copy(bootAutoRestoreEnabled = enabled) }
        writeSyncMirror(_state.value)
        dataStore.edit { it[KEY_BOOT_AUTO_RESTORE] = enabled }
    }

    fun setBootAutoRestoreEnabledAsync(enabled: Boolean) {
        _state.update { it.copy(bootAutoRestoreEnabled = enabled) }
        writeSyncMirror(_state.value)
        scope.launch {
            runCatching { dataStore.edit { it[KEY_BOOT_AUTO_RESTORE] = enabled } }
        }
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

    suspend fun setBankNotifyEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_BANK_NOTIFY_ENABLED] = enabled }
    }

    suspend fun setEnabledBankNotifyIds(ids: Set<String>) {
        val valid = ids.filterTo(LinkedHashSet()) { BankNotificationApp.byId(it) != null }
        dataStore.edit {
            it[KEY_ENABLED_BANK_NOTIFY_IDS] = valid
            it[KEY_NOTIFY_CATALOG_VERSION] = BankNotificationApp.CATALOG_VERSION
        }
    }

    suspend fun updateEnabledBankNotifyIds(transform: (Set<String>) -> Set<String>) {
        dataStore.edit { prefs ->
            val currentSet = readEnabledBankNotifyIds(prefs)
            val updated = transform(currentSet).filterTo(LinkedHashSet()) { BankNotificationApp.byId(it) != null }
            prefs[KEY_ENABLED_BANK_NOTIFY_IDS] = updated
            prefs[KEY_NOTIFY_CATALOG_VERSION] = BankNotificationApp.CATALOG_VERSION
        }
    }

    suspend fun setBankNotifyAppEnabled(bankId: String, enabled: Boolean) {
        if (BankNotificationApp.byId(bankId) == null) return
        dataStore.edit { prefs ->
            val currentSet = readEnabledBankNotifyIds(prefs).toMutableSet()
            if (enabled) currentSet += bankId else currentSet -= bankId
            prefs[KEY_ENABLED_BANK_NOTIFY_IDS] = currentSet
            prefs[KEY_NOTIFY_CATALOG_VERSION] = BankNotificationApp.CATALOG_VERSION
        }
    }

    suspend fun setDebugIncludeSanitizedText(enabled: Boolean) {
        dataStore.edit { it[KEY_DEBUG_INCLUDE_TEXT] = enabled }
    }

    suspend fun setDebugShowFloatingPill(enabled: Boolean) {
        dataStore.edit { it[KEY_DEBUG_SHOW_PILL] = enabled }
    }

    private fun toSnapshot(prefs: Preferences): AppPreferences = AppPreferences(
        themeMode = enumValueOrDefault(prefs[KEY_THEME_MODE].orEmpty(), ThemeMode.SYSTEM),
        privacyMaskEnabled = prefs[KEY_PRIVACY_MASK] ?: false,
        weekStartDay = enumValueOrDefault(prefs[KEY_WEEK_START_DAY].orEmpty(), WeekStartDay.MONDAY),
        activeLedgerId = (prefs[KEY_ACTIVE_LEDGER_ID] ?: 0L).coerceAtLeast(0L),
        autoBookkeepingEnabled = prefs[KEY_AUTO_BOOKKEEPING] ?: false,
        enabledPaymentApps = readEnabledPaymentApps(prefs),
        bankNotifyEnabled = prefs[KEY_BANK_NOTIFY_ENABLED] ?: true,
        enabledBankNotifyIds = readEnabledBankNotifyIds(prefs),
        bootAutoRestoreEnabled = prefs[KEY_BOOT_AUTO_RESTORE] ?: true,
        overlayCountdownSec = AppPreferences.normalizeCountdownSec(
            prefs[KEY_OVERLAY_COUNTDOWN_SEC] ?: AppPreferences.DEFAULT_OVERLAY_COUNTDOWN_SEC,
        ),
        feedbackStyle = enumValueOrDefault(
            prefs[KEY_FEEDBACK_STYLE].orEmpty(),
            FeedbackStyle.OVERLAY_AND_LIVE,
        ),
        autoCaptureLedgerId = (prefs[KEY_AUTO_CAPTURE_LEDGER_ID] ?: 0L).coerceAtLeast(0L),
        biometricLockEnabled = prefs[KEY_BIOMETRIC_LOCK_ENABLED] ?: false,
        debugIncludeSanitizedText = prefs[KEY_DEBUG_INCLUDE_TEXT] ?: false,
        debugShowFloatingPill = prefs[KEY_DEBUG_SHOW_PILL] ?: true,
        monthBudgetStartDay = AppPreferences.normalizeMonthBudgetStartDay(
            prefs[KEY_MONTH_BUDGET_START_DAY] ?: AppPreferences.DEFAULT_MONTH_BUDGET_START_DAY,
        ),
    )

    private fun readEnabledPaymentApps(prefs: Preferences): Set<String> {
        val stored = prefs[KEY_ENABLED_PAYMENT_APPS] ?: return AppPreferences.DEFAULT_ENABLED_PAYMENT_APPS
        return stored.filterTo(LinkedHashSet()) { it in PaymentApps.allPackageNames }
    }

    private fun readEnabledBankNotifyIds(prefs: Preferences): Set<String> {
        val stored = prefs[KEY_ENABLED_BANK_NOTIFY_IDS] ?: return AppPreferences.DEFAULT_ENABLED_BANK_NOTIFY_IDS
        val valid = stored.filterTo(LinkedHashSet()) { BankNotificationApp.byId(it) != null }
        val catalogVersion = prefs[KEY_NOTIFY_CATALOG_VERSION] ?: 1
        // Smoothly enable newly added default-ON sources per catalog version while
        // preserving prior user disables and keeping opt-in WeChat notifications strictly OFF.
        if (catalogVersion < 2) {
            valid.addAll(BankNotificationApp.v2AddedDefaultIds)
        }
        if (catalogVersion < BankNotificationApp.CATALOG_VERSION) {
            valid.addAll(BankNotificationApp.v3AddedDefaultIds)
        }
        return valid
    }

    companion object {
        const val STORE_NAME: String = "qingjian_prefs"
        private const val MIRROR_PREFS_NAME: String = "qingjian_prefs_sync_mirror"
        private const val MIRROR_AUTO = "auto_bookkeeping_enabled"
        private const val MIRROR_BANK_NOTIFY = "bank_notify_enabled"
        private const val MIRROR_BOOT_RESTORE = "boot_auto_restore_enabled"

        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_PRIVACY_MASK = booleanPreferencesKey("privacy_mask_enabled")
        private val KEY_WEEK_START_DAY = stringPreferencesKey("week_start_day")
        private val KEY_MONTH_BUDGET_START_DAY = intPreferencesKey("month_budget_start_day")
        private val KEY_ACTIVE_LEDGER_ID = longPreferencesKey("active_ledger_id")
        private val KEY_AUTO_BOOKKEEPING = booleanPreferencesKey("auto_bookkeeping_enabled")
        private val KEY_ENABLED_PAYMENT_APPS = stringSetPreferencesKey("enabled_payment_apps")
        private val KEY_BANK_NOTIFY_ENABLED = booleanPreferencesKey("bank_notify_enabled")
        private val KEY_ENABLED_BANK_NOTIFY_IDS = stringSetPreferencesKey("enabled_bank_notify_ids")
        private val KEY_NOTIFY_CATALOG_VERSION = intPreferencesKey("notify_catalog_version")
        private val KEY_BOOT_AUTO_RESTORE = booleanPreferencesKey("boot_auto_restore_enabled")
        private val KEY_OVERLAY_COUNTDOWN_SEC = intPreferencesKey("overlay_countdown_sec")
        private val KEY_FEEDBACK_STYLE = stringPreferencesKey("feedback_style")
        private val KEY_AUTO_CAPTURE_LEDGER_ID = longPreferencesKey("auto_capture_ledger_id")
        private val KEY_BIOMETRIC_LOCK_ENABLED = booleanPreferencesKey("biometric_lock_enabled")
        private val KEY_DEBUG_INCLUDE_TEXT = booleanPreferencesKey("debug_include_sanitized_text")
        private val KEY_DEBUG_SHOW_PILL = booleanPreferencesKey("debug_show_floating_pill")

        private fun readInitialMirror(mirror: SharedPreferences?): AppPreferences {
            if (mirror == null || !mirror.contains(MIRROR_AUTO)) return AppPreferences()
            return AppPreferences(
                autoBookkeepingEnabled = mirror.getBoolean(MIRROR_AUTO, false),
                bankNotifyEnabled = mirror.getBoolean(MIRROR_BANK_NOTIFY, true),
                bootAutoRestoreEnabled = mirror.getBoolean(MIRROR_BOOT_RESTORE, true),
            )
        }

        fun create(context: Context, scope: CoroutineScope): AppPreferencesRepository {
            val appCtx = context.applicationContext
            val mirror = appCtx.getSharedPreferences(MIRROR_PREFS_NAME, Context.MODE_PRIVATE)
            return AppPreferencesRepository(appCtx.qingJianPreferencesDataStore, scope, mirror)
        }
    }
}
