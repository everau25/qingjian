/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.rootcenter

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecognitionTask

/**
 * Toggles standard bank/Alipay/SMS notification sources (`BankNotificationApp.defaultEnabledIds`)
 * while strictly preserving the user's independent opt-in WeChat notification fallback toggle.
 */
internal fun computeBankNotifyToggleAllIds(
    currentEnabledIds: Set<String>,
    enableAllDefaults: Boolean,
): Set<String> {
    val standardTarget = if (enableAllDefaults) BankNotificationApp.defaultEnabledIds else emptySet()
    return if (BankNotificationApp.WECHAT_NOTIFY.id in currentEnabledIds) {
        standardTarget + BankNotificationApp.WECHAT_NOTIFY.id
    } else {
        standardTarget
    }
}

/**
 * Resolves the exact target ledger used by the backend auto-capture pipeline:
 * - Honors [autoCaptureLedgerId] when `> 0L` and still present in [ledgers].
 * - Otherwise mirrors `CapturePipelineUseCase` + `LedgerDao.getDefault()`
 *   (`ORDER BY is_default DESC, sort_order ASC, id ASC LIMIT 1`), NEVER `state.activeLedger`.
 */
internal fun resolveAutoCaptureTargetLedger(
    ledgers: List<Ledger>,
    autoCaptureLedgerId: Long,
): Ledger? {
    if (autoCaptureLedgerId > 0L) {
        ledgers.firstOrNull { it.id == autoCaptureLedgerId }?.let { return it }
    }
    return ledgers.minWithOrNull(
        compareByDescending<Ledger> { it.isDefault }
            .thenBy { it.sortOrder }
            .thenBy { it.id },
    )
}

/** Produces an accurate user-facing Snackbar message for dry-run preview based on actual feedback state. */
internal fun dryRunPreviewFeedbackMessage(
    overlayShown: Boolean,
    overlayAllowed: Boolean,
    notificationsEnabled: Boolean,
    feedbackStyle: FeedbackStyle,
): String {
    if (feedbackStyle == FeedbackStyle.LIVE_ONLY) {
        return if (notificationsEnabled) {
            "当前为仅实况模式，已试发实况通知预览"
        } else {
            "当前为仅实况模式，系统通知未开启，请先授予通知权限"
        }
    }
    val liveRequested = feedbackStyle != FeedbackStyle.OVERLAY_ONLY
    val liveAvailable = liveRequested && notificationsEnabled
    return when {
        overlayShown && liveAvailable -> "已试发悬浮确认卡与实况通知预览"
        overlayShown && !liveRequested -> "已试发悬浮确认卡预览"
        overlayShown -> "已试发悬浮确认卡预览（系统通知未开启）"
        !overlayAllowed && liveAvailable -> "未授权悬浮窗，已试发实况通知预览"
        !overlayAllowed && !liveRequested -> "未授权悬浮窗，请先授予悬浮窗权限"
        !overlayAllowed -> "未授权悬浮窗与通知权限，请先授予权限"
        else -> "当前有待确认账单，已跳过演示预览"
    }
}

internal fun shouldRefreshPermissionsOnLifecycleEvent(event: Lifecycle.Event): Boolean =
    event == Lifecycle.Event.ON_RESUME

/**
 * Decides whether [RootCenterScreen] should execute a live `su -c id` probe on refresh:
 * - Always probes once on initial entry (`!initialLiveChecked`).
 * - Re-probes on subsequent `ON_RESUME` returns (`resumeRefreshTick != lastLiveProbeResumeTick`)
 *   ONLY when Root was not yet granted (`lastSnapshotRootGranted != true`), so returning from
 *   Magisk/KernelSU/SukiSU after granting immediately updates to green without re-probing on
 *   in-screen switch toggles or once already authorized.
 */
internal fun shouldProbeRootLiveOnRefresh(
    initialLiveChecked: Boolean,
    resumeRefreshTick: Int,
    lastLiveProbeResumeTick: Int,
    lastSnapshotRootGranted: Boolean?,
): Boolean {
    if (!initialLiveChecked) return true
    if (resumeRefreshTick == lastLiveProbeResumeTick) return false
    return lastSnapshotRootGranted != true
}

/**
 * Single source of truth resolving a user-facing channel label for [RecognitionTask] rows across
 * Root Center and Mine Hub: notification tasks prioritize [BankNotificationApp.byPackage] so bank,
 * wallet, e-commerce, and SMS notifications never fall back to `"手动"`.
 */
internal fun resolveRecognitionTaskOriginLabel(task: RecognitionTask): String =
    resolveRecognitionTaskOriginLabel(task.source, task.origin)

internal fun resolveRecognitionTaskOriginLabel(source: Source, origin: String): String {
    val pkg = origin.substringAfter(':', origin)
    val isNotify = source == Source.NOTIFICATION ||
        source == Source.SMS ||
        origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)
    return if (isNotify) {
        BankNotificationApp.byPackage(pkg)?.label
            ?: PaymentApps.byPackage(pkg)?.label
            ?: "动账通知"
    } else {
        PaymentApps.byPackage(pkg)?.label
            ?: BankNotificationApp.byPackage(pkg)?.label
            ?: "手动"
    }
}

internal fun readOverlayPermissionAllowed(context: Context): Boolean =
    runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

internal fun readNotificationPermissionEnabled(context: Context): Boolean =
    runCatching {
        context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    }.getOrDefault(false)

internal fun openOverlayPermissionSettings(context: Context): Boolean {
    val intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        "package:${context.packageName}".toUri(),
    )
    return runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}

internal fun openNotificationPermissionSettings(context: Context): Boolean {
    val notifIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }
    if (runCatching { context.startActivity(notifIntent); true }.getOrDefault(false)) {
        return true
    }
    val detailsIntent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        "package:${context.packageName}".toUri(),
    )
    return runCatching {
        context.startActivity(detailsIntent)
        true
    }.getOrDefault(false)
}
