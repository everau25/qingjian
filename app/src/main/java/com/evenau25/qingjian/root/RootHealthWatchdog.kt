/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.RecognitionLiveUpdate
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.usecase.RootHealthConfig
import com.evenau25.qingjian.domain.usecase.RootHealthSnapshot
import com.evenau25.qingjian.domain.usecase.RootHealthStateMachine
import com.evenau25.qingjian.domain.usecase.RootHealthStatus
import com.evenau25.qingjian.domain.usecase.RootHealthTransition

/** Injectable notification sink for pure-JVM testing of [RootHealthWatchdog]. */
interface RootHealthNotifier {
    fun showRecoveryAlert(reason: String)
    fun cancelRecoveryAlert()
}

/** Optional lightweight persistence so consecutive failure streaks survive ColorOS SIGKILL. */
interface RootHealthStore {
    fun load(): RootHealthSnapshot
    fun save(snapshot: RootHealthSnapshot)
    fun clear()

    object InMemory : RootHealthStore {
        override fun load(): RootHealthSnapshot = RootHealthSnapshot()
        override fun save(snapshot: RootHealthSnapshot) = Unit
        override fun clear() = Unit
    }
}

/**
 * Wraps `:domain`'s [RootHealthStateMachine] and posts a gentle local recovery notification
 * (tap-to-open RootCenter) ONLY when `transition.shouldEmitAlert == true` (zero spam),
 * automatically cancelling the notification upon recovery. Persists failure streaks so
 * unexpected ColorOS process kills are still counted accurately across restarts.
 */
class RootHealthWatchdog(
    private val notifier: RootHealthNotifier,
    config: RootHealthConfig = RootHealthConfig(),
    private val clock: ClockPort = SystemClockPort,
    private val store: RootHealthStore = RootHealthStore.InMemory,
) {
    constructor(
        context: Context,
        config: RootHealthConfig = RootHealthConfig(),
        smallIconResProvider: () -> Int = {
            CaptureRuntimeHost.from(context)?.notificationSmallIconRes ?: android.R.drawable.ic_menu_agenda
        },
        rootCenterIntentProvider: () -> Intent = {
            CaptureRuntimeHost.from(context)?.createRootCenterIntent()
                ?: CaptureRuntimeHost.defaultRootCenterIntent(context)
        },
    ) : this(
        notifier = AndroidRootHealthNotifier(
            context = context.applicationContext,
            smallIconResProvider = smallIconResProvider,
            rootCenterIntentProvider = rootCenterIntentProvider,
        ),
        config = config,
        store = PrefsRootHealthStore(context.applicationContext),
    )

    private val stateMachine = RootHealthStateMachine(
        config = config,
        clock = clock,
        initialState = runCatching { store.load() }.getOrDefault(RootHealthSnapshot()),
    )

    fun snapshot(): RootHealthSnapshot = stateMachine.currentSnapshot()

    fun recordServiceFailure(reason: String, atMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition =
        dispatch(stateMachine.recordServiceFailure(reason, atMs))

    fun recordWatchdogRestart(reason: String, atMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition =
        dispatch(stateMachine.recordWatchdogRestart(reason, atMs))

    fun recordProcessKill(reason: String, atMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition =
        dispatch(stateMachine.recordProcessKill(reason, atMs))

    fun recordHealthyHeartbeat(atMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition =
        dispatch(stateMachine.recordHealthyHeartbeat(atMs))

    fun checkStaleness(nowMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition =
        dispatch(stateMachine.checkStaleness(nowMs))

    fun reset() {
        stateMachine.reset()
        runCatching { store.clear() }
        runCatching { notifier.cancelRecoveryAlert() }
    }

    private fun dispatch(transition: RootHealthTransition): RootHealthTransition {
        runCatching { store.save(transition.snapshot) }
        if (transition.shouldEmitAlert) {
            runCatching { notifier.showRecoveryAlert(transition.alertReason.orEmpty()) }
        } else if (transition.recoveredFromAlert) {
            runCatching { notifier.cancelRecoveryAlert() }
        }
        return transition
    }
}

private class PrefsRootHealthStore(context: Context) : RootHealthStore {
    private val prefs = context.getSharedPreferences(RootPrivilegeManager.PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): RootHealthSnapshot {
        val consecutive = prefs.getInt(KEY_CONSECUTIVE, 0).coerceAtLeast(0)
        val total = prefs.getInt(KEY_TOTAL, 0).coerceAtLeast(0)
        val alertActive = prefs.getBoolean(KEY_ALERT_ACTIVE, false)
        val reason = prefs.getString(KEY_LAST_REASON, null)
        val status = when {
            alertActive -> RootHealthStatus.SILENT_DEATH_ALERTED
            consecutive > 0 -> RootHealthStatus.DEGRADED
            else -> RootHealthStatus.HEALTHY
        }
        return RootHealthSnapshot(
            status = status,
            consecutiveFailures = consecutive,
            totalFailuresSinceRecovery = total,
            alertActive = alertActive,
            lastFailureReason = reason,
        )
    }

    override fun save(snapshot: RootHealthSnapshot) {
        prefs.edit {
            putInt(KEY_CONSECUTIVE, snapshot.consecutiveFailures)
            putInt(KEY_TOTAL, snapshot.totalFailuresSinceRecovery)
            putBoolean(KEY_ALERT_ACTIVE, snapshot.alertActive)
            val reason = snapshot.lastFailureReason
            if (reason != null) {
                putString(KEY_LAST_REASON, reason.take(120))
            } else {
                remove(KEY_LAST_REASON)
            }
        }
    }

    override fun clear() {
        prefs.edit {
            remove(KEY_CONSECUTIVE)
            remove(KEY_TOTAL)
            remove(KEY_ALERT_ACTIVE)
            remove(KEY_LAST_REASON)
        }
    }

    companion object {
        private const val KEY_CONSECUTIVE = "health_consecutive_failures"
        private const val KEY_TOTAL = "health_total_failures"
        private const val KEY_ALERT_ACTIVE = "health_alert_active"
        private const val KEY_LAST_REASON = "health_last_failure_reason"
    }
}

private class AndroidRootHealthNotifier(
    private val context: Context,
    private val smallIconResProvider: () -> Int,
    private val rootCenterIntentProvider: () -> Intent,
) : RootHealthNotifier {
    private val manager: NotificationManager? = context.getSystemService(NotificationManager::class.java)

    override fun showRecoveryAlert(reason: String) {
        val nm = manager ?: return
        if (!nm.areNotificationsEnabled()) return
        ensureChannel(nm)
        val openIntent = rootCenterIntentProvider()
        val pending = PendingIntent.getActivity(
            context,
            ALERT_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(smallIconResProvider())
            .setColor(RecognitionLiveUpdate.EMERALD_ACCENT_COLOR)
            .setContentTitle("青笺记 · 纯 Root 守卫异常")
            .setContentText("后台监听多次中断，轻触进入 Root 中心一键恢复")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .build()
        nm.notify(ALERT_NOTIFICATION_ID, notification)
    }

    override fun cancelRecoveryAlert() {
        manager?.cancel(ALERT_NOTIFICATION_ID)
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(ALERT_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "纯 Root 守卫异常提醒",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "仅在后台守卫连续中断时温和提醒，恢复后自动消除"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val ALERT_CHANNEL_ID = "qingjian_root_health_alert"
        const val ALERT_NOTIFICATION_ID = 4725
    }
}
