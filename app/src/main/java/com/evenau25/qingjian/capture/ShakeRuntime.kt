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

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.edit
import com.evenau25.qingjian.root.RootCaptureService
import org.json.JSONObject

/** Timing and system-flag telemetry for shake capture. Never stores motion vectors or bill data. */
class ShakeRuntime(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile private var lastSampleAgeMs = -1L
    @Volatile private var lastSampleAtMs = -1L
    @Volatile internal var lastFreshSampleAtMs = -1L
        private set
    @Volatile private var deliveryThread = "not_received"
    @Volatile private var lastPersistedDelayAtMs = -3_000L

    fun started() {
        preferences.edit {
            putLong("startedAt", System.currentTimeMillis())
            putString("sensorThread", "dedicated")
        }
    }

    fun sample(eventAtMs: Long, receivedAtMs: Long) {
        val age = receivedAtMs - eventAtMs
        lastSampleAgeMs = age
        lastSampleAtMs = receivedAtMs
        if (age in 0L..MAX_FRESH_AGE_MS) {
            lastFreshSampleAtMs = receivedAtMs
        }
        deliveryThread = Thread.currentThread().name
        if (age !in 0L..MAX_FRESH_AGE_MS && receivedAtMs - lastPersistedDelayAtMs >= DELAY_LOG_COOLDOWN_MS) {
            lastPersistedDelayAtMs = receivedAtMs
            preferences.edit {
                putLong("lastDelayedSampleAgeMs", age)
                putLong("lastDelayedSampleAt", System.currentTimeMillis())
            }
        }
    }

    fun trigger(ageMs: Long) {
        preferences.edit {
            putLong("lastTriggerAgeMs", ageMs)
            putLong("lastTriggerAt", System.currentTimeMillis())
        }
    }

    fun statusMessage(): String = when (RootCaptureService.sensorStatus()) {
        "ready" -> "摇一摇运行中"
        "disabled" -> "摇一摇已关闭"
        "disconnected" -> "纯 Root 识别守卫未启动"
        "screen_off", "locked" -> "解锁后恢复摇一摇"
        "starting" -> "正在启动摇动监听"
        "recovering", "stalled" -> "摇动监听恢复中，请检查后台运行设置"
        else -> "摇动监听不可用，请使用截图导入"
    }

    fun snapshot(): JSONObject {
        val power = appContext.getSystemService(PowerManager::class.java)
        val activity = appContext.getSystemService(ActivityManager::class.java)
        val status = RootCaptureService.sensorStatus()
        val sensorRegistered = RootCaptureService.isSensorRegistered()
        return JSONObject()
            .put("running", status == "ready")
            .put("sensorStatus", status)
            .put("sensorRegistered", sensorRegistered)
            .put("backgroundRestricted", activity?.isBackgroundRestricted == true)
            .put("batteryExempt", power?.isIgnoringBatteryOptimizations(appContext.packageName) == true)
            .put("powerSave", power?.isPowerSaveMode == true)
            .put("sensorThread", preferences.getString("sensorThread", "not_started"))
            .put("deliveryThread", deliveryThread)
            .put("startedAt", preferences.getLong("startedAt", 0L))
            .put("lastSampleAgeMs", lastSampleAgeMs)
            .put(
                "lastSampleReceivedAgoMs",
                if (lastSampleAtMs >= 0L) (SystemClock.elapsedRealtime() - lastSampleAtMs).coerceAtLeast(0L) else -1L,
            )
            .put("lastDelayedSampleAgeMs", preferences.getLong("lastDelayedSampleAgeMs", -1L))
            .put("lastDelayedSampleAt", preferences.getLong("lastDelayedSampleAt", 0L))
            .put("lastTriggerAgeMs", preferences.getLong("lastTriggerAgeMs", -1L))
            .put("lastTriggerAt", preferences.getLong("lastTriggerAt", 0L))
    }

    companion object {
        private const val PREFS_NAME = "shake_runtime"
        private const val MAX_FRESH_AGE_MS = 1_500L
        private const val DELAY_LOG_COOLDOWN_MS = 3_000L
    }
}

internal data class ShakeTrigger(
    val eventAtMs: Long,
    val receivedAtMs: Long,
) {
    fun freshAt(nowMs: Long): Boolean = nowMs - eventAtMs in 0L..1_500L

    companion object {
        fun now(): ShakeTrigger = SystemClock.elapsedRealtime().let { ShakeTrigger(it, it) }
    }
}
