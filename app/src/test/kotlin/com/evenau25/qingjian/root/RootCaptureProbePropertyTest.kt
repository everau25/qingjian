/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import android.content.Intent
import com.evenau25.qingjian.capture.AlarmRescheduleCallback
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.CaptureSettingsSnapshot
import com.evenau25.qingjian.capture.PaymentRecognitionQueue
import com.evenau25.qingjian.capture.RecognitionLiveUpdate
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.PaymentMatch
import com.evenau25.qingjian.core.platforms.AlipayPlatformRule
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.port.ScreenshotHideLease
import com.evenau25.qingjian.domain.port.ScreenshotHideState
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Property-based tests for [ProbeSessionTracker] and [RootCaptureProbeRunner] debug recording
 * covering `BUG-004a`:
 * - Calling `stopGracefully()` followed by `cancelActiveProbeImmediately()` MUST cancel detached
 *   `inFlightFinishingJobs` and release `captureBusy` promptly so the next payment Activity never starves.
 * - Early-exit dropped probe outcomes (`BUSY_RETRY`, `screencap_failed`, `stale_window`,
 *   `busy_retry_exhausted`) are recorded into [ManualDebugRecorder].
 */
class RootCaptureProbePropertyTest {

    @Test
    fun `BUG-004a cancelActiveProbeImmediately cancels detached inFlightFinishingJobs and releases captureBusy`() = runBugProperty(
        bugId = "BUG-004a",
        testName = "stop_gracefully_then_cancel_immediately_releases_capture_busy",
        iterations = 40,
    ) { config ->
        checkAll(config, Arb.int(1..500), Arb.boolean()) { windowId, callGracefulFirst ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val tracker = ProbeSessionTracker()
                val captureBusy = AtomicBoolean(false)
                val enteredCapture = CompletableDeferred<Unit>()
                val releasedCapture = CompletableDeferred<Unit>()
                val session = ActiveProbeSession(windowId = windowId)
                tracker.setActive(session)

                session.loopJob = scope.launch {
                    captureBusy.compareAndSet(false, true).shouldBeTrue()
                    try {
                        tracker.markInFlightIfAllowed(session) { true }.shouldBeTrue()
                        enteredCapture.complete(Unit)
                        delay(10_000L)
                    } finally {
                        session.inFlightOcr.set(false)
                        captureBusy.set(false)
                        tracker.onLoopFinished(session.loopJob)
                        releasedCapture.complete(Unit)
                    }
                }
                enteredCapture.await()

                if (callGracefulFirst) {
                    // Simulates wm_pause_activity(RemittanceUI) moving the active probe into inFlightFinishingJobs.
                    tracker.stopGracefully()
                    tracker.activeProbe.shouldBeNull()
                    tracker.inFlightCount() shouldBe 1
                    captureBusy.get().shouldBeTrue()
                }

                // Simulates onActivityResumed(UIPageFragmentActivity) calling cancelActiveProbeImmediately().
                tracker.cancelActiveProbeImmediately()
                releasedCapture.await()

                tracker.activeProbe.shouldBeNull()
                tracker.inFlightCount() shouldBe 0
                captureBusy.get().shouldBeFalse()
                (RootCaptureProbeRunner.MAX_BUSY_RETRIES >= 20).shouldBeTrue()
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `BUG-004a early-exit dropped probe outcomes are recorded into ManualDebugRecorder`() = runBugProperty(
        bugId = "BUG-004a",
        testName = "early_exit_probe_outcomes_recorded_to_manual_debug_recorder",
        iterations = 40,
    ) { config ->
        val droppedCases = listOf(
            ProbeResult(ProbeOutcome.BUSY_RETRY, "capture_busy"),
            ProbeResult(ProbeOutcome.FAILED, "screencap_failed"),
            ProbeResult(ProbeOutcome.FAILED, "stale_window"),
            ProbeResult(ProbeOutcome.FAILED, "busy_retry_exhausted"),
        )
        checkAll(config, Arb.element(droppedCases), Arb.int(0..10), Arb.boolean()) { probe, attempt, includeText ->
            val recorder = ManualDebugRecorder()
            recorder.start(includeSanitizedText = includeText)

            RootCaptureProbeRunner.recordDebugProbeEvent(
                recorder = recorder,
                pkg = "com.tencent.mm",
                activity = "com.tencent.mm.framework.app.UIPageFragmentActivity",
                attempt = attempt,
                probe = probe,
                durationMs = 42L,
                cleanLines = emptyList(),
                isSensitive = false,
            )

            val bundle = recorder.stop(reason = "manual_stop").shouldNotBeNull()
            bundle.events shouldHaveSize 1
            val ev = bundle.events.single()
            ev.kind shouldBe "probe"
            ev.outcome shouldBe probe.outcome.name.lowercase()
            ev.reason shouldBe probe.detectReason
            ev.durationMs shouldBe 42L
            ev.extra["attempt"] shouldBe attempt.toString()
            ev.sanitizedLines shouldHaveSize 0
            (probe.rawLines < 0).shouldBeTrue()
            RootCaptureProbeRunner.MAX_BUSY_RETRIES shouldBeGreaterThanOrEqual 20
        }
    }

    @Test
    fun `BUG-004c keep-alive constants stay strictly bounded and consistent`() {
        (RootEventCommandBuilder.PAYMENT_KEEPALIVE_INTERVAL_SEC in 1..3).shouldBeTrue()
        (RootEventCommandBuilder.PAYMENT_KEEPALIVE_MAX_BEATS in 3..12).shouldBeTrue()
        RootEventCommandBuilder.PAYMENT_KEEPALIVE_MAX_DURATION_MS shouldBe
            RootEventCommandBuilder.PAYMENT_KEEPALIVE_INTERVAL_SEC * RootEventCommandBuilder.PAYMENT_KEEPALIVE_MAX_BEATS * 1_000L
        (RootEventCommandBuilder.PAYMENT_KEEPALIVE_MAX_DURATION_MS <= 20_000L).shouldBeTrue()
    }

    private enum class HandoffPath {
        SUCCESS, PREPARE_IO, PREPARE_CANCEL, STALE_WINDOW, CREATE_IO,
        MARK_QUEUED_FALSE, MARK_QUEUED_IO, MARK_QUEUED_CANCEL, ENQUEUE_FULL, ENQUEUE_CANCEL,
    }

    @Test
    fun `BUG-005 handoffClaimedMatch always releases claim and cleans orphan CAPTURING task on failure or cancellation`() = runBugProperty(
        bugId = "BUG-005",
        testName = "handoff_claimed_match_releases_claim_and_cleans_orphan_task",
        iterations = 40,
    ) { config ->
        checkAll(config, Arb.element(HandoffPath.entries)) { path ->
            val released = AtomicBoolean(false)
            val cache = HashSet<Long>()
            val taskStatus = HashMap<Long, RecognitionTaskStatus>()

            suspend fun invokeHandoff(): ProbeResult? = RootCaptureProbeRunner.handoffClaimedMatch(
                releaseClaim = { released.set(true) },
                prepareJpeg = {
                    when (path) {
                        HandoffPath.PREPARE_IO -> throw IOException("prepare io")
                        HandoffPath.PREPARE_CANCEL -> throw CancellationException("prepare cancel")
                        else -> byteArrayOf(1, 2, 3)
                    }
                },
                stillPermitted = { path != HandoffPath.STALE_WINDOW },
                createTask = {
                    if (path == HandoffPath.CREATE_IO) throw IOException("create io")
                    taskStatus[99L] = RecognitionTaskStatus.CAPTURING
                    99L
                },
                markQueued = { id, _ ->
                    when (path) {
                        HandoffPath.MARK_QUEUED_FALSE -> false
                        HandoffPath.MARK_QUEUED_IO -> throw IOException("markQueued io")
                        HandoffPath.MARK_QUEUED_CANCEL -> throw CancellationException("markQueued cancel")
                        else -> { taskStatus[id] = RecognitionTaskStatus.QUEUED; true }
                    }
                },
                putOcrCache = { id -> cache.add(id) },
                removeOcrCache = { id -> cache.remove(id) },
                enqueueTask = { _ ->
                    when (path) {
                        HandoffPath.ENQUEUE_FULL -> false
                        HandoffPath.ENQUEUE_CANCEL -> throw CancellationException("enqueue cancel")
                        else -> true
                    }
                },
                markTerminal = { id, st, _ -> taskStatus[id] = st },
            )

            when (path) {
                HandoffPath.SUCCESS -> {
                    invokeHandoff().shouldBeNull()
                    released.get().shouldBeFalse()
                    taskStatus[99L] shouldBe RecognitionTaskStatus.QUEUED
                    (99L in cache).shouldBeTrue()
                }
                HandoffPath.PREPARE_IO, HandoffPath.CREATE_IO, HandoffPath.MARK_QUEUED_IO -> {
                    shouldThrow<IOException> { invokeHandoff() }
                    released.get().shouldBeTrue()
                    (99L in cache).shouldBeFalse()
                    if (99L in taskStatus) taskStatus[99L] shouldBe RecognitionTaskStatus.FAILED
                }
                HandoffPath.PREPARE_CANCEL, HandoffPath.MARK_QUEUED_CANCEL, HandoffPath.ENQUEUE_CANCEL -> {
                    shouldThrow<CancellationException> { invokeHandoff() }
                    released.get().shouldBeTrue()
                    (99L in cache).shouldBeFalse()
                    if (99L in taskStatus) taskStatus[99L] shouldBe RecognitionTaskStatus.CANCELLED
                }
                HandoffPath.STALE_WINDOW, HandoffPath.MARK_QUEUED_FALSE, HandoffPath.ENQUEUE_FULL -> {
                    invokeHandoff().shouldNotBeNull().outcome shouldBe ProbeOutcome.FAILED
                    released.get().shouldBeTrue()
                    (99L in cache).shouldBeFalse()
                    if (99L in taskStatus) taskStatus[99L] shouldBe RecognitionTaskStatus.FAILED
                }
            }
        }
    }

    @Test
    fun `BUG-NFC-SETTLE-01 NfcSettleBuffer captures discounted frame, flushes once on unchanged or fast-exit, and respects privacy and cancelAll`() =
        runBugProperty(
            bugId = "BUG-NFC-SETTLE-01",
            testName = "nfc_settle_buffer_discount_update_fast_exit_and_cancel_semantics",
        ) { config ->
            checkAll(
                config,
                Arb.long(500L..50_000L),
                Arb.long(1L..400L),
            ) { origCents, discountCents ->
                val discountedCents = origCents - discountCents
                fun makeCandidate(cents: Long, attempt: Int, dir: Direction = Direction.EXPENSE) =
                    PendingNfcCandidate(
                        match = PaymentMatch(
                            signature = "sig:$cents:$attempt",
                            transactionId = null,
                            packageName = PaymentApps.ALIPAY,
                            windowId = 10,
                            activity = AlipayPlatformRule.EPHEMERAL_NFC_RESULT_ACTIVITY,
                            eventIdentity = "id:$cents",
                            direction = dir,
                            amountCents = cents,
                        ),
                        diagReason = "matched_expense",
                        rawLines = 5,
                        cleanLines = 4,
                        recentReceipt = false,
                        cleanTexts = listOf("支付成功", "¥$cents"),
                        probeDurationMs = 80L,
                        attempt = attempt,
                        payload = "payload:$cents:$attempt",
                    )

                // Policy checks: scoped strictly to NResPageActivity with bounded settle cadence.
                RootActivityPolicy.isEphemeralNfcResultActivity(
                    PaymentApps.ALIPAY,
                    AlipayPlatformRule.EPHEMERAL_NFC_RESULT_ACTIVITY,
                ).shouldBeTrue()
                RootActivityPolicy.isEphemeralNfcResultActivity(
                    PaymentApps.ALIPAY,
                    "com.alipay.android.msp.ui.views.MspContainerActivity",
                ).shouldBeFalse()
                (RootActivityPolicy.EPHEMERAL_NFC_SETTLE_DELAY_MS in 300L..600L).shouldBeTrue()
                RootActivityPolicy.EPHEMERAL_NFC_MAX_SETTLE_CHECKS shouldBe 2

                // 1. Discount animation path: 15.00 -> wait -> 13.94 -> wait -> unchanged frame => flushes 13.94 ONCE!
                val discountBuf = NfcSettleBuffer<String>()
                discountBuf.onMatch(makeCandidate(origCents, 0)) shouldBe NfcSettleDecision.WaitMore
                discountBuf.hasPending.shouldBeTrue()
                discountBuf.onMatch(makeCandidate(discountedCents, 1)) shouldBe NfcSettleDecision.WaitMore
                val flushedDiscount = discountBuf.onFrameUnchanged()
                    .shouldNotBeNull()
                flushedDiscount.shouldBe(NfcSettleDecision.Flush(makeCandidate(discountedCents, 1)))
                discountBuf.hasPending.shouldBeFalse()
                discountBuf.onLoopExit(discardRequested = false).shouldBeNull()

                // 2. Stable non-discount path: 15.00 -> unchanged frame => flushes 15.00 after 1 check!
                val stableBuf = NfcSettleBuffer<String>()
                stableBuf.onMatch(makeCandidate(origCents, 0)) shouldBe NfcSettleDecision.WaitMore
                stableBuf.onFrameUnchanged() shouldBe NfcSettleDecision.Flush(makeCandidate(origCents, 0))
                stableBuf.hasPending.shouldBeFalse()

                // 3. Fast-exit / screen-off during settle wait => graceful exit flushes already-captured frame (zero missed bills)!
                val fastExitBuf = NfcSettleBuffer<String>()
                fastExitBuf.onMatch(makeCandidate(origCents, 0)) shouldBe NfcSettleDecision.WaitMore
                fastExitBuf.onLoopExit(discardRequested = false)?.match?.amountCents shouldBe origCents
                fastExitBuf.onLoopExit(discardRequested = false).shouldBeNull()

                // 4. Hard cancelAll (service stop / auto-capture disabled) => discards pending without ghost booking!
                val hardCancelBuf = NfcSettleBuffer<String>()
                hardCancelBuf.onMatch(makeCandidate(origCents, 0)) shouldBe NfcSettleDecision.WaitMore
                hardCancelBuf.onLoopExit(discardRequested = true).shouldBeNull()
                hardCancelBuf.hasPending.shouldBeFalse()

                // 5. Privacy abort on follow-up frame => discards pending; ordinary non-match => flushes captured frame!
                val privacyBuf = NfcSettleBuffer<String>()
                privacyBuf.onMatch(makeCandidate(origCents, 0)) shouldBe NfcSettleDecision.WaitMore
                privacyBuf.onNonMatch(ProbeOutcome.PRIVACY_ABORT) shouldBe NfcSettleDecision.Discard
                privacyBuf.hasPending.shouldBeFalse()

                val occludedBuf = NfcSettleBuffer<String>()
                occludedBuf.onMatch(makeCandidate(origCents, 0)) shouldBe NfcSettleDecision.WaitMore
                occludedBuf.onNonMatch(ProbeOutcome.NOT_PAYMENT) shouldBe
                    NfcSettleDecision.Flush(makeCandidate(origCents, 0))

                // 6. Income matches never delay in settle buffer.
                val incomeBuf = NfcSettleBuffer<String>()
                val incomeCand = makeCandidate(origCents, 0, dir = Direction.INCOME)
                incomeBuf.onMatch(incomeCand) shouldBe NfcSettleDecision.Flush(incomeCand)
                incomeBuf.hasPending.shouldBeFalse()
            }
        }

    @Test
    fun `BUG-NFC-SETTLE-01 ProbeSessionTracker distinguishes graceful stop and screen-off from hard cancelAll`() {
        val tracker = ProbeSessionTracker()

        val s1 = ActiveProbeSession(windowId = 1)
        tracker.setActive(s1)
        tracker.stopGracefully()
        s1.stopFurtherProbes.get().shouldBeTrue()
        s1.discardPendingOnCancel.get().shouldBeFalse()

        val s2 = ActiveProbeSession(windowId = 2)
        tracker.setActive(s2)
        tracker.cancelPreservingPendingNfc()
        s2.stopFurtherProbes.get().shouldBeTrue()
        s2.discardPendingOnCancel.get().shouldBeFalse()

        val s3 = ActiveProbeSession(windowId = 3)
        tracker.setActive(s3)
        tracker.cancelAll()
        s3.stopFurtherProbes.get().shouldBeTrue()
        s3.discardPendingOnCancel.get().shouldBeTrue()
    }

    @Test
    fun `A06 handoffClaimedMatch awaits taskRecovery before createTask and handles cancellation or failure without deadlock`() =
        runBugProperty(
            bugId = "A06",
            testName = "handoff_claimed_match_recovery_gate_barrier_and_failure_safety",
            iterations = 1,
        ) { _ ->
            // 1. Barrier: handoff suspends BEFORE createTask() until taskRecovery completes, and putOcrCache runs before markQueued.
            run {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val recovery = CompletableDeferred<Unit>()
                    val order = ArrayList<String>()
                    val enteredRecoveryWait = CompletableDeferred<Unit>()
                    val released = AtomicBoolean(false)

                    val job = scope.launch {
                        val res = RootCaptureProbeRunner.handoffClaimedMatch(
                            releaseClaim = { released.set(true) },
                            prepareJpeg = { byteArrayOf(1, 2, 3) },
                            stillPermitted = { true },
                            createTask = { order.add("create"); 42L },
                            markQueued = { _, _ -> order.add("markQueued"); true },
                            putOcrCache = { order.add("putCache:$it") },
                            removeOcrCache = { order.add("removeCache:$it") },
                            enqueueTask = { order.add("enqueue:$it"); true },
                            markTerminal = { id, st, _ -> order.add("terminal:$id:$st") },
                            awaitTaskRecovery = {
                                enteredRecoveryWait.complete(Unit)
                                com.evenau25.qingjian.awaitTaskRecoveryGate(recovery)
                            },
                        )
                        res.shouldBeNull()
                    }
                    enteredRecoveryWait.await()
                    delay(30L)
                    // Must NOT have called createTask() yet!
                    order shouldBe emptyList()

                    recovery.complete(Unit)
                    job.join()
                    released.get().shouldBeFalse()
                    order shouldBe listOf("create", "putCache:42", "markQueued", "enqueue:42")
                } finally {
                    scope.cancel()
                }
            }

            // 2. Cancelled taskRecovery -> returns FAILED("recovery_cancelled"), never creates orphan task, releases claim.
            run {
                val cancelledRecovery = CompletableDeferred<Unit>().apply { cancel() }
                val released = AtomicBoolean(false)
                var created = false
                val res = RootCaptureProbeRunner.handoffClaimedMatch(
                    releaseClaim = { released.set(true) },
                    prepareJpeg = { byteArrayOf(1, 2, 3) },
                    stillPermitted = { true },
                    createTask = { created = true; 1L },
                    markQueued = { _, _ -> true },
                    putOcrCache = {},
                    removeOcrCache = {},
                    enqueueTask = { true },
                    markTerminal = { _, _, _ -> },
                    awaitTaskRecovery = { com.evenau25.qingjian.awaitTaskRecoveryGate(cancelledRecovery) },
                )
                res.shouldNotBeNull().outcome shouldBe ProbeOutcome.FAILED
                res.detectReason shouldBe "recovery_cancelled"
                created.shouldBeFalse()
                released.get().shouldBeTrue()
            }

            // 3. Caller cancelled while awaiting recovery -> rethrows CancellationException, never creates task, releases claim.
            run {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val recovery = CompletableDeferred<Unit>()
                    val waiting = CompletableDeferred<Unit>()
                    val released = AtomicBoolean(false)
                    var created = false
                    var caughtCancel = false
                    val job = scope.launch {
                        try {
                            RootCaptureProbeRunner.handoffClaimedMatch(
                                releaseClaim = { released.set(true) },
                                prepareJpeg = { byteArrayOf(1, 2, 3) },
                                stillPermitted = { true },
                                createTask = { created = true; 1L },
                                markQueued = { _, _ -> true },
                                putOcrCache = {},
                                removeOcrCache = {},
                                enqueueTask = { true },
                                markTerminal = { _, _, _ -> },
                                awaitTaskRecovery = {
                                    waiting.complete(Unit)
                                    com.evenau25.qingjian.awaitTaskRecoveryGate(recovery)
                                },
                            )
                        } catch (_: CancellationException) {
                            caughtCancel = true
                        }
                    }
                    waiting.await()
                    job.cancel()
                    job.join()
                    caughtCancel.shouldBeTrue()
                    created.shouldBeFalse()
                    released.get().shouldBeTrue()
                } finally {
                    scope.cancel()
                }
            }

            // 4. Recovery completed exceptionally (non-cancellation error) -> does NOT deadlock or block new capture.
            run {
                val failedRecovery = CompletableDeferred<Unit>().apply {
                    completeExceptionally(IllegalStateException("synthetic recovery error"))
                }
                val released = AtomicBoolean(false)
                var created = false
                val res = RootCaptureProbeRunner.handoffClaimedMatch(
                    releaseClaim = { released.set(true) },
                    prepareJpeg = { byteArrayOf(1, 2, 3) },
                    stillPermitted = { true },
                    createTask = { created = true; 7L },
                    markQueued = { _, _ -> true },
                    putOcrCache = {},
                    removeOcrCache = {},
                    enqueueTask = { true },
                    markTerminal = { _, _, _ -> },
                    awaitTaskRecovery = { com.evenau25.qingjian.awaitTaskRecoveryGate(failedRecovery) },
                )
                res.shouldBeNull()
                created.shouldBeTrue()
                released.get().shouldBeFalse()
            }
        }

