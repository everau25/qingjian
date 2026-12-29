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
package com.evenau25.qingjian.root

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.evenau25.qingjian.awaitTaskRecoveryGate
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.PaymentVisits
import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.LocalOcrLine
import com.evenau25.qingjian.core.PaymentGate
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.PaymentPageDetector
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.util.runSuspendCatching
import com.evenau25.qingjian.ocr.LocalInferenceGate
import com.evenau25.qingjian.ocr.LocalOcrResult
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-RAM automatic screen probe runner for [RootCaptureService].
 *
 * - Sends bounded 1.5s synchronous Binder `dumpsys activity service` keepalive pings during active
 *   probes so ColorOS 16 `OplusHansManager` never freezes mid-probe (0% idle overhead).
 * - Dismisses any visible floating confirm overlay (+120ms settle) before `screencap -p`.
 * - Streams `screencap -p` strictly in RAM, skips identical frames via [FrameFingerprint],
 *   evaluates [CapturePrivacy.sensitive] on RAW lines BEFORE sanitization AND again after,
 *   and hands off via [LocalOcrResultCache] to `PaymentRecognitionQueue`.
 */
internal class RootCaptureProbeRunner(
    private val context: Context,
    private val ownPackage: String,
    private val host: CaptureRuntimeHost,
    private val scope: CoroutineScope,
    private val visits: PaymentVisits,
    private val claims: PaymentGate,
    private val state: RootCaptureState,
    private val paymentBoot: () -> String,
    private val captureBusy: AtomicBoolean,
    private val shouldStayActive: () -> Boolean,
    private val isAwakeAndUnlocked: () -> Boolean,
    private val onCaptured: (String, Long) -> Unit,
    private val shell: ShellRunner = SuShellRunner,
) {
    private val tracker = ProbeSessionTracker()
    val activeProbe: ActiveProbeSession?
        get() = tracker.activeProbe
    private val lastWakePingSentAtElapsedMs = AtomicLong(0L)

    private data class PendingNfcPayload(val jpegBytes: ByteArray, val ocr: LocalOcrResult)

    fun hasActiveLoop(): Boolean = tracker.hasActiveLoop()

    fun cancelAll() = tracker.cancelAll()

    suspend fun cancelAndDrainForRestore() = tracker.cancelAndDrain()

    /** Cancels active screencap/OCR immediately on screen-off while still flushing any already-captured NFC bill. */
    fun cancelForScreenOff() = tracker.cancelPreservingPendingNfc()

    /** Cancels both active and detached in-flight pre-payment probes so a new payment Activity isn't blocked on `captureBusy`. */
    fun cancelActiveProbeImmediately() = tracker.cancelActiveProbeImmediately()

    /** Detaches an already-captured in-flight frame so quick taps on 「完成」 still finish OCR. */
    fun stopGracefully() = tracker.stopGracefully()

    fun schedule(
        pkg: String,
        activity: String,
        windowId: Int,
        postCashierMode: Boolean = false,
        initialActivePaymentFlow: Boolean = false,
    ) {
        stopGracefully()
        val epoch = host.autoGeneration(pkg)
        val qrReceiveMode = RootActivityPolicy.isQrReceiveActivity(pkg, activity)
        val maxProbes = when {
            qrReceiveMode -> RootActivityPolicy.MAX_QR_RECEIVE_PROBES
            postCashierMode -> RootActivityPolicy.MAX_POST_CASHIER_PROBES
            else -> RootActivityPolicy.MAX_ACTIVE_PAYMENT_PROBES
        }
        val retryDelayMs = if (qrReceiveMode) RootActivityPolicy.QR_RECEIVE_RETRY_DELAY_MS else RootActivityPolicy.ACTIVE_PAYMENT_RETRY_DELAY_MS
        val session = ActiveProbeSession(windowId = windowId, sawActivePaymentFlow = AtomicBoolean(initialActivePaymentFlow))
        tracker.setActive(session)

        val spec = ProbeLoopSpec(
            pkg = pkg, activity = activity, windowId = windowId, maxProbes = maxProbes,
            retryDelayMs = retryDelayMs, epoch = epoch, qrReceiveMode = qrReceiveMode, postCashierMode = postCashierMode,
        )
        session.loopJob = scope.launch {
            val keepAliveDeadlineMs = SystemClock.elapsedRealtime() + RootEventCommandBuilder.PAYMENT_KEEPALIVE_MAX_DURATION_MS
            val keepAwakeJob = launch {
                while (isActive && !session.stopFurtherProbes.get() && SystemClock.elapsedRealtime() < keepAliveDeadlineMs) {
                    delay(RootActivityPolicy.ACTIVE_WAKE_PING_INTERVAL_MS)
                    if (!isActive || session.stopFurtherProbes.get() || !shouldStayActive() || !isAwakeAndUnlocked()) break
                    if (SystemClock.elapsedRealtime() >= keepAliveDeadlineMs) break
                    sendActiveProbeWakePing()
                }
            }
            session.keepAwakeJob = keepAwakeJob
            try {
                runProbeLoop(session, spec)
            } finally {
                keepAwakeJob.cancel()
                tracker.onLoopFinished(session.loopJob)
            }
        }
    }

    private suspend fun runProbeLoop(session: ActiveProbeSession, spec: ProbeLoopSpec) {
        val (pkg, activity, windowId, maxProbes, retryDelayMs, epoch, qrReceiveMode, postCashierMode) = spec
        var attempt = 0; var busyRetries = 0; var transitionAttempts = 0; var consecutiveLoading = 0
        var lastOutcome: ProbeOutcome? = null
        val nfcBuffer = if (RootActivityPolicy.isEphemeralNfcResultActivity(pkg, activity)) {
            NfcSettleBuffer<PendingNfcPayload>()
        } else null
        try {
            while (attempt < maxProbes) {
                val waitMs = when {
                    nfcBuffer?.hasPending == true -> RootActivityPolicy.EPHEMERAL_NFC_SETTLE_DELAY_MS
                    attempt == 0 && busyRetries == 0 -> RootActivityPolicy.INITIAL_PROBE_DELAY_MS
                    postCashierMode -> RootActivityPolicy.postCashierRetryDelayMs(attempt)
                    else -> retryDelayMs
                }
                delay(waitMs)
                if (session.stopFurtherProbes.get() || !shouldStayActive() || !isAwakeAndUnlocked() || host.isCapturePausedForRestore()) return
                if (!host.settingsSnapshot().autoAllowed(pkg) || host.autoGeneration(pkg) != epoch) return
                if (state.currentForeground != (pkg to activity) || state.currentWindowId != windowId) return
                if (!host.captureQueue.hasCapacity()) return

                val probeStartMs = SystemClock.elapsedRealtime()
                val probe = runSingleProbe(session, spec, attempt, transitionAttempts, consecutiveLoading < 3, nfcBuffer)
                val loopProbeDurationMs = (SystemClock.elapsedRealtime() - probeStartMs).coerceAtLeast(0L)
                when (probe.outcome) {
                    ProbeOutcome.RETRY_LOADING -> consecutiveLoading++
                    ProbeOutcome.BUSY_RETRY -> Unit
                    else -> consecutiveLoading = 0
                }
                val suppressQrDup = qrReceiveMode &&
                    probe.outcome == ProbeOutcome.ALREADY_CLAIMED &&
                    lastOutcome == ProbeOutcome.ALREADY_CLAIMED
                lastOutcome = probe.outcome
                if (!suppressQrDup) {
                    logProbeOutcome(pkg, activity, attempt, probe, postCashierMode)
                    if (probe.rawLines < 0) {
                        recordDebugProbe(pkg, activity, attempt, probe, loopProbeDurationMs, emptyList(), isSensitive = false)
                    }
                }
                if (session.stopFurtherProbes.get()) return
                when (probe.outcome) {
                    ProbeOutcome.PRIVACY_ABORT, ProbeOutcome.NOT_PAYMENT, ProbeOutcome.FAILED -> return
                    ProbeOutcome.CAPTURED, ProbeOutcome.ALREADY_CLAIMED -> { if (!qrReceiveMode) return; attempt++ }
                    ProbeOutcome.SETTLE_PENDING -> attempt++
                    ProbeOutcome.BUSY_RETRY -> {
                        if (++busyRetries > MAX_BUSY_RETRIES) {
                            recordDebugProbe(pkg, activity, attempt, ProbeResult(ProbeOutcome.FAILED, "busy_retry_exhausted"), 0L, emptyList(), isSensitive = false)
                            return
                        }
                    }
                    ProbeOutcome.RETRY_CASHIER, ProbeOutcome.RETRY_LOADING -> {
                        if (postCashierMode && probe.countsAsPostCashierTransition) transitionAttempts++
                        attempt++
                    }
                }
            }
        } finally {
            val pending = nfcBuffer?.onLoopExit(session.discardPendingOnCancel.get())
            if (pending != null) {
                withContext(NonCancellable) {
                    val allowedToFlush: () -> Boolean = {
                        shouldStayActive() && host.settingsSnapshot().autoAllowed(pkg) && host.autoGeneration(pkg) == epoch
                    }
                    if (allowedToFlush()) {
                        runSuspendCatching { flushPendingNfcCandidate(pkg, activity, pending, allowedToFlush) }.getOrNull()
                            ?.let { logProbeOutcome(pkg, activity, pending.attempt, it, postCashierMode) }
                    }
                }
            }
        }
    }

    private suspend fun sendActiveProbeWakePing() {
        val now = SystemClock.elapsedRealtime()
        val prev = lastWakePingSentAtElapsedMs.get()
        if (now - prev < RootActivityPolicy.ACTIVE_WAKE_PING_INTERVAL_MS - 100L) return
        if (!lastWakePingSentAtElapsedMs.compareAndSet(prev, now)) return
        state.wakePingsSent.incrementAndGet()
        runSuspendCatching { shell.run(RootEventCommandBuilder.buildSyncWakeCommand(ownPackage), timeoutMs = 2_000L) }
    }

    private suspend fun runSingleProbe(
        session: ActiveProbeSession,
        spec: ProbeLoopSpec,
        attempt: Int,
        transitionAttempts: Int,
        allowLoadingRetry: Boolean,
        nfcBuffer: NfcSettleBuffer<PendingNfcPayload>?,
    ): ProbeResult {
        val (pkg, activity, windowId, maxProbes, _, epoch, qrReceiveMode, postCashierMode) = spec
        if (!captureBusy.compareAndSet(false, true)) return ProbeResult(ProbeOutcome.BUSY_RETRY, "capture_busy")
        var bitmap: Bitmap? = null
        val probeStartElapsed = SystemClock.elapsedRealtime()
        return try {
            fun stillPermitted(): Boolean =
                shouldStayActive() && isAwakeAndUnlocked() && !host.isCapturePausedForRestore() &&
                    host.settingsSnapshot().autoAllowed(pkg) &&
                    host.autoGeneration(pkg) == epoch

            fun stillForeground(): Boolean =
                stillPermitted() && !session.stopFurtherProbes.get() &&
                    state.currentForeground == (pkg to activity) && state.currentWindowId == windowId

            if (!stillForeground()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")

            val minGap = 100L - (SystemClock.elapsedRealtime() - state.lastScreenshotAt)
            if (state.lastScreenshotAt != 0L && minGap > 0L) delay(minGap)
            if (!stillForeground()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")

            // Mark in-flight BEFORE screencap so a fast tap on 「完成」 during screencap still finishes OCR.
            if (!tracker.markInFlightIfAllowed(session) { stillForeground() }) {
                return ProbeResult(ProbeOutcome.FAILED, "stale_window")
            }

            state.probesExecuted.incrementAndGet()
            state.lastScreenshotAt = SystemClock.elapsedRealtime()
            val frame = when (
                val attemptFrame = captureScreenFrameAttemptWithOverlaysHidden(host, shell, state, OVERLAY_SETTLE_DELAY_MS)
            ) {
                ScreenCaptureAttempt.HideFailed -> return ProbeResult(ProbeOutcome.BUSY_RETRY, "overlay_hide_failed")
                ScreenCaptureAttempt.ScreencapFailed -> return ProbeResult(ProbeOutcome.FAILED, "screencap_failed")
                is ScreenCaptureAttempt.Captured -> attemptFrame.frame
            }

            val fp = frame.fingerprint
            RootCaptureProbeHelpers.reuseUnchangedFrame(session, fp, allowLoadingRetry, postCashierMode, transitionAttempts)
                ?.let { unchanged ->
                    val settled = nfcBuffer?.onFrameUnchanged()
                    if (settled is NfcSettleDecision.Flush) {
                        val res = flushPendingNfcCandidate(pkg, activity, settled.candidate, ::stillPermitted)
                        session.rememberFrame(fp, res.outcome, res.detectReason)
                        return res
                    }
                    return unchanged
                }

            if (!stillPermitted()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")

            bitmap = frame.decodeBitmap(1800)
                ?: return ProbeResult(ProbeOutcome.FAILED, "decode_failed")
            val activeBitmap = bitmap
            val ocr = LocalInferenceGate.shared.runWithWarmOcr(context) { engine ->
                if (!stillPermitted()) throw CancellationException("capture cancelled")
                engine.recognize(activeBitmap)
            }
            if (!stillPermitted()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")

            val rawTexts = ocr.lines.map { it.text }
            val probeDurationMs = (SystemClock.elapsedRealtime() - probeStartElapsed).coerceAtLeast(0L)
            val rawPage = PaymentPage(pkg, windowId, activity, rawTexts, editable = false)
            if (CapturePrivacy.sensitive(rawPage)) {
                nfcBuffer?.onNonMatch(ProbeOutcome.PRIVACY_ABORT)
                val res = handleSensitive(session, fp, pkg, rawTexts, emptyList(), "sensitive_raw")
                recordDebugProbe(pkg, activity, attempt, res, probeDurationMs, emptyList(), isSensitive = true)
                return res
            }

            val localLines = ocr.lines.map { line ->
                val b = line.box
                LocalOcrLine(line.text, b?.left ?: 0, b?.top ?: 0, b?.right ?: 0, b?.bottom ?: 0)
            }
            val cleanTexts = RootOcrLineSanitizer.prepareForDetector(localLines, ocr.width, ocr.height)
            val page = PaymentPage(pkg, windowId, activity, cleanTexts, editable = false)
            if (CapturePrivacy.sensitive(page)) {
                nfcBuffer?.onNonMatch(ProbeOutcome.PRIVACY_ABORT)
                val res = handleSensitive(session, fp, pkg, rawTexts, cleanTexts, "sensitive_clean")
                recordDebugProbe(pkg, activity, attempt, res, probeDurationMs, emptyList(), isSensitive = true)
                return res
            }

            val isPending = PaymentPageDetector.isPendingWechatReceipt(rawPage) ||
                PaymentPageDetector.isPendingWechatReceipt(page) ||
                (RootActivityPolicy.isWechatPendingReceiptHost(pkg, activity) &&
                    RootActivityPolicy.isPendingReceiptText(rawTexts))
            if (isPending) session.sawPendingReceipt.set(true)

            val recentReceipt = session.sawPendingReceipt.get()
            val effectiveCashierTransition = if (RootActivityPolicy.supportsPostCashierWindow(pkg)) {
                postCashierMode
            } else {
                session.sawActivePaymentFlow.get()
            }
            val diag = visits.diagnose(
                page,
                recentReceiptTransition = recentReceipt,
                recentCashierTransition = effectiveCashierTransition,
            )
            val match = diag.match ?: run {
                val nonMatch = RootCaptureProbeHelpers.classifyNonMatch(
                    session, fp, diag, rawTexts, cleanTexts, isPending, recentReceipt,
                    attempt, maxProbes, transitionAttempts, allowLoadingRetry, qrReceiveMode, postCashierMode,
                )
                if (nonMatch.retryTrigger == "in_progress" && hasConfirmedPaymentFlow(rawTexts, cleanTexts)) session.sawActivePaymentFlow.set(true)
                val settleExit = nfcBuffer?.onNonMatch(nonMatch.outcome)
                if (settleExit is NfcSettleDecision.Flush) {
                    val res = flushPendingNfcCandidate(pkg, activity, settleExit.candidate, ::stillPermitted)
                    session.rememberFrame(fp, res.outcome, res.detectReason)
                    return res
                }
                recordDebugProbe(pkg, activity, attempt, nonMatch, probeDurationMs, cleanTexts, isSensitive = false)
                return nonMatch
            }

            if (nfcBuffer != null) {
                val jpeg = withContext(Dispatchers.Default) { host.ocrClient.prepareScreenshot(activeBitmap) }
                    .also { bitmap?.recycle(); bitmap = null }
                if (!stillPermitted()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")
                val cand = PendingNfcCandidate(
                    match, diag.reason, rawTexts.size, cleanTexts.size, recentReceipt,
                    cleanTexts, probeDurationMs, attempt, PendingNfcPayload(jpeg, ocr),
                )
                return when (val decision = nfcBuffer.onMatch(cand)) {
                    NfcSettleDecision.WaitMore -> {
                        session.rememberFrame(fp, ProbeOutcome.SETTLE_PENDING, "nfc_amount_settle")
                        val pendingRes = ProbeResult(ProbeOutcome.SETTLE_PENDING, "nfc_amount_settle", rawTexts.size, cleanTexts.size, recentReceipt)
                        recordDebugProbe(pkg, activity, attempt, pendingRes, probeDurationMs, cleanTexts, isSensitive = false)
                        pendingRes
                    }
                    is NfcSettleDecision.Flush -> {
                        val res = flushPendingNfcCandidate(pkg, activity, decision.candidate, ::stillPermitted)
                        session.rememberFrame(fp, res.outcome, res.detectReason)
                        res
                    }
                    NfcSettleDecision.Discard -> ProbeResult(ProbeOutcome.PRIVACY_ABORT, "nfc_settle_discarded")
                }
            }

            val res = enqueueMatchedFrame(
                pkg = pkg, activity = activity, match = match, diagReason = diag.reason,
                rawLines = rawTexts.size, cleanLines = cleanTexts.size, recentReceipt = recentReceipt,
                cleanTexts = cleanTexts, probeDurationMs = probeDurationMs, attempt = attempt,
                ocr = ocr, stillPermitted = ::stillPermitted,
                prepareJpeg = { withContext(Dispatchers.Default) { host.ocrClient.prepareScreenshot(activeBitmap) }.also { bitmap?.recycle(); bitmap = null } },
            )
            if (res.outcome == ProbeOutcome.CAPTURED || res.outcome == ProbeOutcome.ALREADY_CLAIMED) {
                session.rememberFrame(fp, res.outcome, diag.reason)
            }
            res
        } catch (cancelled: CancellationException) {
            state.recordTrace("probe", pkg, activity, "cancelled", attempt = attempt)
            throw cancelled
        } catch (error: Exception) {
            host.diagnostics.recordEvent(
                "payment_auto", "root_capture", "error",
                JSONObject().put("errorType", error.javaClass.simpleName).toString(),
            )
            ProbeResult(ProbeOutcome.FAILED, "exception")
        } finally {
            session.inFlightOcr.set(false)
            bitmap?.recycle()
            captureBusy.set(false)
        }
    }

    private suspend fun flushPendingNfcCandidate(
        pkg: String, activity: String, cand: PendingNfcCandidate<PendingNfcPayload>, stillPermitted: () -> Boolean,
    ): ProbeResult = enqueueMatchedFrame(
        pkg = pkg, activity = activity, match = cand.match, diagReason = cand.diagReason,
        rawLines = cand.rawLines, cleanLines = cand.cleanLines, recentReceipt = cand.recentReceipt,
        cleanTexts = cand.cleanTexts, probeDurationMs = cand.probeDurationMs, attempt = cand.attempt,
        ocr = cand.payload.ocr, stillPermitted = stillPermitted, prepareJpeg = { cand.payload.jpegBytes },
    )

    private suspend fun enqueueMatchedFrame(
        pkg: String, activity: String, match: com.evenau25.qingjian.core.PaymentMatch, diagReason: String,
        rawLines: Int, cleanLines: Int, recentReceipt: Boolean, cleanTexts: List<String>,
        probeDurationMs: Long, attempt: Int, ocr: LocalOcrResult,
        stillPermitted: () -> Boolean, prepareJpeg: suspend () -> ByteArray,
    ): ProbeResult {
        if (!claims.observe(match) || !claims.claim(match)) {
            val claimed = ProbeResult(ProbeOutcome.ALREADY_CLAIMED, diagReason, rawLines, cleanLines, recentReceipt)
            recordDebugProbe(pkg, activity, attempt, claimed, probeDurationMs, cleanTexts, isSensitive = false)
            return claimed
        }
        val nowWall = System.currentTimeMillis(); val allowIncome = match.direction == Direction.INCOME
        val origin = "payment_auto:$pkg"; val identity = "payment_page:${paymentBoot()}:${match.eventIdentity}"
        handoffClaimedMatch(
            releaseClaim = { claims.release(match) },
            prepareJpeg = prepareJpeg,
            stillPermitted = stillPermitted,
            createTask = { host.recognitionTasks.create(Source.OCR, origin, allowIncome, identity, nowWall) },
            markQueued = host.recognitionTasks::markQueued,
            putOcrCache = { LocalOcrResultCache.put(it, ocr) },
            removeOcrCache = LocalOcrResultCache::remove,
            enqueueTask = { host.captureQueue.enqueue(QueuedTaskDescriptor(it, Source.OCR, origin, allowIncome, identity, nowWall, nowWall)) },
            markTerminal = { id, st, msg -> host.recognitionTasks.markTerminal(id, st, msg) },
            awaitTaskRecovery = { awaitTaskRecoveryGate(host.taskRecovery) },
        )?.let { return it }
        onCaptured(pkg, SystemClock.elapsedRealtime())
        host.diagnostics.recordEvent(
            "payment_auto", "root_capture", "enqueued",
            JSONObject().put("package", pkg).put("attempt", attempt).put("direction", match.direction.name).toString(),
        )
        host.onCaptureStateChanged()
        val capturedRes = ProbeResult(ProbeOutcome.CAPTURED, diagReason, rawLines, cleanLines, recentReceipt)
        recordDebugProbe(pkg, activity, attempt, capturedRes, probeDurationMs, cleanTexts, isSensitive = false)
        return capturedRes
    }

    private fun handleSensitive(
        session: ActiveProbeSession, fp: FrameFingerprint, pkg: String,
        rawTexts: List<String>, cleanTexts: List<String>, reason: String,
    ): ProbeResult {
        state.privacySkipped.incrementAndGet()
        val inProgress = RootActivityPolicy.isPaymentInProgressText(rawTexts) ||
            (cleanTexts.isNotEmpty() && RootActivityPolicy.isPaymentInProgressText(cleanTexts))
        if (inProgress) {
            visits.beginVisit(pkg)
            if (hasConfirmedPaymentFlow(rawTexts, cleanTexts)) session.sawActivePaymentFlow.set(true)
        }
        val outcome = if (inProgress) ProbeOutcome.RETRY_CASHIER else ProbeOutcome.PRIVACY_ABORT
        session.rememberFrame(fp, outcome, reason)
        return ProbeResult(outcome, reason, rawTexts.size, if (cleanTexts.isEmpty()) -1 else cleanTexts.size, session.sawPendingReceipt.get())
    }

    private fun hasConfirmedPaymentFlow(rawTexts: List<String>, cleanTexts: List<String>): Boolean =
        RootActivityPolicy.isConfirmedActivePaymentFlowText(rawTexts) ||
            (cleanTexts.isNotEmpty() && RootActivityPolicy.isConfirmedActivePaymentFlowText(cleanTexts))

    private fun recordDebugProbe(pkg: String, activity: String, attempt: Int, probe: ProbeResult, durationMs: Long, cleanLines: List<String>, isSensitive: Boolean) =
        recordDebugProbeEvent(host.manualDebugRecorder, pkg, activity, attempt, probe, durationMs, cleanLines, isSensitive)

    private fun logProbeOutcome(pkg: String, activity: String, attempt: Int, probe: ProbeResult, postCashierMode: Boolean) {
        val nonMatched = probe.outcome != ProbeOutcome.CAPTURED
        val sensitive = probe.outcome == ProbeOutcome.PRIVACY_ABORT || probe.detectReason.startsWith("sensitive")
        val signalsJson = if (nonMatched && !sensitive && probe.rawLines >= 0) {
            RootCaptureProbeHelpers.encodeSignals(probe.signals, postCashierMode, probe.retryTrigger)
        } else null
        state.recordTrace(
            kind = "probe", pkg = pkg, activity = activity, outcome = probe.outcome.name.lowercase(),
            attempt = attempt, detectReason = probe.detectReason,
            rawLines = if (nonMatched) probe.rawLines else -1,
            cleanLines = if (nonMatched) probe.cleanLines else -1,
            pendingSeen = if (nonMatched && probe.rawLines >= 0) probe.pendingSeen else null,
            signals = signalsJson?.let { JSONObject(it.toString()) },
        )
        host.diagnostics.recordEvent(
            "payment_auto", "root_probe", probe.outcome.name.lowercase(),
            RootCaptureProbeHelpers.buildProbeDiagJson(pkg, activity, attempt, probe, nonMatched, signalsJson),
        )
    }

    companion object {
        internal const val MAX_BUSY_RETRIES = 25
        private const val OVERLAY_SETTLE_DELAY_MS = 60L
        fun decodeScaledBitmap(bytes: ByteArray, maxEdge: Int): Bitmap? = RootCaptureProbeHelpers.decodeScaledBitmap(bytes, maxEdge)

        internal suspend fun handoffClaimedMatch(
            releaseClaim: () -> Unit, prepareJpeg: suspend () -> ByteArray, stillPermitted: () -> Boolean,
            createTask: suspend () -> Long, markQueued: suspend (Long, ByteArray) -> Boolean,
            putOcrCache: (Long) -> Unit, removeOcrCache: (Long) -> Unit, enqueueTask: (Long) -> Boolean,
            markTerminal: suspend (Long, RecognitionTaskStatus, String) -> Unit,
            awaitTaskRecovery: suspend () -> Boolean = { true },
        ): ProbeResult? = RootCaptureProbeHelpers.handoffClaimedMatch(
            releaseClaim, prepareJpeg, stillPermitted, createTask, markQueued,
            putOcrCache, removeOcrCache, enqueueTask, markTerminal, awaitTaskRecovery,
        )

        internal fun recordDebugProbeEvent(
            recorder: com.evenau25.qingjian.diag.ManualDebugRecorder?, pkg: String, activity: String, attempt: Int,
            probe: ProbeResult, durationMs: Long, cleanLines: List<String>, isSensitive: Boolean,
        ) = RootCaptureProbeHelpers.recordDebugProbeEvent(recorder, pkg, activity, attempt, probe, durationMs, cleanLines, isSensitive)
    }
}
