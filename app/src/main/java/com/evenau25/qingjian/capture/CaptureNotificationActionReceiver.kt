/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Handles the "撤销" PendingIntent action on Android 16 Live Update saved notifications.
 * Performs an atomic UID-verified rollback via `CaptureLedgerPort.undoTransaction` inside `goAsync()`.
 */
class CaptureNotificationActionReceiver internal constructor(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeoutMs: Long = UNDO_TIMEOUT_MS,
) : BroadcastReceiver() {
    constructor() : this(Dispatchers.IO, UNDO_TIMEOUT_MS)

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_UNDO) return
        val txId = intent.getLongExtra(EXTRA_TX_ID, -1L)
        val txUid = intent.getStringExtra(EXTRA_TX_UID).orEmpty()
        val notificationId = intent.getIntExtra(
            EXTRA_NOTIFICATION_ID,
            RecognitionLiveUpdate.SAVED_NOTIFICATION_ID,
        )
        runCatching {
            context.applicationContext
                .getSystemService(NotificationManager::class.java)
                ?.cancel(notificationId)
        }
        if (txId <= 0L || txUid.isBlank()) return
        val host = CaptureRuntimeHost.from(context) ?: return
        val pendingResult = goAsync() ?: return
        host.applicationScope.launch(dispatcher) {
            try {
                executeUndo(
                    host = host,
                    txId = txId,
                    txUid = txUid,
                    timeoutMs = timeoutMs,
                )
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }

    companion object {
        const val ACTION_UNDO = "com.evenau25.qingjian.action.UNDO_CAPTURED_TX"
        const val EXTRA_TX_ID = "extra_tx_id"
        const val EXTRA_TX_UID = "extra_tx_uid"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
        internal const val UNDO_TIMEOUT_MS = 6_000L
        internal const val MSG_UNDO_SUCCESS = "已撤销该笔账单"
        internal const val MSG_UNDO_UNAVAILABLE = "该账单已删除或无法撤销"
        internal const val MSG_UNDO_FAILED = "撤销失败，请在账单页手动删除"

        internal suspend fun executeUndo(
            host: CaptureRuntimeHost,
            txId: Long,
            txUid: String,
            timeoutMs: Long = UNDO_TIMEOUT_MS,
        ): Boolean {
            return try {
                val undone = withTimeoutOrNull(timeoutMs) {
                    if (!host.awaitDatabaseReady()) return@withTimeoutOrNull false
                    host.captureLedger.undoTransaction(txId, txUid)
                } == true
                val message = if (undone) MSG_UNDO_SUCCESS else MSG_UNDO_UNAVAILABLE
                runCatching { host.captureFeedback.showTerminalNotice(message) }
                if (undone) {
                    runCatching { host.onCaptureStateChanged() }
                }
                undone
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                runCatching { host.captureFeedback.showTerminalNotice(MSG_UNDO_FAILED) }
                false
            }
        }
    }
}
