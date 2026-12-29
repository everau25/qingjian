/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import android.content.Intent
import com.evenau25.qingjian.R
import com.evenau25.qingjian.capture.AlarmRescheduleCallback
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.CaptureSettingsSnapshot
import com.evenau25.qingjian.capture.PaymentRecognitionQueue
import com.evenau25.qingjian.capture.RecognitionLiveUpdate
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.root.CapturedFrame
import com.evenau25.qingjian.root.FrameFingerprint
import com.evenau25.qingjian.root.RootCaptureProbeHelpers
import com.evenau25.qingjian.root.RootCaptureState
import com.evenau25.qingjian.root.RootCommandResult
import com.evenau25.qingjian.root.RootHealthWatchdog
import com.evenau25.qingjian.root.ShellRunner
import java.util.concurrent.atomic.AtomicInteger
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.data.prefs.ThemeMode
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.ScreenshotHideLease
import com.evenau25.qingjian.domain.port.ScreenshotHideState
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings

/**
 * End-to-end Robolectric regression tests for B08:
 * main-thread stall > 300ms during screenshot temporary hide must NEVER leave
 * [FloatingConfirmOverlay] permanently `View.INVISIBLE`, paused, un-self-healable,
 * or blocking subsequent bills.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class OverlayScreenshotHideRecoveryTest {

    private val context: Context
        get() = TestOverlayContext(ApplicationProvider.getApplicationContext())

    private class TestOverlayContext(base: Context) : ContextWrapper(base) {
        @Suppress("DEPRECATION")
        private val stubResources = object : Resources(
            base.assets,
            base.resources.displayMetrics,
            base.resources.configuration,
        ) {
            override fun getString(id: Int): String = when (id) {
                R.string.overlay_account_chip_format -> "%1\$s · %2\$s"
                R.string.overlay_countdown_format -> "%d秒"
                R.string.overlay_meta_preview_format -> "演示 · %1\$s"
                R.string.overlay_meta_auto_format -> "自动 · %1\$s"
                else -> runCatching { super.getString(id) }.getOrDefault("")
            }

            override fun getString(id: Int, vararg formatArgs: Any?): String =
                String.format(getString(id), *formatArgs)

            override fun getDrawable(id: Int, theme: Theme?): Drawable =
                runCatching { super.getDrawable(id, theme) }.getOrNull() ?: ColorDrawable(Color.TRANSPARENT)

            @Deprecated("Deprecated in Java")
            override fun getDrawable(id: Int): Drawable = getDrawable(id, null)
        }

        override fun getApplicationContext(): Context = this

        override fun getResources(): Resources = stubResources
    }

    private val testCategories = listOf(
        Category(id = 1L, uid = "cat-food", name = "餐饮美食", direction = Direction.EXPENSE),
    )

    private val testAccounts = listOf(
        Account(
            id = 1L,
            uid = "acc-wechat",
            name = "微信零钱",
            nameNormalized = "微信零钱",
            accountType = AccountType.ASSET,
            balanceCents = 10_000L,
        ),
    )

    private fun candidate(id: Long, merchant: String, amountCents: Long): PendingCaptureCandidate {
        val now = 1_760_000_000_000L + id * 1_000L
        return PendingCaptureCandidate(
            eventKey = "ev-b08-$id",
            capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", merchant, now),
            bill = ParsedBill(amountCents, Direction.EXPENSE, merchant, "餐饮美食", now, null, true, "ok", true),
            ledgerId = 1L,
            type = TransactionKind.EXPENSE,
            amountCents = amountCents,
            categoryId = 1L,
            categoryName = "餐饮美食",
            accountId = 1L,
            accountName = "微信零钱",
            merchant = merchant,
            note = "",
            occurredAtMs = now,
            timeExplicit = true,
            reviewState = TransactionReviewState.POSTED,
        )
    }

    private fun buildController(scope: CoroutineScope): OverlayFeedbackController {
        ShadowSettings.setCanDrawOverlays(true)
        return OverlayFeedbackController(
            context = context,
            scope = scope,
            liveUpdate = RecognitionLiveUpdate(context),
            themeModeProvider = { ThemeMode.LIGHT },
            feedbackStyleProvider = { FeedbackStyle.OVERLAY_ONLY },
            categoriesProvider = { testCategories },
            accountsProvider = { testAccounts },
            onOpenFullEdit = { _, _ -> },
        )
    }

    private fun OverlayFeedbackController.inspectActiveOverlay(): FloatingConfirmOverlay? {
        val field = OverlayFeedbackController::class.java.getDeclaredField("activeOverlay")
        field.isAccessible = true
        return field.get(this) as? FloatingConfirmOverlay
    }

    private fun FloatingConfirmOverlay.inspectRootView(): FrameLayout? {
        val field = FloatingConfirmOverlay::class.java.getDeclaredField("rootContainer")
        field.isAccessible = true
        return field.get(this) as? FrameLayout
    }

    private fun FloatingConfirmOverlay.inspectCountdown(): OverlayCountdownController {
        val field = FloatingConfirmOverlay::class.java.getDeclaredField("countdown")
        field.isAccessible = true
        return field.get(this) as OverlayCountdownController
    }

    private fun awaitOverlayMounted(
        controller: OverlayFeedbackController,
        previous: FloatingConfirmOverlay? = null,
    ): FloatingConfirmOverlay {
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            val active = controller.inspectActiveOverlay()
            if (active != null && active !== previous && active.inspectRootView() != null) {
                return active
            }
            Thread.sleep(10L)
        }
        error("Timed out waiting for FloatingConfirmOverlay to mount")
    }

    private fun <T> awaitWithResponsiveMainLooper(deferred: Deferred<T>): T {
        val deadline = System.currentTimeMillis() + 3_000L
        while (!deferred.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5L)
        }
        ShadowLooper.idleMainLooper()
        return runBlocking { deferred.await() }
    }

    @Test
    fun `B08 T1 main thread blocked 350ms during acquireScreenshotHideLease keeps manual-mode overlay visible and unblocked`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val controller = buildController(scope)
                var bill1Committed = false
                var bill2Committed = false

                controller.showPendingOverlay(
                    taskId = 1L,
                    candidate = candidate(1L, "星巴克", 3200L),
                    countdownSec = 0,
                    onCommit = { bill1Committed = true },
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val overlay1 = awaitOverlayMounted(controller)
                val root1 = overlay1.inspectRootView().shouldNotBeNull()
                root1.visibility shouldBe View.VISIBLE

                // Main looper stays paused for 350ms (> 300ms hide wait timeout) while IO capture acquires lease.
                val timedOutLease = async(Dispatchers.IO) {
                    val lease = controller.acquireScreenshotHideLease()
                    try {
                        lease
                    } finally {
                        lease.release()
                    }
                }
                Thread.sleep(350L)
                val lease1 = timedOutLease.await()
                lease1.overlayHidden.shouldBeFalse()

                // Main thread unblocks and drains queue -> Bill 1 MUST remain visible and interactive!
                ShadowLooper.idleMainLooper()
                root1.visibility shouldBe View.VISIBLE
                overlay1.isTemporarilyHidden.shouldBeFalse()
                overlay1.inspectCountdown().hiddenForScreenshot.shouldBeFalse()

                // Subsequent fast capture hides and restores cleanly.
                val fastLease = awaitWithResponsiveMainLooper(
                    async(Dispatchers.IO) { controller.acquireScreenshotHideLease() },
                )
                fastLease.overlayHidden.shouldBeTrue()
                root1.visibility shouldBe View.INVISIBLE
                fastLease.release()
                ShadowLooper.idleMainLooper()
                root1.visibility shouldBe View.VISIBLE

                // Bill 2 arrives behind manual Bill 1; confirming Bill 1 immediately displays Bill 2 visible.
                controller.showPendingOverlay(
                    taskId = 2L,
                    candidate = candidate(2L, "瑞幸咖啡", 1800L),
                    countdownSec = 0,
                    onCommit = { bill2Committed = true },
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                ShadowLooper.idleMainLooper()
                overlay1.commitImmediate().shouldBeTrue()
                bill1Committed.shouldBeTrue()

                val overlay2 = awaitOverlayMounted(controller, previous = overlay1)
                overlay2.inspectRootView().shouldNotBeNull().visibility shouldBe View.VISIBLE
                overlay2.isTemporarilyHidden.shouldBeFalse()
                overlay2.commitImmediate().shouldBeTrue()
                bill2Committed.shouldBeTrue()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `B08 T2 main thread blocked 350ms during acquireScreenshotHideLease preserves auto-countdown and superseding bill visibility`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val controller = buildController(scope)
                var bill1Committed = false

                controller.showPendingOverlay(
                    taskId = 10L,
                    candidate = candidate(10L, "便利蜂", 1500L),
                    countdownSec = 5,
                    onCommit = { bill1Committed = true },
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val overlay1 = awaitOverlayMounted(controller)
                val root1 = overlay1.inspectRootView().shouldNotBeNull()
                root1.visibility shouldBe View.VISIBLE

                val captureJob = launch(Dispatchers.IO) {
                    val lease = controller.acquireScreenshotHideLease()
                    try {
                        lease.overlayHidden.shouldBeFalse()
                    } finally {
                        lease.release()
                    }
                }
                Thread.sleep(350L)
                captureJob.join()

                ShadowLooper.idleMainLooper()
                root1.visibility shouldBe View.VISIBLE
                overlay1.isTemporarilyHidden.shouldBeFalse()
                overlay1.inspectCountdown().hiddenForScreenshot.shouldBeFalse()
                overlay1.inspectCountdown().remainingMs shouldBeGreaterThan 0L

                // Superseding Bill 2 auto-commits Bill 1 and MUST mount VISIBLE!
                controller.showPendingOverlay(
                    taskId = 11L,
                    candidate = candidate(11L, "美团外卖", 2600L),
                    countdownSec = 5,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val overlay2 = awaitOverlayMounted(controller, previous = overlay1)
                bill1Committed.shouldBeTrue()
                overlay2.inspectRootView().shouldNotBeNull().visibility shouldBe View.VISIBLE
                overlay2.isTemporarilyHidden.shouldBeFalse()
                controller.dismissImmediate(notifyDismiss = false)
                ShadowLooper.idleMainLooper()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `B08 T3 fast path hides overlay, preserves countdown or manual pause state, and restores visibility on release`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val controller = buildController(scope)

                // Part A: Auto-countdown mode (countdownSec = 5)
                controller.showPendingOverlay(
                    taskId = 20L,
                    candidate = candidate(20L, "麦当劳", 3500L),
                    countdownSec = 5,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val autoOverlay = awaitOverlayMounted(controller)
                val autoRoot = autoOverlay.inspectRootView().shouldNotBeNull()
                autoRoot.visibility shouldBe View.VISIBLE

                val leaseAuto = awaitWithResponsiveMainLooper(
                    async(Dispatchers.IO) { controller.acquireScreenshotHideLease() },
                )
                leaseAuto.overlayHidden.shouldBeTrue()
                autoRoot.visibility shouldBe View.INVISIBLE
                autoOverlay.isTemporarilyHidden.shouldBeTrue()
                val preservedRemaining = autoOverlay.inspectCountdown().remainingMs
                preservedRemaining shouldBeGreaterThan 0L

                leaseAuto.release()
                ShadowLooper.idleMainLooper()
                autoRoot.visibility shouldBe View.VISIBLE
                autoOverlay.isTemporarilyHidden.shouldBeFalse()
                autoOverlay.inspectCountdown().userPaused.shouldBeFalse()
                controller.dismissImmediate(notifyDismiss = false)
                ShadowLooper.idleMainLooper()

                // Part B: Manual mode (countdownSec = 0) stays paused after restore
                controller.showPendingOverlay(
                    taskId = 21L,
                    candidate = candidate(21L, "盒马鲜生", 6800L),
                    countdownSec = 0,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val manualOverlay = awaitOverlayMounted(controller, previous = autoOverlay)
                val manualRoot = manualOverlay.inspectRootView().shouldNotBeNull()

                val leaseManual = awaitWithResponsiveMainLooper(
                    async(Dispatchers.IO) { controller.acquireScreenshotHideLease() },
                )
                leaseManual.overlayHidden.shouldBeTrue()
                manualRoot.visibility shouldBe View.INVISIBLE
                leaseManual.release()
                ShadowLooper.idleMainLooper()

                manualRoot.visibility shouldBe View.VISIBLE
                manualOverlay.inspectCountdown().userPaused.shouldBeTrue()
                controller.dismissImmediate(notifyDismiss = false)
                ShadowLooper.idleMainLooper()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `B08 T4 concurrent overlapping and back-to-back captures never prematurely restore active hide`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val controller = buildController(scope)
                controller.showPendingOverlay(
                    taskId = 30L,
                    candidate = candidate(30L, "山姆会员店", 19900L),
                    countdownSec = 0,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val overlay = awaitOverlayMounted(controller)
                val root = overlay.inspectRootView().shouldNotBeNull()

                // 1. Overlapping leases: releasing lease1 (even twice!) must NOT restore while lease2 is active.
                val lease1 = awaitWithResponsiveMainLooper(async(Dispatchers.IO) { controller.acquireScreenshotHideLease() })
                val lease2 = awaitWithResponsiveMainLooper(async(Dispatchers.IO) { controller.acquireScreenshotHideLease() })
                lease1.overlayHidden.shouldBeTrue()
                lease2.overlayHidden.shouldBeTrue()
                root.visibility shouldBe View.INVISIBLE

                lease1.release()
                lease1.release() // Idempotent double-release must not affect lease2!
                ShadowLooper.idleMainLooper()
                root.visibility shouldBe View.INVISIBLE
                overlay.isTemporarilyHidden.shouldBeTrue()

                // 2. Capture 3 times out while lease2 is STILL held -> must NOT break lease2!
                val timedOut3 = async(Dispatchers.IO) { controller.acquireScreenshotHideLease() }
                Thread.sleep(350L)
                timedOut3.await().overlayHidden.shouldBeFalse()
                ShadowLooper.idleMainLooper()
                root.visibility shouldBe View.INVISIBLE

                // 3. Back-to-back: release lease2 (queues reconcile on paused looper), immediately acquire lease4.
                lease2.release()
                val lease4 = awaitWithResponsiveMainLooper(async(Dispatchers.IO) { controller.acquireScreenshotHideLease() })
                lease4.overlayHidden.shouldBeTrue()
                root.visibility shouldBe View.INVISIBLE

                // 4. Once lease4 releases, overlay restores cleanly to VISIBLE.
                lease4.release()
                ShadowLooper.idleMainLooper()
                root.visibility shouldBe View.VISIBLE
                overlay.isTemporarilyHidden.shouldBeFalse()
                controller.dismissImmediate(notifyDismiss = false)
                ShadowLooper.idleMainLooper()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `B08 T5 overlay mounted, replaced, or dismissed while hidden converges cleanly on lease release`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val controller = buildController(scope)

                // A. Capture starts while NO overlay is mounted -> overlayHidden = false, yet bill mounting mid-capture mounts hidden.
                val leaseNoOverlay: ScreenshotHideLease = awaitWithResponsiveMainLooper(
                    async(Dispatchers.IO) { controller.acquireScreenshotHideLease() },
                )
                leaseNoOverlay.overlayHidden.shouldBeFalse()

                controller.showPendingOverlay(
                    taskId = 40L,
                    candidate = candidate(40L, "滴滴出行", 2400L),
                    countdownSec = 5,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val mountedMidCapture = awaitOverlayMounted(controller)
                val midRoot = mountedMidCapture.inspectRootView().shouldNotBeNull()
                midRoot.visibility shouldBe View.INVISIBLE
                mountedMidCapture.isTemporarilyHidden.shouldBeTrue()

                leaseNoOverlay.release()
                ShadowLooper.idleMainLooper()
                midRoot.visibility shouldBe View.VISIBLE
                mountedMidCapture.isTemporarilyHidden.shouldBeFalse()

                // B. Superseding Bill 2 arrives while Bill 1 is hidden -> Bill 2 stays hidden until lease releases, then shows VISIBLE.
                val leaseReplace = awaitWithResponsiveMainLooper(
                    async(Dispatchers.IO) { controller.acquireScreenshotHideLease() },
                )
                leaseReplace.overlayHidden.shouldBeTrue()
                midRoot.visibility shouldBe View.INVISIBLE

                controller.showPendingOverlay(
                    taskId = 41L,
                    candidate = candidate(41L, "美团单车", 200L),
                    countdownSec = 5,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val replacedOverlay = awaitOverlayMounted(controller, previous = mountedMidCapture)
                val replacedRoot = replacedOverlay.inspectRootView().shouldNotBeNull()
                replacedRoot.visibility shouldBe View.INVISIBLE

                leaseReplace.release()
                ShadowLooper.idleMainLooper()
                replacedRoot.visibility shouldBe View.VISIBLE

                // C. Active overlay dismissed while hidden -> release is safe and next bill mounts VISIBLE.
                val leaseDismiss = awaitWithResponsiveMainLooper(
                    async(Dispatchers.IO) { controller.acquireScreenshotHideLease() },
                )
                replacedRoot.visibility shouldBe View.INVISIBLE
                controller.dismissImmediate(notifyDismiss = false).shouldBeTrue()
                leaseDismiss.release()
                ShadowLooper.idleMainLooper()

                controller.showPendingOverlay(
                    taskId = 42L,
                    candidate = candidate(42L, "肯德基", 3900L),
                    countdownSec = 0,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val afterDismiss = awaitOverlayMounted(controller, previous = replacedOverlay)
                afterDismiss.inspectRootView().shouldNotBeNull().visibility shouldBe View.VISIBLE
                controller.dismissImmediate(notifyDismiss = false)
                ShadowLooper.idleMainLooper()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `B08 T6 legacy setOverlayHiddenForScreenshot main thread blocked 350ms does not leave manual-mode overlay invisible`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val controller = buildController(scope)
                var bill1Committed = false
                var bill2Committed = false

                controller.showPendingOverlay(
                    taskId = 50L,
                    candidate = candidate(50L, "星巴克", 3200L),
                    countdownSec = 0,
                    onCommit = { bill1Committed = true },
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val overlay1 = awaitOverlayMounted(controller)
                val root1 = overlay1.inspectRootView().shouldNotBeNull()
                root1.visibility shouldBe View.VISIBLE

                val captureDone = CompletableDeferred<Boolean>()
                val captureJob = launch(Dispatchers.IO) {
                    val hid = controller.setOverlayHiddenForScreenshot(true)
                    try {
                        // Simulated screencap completes quickly.
                    } finally {
                        if (hid) controller.setOverlayHiddenForScreenshot(false)
                    }
                    captureDone.complete(hid)
                }

                Thread.sleep(350L)
                captureJob.join()
                captureDone.await().shouldBeFalse()

                ShadowLooper.idleMainLooper()
                root1.visibility shouldBe View.VISIBLE
                overlay1.inspectCountdown().hiddenForScreenshot.shouldBeFalse()

                controller.showPendingOverlay(
                    taskId = 51L,
                    candidate = candidate(51L, "瑞幸咖啡", 1800L),
                    countdownSec = 0,
                    onCommit = { bill2Committed = true },
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                ShadowLooper.idleMainLooper()

                overlay1.commitImmediate().shouldBeTrue()
                bill1Committed.shouldBeTrue()

                val overlay2 = awaitOverlayMounted(controller, previous = overlay1)
                overlay2.inspectRootView().shouldNotBeNull().visibility shouldBe View.VISIBLE
                overlay2.inspectCountdown().hiddenForScreenshot.shouldBeFalse()
                overlay2.commitImmediate().shouldBeTrue()
                bill2Committed.shouldBeTrue()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `B08 T6 legacy setOverlayHiddenForScreenshot main thread blocked 350ms does not pause auto-countdown or hide superseding bill`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val controller = buildController(scope)
                var bill1Committed = false

                controller.showPendingOverlay(
                    taskId = 60L,
                    candidate = candidate(60L, "便利蜂", 1500L),
                    countdownSec = 5,
                    onCommit = { bill1Committed = true },
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val overlay1 = awaitOverlayMounted(controller)
                val root1 = overlay1.inspectRootView().shouldNotBeNull()
                root1.visibility shouldBe View.VISIBLE
                overlay1.inspectCountdown().hiddenForScreenshot.shouldBeFalse()

                val captureJob = launch(Dispatchers.IO) {
                    val hid = controller.setOverlayHiddenForScreenshot(true)
                    try {
                        // Simulated screencap.
                    } finally {
                        if (hid) controller.setOverlayHiddenForScreenshot(false)
                    }
                }
                Thread.sleep(350L)
                captureJob.join()

                ShadowLooper.idleMainLooper()
                root1.visibility shouldBe View.VISIBLE
                overlay1.inspectCountdown().hiddenForScreenshot.shouldBeFalse()

                controller.showPendingOverlay(
                    taskId = 61L,
                    candidate = candidate(61L, "美团外卖", 2600L),
                    countdownSec = 5,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val overlay2 = awaitOverlayMounted(controller, previous = overlay1)
                bill1Committed.shouldBeTrue()
                overlay2.inspectRootView().shouldNotBeNull().visibility shouldBe View.VISIBLE
                overlay2.inspectCountdown().hiddenForScreenshot.shouldBeFalse()
                controller.dismissImmediate(notifyDismiss = false)
                ShadowLooper.idleMainLooper()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `R08 main thread blocked 350ms skips screencap with zero invocations while no-overlay and fast-hide capture once`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val controller = buildController(scope)
                val host = object : CaptureRuntimeHost {
                    override val applicationScope: CoroutineScope = scope
                    override val captureLedger: CaptureLedgerPort get() = error("unused")
                    override val recognitionTasks: RecognitionTaskPort get() = error("unused")
                    override val captureFeedback: CaptureFeedbackPort = controller
                    override val ocrClient: OcrClient get() = error("unused")
                    override val captureQueue: PaymentRecognitionQueue get() = error("unused")
                    override val rootHealthWatchdog: RootHealthWatchdog get() = error("unused")
                    override val liveUpdate: RecognitionLiveUpdate get() = error("unused")
                    override val alarmRescheduler: AlarmRescheduleCallback = AlarmRescheduleCallback {}
                    override val diagnostics: CaptureDiagnosticSink = CaptureDiagnosticSink.NoOp
                    override val taskRecovery = CompletableDeferred(Unit)
                    override fun settingsSnapshot(): CaptureSettingsSnapshot = CaptureSettingsSnapshot.DISABLED
                    override fun createMainActivityIntent(): Intent = Intent()
                    override fun createEditTransactionIntent(transactionId: Long): Intent = Intent()
                    override fun createRootCenterIntent(): Intent = Intent()
                }
                val unusedShell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long) = RootCommandResult(-1, "", "")
                }
                val dummyFrame = CapturedFrame.Png(byteArrayOf(7, 8, 9), FrameFingerprint(size = 3, crc32 = 1L, adler32 = 2L))
                val screencapCount = AtomicInteger(0)

                // 1. No overlay mounted -> normal capture executes exactly once!
                val noOverlayFrame = awaitWithResponsiveMainLooper(
                    async(Dispatchers.IO) {
                        RootCaptureProbeHelpers.captureScreenFrameWithOverlaysHidden(
                            host = host,
                            shell = unusedShell,
                            state = RootCaptureState(),
                            overlaySettleDelayMs = 20L,
                        ) {
                            screencapCount.incrementAndGet()
                            dummyFrame
                        }
                    },
                )
                noOverlayFrame shouldBe dummyFrame
                screencapCount.get() shouldBe 1

                // 2. Mount visible auto-countdown overlay -> fast hide captures once while INVISIBLE and restores VISIBLE + countdown!
                controller.showPendingOverlay(
                    taskId = 70L,
                    candidate = candidate(70L, "瑞幸咖啡", 2850L),
                    countdownSec = 5,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val overlay1 = awaitOverlayMounted(controller)
                val root1 = overlay1.inspectRootView().shouldNotBeNull()
                root1.visibility shouldBe View.VISIBLE

                var visibilityDuringCapture = -1
                val fastHideFrame = awaitWithResponsiveMainLooper(
                    async(Dispatchers.IO) {
                        RootCaptureProbeHelpers.captureScreenFrameWithOverlaysHidden(
                            host = host,
                            shell = unusedShell,
                            state = RootCaptureState(),
                            overlaySettleDelayMs = 20L,
                        ) {
                            visibilityDuringCapture = root1.visibility
                            screencapCount.incrementAndGet()
                            dummyFrame
                        }
                    },
                )
                fastHideFrame shouldBe dummyFrame
                visibilityDuringCapture shouldBe View.INVISIBLE
                screencapCount.get() shouldBe 2
                ShadowLooper.idleMainLooper()
                root1.visibility shouldBe View.VISIBLE
                overlay1.inspectCountdown().remainingMs shouldBeGreaterThan 0L

                // 3. Main thread stalled 350ms (>300ms hide wait timeout) with overlay visible -> MUST skip screencap (0 calls)!
                val stalledCapture = async(Dispatchers.IO) {
                    RootCaptureProbeHelpers.captureScreenFrameWithOverlaysHidden(
                        host = host,
                        shell = unusedShell,
                        state = RootCaptureState(),
                        overlaySettleDelayMs = 20L,
                    ) {
                        screencapCount.incrementAndGet()
                        dummyFrame
                    }
                }
                Thread.sleep(350L)
                val stalledFrame = stalledCapture.await()
                (stalledFrame == null).shouldBeTrue()
                screencapCount.get() shouldBe 2 // Strictly 0 new screencap invocations during stall!

                ShadowLooper.idleMainLooper()
                root1.visibility shouldBe View.VISIBLE
                overlay1.isTemporarilyHidden.shouldBeFalse()

                // 4. Explicit 3-state lease checks: NO_OVERLAY / HIDDEN / HIDE_FAILED + concurrent leases + card replacement!
                val leaseHidden1 = awaitWithResponsiveMainLooper(async(Dispatchers.IO) { controller.acquireScreenshotHideLease() })
                leaseHidden1.state shouldBe ScreenshotHideState.HIDDEN
                leaseHidden1.canCapture.shouldBeTrue()
                root1.visibility shouldBe View.INVISIBLE

                // Replacing card while hidden keeps replacement INVISIBLE; concurrent lease2 also gets HIDDEN.
                controller.showPendingOverlay(
                    taskId = 71L,
                    candidate = candidate(71L, "星巴克", 3600L),
                    countdownSec = 5,
                    onCommit = {},
                    onDismiss = {},
                    onHandoffToFullEdit = {},
                )
                val overlay2 = awaitOverlayMounted(controller, previous = overlay1)
                val root2 = overlay2.inspectRootView().shouldNotBeNull()
                root2.visibility shouldBe View.INVISIBLE

                val leaseHidden2 = awaitWithResponsiveMainLooper(async(Dispatchers.IO) { controller.acquireScreenshotHideLease() })
                leaseHidden2.state shouldBe ScreenshotHideState.HIDDEN
                leaseHidden1.release()
                ShadowLooper.idleMainLooper()
                root2.visibility shouldBe View.INVISIBLE // lease2 still active!

                // Timed-out 3rd capture returns HIDE_FAILED & invokes screencap 0 times WITHOUT breaking lease2!
                val stalledConcurrent = async(Dispatchers.IO) {
                    RootCaptureProbeHelpers.captureScreenFrameWithOverlaysHidden(
                        host = host,
                        shell = unusedShell,
                        state = RootCaptureState(),
                        overlaySettleDelayMs = 20L,
                    ) {
                        screencapCount.incrementAndGet()
                        dummyFrame
                    }
                }
                Thread.sleep(350L)
                (stalledConcurrent.await() == null).shouldBeTrue()
                screencapCount.get() shouldBe 2
                ShadowLooper.idleMainLooper()
                root2.visibility shouldBe View.INVISIBLE

                // Final lease release restores overlay2 VISIBLE!
                leaseHidden2.release()
                ShadowLooper.idleMainLooper()
                root2.visibility shouldBe View.VISIBLE

                // After dismiss, acquire returns NO_OVERLAY with canCapture=true and captures normally.
                controller.dismissImmediate(notifyDismiss = false)
                ShadowLooper.idleMainLooper()
                val leaseNoOverlay = awaitWithResponsiveMainLooper(async(Dispatchers.IO) { controller.acquireScreenshotHideLease() })
                leaseNoOverlay.state shouldBe ScreenshotHideState.NO_OVERLAY
                leaseNoOverlay.canCapture.shouldBeTrue()
                leaseNoOverlay.release()
                ShadowLooper.idleMainLooper()
            } finally {
                scope.cancel()
            }
        }
}
