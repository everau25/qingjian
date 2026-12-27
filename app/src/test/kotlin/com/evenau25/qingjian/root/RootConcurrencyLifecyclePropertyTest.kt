/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.RootHealthConfig
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Property-based lifecycle tests for [RootBootRestoreReceiver] covering `BUG-ROOT-09`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RootConcurrencyLifecyclePropertyTest {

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

    @Test
    fun `BUG-008a bootRestore skips su completely when device never authorized root`() = runBugProperty(
        bugId = "BUG-008a",
        testName = "bootRestoreSkipsSuWhenUnauthorized",
    ) { config ->
        checkAll(config, Arb.boolean(), Arb.boolean()) { shouldRestoreSetting, alarmThrows ->
            runTest(StandardTestDispatcher()) {
                var alarmCalls = 0
                var suCalls = 0
                val outcome = RootBootRestoreReceiver.executeRestore(
                    timeoutMs = RootBootRestoreReceiver.BOOT_RESTORE_TIMEOUT_MS,
                    shouldRestoreRoot = shouldRestoreSetting,
                    rootEverAuthorized = false,
                    rescheduleAlarms = {
                        alarmCalls += 1
                        if (alarmThrows) error("alarm failure")
                    },
                    restoreRoot = {
                        suCalls += 1
                        RootActionReport(ok = true, summary = "should not run", steps = emptyList())
                    },
                )
                alarmCalls shouldBe 1
                suCalls shouldBe 0
                outcome.alarmsRescheduled shouldBe !alarmThrows
                outcome.rootAttempted.shouldBeFalse()
                outcome.rootOk.shouldBeFalse()
                outcome.timedOut.shouldBeFalse()
            }
        }
    }

    @Test
    fun `BUG-008a watchdog bounds timeout falls back to root start and never double counts failures`() =
        runBugProperty(
            bugId = "BUG-008a",
            testName = "watchdogBoundsTimeoutFallsBackAndSingleCounts",
        ) { config ->
            val limit = RootWatchdogReceiver.WATCHDOG_TIMEOUT_MS
            val hangArb = Arb.long(0L..15_000L).withEdgecases(0L, 100L, limit - 1L, limit + 1L, 12_000L)
            checkAll(config, Arb.boolean(), Arb.boolean(), hangArb) { syncOk, fallbackOk, fallbackHangMs ->
                runTest(StandardTestDispatcher()) {
                    val notifier = object : RootHealthNotifier {
                        override fun showRecoveryAlert(reason: String) = Unit
                        override fun cancelRecoveryAlert() = Unit
                    }
                    val clock = object : ClockPort {
                        override fun nowMillis(): Long = 1_760_000_000_000L
                        override fun today(zoneId: ZoneId): LocalDate = LocalDate.of(2026, 12, 25)
                        override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
                        override fun elapsedRealtimeMs(): Long = 50_000L
                    }
                    val watchdog = RootHealthWatchdog(
                        notifier = notifier,
                        config = RootHealthConfig(failureThreshold = 5),
                        clock = clock,
                    )
                    var finishCalls = 0
                    var finishedAt = -1L
                    var fallbackCalls = 0
                    var outcome: WatchdogCheckOutcome? = null

                    val job = launch {
                        try {
                            outcome = RootWatchdogReceiver.executeCheck(
                                timeoutMs = limit,
                                awaitPreferences = {},
                                shouldRunProvider = { true },
                                onSchedulePiggyback = {},
                                onCancelPiggyback = {},
                                isServiceAlive = { false },
                                isStreamConnected = { false },
                                onRecordProcessKill = { reason -> watchdog.recordProcessKill(reason) },
                                onCheckStaleness = { watchdog.checkStaleness() },
                                syncServiceWithoutFailureCount = { syncOk },
                                fallbackStartViaRoot = {
                                    fallbackCalls += 1
                                    if (fallbackHangMs > 0L) delay(fallbackHangMs)
                                    if (fallbackOk) RootCommandResult(0, "", "")
                                    else RootCommandResult(1, "", "am failed")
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

                    // Never double-counted: single dead-service pass increments consecutiveFailures by exactly 1
                    watchdog.snapshot().consecutiveFailures shouldBe 1

                    val res = requireNotNull(outcome)
                    if (syncOk) {
                        fallbackCalls shouldBe 0
                        res.timedOut.shouldBeFalse()
                        res.revived.shouldBeTrue()
                        res.usedRootFallback.shouldBeFalse()
                    } else {
                        fallbackCalls shouldBe 1
                        if (fallbackHangMs > limit) {
                            res.timedOut.shouldBeTrue()
                            res.revived.shouldBeFalse()
                        } else if (fallbackHangMs < limit) {
                            res.timedOut.shouldBeFalse()
                            res.revived shouldBe fallbackOk
                            res.usedRootFallback shouldBe fallbackOk
                        }
                    }
                }
            }
        }

    @Test
    fun `P1-1 bootPass still launches Root guard when DB open times out while aborting when DB startup is blocked`() =
        runBugProperty(
            bugId = "P1-1",
            testName = "bootPassContinuesRootRestoreOnDbTimeoutAndAbortsWhenBlocked",
            iterations = 50,
        ) { config ->
            checkAll(config, Arb.boolean(), Arb.boolean(), Arb.boolean()) {
                shouldRestoreRoot, rootAuthorized, rootOk ->
                // 1. Slow DB open (exceeds 4s DB budget) while NOT permanently blocked -> MUST still run Root restore!
                runTest(StandardTestDispatcher()) {
                    var alarmCalls = 0
                    var rootCalls = 0
                    var prefsLoadedCalls = 0
                    val outcome = RootBootRestoreReceiver.executeBootPass(
                        timeoutMs = RootBootRestoreReceiver.BOOT_RESTORE_TIMEOUT_MS,
                        nowElapsedMs = { currentTime },
                        awaitDatabaseReady = {
                            delay(RootBootRestoreReceiver.DB_OPEN_BUDGET_MS + 1_000L)
                            true
                        },
                        isDatabaseStartupBlocked = { false },
                        awaitPreferencesLoaded = { prefsLoadedCalls += 1 },
                        shouldRestoreRootProvider = { shouldRestoreRoot },
                        rootEverAuthorized = rootAuthorized,
                        rescheduleAlarms = { alarmCalls += 1 },
                        restoreRoot = {
                            rootCalls += 1
                            RootActionReport(ok = rootOk, summary = if (rootOk) "ok" else "fail", steps = emptyList())
                        },
                    )
                    val res = requireNotNull(outcome)
                    prefsLoadedCalls shouldBe 1
                    alarmCalls shouldBe 0
                    res.dbTimedOutOpening.shouldBeTrue()
                    res.alarmsRescheduled.shouldBeFalse()
                    val expectRoot = shouldRestoreRoot && rootAuthorized
                    rootCalls shouldBe if (expectRoot) 1 else 0
                    res.rootAttempted shouldBe expectRoot
                    res.rootOk shouldBe (expectRoot && rootOk)
                    res.timedOut.shouldBeFalse()
                }

                // 2. Permanently blocked DB (e.g. DowngradeBlocked / BackupFailed) -> MUST abort without running alarms or Root!
                runTest(StandardTestDispatcher()) {
                    var alarmCalls = 0
                    var rootCalls = 0
                    val outcome = RootBootRestoreReceiver.executeBootPass(
                        timeoutMs = RootBootRestoreReceiver.BOOT_RESTORE_TIMEOUT_MS,
                        nowElapsedMs = { currentTime },
                        awaitDatabaseReady = { false },
                        isDatabaseStartupBlocked = { true },
                        awaitPreferencesLoaded = {},
                        shouldRestoreRootProvider = { true },
                        rootEverAuthorized = true,
                        rescheduleAlarms = { alarmCalls += 1 },
                        restoreRoot = {
                            rootCalls += 1
                            RootActionReport(ok = true, summary = "should not run", steps = emptyList())
                        },
                    )
                    (outcome == null).shouldBeTrue()
                    alarmCalls shouldBe 0
                    rootCalls shouldBe 0
                }
            }
        }
}
