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
import com.evenau25.qingjian.core.bookkeeping.RecurringSchedule
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.domain.model.RecurringRule
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * Pure `AlarmManager` scheduler (standalone, requiring zero network permissions).
 * Uses `setAndAllowWhileIdle` exclusively so no `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM`
 * special-access permission is ever required.
 */
class AlarmScheduler(context: Context) {
    private val appContext: Context = context.applicationContext
    private val alarmManager: AlarmManager? =
        appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    fun scheduleRecurring(triggerAtMs: Long) {
        val manager = alarmManager ?: return
        scheduleRtcWakeup(manager, triggerAtMs, recurringPendingIntent())
    }

    fun cancelRecurring() {
        alarmManager?.cancel(recurringPendingIntent())
    }

    fun rescheduleRecurring(
        rules: List<RecurringRule>,
        nowZdt: ZonedDateTime = ZonedDateTime.now(),
    ): Long? {
        val nextTrigger = computeNextRecurringTriggerMs(rules, nowZdt)
        if (nextTrigger != null) {
            scheduleRecurring(nextTrigger)
        } else {
            cancelRecurring()
        }
        return nextTrigger
    }

    fun scheduleDailyReminder(
        hour: Int,
        minute: Int,
        nowZdt: ZonedDateTime = ZonedDateTime.now(),
    ): Long {
        val triggerAtMs = RecurringSchedule.nextDailyAlarmTriggerMs(nowZdt, hour, minute)
        val manager = alarmManager ?: return triggerAtMs
        scheduleRtcWakeup(manager, triggerAtMs, dailyReminderPendingIntent())
        return triggerAtMs
    }

    fun cancelDailyReminder() {
        alarmManager?.cancel(dailyReminderPendingIntent())
    }

    /** Convenience entrypoint for `RootBootRestoreReceiver` and app startup. */
    fun rescheduleAll(
        rules: List<RecurringRule>,
        prefs: AppPreferences,
        nowZdt: ZonedDateTime = ZonedDateTime.now(),
    ) {
        rescheduleRecurring(rules, nowZdt)
        if (prefs.dailyReminderEnabled) {
            scheduleDailyReminder(prefs.dailyReminderHour, prefs.dailyReminderMinute, nowZdt)
        } else {
            cancelDailyReminder()
        }
    }

    private fun scheduleRtcWakeup(
        manager: AlarmManager,
        triggerAtMs: Long,
        operation: PendingIntent,
    ) {
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, operation)
    }

    private fun recurringPendingIntent(): PendingIntent {
        val intent = Intent(appContext, RecurringRuleReceiver::class.java).apply {
            action = ACTION_RUN_RECURRING
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQ_RECURRING,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun dailyReminderPendingIntent(): PendingIntent {
        val intent = Intent(appContext, DailyReminderReceiver::class.java).apply {
            action = ACTION_DAILY_REMINDER
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQ_DAILY_REMINDER,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val ACTION_RUN_RECURRING: String = "com.evenau25.qingjian.alarm.RUN_RECURRING"
        const val ACTION_DAILY_REMINDER: String = "com.evenau25.qingjian.alarm.DAILY_REMINDER"
        private const val REQ_RECURRING = 2101
        private const val REQ_DAILY_REMINDER = 2102
        private const val MIN_FUTURE_DELAY_MS = 60_000L

        /**
         * Pure helper computing the earliest enabled recurring rule trigger timestamp strictly
         * after [nowZdt]. Returns `null` when no enabled rules remain active.
         */
        fun computeNextRecurringTriggerMs(
            rules: List<RecurringRule>,
            nowZdt: ZonedDateTime,
        ): Long? {
            val nowMs = nowZdt.toInstant().toEpochMilli()
            val zone = nowZdt.zone
            var earliest: Long? = null
            for (rule in rules) {
                if (!rule.isEnabled) continue
                val endDay = rule.endEpochDay
                if (endDay != null && rule.nextDueEpochDay > endDay) continue
                val dueDate = LocalDate.ofEpochDay(rule.nextDueEpochDay)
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
