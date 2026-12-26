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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.provider.Settings
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.RecognitionLiveUpdate
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared thread-safe telemetry, foreground tracking, and Zero-PII `recentTrace` ring buffer
 * for [RootCaptureService] and [RootCaptureProbeRunner].
 */
internal class RootCaptureState {
    val eventsReceived = AtomicLong(0L)
    val probesExecuted = AtomicLong(0L)
    val privacySkipped = AtomicLong(0L)
    val freezeDetectedCount = AtomicLong(0L)
    val maxEventLagMs = AtomicLong(0L)
    val wakePingsSent = AtomicLong(0L)
    val rawFrameHits = AtomicLong(0L)
    val pngFallbackCount = AtomicLong(0L)
    private val screencapTotalMs = AtomicLong(0L)
    private val screencapSamples = AtomicLong(0L)
    @Volatile var rawFallbackToPng: Boolean = false
        private set

    fun markRawFallbackToPng() {
        rawFallbackToPng = true
        pngFallbackCount.incrementAndGet()
    }

    fun recordScreencapTiming(raw: Boolean, durationMs: Long) {
        if (raw) rawFrameHits.incrementAndGet()
        screencapTotalMs.addAndGet(durationMs.coerceAtLeast(0L))
        screencapSamples.incrementAndGet()
    }

    val recentCashierAtByPkg = ConcurrentHashMap<String, Long>()
    val recentInitiationAtByPkg = ConcurrentHashMap<String, Long>()
    val lastCapturedAtByPkg = ConcurrentHashMap<String, Long>()

    val foregroundSeq = AtomicLong(0L)
    @Volatile var currentForeground: Pair<String, String>? = null
    @Volatile var currentWindowId: Int = 1
    @Volatile var lastResumedPair: Pair<String, String>? = null
    @Volatile var lastResumedAtElapsedMs: Long = 0L
    @Volatile var lastScreenshotAt: Long = 0L

    private val recentTrace = ArrayDeque<JSONObject>()

    fun recordTrace(
        kind: String,
        pkg: String,
        activity: String,
        outcome: String,
        attempt: Int = -1,
        detectReason: String = "",
        rawLines: Int = -1,
        cleanLines: Int = -1,
        pendingSeen: Boolean? = null,
        signals: JSONObject? = null,
    ) {
        val entry = JSONObject()
            .put("at", System.currentTimeMillis())
            .put("kind", kind)
            .put("pkg", pkg)
            .put("activity", activity.take(160))
            .put("outcome", outcome)
            .apply {
                if (attempt >= 0) put("attempt", attempt)
                if (detectReason.isNotEmpty()) put("detectReason", detectReason)
                if (rawLines >= 0) put("rawLines", rawLines)
                if (cleanLines >= 0) put("cleanLines", cleanLines)
                if (pendingSeen != null) put("pendingSeen", pendingSeen)
                if (signals != null) put("signals", signals)
            }
        synchronized(recentTrace) {
            recentTrace.addLast(entry)
            while (recentTrace.size > MAX_TRACE_ENTRIES) recentTrace.removeFirst()
        }
    }

    fun clearSessionMaps() {
        recentCashierAtByPkg.clear()
        recentInitiationAtByPkg.clear()
        lastCapturedAtByPkg.clear()
    }

    fun diagnosticsSnapshot(
        context: Context,
        running: Boolean,
        stream: RootEventStreamController?,
    ): JSONObject {
        val traceSnapshot = synchronized(recentTrace) {
            JSONArray().apply {
                for (item in recentTrace) put(JSONObject(item.toString()))
            }
        }
        return JSONObject()
            .put("running", running)
            .put("streamConnected", stream?.streamConnected == true)
            .put("activeStreamTargetCount", stream?.activeTargetCount ?: 0)
            .put("rawLinesReceived", stream?.rawLinesCount ?: 0L)
            .put("lastRawLineAgeMs", stream?.lastRawLineAgeMs ?: -1L)
            .put("eventsReceived", eventsReceived.get())
            .put("probesExecuted", probesExecuted.get())
            .put("privacySkipped", privacySkipped.get())
            .put("freezeDetectedCount", freezeDetectedCount.get())
            .put("maxEventLagMs", maxEventLagMs.get())
            .put("wakePingsSent", wakePingsSent.get())
            .put("captureMode", if (rawFallbackToPng) "png_fallback" else "raw")
            .put("rawFrameHits", rawFrameHits.get())
            .put("pngFallbackCount", pngFallbackCount.get())
            .put(
                "avgScreencapMs",
                screencapSamples.get().let { n -> if (n <= 0L) 0L else screencapTotalMs.get() / n },
            )
            .put("lastStreamError", stream?.lastStreamError.orEmpty())
            .put("foregroundPackage", currentForeground?.first.orEmpty())
            .put("foregroundActivity", currentForeground?.second.orEmpty())
            .put("overlayAllowed", runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false))
            .put("recentTrace", traceSnapshot)
    }

    companion object {
        private const val MAX_TRACE_ENTRIES = 40

        fun emptyDiagnostics(): JSONObject = JSONObject()
            .put("running", false)
            .put("streamConnected", false)
            .put("rawLinesReceived", 0L)
            .put("eventsReceived", 0L)
            .put("freezeDetectedCount", 0L)
            .put("maxEventLagMs", 0L)
            .put("wakePingsSent", 0L)
            .put("recentTrace", JSONArray())

        fun buildGuardNotification(context: Context, host: CaptureRuntimeHost?): Notification {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager != null && manager.getNotificationChannel(RootCaptureService.GUARD_CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        RootCaptureService.GUARD_CHANNEL_ID,
                        "纯 Root 识别守卫",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "青笺记纯 Root 后台守卫通知（静默）"
                        setSound(null, null)
                        enableVibration(false)
                        setShowBadge(false)
                    },
                )
            }
            val openIntent = host?.createMainActivityIntent()
                ?: CaptureRuntimeHost.defaultMainActivityIntent(context)
            val contentIntent = PendingIntent.getActivity(
                context,
                RootCaptureService.GUARD_NOTIFICATION_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val smallIcon = host?.notificationSmallIconRes ?: android.R.drawable.ic_menu_agenda
            return Notification.Builder(context, RootCaptureService.GUARD_CHANNEL_ID)
                .setSmallIcon(smallIcon)
                .setColor(RecognitionLiveUpdate.EMERALD_ACCENT_COLOR)
                .setContentTitle(RootCaptureService.GUARD_NOTIFICATION_TITLE)
                .setContentText("仅监听已选支付应用 · 100% 本地离线")
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setLocalOnly(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build()
        }
    }
}