    private fun testCaptureHost(
        scope: CoroutineScope,
        feedback: CaptureFeedbackPort,
        onPillHidden: (Boolean) -> Unit,
    ): CaptureRuntimeHost = object : CaptureRuntimeHost {
        override val applicationScope: CoroutineScope = scope
        override val captureLedger: CaptureLedgerPort get() = error("unused")
        override val recognitionTasks: RecognitionTaskPort get() = error("unused")
        override val captureFeedback: CaptureFeedbackPort = feedback
        override val ocrClient: OcrClient get() = error("unused")
        override val captureQueue: PaymentRecognitionQueue get() = error("unused")
        override val rootHealthWatchdog: RootHealthWatchdog get() = error("unused")
        override val liveUpdate: RecognitionLiveUpdate get() = error("unused")
        override val alarmRescheduler: AlarmRescheduleCallback = AlarmRescheduleCallback {}
        override val diagnostics: CaptureDiagnosticSink = CaptureDiagnosticSink.NoOp
        override val taskRecovery = CompletableDeferred(Unit)
        override fun settingsSnapshot(): CaptureSettingsSnapshot = CaptureSettingsSnapshot.DISABLED
        override fun setDebugPillTemporarilyHidden(hidden: Boolean) = onPillHidden(hidden)
        override fun createMainActivityIntent(): Intent = Intent()
        override fun createEditTransactionIntent(transactionId: Long): Intent = Intent()
        override fun createRootCenterIntent(): Intent = Intent()
    }

