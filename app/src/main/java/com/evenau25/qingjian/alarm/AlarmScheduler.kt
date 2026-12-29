/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.evenau25.qingjian.core.bookkeeping.RecurringSchedule
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.root.RootWatchdogReceiver
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * Pure `AlarmManager` scheduler for recurring bookkeeping rules (standalone, zero network permissions).
 * Uses `setAndAllowWhileIdle` exclusively so no `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM`
 * special-access permission is ever required.
 */
class AlarmScheduler(context: Context) {
    private val appContext: Context = context.applicationContext
    private val alarmManager: AlarmManager? =
        appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    fun scheduleRecurring(triggerAtMs: Long) {
        val manager = alarmManager ?: return
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, recurringPendingIntent())
    }

    fun cancelRecurring() {
        alarmManager?.cancel(recurringPendingIntent())
    }

    /**
     * Schedules a strictly NON-WAKING (`ELAPSED_REALTIME`, never `_WAKEUP`) piggyback check
     * that rides natural device wakeups every ~3h without ever breaking Deep Doze.
     */
    fun scheduleRootGuardPiggybackCheck(
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        intervalMs: Long = ROOT_GUARD_PIGGYBACK_INTERVAL_MS,
        windowMs: Long = ROOT_GUARD_PIGGYBACK_WINDOW_MS,
    ) {
        val manager = alarmManager ?: return
        val triggerAt = nowElapsedMs + intervalMs.coerceAtLeast(MIN_FUTURE_DELAY_MS)
        manager.setWindow(
            AlarmManager.ELAPSED_REALTIME,
            triggerAt,
            windowMs.coerceAtLeast(MIN_FUTURE_DELAY_MS),
            rootGuardPendingIntent(),
        )
    }

    fun cancelRootGuardPiggybackCheck() {
        alarmManager?.cancel(rootGuardPendingIntent())
    }

    fun rescheduleRecurring(
        rules: List<RecurringRule>,
        nowZdt: ZonedDateTime = ZonedDateTime.now(),
        excludedRuleIds: Set<Long> = emptySet(),
    ): Long? {
        val nextTrigger = computeNextRecurringTriggerMs(rules, nowZdt, excludedRuleIds)
        if (nextTrigger != null) {
            scheduleRecurring(nextTrigger)
        } else {
            cancelRecurring()
        }
        return nextTrigger
    }

    private fun recurringPendingIntent(): PendingIntent =
        PendingIntent.getBroadcast(
            appContext,
            REQ_RECURRING,
            Intent(appContext, RecurringRuleReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun rootGuardPendingIntent(): PendingIntent =
        PendingIntent.getBroadcast(
            appContext,
            REQ_ROOT_GUARD_PIGGYBACK,
            Intent(appContext, RootWatchdogReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    companion object {
        private const val REQ_RECURRING = 2101
        private const val REQ_ROOT_GUARD_PIGGYBACK = 2102
        private const val MIN_FUTURE_DELAY_MS = 60_000L
        const val ROOT_GUARD_PIGGYBACK_INTERVAL_MS = 3L * 60L * 60L * 1_000L
        const val ROOT_GUARD_PIGGYBACK_WINDOW_MS = 60L * 60L * 1_000L

        /**
         * Pure helper computing the earliest enabled recurring rule trigger timestamp strictly
         * after [nowZdt]. Rules in [excludedRuleIds] (for example, rules that just failed during
         * execution) are skipped so a broken rule cannot cause an infinite 1-minute alarm loop.
         * Returns `null` when no schedulable enabled rules remain active.
         */
        fun computeNextRecurringTriggerMs(
            rules: List<RecurringRule>,
            nowZdt: ZonedDateTime,
            excludedRuleIds: Set<Long> = emptySet(),
        ): Long? {
            val nowMs = nowZdt.toInstant().toEpochMilli()
            val zone = nowZdt.zone
            var earliest: Long? = null
            for (rule in rules) {
                if (!rule.isEnabled) continue
                if (rule.id in excludedRuleIds) continue
                val effectiveDueDay = RecurringSchedule.effectiveNextDueEpochDay(
                    startEpochDay = rule.startEpochDay,
                    nextDueEpochDay = rule.nextDueEpochDay,
                )
                val endDay = rule.endEpochDay
                if (endDay != null && effectiveDueDay > endDay) continue
                val dueDate = LocalDate.ofEpochDay(effectiveDueDay)
                val safeMinutes = rule.timeOfDayMinutes.coerceIn(0, 23 * 60 + 59)
                val time = LocalTime.of(safeMinutes / 60, safeMinutes % 60)
                val scheduledMs = ZonedDateTime.of(dueDate, time, zone).toInstant().toEpochMilli()
                val triggerMs = if (scheduledMs > nowMs) scheduledMs else nowMs + MIN_FUTURE_DELAY_MS
                if (earliest == null || triggerMs < earliest) {
                    earliest = triggerMs
                }
            }
            return earliest
        }
    }
}
