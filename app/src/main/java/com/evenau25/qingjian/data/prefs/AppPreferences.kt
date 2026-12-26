/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.prefs

import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.domain.usecase.BudgetCycleCalculator
import java.time.DayOfWeek

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
}

enum class WeekStartDay {
    MONDAY,
    SUNDAY,
    ;

    fun toDayOfWeek(): DayOfWeek = when (this) {
        MONDAY -> DayOfWeek.MONDAY
        SUNDAY -> DayOfWeek.SUNDAY
    }
}

enum class FeedbackStyle {
    OVERLAY_AND_LIVE,
    OVERLAY_ONLY,
    LIVE_ONLY,
}

/** Immutable snapshot of all user preferences exposed to Compose via eager async `StateFlow`. */
data class AppPreferences(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val privacyMaskEnabled: Boolean = false,
    val weekStartDay: WeekStartDay = WeekStartDay.MONDAY,
    val activeLedgerId: Long = 0L,
    val autoBookkeepingEnabled: Boolean = false,
    val enabledPaymentApps: Set<String> = DEFAULT_ENABLED_PAYMENT_APPS,
    val bankNotifyEnabled: Boolean = true,
    val enabledBankNotifyIds: Set<String> = DEFAULT_ENABLED_BANK_NOTIFY_IDS,
    val bootAutoRestoreEnabled: Boolean = true,
    val overlayCountdownSec: Int = DEFAULT_OVERLAY_COUNTDOWN_SEC,
    val feedbackStyle: FeedbackStyle = FeedbackStyle.OVERLAY_AND_LIVE,
    val autoCaptureLedgerId: Long = 0L,
    val biometricLockEnabled: Boolean = false,
    val debugIncludeSanitizedText: Boolean = false,
    val debugShowFloatingPill: Boolean = true,
    val monthBudgetStartDay: Int = DEFAULT_MONTH_BUDGET_START_DAY,
) {
    companion object {
        const val DEFAULT_MONTH_BUDGET_START_DAY: Int = 1
        const val DEFAULT_OVERLAY_COUNTDOWN_SEC: Int = 5
        val ALLOWED_OVERLAY_COUNTDOWNS: Set<Int> = setOf(3, 5, 8, 0)
        val DEFAULT_ENABLED_PAYMENT_APPS: Set<String> = PaymentApps.allPackageNames.toSet()
        val DEFAULT_ENABLED_BANK_NOTIFY_IDS: Set<String> = BankNotificationApp.defaultEnabledIds

        fun normalizeMonthBudgetStartDay(day: Int): Int =
            BudgetCycleCalculator.normalizeMonthStartDay(day)

        fun normalizeCountdownSec(seconds: Int): Int =
            if (seconds in ALLOWED_OVERLAY_COUNTDOWNS) seconds else DEFAULT_OVERLAY_COUNTDOWN_SEC
    }
}
