/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-or-later).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.evenau25.qingjian.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import org.json.JSONObject

/**
 * Pure AOSP Android 16 (API 36) Live Updates notifier (`POST_PROMOTED_NOTIFICATIONS`)
 * with graceful fallback to standard silent `IMPORTANCE_HIGH` notifications on older API levels
 * or when promoted ongoing eligibility is disabled. Zero OEM-specific extras.
 */
class RecognitionLiveUpdate(
    context: Context,
    private val smallIconResProvider: () -> Int = {
        CaptureRuntimeHost.from(context)?.notificationSmallIconRes ?: android.R.drawable.ic_menu_agenda
    },
    private val mainIntentProvider: () -> Intent = {
        CaptureRuntimeHost.from(context)?.createMainActivityIntent()
            ?: CaptureRuntimeHost.defaultMainActivityIntent(context)
    },
) {
    private val appContext = context.applicationContext
    private val manager: NotificationManager? = appContext.getSystemService(NotificationManager::class.java)

    @Volatile private var lastFailure = ""
    @Volatile private var lastPromotable = false
    @Volatile private var lastChannel = ""

    fun canPromote(): Boolean = Build.VERSION.SDK_INT >= 36 &&
        manager?.canPostPromotedNotifications() == true

    fun promoted(): Boolean {
        val nm = manager ?: return false
        if (Build.VERSION.SDK_INT < 36) return false
        return nm.activeNotifications.any {
            it.id in NOTIFICATION_IDS && (it.notification.flags and Notification.FLAG_PROMOTED_ONGOING) != 0
        }
    }

    fun showLoading(message: String = "正在识别账单"): Boolean {
        val nm = manager ?: return false
        if (!nm.areNotificationsEnabled()) {
            lastFailure = "notifications_disabled"
            return false
        }
        return runCatching {
            val channel = ensureChannel(nm, loading = true)
            check(channel.importance != NotificationManager.IMPORTANCE_NONE) { "channel_blocked" }
            lastChannel = channel.id
            val promote = canPromote()
            val builder = baseBuilder(
                channelId = channel.id,
                title = message,
                subtitle = "正在离线解析当前账单，请稍候",
                contentIntent = activityPendingIntent(PROGRESS_NOTIFICATION_ID, mainIntentProvider()),
                timeoutMs = LOADING_TIMEOUT_MS,
                ongoing = true,
                promote = promote,
                criticalText = LOADING_CRITICAL_TEXT,
            ).setProgress(0, 0, true)
            val notification = builder.build()
            lastPromotable = Build.VERSION.SDK_INT >= 36 && notification.hasPromotableCharacteristics()
            nm.cancel(SAVED_NOTIFICATION_ID)
            nm.notify(PROGRESS_NOTIFICATION_ID, notification)
            lastFailure = ""
            true
        }.getOrElse { error ->
            lastFailure = error.javaClass.simpleName
            false
        }
    }

    fun showSaved(summary: CapturedTxSummary, editIntent: Intent? = null): Boolean {
        val nm = manager ?: return false
        if (!nm.areNotificationsEnabled()) {
            lastFailure = "notifications_disabled"
            return false
        }
        return runCatching {
            val channel = ensureChannel(nm, loading = false)
            check(channel.importance != NotificationManager.IMPORTANCE_NONE) { "channel_blocked" }
            lastChannel = channel.id
            val promote = canPromote()
            val amountLabel = Money.display(summary.amountCents)
            val title = if (summary.reviewState == TransactionReviewState.REVIEW) {
                "待核对 ¥$amountLabel"
            } else {
                "已记账 ¥$amountLabel"
            }
            val subtitle = buildString {
                append(summary.merchant.ifBlank { summary.categoryName })
                if (summary.accountName.isNotBlank()) {
                    append(" · ")
                    append(summary.accountName)
                }
            }
            val targetEditIntent = editIntent
                ?: CaptureRuntimeHost.from(appContext)?.createEditTransactionIntent(summary.transactionId)
                ?: CaptureRuntimeHost.defaultEditTransactionIntent(appContext, summary.transactionId)
            val editPending = activityPendingIntent(EDIT_ACTION_REQUEST_CODE, targetEditIntent)
            val undoPending = buildUndoPendingIntent(summary.transactionId, summary.uid)
            val undoAction = Notification.Action.Builder(null as Icon?, "撤销", undoPending).build()
            val editAction = Notification.Action.Builder(null as Icon?, "修改", editPending).build()

            val builder = baseBuilder(
                channelId = channel.id,
                title = title,
                subtitle = subtitle,
                contentIntent = editPending,
                timeoutMs = SAVED_TIMEOUT_MS,
                ongoing = promote,
                promote = promote,
                criticalText = formatShortCriticalText(summary),
            )
                .setAutoCancel(!promote)
                .addAction(undoAction)
                .addAction(editAction)

            val notification = builder.build()
            lastPromotable = Build.VERSION.SDK_INT >= 36 && notification.hasPromotableCharacteristics()
            nm.cancel(PROGRESS_NOTIFICATION_ID)
            nm.notify(SAVED_NOTIFICATION_ID, notification)
            lastFailure = ""
            true
        }.getOrElse { error ->
            lastFailure = error.javaClass.simpleName
            false
        }
    }

    fun showNotice(message: String): Boolean {
        val nm = manager ?: return false
        if (!nm.areNotificationsEnabled()) return false
        return runCatching {
            val channel = ensureChannel(nm, loading = false)
            if (channel.importance == NotificationManager.IMPORTANCE_NONE) return false
            val notification = Notification.Builder(appContext, channel.id)
                .setSmallIcon(smallIconResProvider())
                .setColor(EMERALD_ACCENT_COLOR)
                .setContentTitle("青笺记")
                .setContentText(message)
                .setContentIntent(activityPendingIntent(SAVED_NOTIFICATION_ID, mainIntentProvider()))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setLocalOnly(true)
                .setTimeoutAfter(NOTICE_TIMEOUT_MS)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build()
            nm.cancel(PROGRESS_NOTIFICATION_ID)
            nm.notify(SAVED_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    /** Non-destructive preview verifying Live Update eligibility without writing any transaction. */
    fun showPreview(loading: Boolean = false): JSONObject {
        val posted = if (loading) {
            showLoading("演示 · 正在识别账单")
        } else {
            val nm = manager
            if (nm == null || !nm.areNotificationsEnabled()) {
                lastFailure = "notifications_disabled"
                false
            } else {
                runCatching {
                    val channel = ensureChannel(nm, loading = false)
                    val promote = canPromote()
                    val notification = baseBuilder(
                        channelId = channel.id,
                        title = "演示 · 已记账 ¥28.5",
                        subtitle = "青笺记测试预览（不会写入账本）",
                        contentIntent = activityPendingIntent(SAVED_NOTIFICATION_ID, mainIntentProvider()),
                        timeoutMs = SAVED_TIMEOUT_MS,
                        ongoing = promote,
                        promote = promote,
                        criticalText = "-¥28.5",
                    ).setAutoCancel(!promote).build()
                    lastPromotable = Build.VERSION.SDK_INT >= 36 && notification.hasPromotableCharacteristics()
                    nm.notify(SAVED_NOTIFICATION_ID, notification)
                    true
                }.getOrDefault(false)
            }
        }
        return diagnostics().put("posted", posted)
    }

    fun cancel() {
        val nm = manager ?: return
        NOTIFICATION_IDS.forEach(nm::cancel)
    }

    fun diagnostics(): JSONObject = JSONObject()
        .put("supported", Build.VERSION.SDK_INT >= 36)
        .put("notificationsEnabled", manager?.areNotificationsEnabled() == true)
        .put("canPromote", canPromote())
        .put("promoted", promoted())
        .put("hasPromotableCharacteristics", lastPromotable)
        .put("channel", lastChannel)
        .put("failure", lastFailure)
        .put("nativePath", if (Build.VERSION.SDK_INT >= 36) "android_live_update" else "standard_high")

    private fun baseBuilder(
        channelId: String,
        title: String,
        subtitle: String,
        contentIntent: PendingIntent,
        timeoutMs: Long,
        ongoing: Boolean,
        promote: Boolean,
        criticalText: String,
    ): Notification.Builder {
        val builder = Notification.Builder(appContext, channelId)
            .setSmallIcon(smallIconResProvider())
            .setColor(EMERALD_ACCENT_COLOR)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(contentIntent)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setTimeoutAfter(timeoutMs)
        if (Build.VERSION.SDK_INT >= 36) {
            builder.addExtras(Bundle().apply { putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, promote) })
            builder.setShortCriticalText(truncateCriticalText(criticalText))
        }
        return builder
    }

    private fun buildUndoPendingIntent(transactionId: Long, uid: String): PendingIntent {
        val intent = Intent(appContext, CaptureNotificationActionReceiver::class.java).apply {
            action = CaptureNotificationActionReceiver.ACTION_UNDO
            putExtra(CaptureNotificationActionReceiver.EXTRA_TX_ID, transactionId)
            putExtra(CaptureNotificationActionReceiver.EXTRA_TX_UID, uid)
            putExtra(CaptureNotificationActionReceiver.EXTRA_NOTIFICATION_ID, SAVED_NOTIFICATION_ID)
        }
        val requestCode = UNDO_ACTION_REQUEST_BASE + (transactionId and 0x7FFF).toInt()
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun activityPendingIntent(requestCode: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun ensureChannel(nm: NotificationManager, loading: Boolean): NotificationChannel {
        val id = if (loading) PROGRESS_CHANNEL_ID else SAVED_CHANNEL_ID
        nm.getNotificationChannel(id)?.let { return it }
        val channel = if (loading) {
            NotificationChannel(id, "账单识别进度", NotificationManager.IMPORTANCE_LOW).apply {
                description = "离线识别账单时的简短进度提示"
            }
        } else {
            NotificationChannel(id, "账单记账实况", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "记账完成后的实况通知（支持撤销与修改，8 秒自动消失）"
            }
        }.apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
        return nm.getNotificationChannel(id) ?: channel
    }

    companion object {
        const val PROGRESS_CHANNEL_ID = "qingjian_recognition_progress"
        const val SAVED_CHANNEL_ID = "qingjian_recognition_live"
        const val PROGRESS_NOTIFICATION_ID = 4700
        const val SAVED_NOTIFICATION_ID = 4701
        const val SAVED_TIMEOUT_MS = 8_000L
        const val LOADING_TIMEOUT_MS = 60_000L
        const val NOTICE_TIMEOUT_MS = 4_000L
        const val MAX_CRITICAL_TEXT_CHARS = 7
        const val LOADING_CRITICAL_TEXT = "识别中"
        const val EMERALD_ACCENT_COLOR = 0xFF1A7F72.toInt()
        const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
        private const val EDIT_ACTION_REQUEST_CODE = 4710
        private const val UNDO_ACTION_REQUEST_BASE = 4800
        private val NOTIFICATION_IDS = setOf(PROGRESS_NOTIFICATION_ID, SAVED_NOTIFICATION_ID)

        /** Formats a concise status-bar chip string strictly bounded to `<= 7` characters. */
        fun formatShortCriticalText(summary: CapturedTxSummary): String {
            val prefix = when (summary.type) {
                TransactionKind.EXPENSE -> "-¥"
                TransactionKind.INCOME, TransactionKind.REFUND -> "+¥"
                TransactionKind.TRANSFER -> "¥"
            }
            val full = prefix + Money.display(summary.amountCents)
            if (full.length <= MAX_CRITICAL_TEXT_CHARS) return full
            val whole = prefix + (summary.amountCents / 100L).toString()
            return truncateCriticalText(whole)
        }

        fun truncateCriticalText(raw: String, maxChars: Int = MAX_CRITICAL_TEXT_CHARS): String {
            val trimmed = raw.trim()
            if (trimmed.length <= maxChars) return trimmed
            return trimmed.take(maxChars)
        }
    }
}
