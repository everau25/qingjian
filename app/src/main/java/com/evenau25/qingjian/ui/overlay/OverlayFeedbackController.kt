/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import com.evenau25.qingjian.capture.RecognitionLiveUpdate
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.data.prefs.ThemeMode
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates [FloatingConfirmOverlay] (when `SYSTEM_ALERT_WINDOW` is granted) and Android 16
 * [RecognitionLiveUpdate] notifications, enforcing strict feedback-style preferences and
 * synchronous pre-screenshot overlay teardown.
 */
class OverlayFeedbackController(
    context: Context,
    private val scope: CoroutineScope,
    private val liveUpdate: RecognitionLiveUpdate,
    private val themeModeProvider: () -> ThemeMode,
    private val feedbackStyleProvider: () -> FeedbackStyle,
    private val categoriesProvider: suspend () -> List<Category>,
    private val accountsProvider: suspend () -> List<Account>,
    private val onOpenFullEdit: (PendingCaptureCandidate, CaptureUserOverrides?) -> Unit,
) : CaptureFeedbackPort {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager? = appContext.getSystemService(WindowManager::class.java)
    private val suppressNextNotice = AtomicBoolean(false)

    @Volatile
    private var activeOverlay: FloatingConfirmOverlay? = null

    override fun showLoading(taskId: Long, message: String) {
        if (feedbackStyleProvider() != FeedbackStyle.OVERLAY_ONLY) {
            liveUpdate.showLoading(message)
        }
    }

    override fun showPendingOverlay(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
    ) {
        val style = feedbackStyleProvider()
        val wm = windowManager
        val canDraw = runCatching { Settings.canDrawOverlays(appContext) }.getOrDefault(false)
        if (style == FeedbackStyle.LIVE_ONLY || wm == null || !canDraw) {
            // Gracefully fall back to immediate commit so Live Update notification owns feedback.
            onCommit(null)
            return
        }
        presentOverlay(
            wm = wm,
            candidate = candidate,
            countdownSec = countdownSec,
            isDryRun = false,
            onCommit = { overrides ->
                activeOverlay = null
                onCommit(overrides)
            },
            onDismiss = {
                activeOverlay = null
                onDismiss()
            },
            onFullEdit = { cand, overrides ->
                activeOverlay = null
                suppressNextNotice.set(true)
                onDismiss()
                onOpenFullEdit(cand, overrides)
            },
        )
    }

    override fun showSavedFeedback(saved: CaptureIngestResult.Saved) {
        if (feedbackStyleProvider() != FeedbackStyle.OVERLAY_ONLY) {
            liveUpdate.showSaved(saved.summary)
        } else {
            liveUpdate.cancel()
        }
    }

    override fun showTerminalNotice(message: String) {
        if (suppressNextNotice.compareAndSet(true, false)) {
            liveUpdate.cancel()
            return
        }
        if (feedbackStyleProvider() != FeedbackStyle.OVERLAY_ONLY) {
            liveUpdate.showNotice(message)
        } else {
            liveUpdate.cancel()
        }
    }

    override fun dismissOverlayBeforeScreenshot(): Boolean = dismissImmediate(notifyDismiss = true)

    /** Synchronously tears down any visible overlay on the main thread before `screencap -p`. */
    fun dismissImmediate(notifyDismiss: Boolean = true): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return dismissOnMainLocked(notifyDismiss)
        }
        val wasVisible = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                wasVisible.set(dismissOnMainLocked(notifyDismiss))
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(400L, TimeUnit.MILLISECONDS) }
        return wasVisible.get()
    }

    /** Shows a non-destructive preview card and optional Live Update notification without writing DB. */
    fun showDryRunPreview(countdownSec: Int): Boolean {
        val canDraw = runCatching { Settings.canDrawOverlays(appContext) }.getOrDefault(false)
        val wm = windowManager
        val now = System.currentTimeMillis()
        if (feedbackStyleProvider() != FeedbackStyle.OVERLAY_ONLY) {
            liveUpdate.showPreview(loading = false)
        }
        if (!canDraw || wm == null) return false
        val sample = PendingCaptureCandidate(
            eventKey = null,
            capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "演示预览", now),
            bill = ParsedBill(
                amountCents = 2850L,
                direction = Direction.EXPENSE,
                merchant = "瑞幸咖啡（演示）",
                category = "餐饮美食",
                occurredAt = now,
                transactionId = null,
                reliable = true,
                reason = "dry_run",
            ),
            ledgerId = 0L,
            type = TransactionKind.EXPENSE,
            amountCents = 2850L,
            categoryId = null,
            categoryName = "餐饮美食",
            accountId = null,
            accountName = "微信零钱",
            merchant = "瑞幸咖啡（演示）",
            note = "演示预览（不会写入账本）",
            occurredAtMs = now,
            timeExplicit = true,
            reviewState = TransactionReviewState.POSTED,
        )
        presentOverlay(
            wm = wm,
            candidate = sample,
            countdownSec = countdownSec,
            isDryRun = true,
            onCommit = { activeOverlay = null },
            onDismiss = { activeOverlay = null },
            onFullEdit = { _, _ -> activeOverlay = null },
        )
        return true
    }

    private fun presentOverlay(
        wm: WindowManager,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        isDryRun: Boolean,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
        onFullEdit: (PendingCaptureCandidate, CaptureUserOverrides?) -> Unit,
    ) {
        scope.launch(Dispatchers.IO) {
            val cats = runCatching { categoriesProvider() }.getOrDefault(emptyList())
            val accs = runCatching { accountsProvider() }.getOrDefault(emptyList())
            val dark = resolveDark()
            mainHandler.post {
                dismissOnMainLocked(notifyDismiss = true)
                val overlay = FloatingConfirmOverlay(
                    context = appContext,
                    windowManager = wm,
                    candidate = candidate,
                    countdownSec = countdownSec,
                    darkTheme = dark,
                    isDryRun = isDryRun,
                    categories = cats,
                    accounts = accs,
                    onCommit = onCommit,
                    onDismiss = onDismiss,
                    onOpenFullEdit = onFullEdit,
                )
                if (overlay.show()) {
                    activeOverlay = overlay
                } else if (!isDryRun) {
                    onCommit(null)
                }
            }
        }
    }

    private fun dismissOnMainLocked(notifyDismiss: Boolean): Boolean {
        val current = activeOverlay ?: return false
        activeOverlay = null
        if (notifyDismiss) suppressNextNotice.set(true)
        return current.dismissImmediate(notifyDismiss = notifyDismiss)
    }

    private fun resolveDark(): Boolean = when (themeModeProvider()) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> {
            val night = appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            night == Configuration.UI_MODE_NIGHT_YES
        }
    }
}
