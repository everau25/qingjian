/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.diag.ManualDebugUiState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Draggable mini live-debug floating pill shown ONLY during an explicit user-triggered Manual Debug Session.
 * - Uses `WindowManager.LayoutParams` + `updateViewLayout` cleanly for drag positioning.
 * - Temporarily hides (`View.INVISIBLE`) during `screencap -p` so it never contaminates OCR.
 * - Auto-dismisses when the 10-minute session timer expires or user taps「停止」.
 */
class DebugFloatingPillController(
    context: Context,
    private val scope: CoroutineScope,
    private val recorder: ManualDebugRecorder,
    private val onStopRequested: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager? = appContext.getSystemService(WindowManager::class.java)

    @Volatile
    private var rootView: View? = null
    private var statusView: TextView? = null
    private var timerView: TextView? = null
    private val jobLifecycle = DebugPillJobLifecycle()

    fun showIfAllowed(): Boolean {
        val wm = windowManager ?: return false
        if (!runCatching { Settings.canDrawOverlays(appContext) }.getOrDefault(false)) return false
        mainHandler.post { showOnMain(wm) }
        return true
    }

    fun hide() {
        jobLifecycle.cancelAll()
        mainHandler.post { removeOnMain() }
    }

    /** Synchronously hides or restores the pill around `screencap -p` so OCR never sees the pill itself. */
    fun setTemporarilyHidden(hidden: Boolean) {
        if (rootView == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            return
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(250L, TimeUnit.MILLISECONDS) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOnMain(wm: WindowManager) {
        removeOnMain()
        val density = appContext.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val container = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(8), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(Color.argb(232, 18, 42, 38))
                setStroke(dp(1), Color.argb(180, 52, 199, 165))
            }
            elevation = dp(6).toFloat()
        }

        val dot = View(appContext).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(52, 211, 153))
            }
        }
        container.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) })

        val timer = TextView(appContext).apply {
            text = "00:00"
            setTextColor(Color.rgb(167, 243, 208))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        timerView = timer
        container.addView(timer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })

        val status = TextView(appContext).apply {
            text = recorder.uiState.value.liveStatus
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(175)
        }
        statusView = status
        container.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })

        val stopBtn = TextView(appContext).apply {
            text = "停止导出"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.rgb(217, 70, 60))
            }
            setOnClickListener { onStopRequested() }
        }
        container.addView(stopBtn)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(96)
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        container.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 3 || abs(dy) > 3) {
                        params.x = (initialX + dx).coerceAtLeast(0)
                        params.y = (initialY + dy).coerceAtLeast(dp(36))
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }
                else -> false
            }
        }

        val added = runCatching {
            wm.addView(container, params)
            true
        }.getOrDefault(false)
        if (!added) return

        rootView = container

        jobLifecycle.start(
            scope = scope,
            recorder = recorder,
            onState = ::renderActiveState,
            onTick = ::renderTimer,
            onStopCleanup = ::removeOnMain,
        )
    }

    private fun renderActiveState(state: ManualDebugUiState) {
        statusView?.text = "[${state.eventCount}] ${state.liveStatus}"
        renderTimer(state)
    }

    private fun renderTimer(state: ManualDebugUiState) {
        if (!state.recording || state.startedAtMs <= 0L) return
        val elapsedSec = ((System.currentTimeMillis() - state.startedAtMs).coerceAtLeast(0L) / 1_000L).toInt()
        val mm = elapsedSec / 60
        val ss = elapsedSec % 60
        timerView?.text = "%02d:%02d".format(mm, ss)
    }

    private fun removeOnMain() {
        jobLifecycle.cancelAll()
        val view = rootView ?: return
        rootView = null
        statusView = null
        timerView = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }
}

/**
 * Manages the `StateFlow` collector and 1-second auto-stop ticker for [DebugFloatingPillController].
 * Cancelling synchronously inside `removeOnMain()` covers both manual stop and 10-minute auto-timeout
 * without leaking collector coroutines.
 */
internal class DebugPillJobLifecycle {
    @Volatile
    var collectorJob: Job? = null
        private set

    @Volatile
    var tickerJob: Job? = null
        private set

    fun start(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        recorder: ManualDebugRecorder,
        tickIntervalMs: Long = 1_000L,
        onState: (ManualDebugUiState) -> Unit,
        onTick: (ManualDebugUiState) -> Unit,
        onStopCleanup: () -> Unit,
    ) {
        cancelAll()
        collectorJob = scope.launch(dispatcher) {
            recorder.uiState.collect { state ->
                if (!state.recording) {
                    onStopCleanup()
                    return@collect
                }
                onState(state)
            }
        }
        tickerJob = scope.launch(dispatcher) {
            while (isActive) {
                val stopped = recorder.checkAutoStop()
                if (stopped != null || !recorder.isRecording) {
                    onStopCleanup()
                    break
                }
                onTick(recorder.uiState.value)
                delay(tickIntervalMs)
            }
        }
    }

    fun cancelAll() {
        val collector = collectorJob
        collectorJob = null
        collector?.cancel()
        val ticker = tickerJob
        tickerJob = null
        ticker?.cancel()
    }
}
