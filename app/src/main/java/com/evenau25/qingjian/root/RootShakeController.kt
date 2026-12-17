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

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.ShakeTrigger
import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.ShakeDetector
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.ocr.LocalInferenceGate
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.RecognitionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Optional accelerometer shake-capture and one-tap QS-tile capture controller for [RootCaptureService].
 * Uses `CoroutineStart.LAZY` + `job.invokeOnCompletion { captureBusy.set(false) }` so premature
 * cancellation before coroutine body entry can never deadlock `captureBusy`.
 */
internal class RootShakeController(
    private val context: Context,
    private val host: CaptureRuntimeHost,
    private val scope: CoroutineScope,
    private val captureBusy: AtomicBoolean,
    private val privacySkipped: AtomicLong,
    private val isServiceRunning: () -> Boolean,
    private val shouldStayActive: () -> Boolean,
    private val isAwakeAndUnlocked: () -> Boolean,
    private val currentForeground: () -> Pair<String, String>?,
    private val currentWindowId: () -> Int,
    private val onScreenshotAt: (Long) -> Unit,
    private val shell: ShellRunner = SuShellRunner,
) : SensorEventListener {
    private val sensors by lazy { context.getSystemService(SensorManager::class.java) }
    @Volatile private var detector = ShakeDetector()
    private var sensorThread: HandlerThread? = null
    @Volatile var sensorRegistered: Boolean = false
        private set
    @Volatile private var sensorRegisteredAt: Long = -1L
    @Volatile private var shakeJob: Job? = null

    @Synchronized
    fun updateSensor() {
        val wantShake = shouldStayActive() &&
            host.settingsSnapshot().shakeEnabled &&
            isAwakeAndUnlocked()
        if (!wantShake) {
            stopSensor()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val freshAt = host.shakeRuntime.lastFreshSampleAtMs
        val stalled = sensorRegistered && now - maxOf(sensorRegisteredAt, freshAt) >= SENSOR_STALL_THRESHOLD_MS
        if (sensorRegistered && !stalled) return
        if (stalled) {
            stopSensor()
        }
        val sensor = sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val thread = HandlerThread("qingjian-shake-sensor").also {
            it.start()
            sensorThread = it
        }
        sensorRegisteredAt = now
        sensorRegistered = sensors?.registerListener(
            this,
            sensor,
            SensorManager.SENSOR_DELAY_GAME,
            0,
            Handler(thread.looper),
        ) == true
        if (sensorRegistered) {
            host.shakeRuntime.started()
        } else {
            thread.quitSafely()
            sensorThread = null
        }
    }

    @Synchronized
    fun stopSensor() {
        if (sensorRegistered) {
            runCatching { sensors?.unregisterListener(this) }
        }
        sensorRegistered = false
        sensorRegisteredAt = -1L
        sensorThread?.quitSafely()
        sensorThread = null
        detector = ShakeDetector()
    }

    @Synchronized
    fun cancelShakeJob() {
        shakeJob?.cancel()
        shakeJob = null
    }

    fun currentSensorState(): String {
        if (!host.settingsSnapshot().shakeEnabled) return "disabled"
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (power?.isInteractive != true) return "screen_off"
        if (keyguard?.isKeyguardLocked == true) return "locked"
        if (!sensorRegistered) return if (sensorRegisteredAt < 0L) "starting" else "unavailable"
        val now = SystemClock.elapsedRealtime()
        val freshAt = host.shakeRuntime.lastFreshSampleAtMs
        if (freshAt >= sensorRegisteredAt && now - freshAt < SENSOR_STALL_THRESHOLD_MS) return "ready"
        if (sensorRegisteredAt >= 0L && now - sensorRegisteredAt >= SENSOR_STALL_THRESHOLD_MS) return "stalled"
        return "starting"
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!isServiceRunning() || !sensorRegistered) return
        val at = event.timestamp / 1_000_000L
        val received = SystemClock.elapsedRealtime()
        if (at < sensorRegisteredAt) return
        val firstFresh = host.shakeRuntime.lastFreshSampleAtMs < sensorRegisteredAt &&
            received - at in 0L..1_500L
        host.shakeRuntime.sample(at, received)
        if (firstFresh) host.onCaptureStateChanged()
        if (!isAwakeAndUnlocked()) return
        if (detector.sample(at, event.values[0], event.values[1], event.values[2], received)) {
            host.shakeRuntime.trigger(received - at)
            triggerManualCapture(originPrefix = "shake", trigger = ShakeTrigger(at, received))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** Triggers a single privacy-gated manual Pure-Root capture (shake or Quick Settings tile). */
    fun triggerManualCapture(
        originPrefix: String = "shake",
        trigger: ShakeTrigger = ShakeTrigger.now(),
    ) {
        if (originPrefix == "shake" && !trigger.freshAt(SystemClock.elapsedRealtime())) return
        if (!isAwakeAndUnlocked()) return
        val settings = host.settingsSnapshot()
        if (originPrefix == "shake" && (!shouldStayActive() || !settings.shakeEnabled)) return
        if (!host.captureQueue.hasCapacity()) {
            host.captureFeedback.showTerminalNotice("待识别账单较多，请稍候再试")
            return
        }
        val shakeEpoch = host.shakeGeneration()
        val recEpoch = host.recognitionSession.generation

        val job = launchGuardedCapture(
            scope = scope,
            captureBusy = captureBusy,
            onBusy = { host.captureFeedback.showTerminalNotice("正在获取上一张账单，请稍候") },
            onFinished = { finished ->
                synchronized(this@RootShakeController) {
                    if (shakeJob === finished) shakeJob = null
                }
            },
        ) {
            runManualCapture(originPrefix, shakeEpoch, recEpoch)
        }
        if (job != null) {
            synchronized(this) { shakeJob = job }
        }
    }

    private suspend fun runManualCapture(
        originPrefix: String,
        shakeEpoch: Long,
        recEpoch: Long,
    ) {
        var bitmap: Bitmap? = null
        try {
            fun stillAllowed(): Boolean {
                if (host.recognitionSession.generation != recEpoch) return false
                if (!isAwakeAndUnlocked()) return false
                return if (originPrefix == "shake") {
                    shouldStayActive() &&
                        host.settingsSnapshot().shakeEnabled &&
                        host.shakeGeneration() == shakeEpoch
                } else {
                    shouldStayActive()
                }
            }
            if (!stillAllowed()) return

            val target = currentForeground() ?: resolveForegroundViaDumpsys()
            val pkg = target?.first
            val activity = target?.second.orEmpty()
            if (pkg == null) {
                host.captureFeedback.showTerminalNotice("暂时无法确认账单窗口，请在账单页重试")
                return
            }
            if (!CapturePrivacy.manualPackageAllowed(pkg)) {
                host.captureFeedback.showTerminalNotice("当前页面不支持截图记账，请进入账单页重试")
                return
            }
            if (!RootActivityPolicy.allowManualShake(pkg, activity)) {
                privacySkipped.incrementAndGet()
                host.captureFeedback.showTerminalNotice("支付验证页，暂不截图")
                return
            }

            val dismissed = withContext(Dispatchers.Main) {
                host.captureFeedback.dismissOverlayBeforeScreenshot()
            }
            if (dismissed) delay(OVERLAY_SETTLE_DELAY_MS)
            if (!stillAllowed()) return

            onScreenshotAt(SystemClock.elapsedRealtime())
            val png = shell.runBytes("screencap -p", timeoutMs = 4_000L)
            if (!png.ok || !ShellRunner.isPng(png.bytes)) {
                host.captureFeedback.showTerminalNotice("Root 截图失败，请检查超级用户授权")
                return
            }
            bitmap = RootCaptureProbeRunner.decodeScaledBitmap(png.bytes, 1800)
                ?: throw RecognitionException("无法读取截图，请尝试导入截图")

            val activeBitmap = bitmap
            val ocr = LocalInferenceGate.shared.runWithWarmOcr(context) { engine ->
                if (!stillAllowed()) throw CancellationException("manual capture cancelled")
                engine.recognize(activeBitmap)
            }
            val rawTexts = ocr.lines.map { it.text }
            if (CapturePrivacy.sensitive(PaymentPage(pkg, currentWindowId(), activity, rawTexts, editable = false))) {
                privacySkipped.incrementAndGet()
                host.captureFeedback.showTerminalNotice("支付验证页，暂不截图")
                return
            }

            val jpeg = withContext(Dispatchers.Default) { host.ocrClient.prepareScreenshot(activeBitmap) }
            bitmap.recycle()
            bitmap = null
            if (!stillAllowed()) return

            val origin = "$originPrefix:$pkg"
            val nowWall = System.currentTimeMillis()
            val taskId = host.recognitionTasks.create(
                source = Source.OCR,
                origin = origin,
                allowIncome = true,
                paymentIdentity = null,
                livePaymentAtMs = null,
            )
            host.onCaptureStateChanged()
            if (!host.recognitionTasks.markQueued(taskId, jpeg)) return
            LocalOcrResultCache.put(taskId, ocr)

            val descriptor = QueuedTaskDescriptor(
                taskId = taskId,
                source = Source.OCR,
                origin = origin,
                allowIncome = true,
                paymentIdentity = null,
                livePaymentAtMs = null,
                createdAtMs = nowWall,
            )
            val enqueued = host.captureQueue.enqueue(descriptor)
            if (!enqueued) {
                LocalOcrResultCache.remove(taskId)
                host.recognitionTasks.markTerminal(taskId, RecognitionTaskStatus.FAILED, "识别任务较多，请稍候重试")
                host.captureFeedback.showTerminalNotice("识别任务较多，请稍候重试")
            }
            host.onCaptureStateChanged()
        } catch (_: CancellationException) {
            // Clean cancel.
        } catch (error: Exception) {
            val msg = (error as? RecognitionException)?.userMessage ?: "获取截图失败，请重试"
            host.captureFeedback.showTerminalNotice(msg)
        } finally {
            bitmap?.recycle()
        }
    }

    private suspend fun resolveForegroundViaDumpsys(): Pair<String, String>? {
        val res = shell.run(RootEventCommandBuilder.buildTopResumedQueryCommand(), timeoutMs = 2_000L)
        if (!res.ok) return null
        return RootEventParser.parseTopResumedFromDumpsys(res.stdout)
    }

    companion object {
        const val SENSOR_STALL_THRESHOLD_MS = 5_000L
        const val OVERLAY_SETTLE_DELAY_MS = 120L

        /**
         * Launches a lazy coroutine guarded by [captureBusy].
         * Because `invokeOnCompletion` owns releasing [captureBusy], cancelling the returned [Job]
         * (or the parent [scope]) even before its body begins can never leave [captureBusy] stuck.
         */
        internal fun launchGuardedCapture(
            scope: CoroutineScope,
            captureBusy: AtomicBoolean,
            onBusy: () -> Unit = {},
            onFinished: (Job) -> Unit = {},
            block: suspend () -> Unit,
        ): Job? {
            if (!captureBusy.compareAndSet(false, true)) {
                onBusy()
                return null
            }
            val job = scope.launch(start = CoroutineStart.LAZY) { block() }
            job.invokeOnCompletion {
                captureBusy.set(false)
                onFinished(job)
            }
            if (!job.start() && job.isCompleted) {
                captureBusy.set(false)
                onFinished(job)
            }
            return job
        }
    }
}