    @Test
    fun `B08 T10 captureScreenFrameWithOverlaysHidden handles fast path, no-overlay skip, cancellation, and pill exceptions`() =
        runBugProperty(
            bugId = "B08",
            testName = "capture_screen_frame_with_overlays_hidden_lease_and_cancel_safety",
            iterations = 1,
        ) { _ ->
            val dummyFrame = CapturedFrame.Png(byteArrayOf(1, 2, 3), FrameFingerprint(size = 3, crc32 = 1L, adler32 = 1L))
            val unusedShell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long) = RootCommandResult(-1, "", "")
            }

            fun makeFeedback(
                leaseState: ScreenshotHideState,
                events: MutableList<String>,
                onAcquire: suspend () -> Unit = {},
            ): CaptureFeedbackPort = object : CaptureFeedbackPort {
                override fun showLoading(taskId: Long, message: String) = Unit
                override fun showPendingOverlay(
                    taskId: Long,
                    candidate: PendingCaptureCandidate,
                    countdownSec: Int,
                    onCommit: (CaptureUserOverrides?) -> Unit,
                    onDismiss: () -> Unit,
                    onHandoffToFullEdit: () -> Unit,
                ) = Unit
                override fun showSavedFeedback(saved: CaptureIngestResult.Saved) = Unit
                override fun showTerminalNotice(message: String) = Unit
                override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
                override suspend fun acquireScreenshotHideLease(): ScreenshotHideLease {
                    events.add("acquire:${leaseState == ScreenshotHideState.HIDDEN}")
                    onAcquire()
                    return object : ScreenshotHideLease {
                        override val state: ScreenshotHideState = leaseState
                        override fun release() {
                            events.add("release")
                        }
                    }
                }
            }

            // 1. Fast path with visible overlay: acquires lease -> hides pill -> settle delay -> capture -> restores pill -> releases lease.
            run {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val events = ArrayList<String>()
                    val host = testCaptureHost(scope, makeFeedback(ScreenshotHideState.HIDDEN, events)) { events.add("pill:$it") }
                    val t0 = System.currentTimeMillis()
                    val frame = RootCaptureProbeHelpers.captureScreenFrameWithOverlaysHidden(
                        host = host,
                        shell = unusedShell,
                        state = RootCaptureState(),
                        overlaySettleDelayMs = 40L,
                    ) {
                        events.add("capture")
                        dummyFrame
                    }
                    val elapsed = System.currentTimeMillis() - t0
                    frame shouldBe dummyFrame
                    (elapsed >= 30L).shouldBeTrue()
                    events shouldBe listOf("acquire:true", "pill:true", "capture", "pill:false", "release")
                } finally {
                    scope.cancel()
                }
            }

            // 2. No-overlay path (`NO_OVERLAY`): skips settle delay yet STILL releases lease!
            run {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val events = ArrayList<String>()
                    val host = testCaptureHost(scope, makeFeedback(ScreenshotHideState.NO_OVERLAY, events)) { events.add("pill:$it") }
                    val t0 = System.currentTimeMillis()
                    val frame = RootCaptureProbeHelpers.captureScreenFrameWithOverlaysHidden(
                        host = host,
                        shell = unusedShell,
                        state = RootCaptureState(),
                        overlaySettleDelayMs = 500L,
                    ) {
                        events.add("capture")
                        dummyFrame
                    }
                    val elapsed = System.currentTimeMillis() - t0
                    frame shouldBe dummyFrame
                    (elapsed < 250L).shouldBeTrue()
                    events shouldBe listOf("acquire:false", "pill:true", "capture", "pill:false", "release")
                } finally {
                    scope.cancel()
                }
            }

            // 3. Coroutine cancelled mid-settle-delay -> unconditionally restores pill, releases lease, and rethrows CancellationException.
            run {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val events = ArrayList<String>()
                    val pillHidden = CompletableDeferred<Unit>()
                    val host = testCaptureHost(scope, makeFeedback(ScreenshotHideState.HIDDEN, events)) {
                        events.add("pill:$it")
                        if (it) pillHidden.complete(Unit)
                    }
                    var caughtCancel = false
                    val job = scope.launch {
                        try {
                            RootCaptureProbeHelpers.captureScreenFrameWithOverlaysHidden(
                                host = host,
                                shell = unusedShell,
                                state = RootCaptureState(),
                                overlaySettleDelayMs = 5_000L,
                            ) {
                                events.add("capture")
                                dummyFrame
                            }
                        } catch (_: CancellationException) {
                            caughtCancel = true
                        }
                    }
                    pillHidden.await()
                    job.cancel()
                    job.join()
                    caughtCancel.shouldBeTrue()
                    events shouldBe listOf("acquire:true", "pill:true", "pill:false", "release")
                } finally {
                    scope.cancel()
                }
            }

            // 4. Coroutine cancelled mid-screencap -> unconditionally restores pill, releases lease, and rethrows CancellationException.
            run {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val events = ArrayList<String>()
                    val enteredCapture = CompletableDeferred<Unit>()
                    val host = testCaptureHost(scope, makeFeedback(ScreenshotHideState.NO_OVERLAY, events)) { events.add("pill:$it") }
                    var caughtCancel = false
                    val job = scope.launch {
                        try {
                            RootCaptureProbeHelpers.captureScreenFrameWithOverlaysHidden(
                                host = host,
                                shell = unusedShell,
                                state = RootCaptureState(),
                                overlaySettleDelayMs = 60L,
                            ) {
                                events.add("capture")
                                enteredCapture.complete(Unit)
                                delay(5_000L)
                                dummyFrame
                            }
                        } catch (_: CancellationException) {
                            caughtCancel = true
                        }
                    }
                    enteredCapture.await()
                    job.cancel()
                    job.join()
                    caughtCancel.shouldBeTrue()
                    events shouldBe listOf("acquire:false", "pill:true", "capture", "pill:false", "release")
                } finally {
                    scope.cancel()
                }
            }

            // 5. Exception in setDebugPillTemporarilyHidden(true) or (false) STILL guarantees hideLease.release()!
            run {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val events = ArrayList<String>()
                    val host = testCaptureHost(scope, makeFeedback(ScreenshotHideState.HIDDEN, events)) { hidden ->
                        events.add("pill:$hidden")
                        throw IllegalStateException("synthetic pill error ($hidden)")
                    }
                    shouldThrow<IllegalStateException> {
                        RootCaptureProbeHelpers.captureScreenFrameWithOverlaysHidden(
                            host = host,
                            shell = unusedShell,
                            state = RootCaptureState(),
                            overlaySettleDelayMs = 60L,
                        ) { dummyFrame }
                    }
                    events shouldBe listOf("acquire:true", "pill:true", "pill:false", "release")
                } finally {
                    scope.cancel()
                }
            }

            // 6 (R08). HIDE_FAILED skips screencap, skips debug pill toggle & settle delay, and STILL calls release() in finally!
            run {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val events = ArrayList<String>()
                    val host = testCaptureHost(scope, makeFeedback(ScreenshotHideState.HIDE_FAILED, events)) { events.add("pill:$it") }
                    val t0 = System.currentTimeMillis()
                    val attempt = captureScreenFrameAttemptWithOverlaysHidden(
                        host = host,
                        shell = unusedShell,
                        state = RootCaptureState(),
                        overlaySettleDelayMs = 500L,
                    ) {
                        events.add("capture")
                        dummyFrame
                    }
                    val elapsed = System.currentTimeMillis() - t0
                    attempt shouldBe ScreenCaptureAttempt.HideFailed
                    (elapsed < 250L).shouldBeTrue()
                    events shouldBe listOf("acquire:false", "release")
                } finally {
                    scope.cancel()
                }
            }
        }
}
