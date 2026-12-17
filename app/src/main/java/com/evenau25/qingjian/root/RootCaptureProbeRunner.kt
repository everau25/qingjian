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
import com.evenau25.qingjian.ocr.LocalInferenceGate
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private val lock = Any()
    @Volatile var activeProbe: ActiveProbeSession? = null
        private set
    private val inFlightFinishingJobs = LinkedHashSet<Job>()
    private val lastWakePingSentAtElapsedMs = AtomicLong(0L)

    fun hasActiveLoop(): Boolean = activeProbe?.loopJob?.isActive == true

    fun cancelAll() {
        val detached: List<Job>
        synchronized(lock) {
            activeProbe?.let { session ->
                session.stopFurtherProbes.set(true)
                session.keepAwakeJob?.cancel()
                session.loopJob?.cancel()
            }
            activeProbe = null
            detached = inFlightFinishingJobs.toList()
            inFlightFinishingJobs.clear()
        }
        detached.forEach { it.cancel() }
    }

    /** Immediately cancels an active pre-payment probe so a new result Activity isn't blocked on `captureBusy`. */
    fun cancelActiveProbeImmediately() {
        synchronized(lock) {
            val session = activeProbe ?: return
            session.stopFurtherProbes.set(true)
            session.keepAwakeJob?.cancel()
            session.loopJob?.cancel()
            activeProbe = null
        }
    }

    /** Detaches an already-captured in-flight PNG so quick taps on 「完成」 still finish OCR. */
    fun stopGracefully() {
        synchronized(lock) {
            val session = activeProbe ?: return
            session.stopFurtherProbes.set(true)
            session.keepAwakeJob?.cancel()
            if (session.inFlightOcr.get()) {
                session.loopJob?.let { inFlightFinishingJobs.add(it) }
            } else {
                session.loopJob?.cancel()
            }
            activeProbe = null
        }
    }

    fun schedule(pkg: String, activity: String, windowId: Int, postCashierMode: Boolean = false) {
        stopGracefully()
        val epoch = host.autoGeneration(pkg)
        val recEpoch = host.recognitionSession.generation
        val qrReceiveMode = RootActivityPolicy.isQrReceiveActivity(pkg, activity)
        val maxProbes = when {
            qrReceiveMode -> RootActivityPolicy.MAX_QR_RECEIVE_PROBES
            postCashierMode -> RootActivityPolicy.MAX_POST_CASHIER_PROBES
            else -> RootActivityPolicy.MAX_ACTIVE_PAYMENT_PROBES
        }
        val retryDelayMs = if (qrReceiveMode) {
            RootActivityPolicy.QR_RECEIVE_RETRY_DELAY_MS
        } else {
            RootActivityPolicy.ACTIVE_PAYMENT_RETRY_DELAY_MS
        }
        val session = ActiveProbeSession(windowId = windowId)
        synchronized(lock) { activeProbe = session }

        session.loopJob = scope.launch {
            val keepAwakeJob = launch {
                while (isActive && !session.stopFurtherProbes.get()) {
                    delay(RootActivityPolicy.ACTIVE_WAKE_PING_INTERVAL_MS)
                    if (!isActive || session.stopFurtherProbes.get() || !shouldStayActive() || !isAwakeAndUnlocked()) break
                    sendActiveProbeWakePing()
                }
            }
            session.keepAwakeJob = keepAwakeJob
            try {
                runProbeLoop(session, pkg, activity, windowId, maxProbes, retryDelayMs, epoch, recEpoch, qrReceiveMode, postCashierMode)
            } finally {
                keepAwakeJob.cancel()
                synchronized(lock) { session.loopJob?.let { inFlightFinishingJobs.remove(it) } }
            }
        }
    }

    private suspend fun runProbeLoop(
        session: ActiveProbeSession,
        pkg: String,
        activity: String,
        windowId: Int,
        maxProbes: Int,
        retryDelayMs: Long,
        epoch: Long,
        recEpoch: Long,
        qrReceiveMode: Boolean,
        postCashierMode: Boolean,
    ) {
        var attempt = 0
        var busyRetries = 0
        var transitionAttempts = 0
        var consecutiveLoading = 0
        var lastOutcome: ProbeOutcome? = null
        while (attempt < maxProbes) {
            val waitMs = when {
                attempt == 0 && busyRetries == 0 -> RootActivityPolicy.INITIAL_PROBE_DELAY_MS
                postCashierMode -> RootActivityPolicy.postCashierRetryDelayMs(attempt)
                else -> retryDelayMs
            }
            delay(waitMs)
            if (session.stopFurtherProbes.get() || !shouldStayActive() || !isAwakeAndUnlocked()) return
            if (!host.settingsSnapshot().autoAllowed(pkg) ||
                host.autoGeneration(pkg) != epoch ||
                host.recognitionSession.generation != recEpoch
            ) return
            if (state.currentForeground != (pkg to activity) || state.currentWindowId != windowId) return
            if (!host.captureQueue.hasCapacity()) return

            val probe = runSingleProbe(
                session, pkg, activity, windowId, attempt, maxProbes, transitionAttempts,
                epoch, recEpoch, consecutiveLoading < 3, qrReceiveMode, postCashierMode,
            )
            when (probe.outcome) {
                ProbeOutcome.RETRY_LOADING -> consecutiveLoading++
                ProbeOutcome.BUSY_RETRY -> Unit
                else -> consecutiveLoading = 0
            }
            val suppressQrDup = qrReceiveMode &&
                probe.outcome == ProbeOutcome.ALREADY_CLAIMED &&
                lastOutcome == ProbeOutcome.ALREADY_CLAIMED
            lastOutcome = probe.outcome
            if (!suppressQrDup) logProbeOutcome(pkg, activity, attempt, probe, postCashierMode)
            if (session.stopFurtherProbes.get()) return
            when (probe.outcome) {
                ProbeOutcome.PRIVACY_ABORT, ProbeOutcome.NOT_PAYMENT, ProbeOutcome.FAILED -> return
                ProbeOutcome.CAPTURED, ProbeOutcome.ALREADY_CLAIMED -> {
                    if (!qrReceiveMode) return
                    attempt++
                }
                ProbeOutcome.BUSY_RETRY -> {
                    busyRetries++
                    if (busyRetries > MAX_BUSY_RETRIES) return
                }
                ProbeOutcome.RETRY_CASHIER, ProbeOutcome.RETRY_LOADING -> {
                    if (postCashierMode && probe.countsAsPostCashierTransition) transitionAttempts++
                    attempt++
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
        runCatching { shell.run(RootEventCommandBuilder.buildSyncWakeCommand(ownPackage), timeoutMs = 2_000L) }
    }

    private suspend fun runSingleProbe(
        session: ActiveProbeSession,
        pkg: String,
        activity: String,
        windowId: Int,
        attempt: Int,
        maxProbes: Int,
        transitionAttempts: Int,
        epoch: Long,
        recEpoch: Long,
        allowLoadingRetry: Boolean,
        qrReceiveMode: Boolean,
        postCashierMode: Boolean,
    ): ProbeResult {
        if (!captureBusy.compareAndSet(false, true)) return ProbeResult(ProbeOutcome.BUSY_RETRY, "capture_busy")
        var bitmap: Bitmap? = null
        val probeStartElapsed = SystemClock.elapsedRealtime()
        return try {
            fun stillPermitted(): Boolean =
                shouldStayActive() && isAwakeAndUnlocked() &&
                    host.settingsSnapshot().autoAllowed(pkg) &&
                    host.autoGeneration(pkg) == epoch &&
                    host.recognitionSession.generation == recEpoch

            fun stillForeground(): Boolean =
                stillPermitted() && !session.stopFurtherProbes.get() &&
                    state.currentForeground == (pkg to activity) && state.currentWindowId == windowId

            if (!stillForeground()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")
            val dismissed = withContext(Dispatchers.Main) { host.captureFeedback.dismissOverlayBeforeScreenshot() }
            if (dismissed) delay(RootShakeController.OVERLAY_SETTLE_DELAY_MS)
            if (!stillForeground()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")

            val minGap = 100L - (SystemClock.elapsedRealtime() - state.lastScreenshotAt)
            if (state.lastScreenshotAt != 0L && minGap > 0L) delay(minGap)
            if (!stillForeground()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")

            // Mark in-flight BEFORE screencap so a fast tap on 「完成」 during screencap still finishes OCR.
            val startedCapture = synchronized(lock) {
                if (!stillForeground()) false else { session.inFlightOcr.set(true); true }
            }
            if (!startedCapture) return ProbeResult(ProbeOutcome.FAILED, "stale_window")

            state.probesExecuted.incrementAndGet()
            state.lastScreenshotAt = SystemClock.elapsedRealtime()
            host.setDebugPillTemporarilyHidden(true)
            val png = try {
                shell.runBytes("screencap -p", timeoutMs = 4_000L)
            } finally {
                host.setDebugPillTemporarilyHidden(false)
            }
            if (!png.ok || !ShellRunner.isPng(png.bytes)) return ProbeResult(ProbeOutcome.FAILED, "screencap_failed")

            val fp = ShellRunner.frameFingerprint(png.bytes)
            RootCaptureProbeHelpers.reuseUnchangedFrame(session, fp, allowLoadingRetry, postCashierMode, transitionAttempts)
                ?.let { return it }

            if (!stillPermitted()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")

            bitmap = RootCaptureProbeHelpers.decodeScaledBitmap(png.bytes, 1800)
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
            val diag = visits.diagnose(page, recentReceiptTransition = recentReceipt, recentCashierTransition = postCashierMode)
            val match = diag.match ?: run {
                val nonMatch = RootCaptureProbeHelpers.classifyNonMatch(
                    session, fp, diag, rawTexts, cleanTexts, isPending, recentReceipt,
                    attempt, maxProbes, transitionAttempts, allowLoadingRetry, qrReceiveMode, postCashierMode,
                )
                recordDebugProbe(pkg, activity, attempt, nonMatch, probeDurationMs, cleanTexts, isSensitive = false)
                return nonMatch
            }

            if (!claims.observe(match) || !claims.claim(match)) {
                session.rememberFrame(fp, ProbeOutcome.ALREADY_CLAIMED, diag.reason)
                val claimed = ProbeResult(ProbeOutcome.ALREADY_CLAIMED, diag.reason, rawTexts.size, cleanTexts.size, recentReceipt)
                recordDebugProbe(pkg, activity, attempt, claimed, probeDurationMs, cleanTexts, isSensitive = false)
                return claimed
            }

            val jpeg = withContext(Dispatchers.Default) { host.ocrClient.prepareScreenshot(activeBitmap) }
            bitmap.recycle()
            bitmap = null
            if (!stillPermitted()) {
                claims.release(match)
                return ProbeResult(ProbeOutcome.FAILED, "stale_window")
            }

            val nowWall = System.currentTimeMillis()
            val allowIncome = match.direction == Direction.INCOME
            val origin = "payment_auto:$pkg"
            val identity = "payment_page:${paymentBoot()}:${match.eventIdentity}"
            val taskId = host.recognitionTasks.create(Source.OCR, origin, allowIncome, identity, nowWall)
            if (!host.recognitionTasks.markQueued(taskId, jpeg)) {
                claims.release(match)
                return ProbeResult(ProbeOutcome.FAILED, "task_queue_failed")
            }
            LocalOcrResultCache.put(taskId, ocr)

            val descriptor = QueuedTaskDescriptor(taskId, Source.OCR, origin, allowIncome, identity, nowWall, nowWall)
            if (!host.captureQueue.enqueue(descriptor)) {
                LocalOcrResultCache.remove(taskId)
                claims.release(match)
                host.recognitionTasks.markTerminal(taskId, RecognitionTaskStatus.FAILED, "识别任务较多，请稍候")
                return ProbeResult(ProbeOutcome.FAILED, "queue_full")
            }
            session.rememberFrame(fp, ProbeOutcome.CAPTURED, diag.reason)
            onCaptured(pkg, SystemClock.elapsedRealtime())
            host.diagnostics.recordEvent(
                "payment_auto", "root_capture", "enqueued",
                JSONObject().put("package", pkg).put("attempt", attempt).put("direction", match.direction.name).toString(),
            )
            host.onCaptureStateChanged()
            val capturedRes = ProbeResult(ProbeOutcome.CAPTURED, diag.reason, rawTexts.size, cleanTexts.size, recentReceipt)
            recordDebugProbe(pkg, activity, attempt, capturedRes, probeDurationMs, cleanTexts, isSensitive = false)
            capturedRes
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

    private fun handleSensitive(
        session: ActiveProbeSession,
        fp: FrameFingerprint,
        pkg: String,
        rawTexts: List<String>,
        cleanTexts: List<String>,
        reason: String,
    ): ProbeResult {
        state.privacySkipped.incrementAndGet()
        val inProgress = RootActivityPolicy.isPaymentInProgressText(rawTexts) ||
            (cleanTexts.isNotEmpty() && RootActivityPolicy.isPaymentInProgressText(cleanTexts))
        if (inProgress) visits.beginVisit(pkg)
        val outcome = if (inProgress) ProbeOutcome.RETRY_CASHIER else ProbeOutcome.PRIVACY_ABORT
        session.rememberFrame(fp, outcome, reason)
        return ProbeResult(outcome, reason, rawTexts.size, if (cleanTexts.isEmpty()) -1 else cleanTexts.size, session.sawPendingReceipt.get())
    }

    private fun recordDebugProbe(
        pkg: String,
        activity: String,
        attempt: Int,
        probe: ProbeResult,
        durationMs: Long,
        cleanLines: List<String>,
        isSensitive: Boolean,
    ) {
        val recorder = host.manualDebugRecorder ?: return
        if (!recorder.isRecording) return
        val extra = buildMap {
            put("attempt", attempt.toString())
            if (probe.rawLines >= 0) put("rawLines", probe.rawLines.toString())
            if (probe.cleanLines >= 0) put("cleanLines", probe.cleanLines.toString())
            if (probe.retryTrigger.isNotEmpty()) put("retryTrigger", probe.retryTrigger)
        }
        recorder.record(
            kind = "probe",
            pkg = pkg,
            activity = activity,
            outcome = probe.outcome.name.lowercase(),
            reason = probe.detectReason,
            durationMs = durationMs,
            extra = extra,
            rawLines = if (isSensitive) emptyList() else cleanLines,
            isSensitive = isSensitive,
        )
    }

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
            JSONObject().put("package", pkg).put("activity", activity.take(120)).put("attempt", attempt).apply {
                if (probe.detectReason.isNotEmpty()) put("detectReason", probe.detectReason)
                if (nonMatched && probe.rawLines >= 0) {
                    put("rawLines", probe.rawLines)
                    if (probe.cleanLines >= 0) put("cleanLines", probe.cleanLines)
                    put("pendingSeen", probe.pendingSeen)
                    if (signalsJson != null) put("signals", signalsJson)
                }
            }.toString(),
        )
    }

    companion object {
        private const val MAX_BUSY_RETRIES = 8

        fun decodeScaledBitmap(bytes: ByteArray, maxEdge: Int): Bitmap? =
            RootCaptureProbeHelpers.decodeScaledBitmap(bytes, maxEdge)
    }
}
