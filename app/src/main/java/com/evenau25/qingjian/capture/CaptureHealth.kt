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
package com.evenau25.qingjian.capture

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.edit
import com.evenau25.qingjian.core.CaptureBlocker
import com.evenau25.qingjian.core.CaptureReadiness
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.root.RootCaptureService
import com.evenau25.qingjian.root.RootPrivilegeManager
import org.json.JSONObject

/**
 * Pure-Root capture readiness and last-successful-bill metadata tracker.
 * Stores strictly non-PII timestamps, blocker codes, and transaction IDs.
 */
class CaptureHealth(
    context: Context,
    private val settingsProvider: () -> CaptureSettingsSnapshot = {
        CaptureRuntimeHost.from(context)?.settingsSnapshot() ?: CaptureSettingsSnapshot()
    },
    private val rootAuthorizedProvider: () -> Boolean = {
        RootPrivilegeManager.isRootEverAuthorized(context)
    },
    private val diagnosticsProvider: () -> CaptureDiagnosticSink = {
        CaptureRuntimeHost.from(context)?.diagnostics ?: CaptureDiagnosticSink.NoOp
    },
    private val onStateChanged: () -> Unit = {
        CaptureRuntimeHost.from(context)?.onCaptureStateChanged()
    },
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var lastNoticeAt = -NOTICE_COOLDOWN_MS
    private var lastNotice = ""

    /** Records metadata for a freshly posted transaction. */
    fun recordSuccess(summary: CapturedTxSummary, origin: String): Boolean {
        if (summary.reviewState != TransactionReviewState.POSTED || summary.amountCents <= 0L) return false
        prefs.edit {
            putLong(KEY_LAST_SUCCESS_AT, System.currentTimeMillis())
            putLong(KEY_LAST_SUCCESS_ID, summary.transactionId)
            putString(KEY_LAST_SUCCESS_ORIGIN, origin.take(150))
        }
        return true
    }

    fun state(): CaptureReadiness {
        val settings = settingsProvider()
        return CaptureReadiness(
            enabled = settings.anyCaptureEnabled,
            permitted = rootAuthorizedProvider(),
            connected = RootCaptureService.current != null,
            runtimeRunning = RootCaptureService.running && RootCaptureService.isStreamConnected(),
        )
    }

    fun message(blocker: CaptureBlocker = state().blocker): String = when (blocker) {
        CaptureBlocker.PERMISSION -> "未获得 Root 授权，请在 SukiSU-Ultra 中允许「青笺记」"
        CaptureBlocker.CONNECTION -> "纯 Root 识别守卫未启动，请打开应用恢复"
        CaptureBlocker.RUNTIME -> "纯 Root 识别监听重连中，请检查后台保活设置"
        CaptureBlocker.DISABLED -> "自动识别与摇一摇均已关闭"
        CaptureBlocker.NONE -> "纯 Root 识别守卫已就绪"
    }

    fun runtimeRequested(): Boolean = settingsProvider().anyCaptureEnabled

    fun snapshot(): JSONObject {
        val current = state()
        val shakeStatus = RootCaptureService.sensorStatus()
        val shakeRuntime = CaptureRuntimeHost.from(appContext)?.shakeRuntime
        return JSONObject()
            .put("enabled", current.enabled)
            .put("ready", current.blocker == CaptureBlocker.NONE)
            .put("rootServiceRunning", RootCaptureService.running)
            .put("streamConnected", RootCaptureService.isStreamConnected())
            .put("shakeReady", shakeStatus == "ready")
            .put("shakeStatus", shakeStatus)
            .put("shakeMessage", shakeRuntime?.statusMessage().orEmpty())
            .put("blocker", current.blocker.name)
            .put("message", message(current.blocker))
            .put("permitted", current.permitted)
            .put("connected", current.connected)
            .put("runtimeRunning", current.runtimeRunning)
            .put("lastBlockedAt", prefs.getLong(KEY_LAST_BLOCKED_AT, 0L))
            .put("lastBlockedReason", prefs.getString(KEY_LAST_BLOCKED_REASON, "").orEmpty())
            .put("lastSuccessfulAt", prefs.getLong(KEY_LAST_SUCCESS_AT, 0L))
            .put("lastSuccessfulRecordId", prefs.getLong(KEY_LAST_SUCCESS_ID, 0L))
            .put("lastSuccessfulOrigin", prefs.getString(KEY_LAST_SUCCESS_ORIGIN, "").orEmpty())
    }

    @Synchronized
    fun blocked(
        showToast: Boolean = true,
        blocker: CaptureBlocker = state().blocker,
        userTriggered: Boolean = false,
    ): Boolean {
        if (blocker == CaptureBlocker.NONE || blocker == CaptureBlocker.DISABLED) return false
        val notice = message(blocker)
        prefs.edit {
            putLong(KEY_LAST_BLOCKED_AT, System.currentTimeMillis())
            putString(KEY_LAST_BLOCKED_REASON, blocker.name)
        }
        diagnosticsProvider().recordEvent(
            category = "ocr",
            stage = "readiness",
            outcome = "blocked",
            detailJson = JSONObject().put("reason", blocker.name).toString(),
        )
        onStateChanged()
        val now = SystemClock.elapsedRealtime()
        if (!userTriggered && lastNotice == blocker.name && now - lastNoticeAt < NOTICE_COOLDOWN_MS) {
            return true
        }
        lastNotice = blocker.name
        lastNoticeAt = now
        if (showToast) {
            Handler(Looper.getMainLooper()).post {
                val feedback = CaptureRuntimeHost.from(appContext)?.captureFeedback
                if (feedback != null && RootCaptureService.current != null) {
                    feedback.showTerminalNotice(notice)
                } else {
                    Toast.makeText(appContext, notice, Toast.LENGTH_SHORT).show()
                }
            }
        }
        return true
    }

    fun clearNotice() {
        lastNotice = ""
    }

    companion object {
        private const val PREFS_NAME = "capture_health"
        private const val NOTICE_COOLDOWN_MS = 10_000L
        private const val KEY_LAST_BLOCKED_AT = "lastBlockedAt"
        private const val KEY_LAST_BLOCKED_REASON = "lastBlockedReason"
        private const val KEY_LAST_SUCCESS_AT = "lastSuccessfulAt"
        private const val KEY_LAST_SUCCESS_ID = "lastSuccessfulRecordId"
        private const val KEY_LAST_SUCCESS_ORIGIN = "lastSuccessfulOrigin"
    }
}
