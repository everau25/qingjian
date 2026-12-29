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

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.core.DetectionDiagnostic
import com.evenau25.qingjian.core.DiagnosticSignals
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.PaymentMatch
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.util.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ProbeOutcome {
    CAPTURED,
    SETTLE_PENDING,
    ALREADY_CLAIMED,
    PRIVACY_ABORT,
    NOT_PAYMENT,
    BUSY_RETRY,
    RETRY_CASHIER,
    RETRY_LOADING,
    FAILED,
}

internal data class ProbeResult(
    val outcome: ProbeOutcome,
    val detectReason: String = "",
    val rawLines: Int = -1,
    val cleanLines: Int = -1,
    val pendingSeen: Boolean = false,
    val signals: DiagnosticSignals? = null,
    val retryTrigger: String = "",
    val countsAsPostCashierTransition: Boolean = false,
)

internal data class ProbeLoopSpec(
    val pkg: String,
    val activity: String,
    val windowId: Int,
    val maxProbes: Int,
    val retryDelayMs: Long,
    val epoch: Long,
    val qrReceiveMode: Boolean,
    val postCashierMode: Boolean,
)

internal class ActiveProbeSession(
    val windowId: Int,
    val stopFurtherProbes: AtomicBoolean = AtomicBoolean(false),
    val discardPendingOnCancel: AtomicBoolean = AtomicBoolean(false),
    val inFlightOcr: AtomicBoolean = AtomicBoolean(false),
    val sawPendingReceipt: AtomicBoolean = AtomicBoolean(false),
    val sawActivePaymentFlow: AtomicBoolean = AtomicBoolean(false),
) {
    @Volatile var loopJob: Job? = null
    @Volatile var keepAwakeJob: Job? = null
    @Volatile var lastFrameFingerprint: FrameFingerprint? = null
    @Volatile var lastFrameOutcome: ProbeOutcome? = null
    @Volatile var lastFrameReason: String = ""

    fun rememberFrame(fingerprint: FrameFingerprint, outcome: ProbeOutcome, reason: String = "") {
        lastFrameFingerprint = fingerprint
        lastFrameOutcome = outcome
        lastFrameReason = reason
    }
}

internal sealed class CapturedFrame {
    abstract val fingerprint: FrameFingerprint
    abstract fun decodeBitmap(maxEdge: Int): Bitmap?

    class Raw(
        private val bytes: ByteArray,
        private val header: RawFrameHeader,
        override val fingerprint: FrameFingerprint,
    ) : CapturedFrame() {
        override fun decodeBitmap(maxEdge: Int): Bitmap? =
            RawFrameDecoder.decodeBitmap(bytes, header, maxEdge)
    }

    class Png(
        private val bytes: ByteArray,
        override val fingerprint: FrameFingerprint,
    ) : CapturedFrame() {
        override fun decodeBitmap(maxEdge: Int): Bitmap? =
            RootCaptureProbeHelpers.decodeScaledBitmap(bytes, maxEdge)
    }
}

/** Pure frame-reuse, non-match classification, bitmap decode, and Zero-PII signal encoding helpers. */
internal object RootCaptureProbeHelpers {
    private const val RAW_SCREENCAP_TIMEOUT_MS = 3_500L
    private const val PNG_SCREENCAP_TIMEOUT_MS = 4_000L

    @Volatile
    private var lastRawFrameSizeHint: Int = 0

    /**
     * Acquires a token-scoped 3-state temporary hide lease around `screencap` (R08): skips capture
     * on `HIDE_FAILED` while always releasing the lease in `finally`.
     */
    suspend fun captureScreenFrameWithOverlaysHidden(
        host: CaptureRuntimeHost,
        shell: ShellRunner,
        state: RootCaptureState,
        overlaySettleDelayMs: Long,
        capture: suspend () -> CapturedFrame? = { captureScreenFrame(shell, state) },
    ): CapturedFrame? = (
        captureScreenFrameAttemptWithOverlaysHidden(host, shell, state, overlaySettleDelayMs, capture)
            as? ScreenCaptureAttempt.Captured
        )?.frame

