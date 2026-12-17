/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Property-based concurrency and lifecycle tests covering `BUG-ROOT-09`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RootConcurrencyLifecyclePropertyTest {

    private enum class ShakeOp {
        TRIGGER_OK,
        TRIGGER_SUSPEND_OK,
        TRIGGER_THROW,
        TRIGGER_CANCEL_SELF,
        TRIGGER_PRE_DISPATCH_CANCEL,
        CANCEL_CURRENT,
        RUN_CURRENT,
        ADVANCE_IDLE,
    }

    @Test
    fun launchGuardedCaptureNeverDeadlocksCaptureBusy() = runBugProperty(
        bugId = "BUG-ROOT-09",
        testName = "launchGuardedCaptureNeverDeadlocksCaptureBusy",
    ) { config ->
        val opsArb = Arb.list(Arb.element(ShakeOp.entries), 1..30).withEdgecases(
            listOf(ShakeOp.TRIGGER_PRE_DISPATCH_CANCEL),
            listOf(ShakeOp.TRIGGER_THROW, ShakeOp.ADVANCE_IDLE),
            listOf(ShakeOp.TRIGGER_SUSPEND_OK, ShakeOp.CANCEL_CURRENT, ShakeOp.TRIGGER_OK),
            listOf(ShakeOp.TRIGGER_CANCEL_SELF, ShakeOp.TRIGGER_OK),
        )
        checkAll(config, opsArb) { ops ->
            val dispatcher = StandardTestDispatcher()
            val swallowed = AtomicInteger(0)
            val handler = CoroutineExceptionHandler { _, _ -> swallowed.incrementAndGet() }
            val supervisor = SupervisorJob()
            val scope = CoroutineScope(dispatcher + supervisor + handler)
            val captureBusy = AtomicBoolean(false)
            val activeBodies = AtomicInteger(0)
            val peakBodies = AtomicInteger(0)
            var currentJob: Job? = null

            for (op in ops) {
                when (op) {
                    ShakeOp.TRIGGER_OK -> {
                        val launched = RootShakeController.launchGuardedCapture(scope, captureBusy) {
                            val now = activeBodies.incrementAndGet()
                            peakBodies.accumulateAndGet(now, ::maxOf)
                            try {
                                Unit
                            } finally {
                                activeBodies.decrementAndGet()
                            }
                        }
                        if (launched != null) currentJob = launched
                    }

                    ShakeOp.TRIGGER_SUSPEND_OK -> {
                        val launched = RootShakeController.launchGuardedCapture(scope, captureBusy) {
                            val now = activeBodies.incrementAndGet()
                            peakBodies.accumulateAndGet(now, ::maxOf)
                            try {
                                delay(50L)
                                yield()
                            } finally {
                                activeBodies.decrementAndGet()
                            }
                        }
                        if (launched != null) currentJob = launched
                    }

                    ShakeOp.TRIGGER_THROW -> {
                        val launched = RootShakeController.launchGuardedCapture(scope, captureBusy) {
                            val now = activeBodies.incrementAndGet()
                            peakBodies.accumulateAndGet(now, ::maxOf)
                            try {
                                yield()
                                error("synthetic failure")
                            } finally {
                                activeBodies.decrementAndGet()
                            }
                        }
                        if (launched != null) currentJob = launched
                    }

                    ShakeOp.TRIGGER_CANCEL_SELF -> {
                        val launched = RootShakeController.launchGuardedCapture(scope, captureBusy) {
                            throw CancellationException("synthetic self cancel")
                        }
                        if (launched != null) currentJob = launched
                    }

                    ShakeOp.TRIGGER_PRE_DISPATCH_CANCEL -> {
                        // Cancel immediately before StandardTestDispatcher dispatches the coroutine body
                        val launched = RootShakeController.launchGuardedCapture(scope, captureBusy) {
                            error("body must never run after pre-dispatch cancel")
                        }
                        launched?.cancel()
                        if (launched != null) currentJob = launched
                    }

                    ShakeOp.CANCEL_CURRENT -> {
                        currentJob?.cancel()
                    }

                    ShakeOp.RUN_CURRENT -> {
                        dispatcher.scheduler.runCurrent()
                    }

                    ShakeOp.ADVANCE_IDLE -> {
                        dispatcher.scheduler.advanceUntilIdle()
                    }
                }
            }

            dispatcher.scheduler.advanceUntilIdle()
            captureBusy.get().shouldBeFalse()
            activeBodies.get() shouldBe 0
            (peakBodies.get() <= 1).shouldBeTrue()
            scope.cancel()
        }
    }

    @Test
    fun launchGuardedCaptureOnAlreadyCancelledScopeReleasesCaptureBusy() = runBugProperty(
        bugId = "BUG-ROOT-09",
        testName = "launchGuardedCaptureOnAlreadyCancelledScopeReleasesCaptureBusy",
    ) { config ->
        checkAll(config, Arb.int(1..5)) { attempts ->
            val dispatcher = StandardTestDispatcher()
            val scope = TestScope(dispatcher)
            scope.cancel()
            val captureBusy = AtomicBoolean(false)
            repeat(attempts) {
                RootShakeController.launchGuardedCapture(scope, captureBusy) {
                    Unit
                }
                captureBusy.get().shouldBeFalse()
            }
        }
    }

    @Test
    fun bootRestoreCompletesAndCallsFinishWithin8500MsVirtualTime() = runBugProperty(
        bugId = "BUG-ROOT-09",
        testName = "bootRestoreCompletesAndCallsFinishWithin8500MsVirtualTime",
    ) { config ->
        val limit = RootBootRestoreReceiver.BOOT_RESTORE_TIMEOUT_MS
        val delayArb = Arb.long(0L..30_000L).withEdgecases(
            0L,
            100L,
            limit - 1L,
            limit,
            limit + 1L,
            10_000L,
            30_000L,
        )
        checkAll(config, Arb.boolean(), delayArb, delayArb, Arb.boolean()) {
            shouldRestoreRoot, alarmHangMs, suHangMs, alarmThrows ->
            runTest(StandardTestDispatcher()) {
                var finishedAt = -1L
                var finishCalls = 0
                var outcome: BootRestoreOutcome? = null

                val job = launch {
                    try {
                        outcome = RootBootRestoreReceiver.executeRestore(
                            timeoutMs = limit,
                            shouldRestoreRoot = shouldRestoreRoot,
                            rescheduleAlarms = {
                                if (alarmHangMs > 0L) delay(alarmHangMs)
                                if (alarmThrows) error("synthetic alarm error")
                            },
                            restoreRoot = {
                                if (suHangMs > 0L) delay(suHangMs)
                                RootActionReport(ok = true, summary = "ok", steps = emptyList())
                            },
                        )
                    } finally {
                        finishCalls += 1
                        finishedAt = currentTime
                    }
                }

                runCurrent()
                advanceTimeBy(limit)
                advanceUntilIdle()
                job.isCompleted.shouldBeTrue()
                finishCalls shouldBe 1
                finishedAt shouldBeLessThanOrEqual limit

                val result = requireNotNull(outcome)
                val expectedWorkMs = alarmHangMs + if (shouldRestoreRoot) suHangMs else 0L
                val expectedTimeout = expectedWorkMs > limit
                if (expectedTimeout) {
                    result.timedOut.shouldBeTrue()
                } else if (expectedWorkMs < limit) {
                    result.timedOut.shouldBeFalse()
                    result.alarmsRescheduled shouldBe !alarmThrows
                    result.rootAttempted shouldBe shouldRestoreRoot
                    result.rootOk shouldBe shouldRestoreRoot
                }
            }
        }
    }
}
