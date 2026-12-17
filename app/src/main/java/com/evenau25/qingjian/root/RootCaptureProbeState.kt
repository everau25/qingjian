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
import com.evenau25.qingjian.core.DetectionDiagnostic
import com.evenau25.qingjian.core.DiagnosticSignals
import kotlinx.coroutines.Job
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ProbeOutcome {
    CAPTURED,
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

internal class ActiveProbeSession(
    val windowId: Int,
    val stopFurtherProbes: AtomicBoolean = AtomicBoolean(false),
    val inFlightOcr: AtomicBoolean = AtomicBoolean(false),
    val sawPendingReceipt: AtomicBoolean = AtomicBoolean(false),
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

/** Pure frame-reuse, non-match classification, bitmap decode, and Zero-PII signal encoding helpers. */
internal object RootCaptureProbeHelpers {
    private val REUSABLE_OUTCOMES = setOf(
        ProbeOutcome.RETRY_CASHIER,
        ProbeOutcome.RETRY_LOADING,
        ProbeOutcome.ALREADY_CLAIMED,
        ProbeOutcome.CAPTURED,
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
}
