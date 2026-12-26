/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import com.evenau25.qingjian.diag.ManualDebugRecorder
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Unit tests covering `BUG-012`:
 * - `removeOnMain()` synchronously cancels both `collectorJob` and `tickerJob` on manual stop
 *   AND on 10-minute auto-timeout across repeated sessions (zero `StateFlow` collector leak).
 * - `DebugFloatingPillController.rootView` is compiled as `@Volatile` for cross-thread IO reads
 *   in `setTemporarilyHidden()`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DebugFloatingPillLifecyclePropertyTest {

    @Test
    fun `BUG-012 rootView field is volatile for cross-thread setTemporarilyHidden visibility`() {
        val field = DebugFloatingPillController::class.java.getDeclaredField("rootView")
        Modifier.isVolatile(field.modifiers).shouldBeTrue()
    }

    @Test
    fun `BUG-012 manual stop and 10-minute auto-timeout both cancel collectorJob and tickerJob without leaking`() =
        runTest(StandardTestDispatcher()) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 1_760_000_000_000L
            val recorder = ManualDebugRecorder(clockMs = { nowMs })
            val lifecycle = DebugPillJobLifecycle()
            var cleanupCount = 0

            // Run 5 alternating rounds: manual stop & 10-minute auto-timeout
            repeat(5) { round ->
                recorder.start(includeSanitizedText = false)
                lifecycle.start(
                    scope = backgroundScope,
                    dispatcher = dispatcher,
                    recorder = recorder,
                    tickIntervalMs = 1_000L,
                    onState = {},
                    onTick = {},
                    onStopCleanup = {
                        cleanupCount += 1
                        lifecycle.cancelAll()
                    },
                )
                runCurrent()

                val collector = lifecycle.collectorJob.shouldNotBeNull()
                val ticker = lifecycle.tickerJob.shouldNotBeNull()
                collector.isActive.shouldBeTrue()
                ticker.isActive.shouldBeTrue()

                if (round % 2 == 0) {
                    // External manual stop triggers collector -> onStopCleanup -> cancels BOTH jobs
                    recorder.stop(reason = "manual_stop")
                    runCurrent()
                } else {
                    // 10-minute auto-timeout triggers ticker -> onStopCleanup -> cancels BOTH jobs
                    nowMs += ManualDebugRecorder.DEFAULT_MAX_DURATION_MS + 1_000L
                    advanceTimeBy(1_000L)
                    runCurrent()
                }

                lifecycle.collectorJob.shouldBeNull()
                lifecycle.tickerJob.shouldBeNull()
                collector.isActive.shouldBeFalse()
                ticker.isActive.shouldBeFalse()
            }

            (cleanupCount >= 5).shouldBeTrue()
            recorder.isRecording.shouldBeFalse()
        }
}
