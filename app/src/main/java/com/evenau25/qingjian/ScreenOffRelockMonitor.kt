/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-scoped dynamic `Intent.ACTION_SCREEN_OFF` receiver registered in [QingJianApp.onCreate],
 * completely independent of `RootCaptureService`.
 *
 * Uses `Context.RECEIVER_NOT_EXPORTED` on API 33–36 (system-protected broadcasts like
 * `ACTION_SCREEN_OFF` are always delivered to non-exported receivers while blocking third-party
 * spoofing and satisfying Android 14–16 lint/runtime rules) and avoids the API 30–32
 * `ContextCompat` custom-permission quirk on older OEM ROMs.
 */
internal class ScreenOffRelockMonitor(
    private val onScreenOff: () -> Unit,
) {
    private val registered = AtomicBoolean(false)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                onScreenOff()
            }
        }
    }

    fun isRegistered(): Boolean = registered.get()

    fun register(context: Context) {
        if (!registered.compareAndSet(false, true)) return
        val appContext = context.applicationContext ?: context
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(receiver, filter)
            }
        } catch (error: RuntimeException) {
            registered.set(false)
            throw error
        }
    }

    fun unregister(context: Context) {
        if (!registered.compareAndSet(true, false)) return
        val appContext = context.applicationContext ?: context
        runCatching { appContext.unregisterReceiver(receiver) }
    }
}