    /**
     * Captures the display strictly in RAM, preferring zero-PNG raw `screencap` (saving 250–500ms
     * of CPU zlib encode+decode) and falling back permanently to `screencap -p` if an OEM device
     * outputs an unexpected pixel format or header layout.
     */
    suspend fun captureScreenFrame(shell: ShellRunner, state: RootCaptureState): CapturedFrame? {
        if (!state.rawFallbackToPng) {
            val started = android.os.SystemClock.elapsedRealtime()
            val rawRes = shell.runBytes(
                command = "screencap",
                timeoutMs = RAW_SCREENCAP_TIMEOUT_MS,
                maxBytes = RawFrameDecoder.MAX_RAW_FRAME_BYTES,
                initialCapacityBytes = lastRawFrameSizeHint,
            )
            val elapsed = (android.os.SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
            if (rawRes.ok && rawRes.bytes.isNotEmpty()) {
                val header = RawFrameDecoder.parseHeader(rawRes.bytes)
                if (header != null) {
                    lastRawFrameSizeHint = rawRes.bytes.size
                    state.recordScreencapTiming(raw = true, durationMs = elapsed)
                    val fp = RawFrameDecoder.strideFingerprint(rawRes.bytes, header)
                    return CapturedFrame.Raw(rawRes.bytes, header, fp)
                }
                // OEM returned non-RGBA_8888 or custom header: permanently fall back to PNG for this service run.
                state.markRawFallbackToPng()
            } else if (rawRes.truncated) {
                state.markRawFallbackToPng()
            } else {
                return null
            }
        }
        val started = android.os.SystemClock.elapsedRealtime()
        val pngRes = shell.runBytes("screencap -p", timeoutMs = PNG_SCREENCAP_TIMEOUT_MS)
        val elapsed = (android.os.SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
        if (!pngRes.ok || !ShellRunner.isPng(pngRes.bytes)) return null
        state.recordScreencapTiming(raw = false, durationMs = elapsed)
        return CapturedFrame.Png(pngRes.bytes, ShellRunner.frameFingerprint(pngRes.bytes))
    }

    private val REUSABLE_OUTCOMES = setOf(
        ProbeOutcome.RETRY_CASHIER,
        ProbeOutcome.RETRY_LOADING,
        ProbeOutcome.ALREADY_CLAIMED,
        ProbeOutcome.CAPTURED,
        ProbeOutcome.SETTLE_PENDING,
    )

    fun reuseUnchangedFrame(
        session: ActiveProbeSession,
        fingerprint: FrameFingerprint,
        allowLoadingRetry: Boolean,
        postCashierMode: Boolean,
        transitionAttempts: Int,
    ): ProbeResult? {
        val prev = session.lastFrameOutcome ?: return null
        if (fingerprint != session.lastFrameFingerprint) return null
        if (prev !in REUSABLE_OUTCOMES) return null
        val prevAmountWait = RootActivityPolicy.isPostCashierAmountWaitReason(session.lastFrameReason)
        val reused = when {
            prev == ProbeOutcome.CAPTURED -> ProbeOutcome.ALREADY_CLAIMED
            prev == ProbeOutcome.RETRY_LOADING && !allowLoadingRetry -> ProbeOutcome.NOT_PAYMENT
            prev == ProbeOutcome.RETRY_CASHIER && postCashierMode && !prevAmountWait &&
                transitionAttempts >= RootActivityPolicy.POST_CASHIER_TRANSITION_MAX_ATTEMPT -> ProbeOutcome.NOT_PAYMENT
            else -> prev
        }
        return ProbeResult(
            outcome = reused,
            detectReason = "frame_unchanged",
            pendingSeen = session.sawPendingReceipt.get(),
            countsAsPostCashierTransition = postCashierMode && !prevAmountWait && reused == ProbeOutcome.RETRY_CASHIER,
        )
    }

    fun classifyNonMatch(
        session: ActiveProbeSession,
        fingerprint: FrameFingerprint,
        diag: DetectionDiagnostic,
        rawTexts: List<String>,
        cleanTexts: List<String>,
        isPendingReceipt: Boolean,
        recentReceipt: Boolean,
        attempt: Int,
        maxProbes: Int,
        transitionAttempts: Int,
        allowLoadingRetry: Boolean,
        qrReceiveMode: Boolean,
        postCashierMode: Boolean,
    ): ProbeResult {
        val isTransition = RootActivityPolicy.isPostCashierTransitionReason(diag.reason)
        val isAmountWait = RootActivityPolicy.isPostCashierAmountWaitReason(diag.reason)
        val transitionExhausted = postCashierMode && !isAmountWait &&
            transitionAttempts >= RootActivityPolicy.POST_CASHIER_TRANSITION_MAX_ATTEMPT
        val amountWaitPending = postCashierMode && isAmountWait && attempt < maxProbes - 1
        val transitionPending = postCashierMode && isTransition &&
            transitionAttempts < RootActivityPolicy.POST_CASHIER_TRANSITION_MAX_ATTEMPT
        val inProgress = RootActivityPolicy.isPaymentInProgressText(rawTexts) ||
            RootActivityPolicy.isPaymentInProgressText(cleanTexts)
        val qrWait = qrReceiveMode &&
            (RootActivityPolicy.isQrReceiveWaitText(rawTexts) || RootActivityPolicy.isQrReceiveWaitText(cleanTexts))
        val (outcome, trigger) = when {
            transitionExhausted -> ProbeOutcome.NOT_PAYMENT to "none"
            amountWaitPending -> ProbeOutcome.RETRY_CASHIER to "post_cashier_amount_wait"
            isPendingReceipt -> ProbeOutcome.RETRY_CASHIER to "pending_receipt"
            inProgress -> ProbeOutcome.RETRY_CASHIER to "in_progress"
            transitionPending -> ProbeOutcome.RETRY_CASHIER to "post_cashier_wait"
            qrWait -> ProbeOutcome.RETRY_CASHIER to "qr_wait"
            allowLoadingRetry && cleanTexts.size <= 3 -> ProbeOutcome.RETRY_LOADING to "loading"
            else -> ProbeOutcome.NOT_PAYMENT to "none"
        }
        session.rememberFrame(fingerprint, outcome, diag.reason)
        return ProbeResult(
            outcome = outcome,
            detectReason = diag.reason,
            rawLines = rawTexts.size,
            cleanLines = cleanTexts.size,
            pendingSeen = recentReceipt,
            signals = diag.signals,
            retryTrigger = trigger,
            countsAsPostCashierTransition = postCashierMode && !isAmountWait && outcome == ProbeOutcome.RETRY_CASHIER,
        )
    }

    /** Two-pass `inJustDecodeBounds` + `inSampleSize` decode before scaling to [maxEdge]. */
    fun decodeScaledBitmap(bytes: ByteArray, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth < 1 || bounds.outHeight < 1) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = ShellRunner.computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val longest = maxOf(decoded.width, decoded.height)
        if (longest <= maxEdge || decoded.width < 1 || decoded.height < 1) return decoded
        val scaledW = maxOf(1, decoded.width * maxEdge / longest)
        val scaledH = maxOf(1, decoded.height * maxEdge / longest)
        val scaled = decoded.scale(scaledW, scaledH)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    fun encodeSignals(
        signals: DiagnosticSignals?,
        postCashier: Boolean,
        retryTrigger: String,
    ): JSONObject? {
        if (signals == null && !postCashier && retryTrigger.isEmpty()) return null
        return JSONObject().apply {
            put("postCashier", postCashier)
            if (retryTrigger.isNotEmpty()) put("retryTrigger", retryTrigger)
            if (signals != null) {
                put("statusKind", signals.statusKind)
                put("hasFlashCue", signals.hasFlashCue)
                put("hasArrowLine", signals.hasArrowLine)
                put("hasActualAmountLabel", signals.hasActualAmountLabel)
                put("actualAmountCount", signals.actualAmountCount)
                put("candidateAmountCount", signals.candidateAmountCount)
                put("hasCompletionControl", signals.hasCompletionControl)
                put("hasOrderTime", signals.hasOrderTime)
                put("hasTxId", signals.hasTxId)
                put("hasBannerCrossCheck", signals.hasBannerCrossCheck)
                put("topLineKind", signals.topLineKind)
            }
        }
    }

    suspend fun handoffClaimedMatch(
        releaseClaim: () -> Unit, prepareJpeg: suspend () -> ByteArray, stillPermitted: () -> Boolean,
        createTask: suspend () -> Long, markQueued: suspend (Long, ByteArray) -> Boolean,
        putOcrCache: (Long) -> Unit, removeOcrCache: (Long) -> Unit, enqueueTask: (Long) -> Boolean,
        markTerminal: suspend (Long, RecognitionTaskStatus, String) -> Unit,
        awaitTaskRecovery: suspend () -> Boolean = { true },
    ): ProbeResult? {
        var taskId: Long? = null; var enqueued = false
        suspend fun failOrphan(id: Long, status: RecognitionTaskStatus, msg: String) {
            removeOcrCache(id); withContext(NonCancellable) { runSuspendCatching { markTerminal(id, status, msg) } }
        }
        try {
            val jpeg = prepareJpeg()
            if (!awaitTaskRecovery()) return ProbeResult(ProbeOutcome.FAILED, "recovery_cancelled")
            if (!stillPermitted()) return ProbeResult(ProbeOutcome.FAILED, "stale_window")
            val id = createTask(); taskId = id
            putOcrCache(id)
            if (!markQueued(id, jpeg)) { failOrphan(id, RecognitionTaskStatus.FAILED, "识别任务入队失败"); return ProbeResult(ProbeOutcome.FAILED, "task_queue_failed") }
            if (!enqueueTask(id)) { failOrphan(id, RecognitionTaskStatus.FAILED, "识别任务较多，请稍候"); return ProbeResult(ProbeOutcome.FAILED, "queue_full") }
            enqueued = true; return null
        } catch (e: CancellationException) {
            taskId?.let { failOrphan(it, RecognitionTaskStatus.CANCELLED, "识别已取消，未新增账单") }; throw e
        } catch (e: Exception) {
            taskId?.let { failOrphan(it, RecognitionTaskStatus.FAILED, "识别入队异常，请重新补录") }; throw e
        } finally { if (!enqueued) releaseClaim() }
    }

    fun recordDebugProbeEvent(
        recorder: com.evenau25.qingjian.diag.ManualDebugRecorder?, pkg: String, activity: String, attempt: Int,
        probe: ProbeResult, durationMs: Long, cleanLines: List<String>, isSensitive: Boolean,
    ) {
        if (recorder == null || !recorder.isRecording) return
        val extra = buildMap {
            put("attempt", attempt.toString())
            if (probe.rawLines >= 0) put("rawLines", probe.rawLines.toString())
            if (probe.cleanLines >= 0) put("cleanLines", probe.cleanLines.toString())
            if (probe.retryTrigger.isNotEmpty()) put("retryTrigger", probe.retryTrigger)
        }
        recorder.record("probe", pkg, activity, probe.outcome.name.lowercase(), probe.detectReason, durationMs, extra, if (isSensitive) emptyList() else cleanLines, isSensitive)
    }

    fun buildProbeDiagJson(pkg: String, activity: String, attempt: Int, probe: ProbeResult, nonMatched: Boolean, signalsJson: JSONObject?): String =
        JSONObject().put("package", pkg).put("activity", activity.take(120)).put("attempt", attempt).apply {
            if (probe.detectReason.isNotEmpty()) put("detectReason", probe.detectReason)
            if (nonMatched && probe.rawLines >= 0) {
                put("rawLines", probe.rawLines)
                if (probe.cleanLines >= 0) put("cleanLines", probe.cleanLines)
                put("pendingSeen", probe.pendingSeen)
                if (signalsJson != null) put("signals", signalsJson)
            }
        }.toString()
}

internal data class PendingNfcCandidate<T>(
    val match: PaymentMatch,
    val diagReason: String,
    val rawLines: Int,
    val cleanLines: Int,
    val recentReceipt: Boolean,
    val cleanTexts: List<String>,
    val probeDurationMs: Long,
    val attempt: Int,
    val payload: T,
)

internal sealed class NfcSettleDecision<out T> {
    data object WaitMore : NfcSettleDecision<Nothing>()
    data class Flush<T>(val candidate: PendingNfcCandidate<T>) : NfcSettleDecision<T>()
    data object Discard : NfcSettleDecision<Nothing>()
}

/**
 * Pure single-shot settle buffer for Alipay ephemeral NFC (`NResPageActivity`):
 * holds the initial pre-discount capture for 1–2 bounded checks (~450ms each) so instant-discount
 * animations settle before enqueueing, while guaranteeing zero missed bills on fast exit / screen-off
 * and strict zero-ghost-booking on privacy abort or hard service cancellation.
 */
internal class NfcSettleBuffer<T>(
    private val maxChecks: Int = RootActivityPolicy.EPHEMERAL_NFC_MAX_SETTLE_CHECKS,
) {
    private var pending: PendingNfcCandidate<T>? = null
    private var checksAfterFirst: Int = 0

    @get:Synchronized
    val hasPending: Boolean
        get() = pending != null

    @Synchronized
    fun onMatch(candidate: PendingNfcCandidate<T>): NfcSettleDecision<T> {
        if (candidate.match.direction != Direction.EXPENSE) {
            pending = null
            checksAfterFirst = 0
            return NfcSettleDecision.Flush(candidate)
        }
        val prev = pending
        if (prev == null) {
            pending = candidate
            checksAfterFirst = 0
            return NfcSettleDecision.WaitMore
        }
        checksAfterFirst++
        val prevCents = prev.match.amountCents
        val newCents = candidate.match.amountCents
        val sameAmount = (prevCents != null && newCents != null && prevCents == newCents) ||
            candidate.match.eventIdentity == prev.match.eventIdentity
        if (sameAmount || checksAfterFirst >= maxChecks) {
            pending = null
            checksAfterFirst = 0
            return NfcSettleDecision.Flush(candidate)
        }
        pending = candidate
        return NfcSettleDecision.WaitMore
    }

    @Synchronized
    fun onFrameUnchanged(): NfcSettleDecision<T>? {
        val current = pending ?: return null
        pending = null
        checksAfterFirst = 0
        return NfcSettleDecision.Flush(current)
    }

    @Synchronized
    fun onNonMatch(outcome: ProbeOutcome): NfcSettleDecision<T>? {
        val current = pending ?: return null
        return when (outcome) {
            ProbeOutcome.PRIVACY_ABORT -> {
                pending = null
                checksAfterFirst = 0
                NfcSettleDecision.Discard
            }
            ProbeOutcome.BUSY_RETRY -> NfcSettleDecision.WaitMore
            else -> {
                pending = null
                checksAfterFirst = 0
                NfcSettleDecision.Flush(current)
            }
        }
    }

    @Synchronized
    fun onLoopExit(discardRequested: Boolean): PendingNfcCandidate<T>? {
        val current = pending
        pending = null
        checksAfterFirst = 0
        return if (discardRequested) null else current
    }
}

internal class ProbeSessionTracker {
    private val lock = Any()
    @Volatile var activeProbe: ActiveProbeSession? = null; private set
    private val inFlightFinishingJobs = LinkedHashSet<Job>()
    fun setActive(session: ActiveProbeSession) = synchronized(lock) { activeProbe = session }
    fun hasActiveLoop(): Boolean = activeProbe?.loopJob?.isActive == true
    fun inFlightCount(): Int = synchronized(lock) { inFlightFinishingJobs.size }
    fun onLoopFinished(job: Job?) { if (job != null) synchronized(lock) { inFlightFinishingJobs.remove(job) } }
    fun markInFlightIfAllowed(session: ActiveProbeSession, check: () -> Boolean): Boolean =
        synchronized(lock) { if (activeProbe !== session || !check()) false else { session.inFlightOcr.set(true); true } }
    fun stopGracefully() = synchronized(lock) {
        val s = activeProbe ?: return@synchronized
        s.stopFurtherProbes.set(true); s.keepAwakeJob?.cancel()
        if (s.inFlightOcr.get()) s.loopJob?.let { inFlightFinishingJobs.add(it) } else s.loopJob?.cancel()
        activeProbe = null
    }
    fun cancelPreservingPendingNfc() = cancelInternal(discardPending = false)
    fun cancelAll() { cancelInternal(discardPending = true) }
    fun cancelActiveProbeImmediately() = cancelAll()

    suspend fun cancelAndDrain(drainTimeoutMs: Long = 3_000L) {
        val toJoin = cancelInternal(discardPending = true)
        if (toJoin.isEmpty()) return
        withTimeoutOrNull(drainTimeoutMs) { toJoin.forEach { it.join() } }
    }

    private fun cancelInternal(discardPending: Boolean): List<Job> {
        val toCancel = ArrayList<Job>()
        synchronized(lock) {
            activeProbe?.let { s ->
                s.stopFurtherProbes.set(true)
                if (discardPending) s.discardPendingOnCancel.set(true)
                s.keepAwakeJob?.cancel()
                s.loopJob?.let(toCancel::add)
            }
            activeProbe = null
            toCancel.addAll(inFlightFinishingJobs)
            inFlightFinishingJobs.clear()
        }
        toCancel.forEach { it.cancel() }
        return toCancel
    }
}
