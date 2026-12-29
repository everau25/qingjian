/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.content.Context
import android.content.Intent
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.root.RootHealthWatchdog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job

/** Callback invoked by `RootBootRestoreReceiver` after reboot or package update to restore alarms. */
fun interface AlarmRescheduleCallback {
    suspend fun rescheduleAll()
}

/** Point-in-time capture preferences snapshot read without blocking disk IO on the main thread. */
data class CaptureSettingsSnapshot(
    val autoBookkeepingEnabled: Boolean = false,
    val enabledPaymentApps: Set<String> = PaymentApps.allPackageNames,
    val bankNotifyEnabled: Boolean = true,
    val enabledBankNotifyIds: Set<String> = BankNotificationApp.defaultEnabledIds,
    val bootAutoRestoreEnabled: Boolean = true,
    val overlayEnabled: Boolean = true,
    val overlayCountdownSec: Int = 5,
    val liveUpdateEnabled: Boolean = true,
) {
    val anyCaptureEnabled: Boolean
        get() = autoBookkeepingEnabled || (bankNotifyEnabled && enabledBankNotifyIds.isNotEmpty())

    fun autoAllowed(packageName: String): Boolean =
        autoBookkeepingEnabled && packageName in enabledPaymentApps

    fun enabledBankNotifyPackages(): Set<String> =
        if (bankNotifyEnabled) BankNotificationApp.packagesForEnabledIds(enabledBankNotifyIds) else emptySet()

    companion object {
        /** Safe all-disabled snapshot returned while the database is unavailable or startup-blocked. */
        val DISABLED: CaptureSettingsSnapshot = CaptureSettingsSnapshot(
            autoBookkeepingEnabled = false,
            enabledPaymentApps = emptySet(),
            bankNotifyEnabled = false,
            enabledBankNotifyIds = emptySet(),
            bootAutoRestoreEnabled = false,
            overlayEnabled = false,
            liveUpdateEnabled = false,
        )
    }
}

/** Zero-PII diagnostic event sink bridged to Room `diagnostic_events` by the application container. */
fun interface CaptureDiagnosticSink {
    fun recordEvent(category: String, stage: String, outcome: String, detailJson: String)

    companion object {
        val NoOp = CaptureDiagnosticSink { _, _, _, _ -> }
    }
}

/**
 * Dependency host contract implemented by `QingJianApp` so `RootCaptureService`,
 * `RootBootRestoreReceiver`, and `CaptureNotificationActionReceiver` resolve runtime ports
 * cleanly without circular coupling to UI or Room DAOs.
 */
interface CaptureRuntimeHost {
    val applicationScope: CoroutineScope
    val captureLedger: CaptureLedgerPort
    val recognitionTasks: RecognitionTaskPort
    val captureFeedback: CaptureFeedbackPort
    val ocrClient: OcrClient
    val captureQueue: PaymentRecognitionQueue
    val rootHealthWatchdog: RootHealthWatchdog
    val liveUpdate: RecognitionLiveUpdate
    val alarmRescheduler: AlarmRescheduleCallback
    val diagnostics: CaptureDiagnosticSink
    val taskRecovery: Deferred<Unit>
    val manualDebugRecorder: ManualDebugRecorder?
        get() = null

    val pendingOverlayDedup: PendingOverlayDedupCoordinator?
        get() = null

    val fullEditHandoff: FullEditHandoffCoordinator?
        get() = null

    val notificationSmallIconRes: Int
        get() = android.R.drawable.ic_menu_agenda

    fun settingsSnapshot(): CaptureSettingsSnapshot

    /** Preferences snapshot readable while DB is still opening; returns disabled when DB startup is blocked. */
    fun bootPreferencesSnapshot(): CaptureSettingsSnapshot = settingsSnapshot()

    fun setBootAutoRestoreEnabled(enabled: Boolean) {}

    val isDatabaseAvailable: Boolean
        get() = true

    /** True ONLY when [PreUpgradeDbGuard] permanently refused DB startup (`DowngradeBlocked` / `BackupFailed`). */
    val isDatabaseStartupBlocked: Boolean
        get() = false

    suspend fun awaitDatabaseReady(): Boolean = isDatabaseAvailable

    suspend fun awaitPreferencesLoaded() {}

    fun arePreferencesLoaded(): Boolean = true

    fun isNotificationUndoActionAllowed(): Boolean = true

    suspend fun evaluateNotificationUndoAccess(): NotificationUndoAccess = NotificationUndoAccess.ALLOWED

    fun setDebugPillTemporarilyHidden(hidden: Boolean) {}

    suspend fun cleanupTerminalTaskImage(taskId: Long) {}

    fun autoGeneration(packageName: String): Long = 0L

    fun captureGeneration(): Long = 0L

    fun isCapturePausedForRestore(): Boolean = false

    fun trackCaptureSettlementJob(job: Job) {}

    fun onCaptureStateChanged() {}

    fun createMainActivityIntent(): Intent

    fun createEditTransactionIntent(transactionId: Long): Intent

    fun createRootCenterIntent(): Intent

    companion object {
        const val MAIN_ACTIVITY_CLASS = "com.evenau25.qingjian.MainActivity"
        const val EXTRA_OPEN_ADD = "com.evenau25.qingjian.extra.OPEN_ADD"
        const val EXTRA_EDIT_TX_ID = "com.evenau25.qingjian.extra.EDIT_TX_ID"
        const val EXTRA_OPEN_ROOT_CENTER = "com.evenau25.qingjian.extra.OPEN_ROOT_CENTER"

        fun from(context: Context): CaptureRuntimeHost? =
            context.applicationContext as? CaptureRuntimeHost

        fun defaultMainActivityIntent(context: Context): Intent =
            Intent().setClassName(context.packageName, MAIN_ACTIVITY_CLASS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }

        fun defaultEditTransactionIntent(context: Context, transactionId: Long): Intent =
            defaultMainActivityIntent(context).putExtra(EXTRA_EDIT_TX_ID, transactionId)

        fun defaultRootCenterIntent(context: Context): Intent =
            defaultMainActivityIntent(context).putExtra(EXTRA_OPEN_ROOT_CENTER, true)
    }
}
