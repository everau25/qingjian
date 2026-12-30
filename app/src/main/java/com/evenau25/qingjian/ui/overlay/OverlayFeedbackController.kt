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
import com.evenau25.qingjian.domain.port.ScreenshotHideLease
import com.evenau25.qingjian.domain.util.runSuspendCatching
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Returns true only when dry-run preview is allowed to pop a floating card under [feedbackStyle]. */
internal fun shouldShowDryRunOverlay(
    feedbackStyle: FeedbackStyle,
    canDrawOverlays: Boolean,
    hasWindowManager: Boolean,
): Boolean = feedbackStyle != FeedbackStyle.LIVE_ONLY && canDrawOverlays && hasWindowManager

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
    private val privacyMaskProvider: () -> Boolean = { false },
    private val categoriesProvider: suspend () -> List<Category>,
    private val accountsProvider: suspend () -> List<Account>,
    private val onOpenFullEdit: (PendingCaptureCandidate, CaptureUserOverrides?) -> Unit,
) : CaptureFeedbackPort {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager? = appContext.getSystemService(WindowManager::class.java)

    private data class OverlayRequest(
        val wm: WindowManager,
        val candidate: PendingCaptureCandidate,
        val countdownSec: Int,
        val isDryRun: Boolean,
        val onCommit: (CaptureUserOverrides?) -> Unit,
        val onDismiss: () -> Unit,
        val onProgrammaticDismiss: () -> Unit,
        val onFullEdit: (PendingCaptureCandidate, CaptureUserOverrides?) -> Unit,
        val commitOnDisplayFailure: Boolean = true,
        val onDisplayFailed: () -> Unit = {},
    )

    private val presentation = OverlayPresentationController<OverlayRequest>(
        isDryRun = { it.isDryRun },
        isManualMode = { it.countdownSec <= 0 },
        canCommitOnDisplayFailure = { it.commitOnDisplayFailure },
    )

    private val screenshotHide = OverlayScreenshotHideCoordinator(
        mainScheduler = HandlerMainThreadScheduler(mainHandler),
        applyHiddenOnMain = ::applyHiddenOnMain,
    )

    @Volatile
    private var activeOverlay: FloatingConfirmOverlay? = null

    override fun showLoading(taskId: Long, message: String) {
        if (feedbackStyleProvider() != FeedbackStyle.OVERLAY_ONLY) {
            liveUpdate.showLoading(message, privacyMask = privacyMaskProvider())
        }
    }

    override fun showPendingOverlay(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
        onHandoffToFullEdit: () -> Unit,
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
            onCommit = onCommit,
            onDismiss = onDismiss,
            onProgrammaticDismiss = onHandoffToFullEdit,
            onFullEdit = { cand, overrides ->
                liveUpdate.cancel()
                onHandoffToFullEdit()
                onOpenFullEdit(cand, overrides)
            },
        )
    }

    override fun showPendingOverlayWithFullEdit(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
        onProgrammaticDismiss: () -> Unit,
        onRequestFullEdit: (CaptureUserOverrides?) -> Unit,
    ) = showPendingOverlayWithFullEdit(
        taskId = taskId,
        candidate = candidate,
        countdownSec = countdownSec,
        onCommit = onCommit,
        onDismiss = onDismiss,
        onProgrammaticDismiss = onProgrammaticDismiss,
        onRequestFullEdit = onRequestFullEdit,
        commitOnDisplayFailure = true,
        onDisplayFailed = {},
    )

    override fun showPendingOverlayWithFullEdit(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
        onProgrammaticDismiss: () -> Unit,
        onRequestFullEdit: (CaptureUserOverrides?) -> Unit,
        commitOnDisplayFailure: Boolean,
        onDisplayFailed: () -> Unit,
    ) {
        val style = feedbackStyleProvider()
        val wm = windowManager
        val canDraw = runCatching { Settings.canDrawOverlays(appContext) }.getOrDefault(false)
        if (style == FeedbackStyle.LIVE_ONLY || wm == null || !canDraw) {
            if (commitOnDisplayFailure) onCommit(null) else onDisplayFailed()
            return
        }
        presentOverlay(
            wm = wm,
            candidate = candidate,
            countdownSec = countdownSec,
            isDryRun = false,
            onCommit = onCommit,
            onDismiss = onDismiss,
            onProgrammaticDismiss = onProgrammaticDismiss,
            onFullEdit = { _, overrides ->
                liveUpdate.cancel()
                onRequestFullEdit(overrides)
            },
            commitOnDisplayFailure = commitOnDisplayFailure,
            onDisplayFailed = onDisplayFailed,
        )
    }

    override fun showSavedFeedback(saved: CaptureIngestResult.Saved) {
        if (feedbackStyleProvider() != FeedbackStyle.OVERLAY_ONLY) {
            liveUpdate.showSaved(saved.summary, privacyMask = privacyMaskProvider())
        } else {
            liveUpdate.cancel()
        }
    }

    override fun showTerminalNotice(message: String) {
        if (feedbackStyleProvider() != FeedbackStyle.OVERLAY_ONLY) {
            liveUpdate.showNotice(message, privacyMask = privacyMaskProvider())
        } else {
            liveUpdate.cancel()
        }
    }

    override suspend fun acquireScreenshotHideLease(): ScreenshotHideLease =
        screenshotHide.acquireLease()

    override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean =
        screenshotHide.setLegacyHiddenSync(hidden)

    /** Synchronously tears down any visible overlay on the main thread (never used for screenshot hide). */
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

    /**
     * Suspends any mounted/queued overlays before full backup restore WITHOUT invoking `onCommit`,
     * `onDismiss`, or `onProgrammaticDismiss` (pauses countdown, zero DB writes). On true rollback,
     * `RestoreCaptureCoordinator` re-dispatches verified stashed overlays via SSOT (F03).
     */
    fun suspendAllForRestore() {
        liveUpdate.cancel()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            discardAllForRestoreOnMain()
            return
        }
        val latch = CountDownLatch(1)
        val posted = mainHandler.post {
            try {
                discardAllForRestoreOnMain()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            runCatching { latch.await(400L, TimeUnit.MILLISECONDS) }
        }
    }

    /**
     * Tears down any mounted overlay, cancels Live Update notifications, and drains all queued
     * pre-restore overlay requests WITHOUT invoking `onCommit`, `onDismiss`, or `onProgrammaticDismiss`
     * so full JSON restore never auto-commits stale bills (R05).
     */
    fun discardAllForRestore() = suspendAllForRestore()

    private fun discardAllForRestoreOnMain() {
        val current = activeOverlay
        activeOverlay = null
        presentation.onDismissAll()
        current?.dismissImmediate(notifyDismiss = false)
        liveUpdate.cancel()
    }

    /** Shows a non-destructive preview card and optional Live Update notification without writing DB. */
    fun showDryRunPreview(countdownSec: Int): Boolean {
        val style = feedbackStyleProvider()
        if (style != FeedbackStyle.LIVE_ONLY && Looper.myLooper() == Looper.getMainLooper() && presentation.isOccupiedByRealItem()) {
            return false
        }
        val now = System.currentTimeMillis()
        if (style != FeedbackStyle.OVERLAY_ONLY) {
            liveUpdate.showPreview(privacyMask = privacyMaskProvider())
        }
        val canDraw = runCatching { Settings.canDrawOverlays(appContext) }.getOrDefault(false)
        val wm = windowManager
        if (!shouldShowDryRunOverlay(style, canDrawOverlays = canDraw, hasWindowManager = wm != null) || wm == null) {
            return false
        }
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
            countdownSec = countdownSec.coerceAtLeast(0),
            isDryRun = true,
            onCommit = { activeOverlay = null },
            onDismiss = { activeOverlay = null },
            onProgrammaticDismiss = { activeOverlay = null },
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
        onProgrammaticDismiss: () -> Unit,
        onFullEdit: (PendingCaptureCandidate, CaptureUserOverrides?) -> Unit,
        commitOnDisplayFailure: Boolean = true,
        onDisplayFailed: () -> Unit = {},
    ) {
        val request = OverlayRequest(
            wm = wm,
            candidate = candidate,
            countdownSec = countdownSec.coerceAtLeast(0),
            isDryRun = isDryRun,
            onCommit = onCommit,
            onDismiss = onDismiss,
            onProgrammaticDismiss = onProgrammaticDismiss,
            onFullEdit = onFullEdit,
            commitOnDisplayFailure = commitOnDisplayFailure,
            onDisplayFailed = onDisplayFailed,
        )
        mainHandler.post {
            when (
                val plan = presentation.onPresent(
                    request = request,
                    activeOverlayUserInteracting = activeOverlay?.isUserInteracting == true,
                )
            ) {
                OverlayPresentationController.PresentPlan.IgnoreDryRun -> Unit
                is OverlayPresentationController.PresentPlan.StartLoad -> {
                    launchOverlayView(plan.item, plan.loadToken)
                }
                is OverlayPresentationController.PresentPlan.CommitActiveAndStartLoad -> {
                    val prev = activeOverlay
                    activeOverlay = null
                    if (plan.toCommitWasDryRun) {
                        prev?.dismissImmediate(notifyDismiss = false)
                    } else if (prev != null && !prev.commitImmediate()) {
                        handleFallbackWithoutDisplay(plan.toCommit)
                    } else if (prev == null) {
                        handleFallbackWithoutDisplay(plan.toCommit)
                    }
                    launchOverlayView(plan.toShow, plan.loadToken)
                }
                OverlayPresentationController.PresentPlan.Enqueued -> Unit
                is OverlayPresentationController.PresentPlan.CommitEvictedAndEnqueue -> {
                    handleFallbackWithoutDisplay(plan.evictedToCommit)
                }
            }
        }
    }

    private fun handleFallbackWithoutDisplay(request: OverlayRequest) {
        if (request.isDryRun) return
        if (request.commitOnDisplayFailure) {
            request.onCommit(null)
        } else {
            request.onDisplayFailed()
        }
    }

    private fun launchOverlayView(request: OverlayRequest, loadToken: Long) {
        scope.launch(Dispatchers.IO) {
            val cats = runSuspendCatching { categoriesProvider() }.getOrDefault(emptyList())
            val accs = runSuspendCatching { accountsProvider() }.getOrDefault(emptyList())
            val dark = resolveDark()
            val privacyMask = privacyMaskProvider()
            mainHandler.post {
                if (!presentation.isLoadCurrent(request, loadToken)) return@post
                val overlay = FloatingConfirmOverlay(
                    context = appContext,
                    windowManager = request.wm,
                    candidate = request.candidate,
                    countdownSec = request.countdownSec,
                    darkTheme = dark,
                    privacyMaskEnabled = privacyMask,
                    isDryRun = request.isDryRun,
                    categories = cats,
                    accounts = accs,
                    onCommit = { overrides ->
                        activeOverlay = null
                        request.onCommit(overrides)
                        showNextQueuedIfAny(request)
                    },
                    onDismiss = {
                        activeOverlay = null
                        request.onDismiss()
                        showNextQueuedIfAny(request)
                    },
                    onOpenFullEdit = { cand, overrides ->
                        activeOverlay = null
                        request.onFullEdit(cand, overrides)
                        showNextQueuedIfAny(request)
                    },
                )
                val shown = runCatching { overlay.show() }.getOrDefault(false)
                when (val outcome = presentation.onLoadFinished(request, loadToken, showSucceeded = shown)) {
                    OverlayPresentationController.LoadCompleteAction.StaleIgnored -> {
                        if (shown) overlay.dismissImmediate(notifyDismiss = false)
                    }
                    is OverlayPresentationController.LoadCompleteAction.Mounted -> {
                        activeOverlay = overlay
                        val shouldHide = screenshotHide.isHidden()
                        presentation.setHiddenForScreenshot(shouldHide)
                        if (shouldHide) {
                            overlay.setTemporarilyHidden(true)
                        }
                    }
                    is OverlayPresentationController.LoadCompleteAction.ShowFailed -> {
                        if (outcome.commitFallback) {
                            request.onCommit(null)
                        } else if (!request.isDryRun) {
                            request.onDisplayFailed()
                        }
                        if (outcome.nextToLoad != null && outcome.nextLoadToken != null) {
                            launchOverlayView(outcome.nextToLoad, outcome.nextLoadToken)
                        }
                    }
                }
            }
        }
    }

    private fun showNextQueuedIfAny(settled: OverlayRequest) {
        val next = presentation.onActiveSettled(settled) ?: return
        launchOverlayView(next.item, next.loadToken)
    }

    private fun applyHiddenOnMain(shouldHide: Boolean): Boolean {
        presentation.setHiddenForScreenshot(shouldHide)
        val overlay = activeOverlay ?: return false
        overlay.setTemporarilyHidden(shouldHide)
        return shouldHide && overlay.isTemporarilyHidden
    }

    private fun dismissOnMainLocked(notifyDismiss: Boolean): Boolean {
        val current = activeOverlay
        activeOverlay = null
        val plan = presentation.onDismissAll()
        val first = plan.drained.firstOrNull()
        if (current == null) {
            if (plan.hadLoading && notifyDismiss) {
                if (first != null && !first.isDryRun) {
                    liveUpdate.cancel()
                    first.onProgrammaticDismiss()
                }
                plan.drained.drop(1).forEach(::handleFallbackWithoutDisplay)
                return true
            }
            plan.drained.forEach(::handleFallbackWithoutDisplay)
            return false
        }
        val wasVisible = current.dismissImmediate(notifyDismiss = false)
        if (wasVisible && notifyDismiss && first != null && !first.isDryRun) {
            liveUpdate.cancel()
            first.onProgrammaticDismiss()
        }
        plan.drained.drop(1).forEach(::handleFallbackWithoutDisplay)
        return wasVisible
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
