/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.alarm

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZonedDateTime

/**
 * Posts a quiet local reminder notification if the user has not recorded any bill today,
 * then schedules the next daily alarm via [AlarmScheduler.scheduleDailyReminder].
 */
class DailyReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val host = AlarmServiceHost.from(context) ?: return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val scope = CoroutineScope(SupervisorJob() + host.ioDispatcher)
        scope.launch {
            try {
                withTimeoutOrNull(RECEIVER_TIMEOUT_MS) {
                    handleReminder(appContext, host)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleReminder(context: Context, host: AlarmServiceHost) {
        val prefs = host.preferencesRepository.awaitLoaded()
        if (!prefs.dailyReminderEnabled) {
            host.alarmScheduler.cancelDailyReminder()
            return
        }

        val zone = host.clock.zoneId()
        val nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(host.clock.nowMillis()), zone)
        val today = nowZdt.toLocalDate()
        val startOfDayMs = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val endOfDayMs = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

        val txRepo = if (host.isDatabaseAvailable) host.transactionRepository else null
        val alreadyRecorded = txRepo?.existsInRange(startOfDayMs, endOfDayMs) ?: true
        if (!alreadyRecorded) {
            postQuietReminder(context)
        }

        // Advance at least 1s beyond current instant so firing right on target schedules tomorrow.
        val scheduleFrom = nowZdt.plusSeconds(1)
        host.alarmScheduler.scheduleDailyReminder(
            hour = prefs.dailyReminderHour,
            minute = prefs.dailyReminderMinute,
            nowZdt = scheduleFrom,
        )
    }

    private fun postQuietReminder(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        ensureChannel(manager)

        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_ADD, true)
        }
        val contentIntent = launchIntent?.let {
            PendingIntent.getActivity(
                context,
                REQ_OPEN_APP,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_today)
            .setContentTitle("今天还没记账哦")
            .setContentText("花几秒记下今日收支，保持账本清晰完整。")
            .setAutoCancel(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .apply { if (contentIntent != null) setContentIntent(contentIntent) }
            .build()

        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "每日记账提醒",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "若当天尚未记录账单，则在设定时间发送一条静默提醒"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID: String = "daily_reminder"
        const val NOTIFICATION_ID: Int = 3101
        const val EXTRA_OPEN_ADD: String = "com.evenau25.qingjian.extra.OPEN_ADD"
        private const val REQ_OPEN_APP = 3102
        private const val RECEIVER_TIMEOUT_MS = 8_500L
    }
}
