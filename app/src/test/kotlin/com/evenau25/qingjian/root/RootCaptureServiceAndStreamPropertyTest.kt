/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Property-based tests covering `BUG-008b`:
 * - `startGuardForegroundOrStop` calls `stopSelf()` on `startForeground()` failure instead of
 *   swallowing the error and crashing 5s later with `ForegroundServiceDidNotStartInTimeException`.
 * - `ForegroundSyncGuard` rejects slow `dumpsys` results once a newer Activity resumed.
 * - `RootEventStreamController.isInitialTailLine` uses `-v epoch` timestamps + single `-T 1` slot
 *   so real payment/bank events arriving right after stream restart are never swallowed.
 */
class RootCaptureServiceAndStreamPropertyTest {

    @Test
    fun `BUG-008b startGuardForegroundOrStop calls stopSelf on failure and succeeds cleanly otherwise`() =
        runBugProperty(
            bugId = "BUG-008b",
            testName = "startGuardForegroundOrStopHandlesFailureCleanly",
            iterations = 40,
        ) { config ->
            val errorArb = Arb.element(
                IllegalStateException("ForegroundServiceStartNotAllowedException"),
                SecurityException("denied"),
                RuntimeException("binder failure"),
            )
            checkAll(config, Arb.boolean(), errorArb) { shouldFail, error ->
                var markedStopping = false
                var stopSelfCalls = 0
                val ok = RootCaptureServiceGuards.startGuardForegroundOrStop(
                    host = null,
                    markStoppingIntentionally = { markedStopping = true },
                    stopSelf = { stopSelfCalls += 1 },
                ) {
                    if (shouldFail) throw error
                }
                ok shouldBe !shouldFail
                markedStopping shouldBe shouldFail
                stopSelfCalls shouldBe if (shouldFail) 1 else 0
            }
        }

    @Test
    fun `BUG-008b slow dumpsys never overwrites newer foreground payment activity`() =
        runBugProperty(
            bugId = "BUG-008b",
            testName = "slowDumpsysNeverOverwritesNewerPaymentActivity",
            iterations = 60,
        ) { config ->
            val paymentActArb = Arb.element(
                PaymentApps.WECHAT to "com.tencent.mm.framework.app.UIPageFragmentActivity",
                PaymentApps.WECHAT to "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                PaymentApps.ALIPAY to "com.alipay.android.msp.ui.views.MspContainerActivity",
            )
            val staleActArb = Arb.element(
                "com.android.launcher" to "com.android.launcher.Launcher",
                PaymentApps.WECHAT to "com.tencent.mm.ui.LauncherUI",
            )
            val delayMsArb = Arb.long(1L..2_000L).withEdgecases(1L, 10L, 150L, 1_500L)

            checkAll(config, paymentActArb, staleActArb, delayMsArb, Arb.boolean()) {
                paymentPair, stalePair, resumeOffsetMs, eventArrivedDuringDumpsys ->
                val state = RootCaptureState()
                val guard = ForegroundSyncGuard(state)
                val winSeq = AtomicInteger(10)

                // Initial foreground before dumpsys starts
                val initialWin = guard.onActivityResumed(
                    pair = "com.android.settings" to "com.android.settings.Settings",
                    nowElapsedMs = 1_000L,
                    nextWindowId = winSeq::incrementAndGet,
                )
                val (querySeq, queryStartedAt) = guard.snapshotQueryToken(nowElapsedMs = 1_100L)

                if (eventArrivedDuringDumpsys) {
                    // Payment activity resumed while dumpsys was still in-flight
                    val payWin = guard.onActivityResumed(
                        pair = paymentPair,
                        nowElapsedMs = 1_100L + resumeOffsetMs,
                        nextWindowId = winSeq::incrementAndGet,
                    )
                    val applied = guard.applyDumpsysIfFresh(
                        querySeq = querySeq,
                        queryStartedAtElapsedMs = queryStartedAt,
                        top = stalePair,
                        nextWindowId = winSeq::incrementAndGet,
                    )
                    applied.shouldBeFalse()
                    state.currentForeground shouldBe paymentPair
                    state.currentWindowId shouldBe payWin
                } else {
                    // No newer activity arrived -> fresh dumpsys updates foreground cleanly
                    val applied = guard.applyDumpsysIfFresh(
                        querySeq = querySeq,
                        queryStartedAtElapsedMs = queryStartedAt,
                        top = stalePair,
                        nextWindowId = winSeq::incrementAndGet,
                    )
                    applied.shouldBeTrue()
                    state.currentForeground shouldBe stalePair
                    (state.currentWindowId > initialWin).shouldBeTrue()
                    state.lastResumedAtElapsedMs shouldBe queryStartedAt

                    // Repeating identical top is a no-op and preserves currentWindowId
                    val sameWin = state.currentWindowId
                    val (seq2, started2) = guard.snapshotQueryToken(nowElapsedMs = 1_500L)
                    guard.applyDumpsysIfFresh(seq2, started2, stalePair, winSeq::incrementAndGet).shouldBeFalse()
                    state.currentWindowId shouldBe sameWin
                }
            }
        }

    @Test
    fun `BUG-008b isInitialTailLine filters stale T1 tail and preserves immediate post-restart live events`() =
        runBugProperty(
            bugId = "BUG-008b",
            testName = "isInitialTailLinePreservesImmediateLiveEvents",
            iterations = 80,
        ) { config ->
            val baseEpoch = 1_760_000_000_000L
            val skew = RootEventStreamController.INITIAL_TAIL_CLOCK_SKEW_MS
            val liveDeltaArb = Arb.long(-skew..500L).withEdgecases(-skew, 0L, 1L, 10L, 50L, 149L, 150L, 500L)
            val staleDeltaArb = Arb.long((skew + 1L)..600_000L).withEdgecases(skew + 1L, 100L, 1_000L, 600_000L)
            val laterIndexArb = Arb.long(2L..100L).withEdgecases(2L, 3L, 10L)

            checkAll(config, liveDeltaArb, staleDeltaArb, laterIndexArb) { liveDelta, staleDelta, laterIdx ->
                // Real event right after stream start (including 0..149ms) is NEVER treated as initial tail
                RootEventStreamController.isInitialTailLine(
                    candidateEventIndex = 1L,
                    eventEpochMs = baseEpoch + liveDelta,
                    streamStartedEpochMs = baseEpoch,
                ).shouldBeFalse()

                // Historical -T 1 tail line strictly older than streamStart - skew IS treated as initial tail
                RootEventStreamController.isInitialTailLine(
                    candidateEventIndex = 1L,
                    eventEpochMs = baseEpoch - staleDelta,
                    streamStartedEpochMs = baseEpoch,
                ).shouldBeTrue()

                // Any subsequent candidate event (index >= 2) is NEVER initial tail even if clock jumped
                RootEventStreamController.isInitialTailLine(
                    candidateEventIndex = laterIdx,
                    eventEpochMs = baseEpoch - staleDelta,
                    streamStartedEpochMs = baseEpoch,
                ).shouldBeFalse()

                // Missing epoch timestamp is never silently dropped
                RootEventStreamController.isInitialTailLine(
                    candidateEventIndex = 1L,
                    eventEpochMs = null,
                    streamStartedEpochMs = baseEpoch,
                ).shouldBeFalse()
            }
        }

    @Test
    fun `BUG-008b stream controller delivers immediate post-restart payment and bank notification events`(): Unit =
        runBlocking {
            val streamStartEpochMs = 1_760_000_000_000L
            var elapsed = 10_000L
            val receivedActivities = mutableListOf<Pair<RootActivityEvent, Boolean>>()
            val receivedNotifications = mutableListOf<RootNotificationEvent>()
            val done = CompletableDeferred<Unit>()
            var active = true

            val fakeShell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(0, "", "")

                override suspend fun streamLines(
                    command: String,
                    onLine: suspend (String) -> Unit,
                ): RootCommandResult {
                    // Heartbeat arrives 5ms after start
                    elapsed += 5L
                    onLine("HB ready")
                    // Real bank notification arrives 15ms after start (formerly dropped by 150ms + <=2 heuristic!)
                    elapsed += 10L
                    onLine("1760000000.015 1000 1000 I notification_enqueue: [10123,2000,cmb.pb,7,null,0,Notification,0]")
                    // Real payment Activity arrives 25ms after start
                    elapsed += 10L
                    onLine("1760000000.025 1000 1000 I wm_set_resumed_activity: [0,com.tencent.mm/.framework.app.UIPageFragmentActivity,resumeTopActivity]")
                    active = false
                    done.complete(Unit)
                    return RootCommandResult(0, "", "")
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = RootEventStreamController(
                    ownPackage = "com.evenau25.qingjian",
                    scope = scope,
                    diagnostics = CaptureDiagnosticSink.NoOp,
                    shouldStayActive = { active },
                    desiredTargets = { setOf(PaymentApps.WECHAT) },
                    onEvent = { ev, initialSeed -> receivedActivities += (ev to initialSeed) },
                    desiredBankNotificationTargets = { setOf("cmb.pb") },
                    onNotificationEvent = { notif -> receivedNotifications += notif },
                    shell = fakeShell,
                    nowElapsedMs = { elapsed },
                    nowEpochMs = { streamStartEpochMs },
                )
                controller.ensureStarted()
                withTimeout(5_000L) { done.await() }
                controller.stop()

                receivedNotifications shouldHaveSize 1
                receivedNotifications.single().packageName shouldBe "cmb.pb"
                receivedActivities shouldHaveSize 1
                receivedActivities.single().first.packageName shouldBe PaymentApps.WECHAT
                receivedActivities.single().second.shouldBeFalse()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `BUG-008b stream controller drops genuine stale T1 notification tail even when arriving slowly`(): Unit =
        runBlocking {
            val streamStartEpochMs = 1_760_000_000_000L
            var elapsed = 10_000L
            val receivedNotifications = mutableListOf<RootNotificationEvent>()
            val done = CompletableDeferred<Unit>()
            var active = true

            val fakeShell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(0, "", "")

                override suspend fun streamLines(
                    command: String,
                    onLine: suspend (String) -> Unit,
                ): RootCommandResult {
                    // Simulate slow su startup (400ms > old 150ms heuristic!)
                    elapsed += 400L
                    onLine("HB ready")
                    // Genuine stale -T 1 buffered notification from 5 seconds BEFORE stream started
                    onLine("1759999995.000 1000 1000 I notification_enqueue: [10123,2000,cmb.pb,1,null,0,Notification,0]")
                    // Followed by a fresh real notification 500ms after stream started
                    elapsed += 100L
                    onLine("1760000000.500 1000 1000 I notification_enqueue: [10123,2000,cmb.pb,2,null,0,Notification,0]")
                    active = false
                    done.complete(Unit)
                    return RootCommandResult(0, "", "")
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = RootEventStreamController(
                    ownPackage = "com.evenau25.qingjian",
                    scope = scope,
                    diagnostics = CaptureDiagnosticSink.NoOp,
                    shouldStayActive = { active },
                    desiredTargets = { setOf(PaymentApps.WECHAT) },
                    onEvent = { _, _ -> },
                    desiredBankNotificationTargets = { setOf("cmb.pb") },
                    onNotificationEvent = { notif -> receivedNotifications += notif },
                    shell = fakeShell,
                    nowElapsedMs = { elapsed },
                    nowEpochMs = { streamStartEpochMs },
                )
                controller.ensureStarted()
                withTimeout(5_000L) { done.await() }
                controller.stop()

                receivedNotifications shouldHaveSize 1
                receivedNotifications.single().notificationId shouldBe 2
            } finally {
                scope.cancel()
            }
        }

    private enum class CreateFailureMode { FOREGROUND_FAIL, MISSING_HOST, INIT_EXCEPTION }

    @Test
    fun `REG-15 onCreate failure latches FAILED_STOPPING and blocks subsequent onStartCommand re-entry`() =
        runBugProperty(
            bugId = "REG-15",
            testName = "onCreateFailureBlocksOnStartCommandReentry",
            iterations = 60,
        ) { config ->
            val modeArb = Arb.element(CreateFailureMode.entries)
            val actionArb = Arb.element(
                RootCaptureService.ACTION_SYNC,
                RootCaptureService.ACTION_STOP,
                RootEventCommandBuilder.wakeAction("com.evenau25.qingjian"),
                null,
            )
            val reentryCountArb = Arb.int(1..5)
            checkAll(config, modeArb, actionArb, reentryCountArb, Arb.boolean()) {
                mode, reentryAction, reentryCount, fgWouldNowSucceed ->
                val guard = RootCaptureServiceLifecycleGuard()
                var fgCalls = 0
                var initCalls = 0
                var startupFailedCalls = 0
                var capturedError: Throwable? = null
                var deactivateCalls = 0

                val created = guard.runOnCreate(
                    startForeground = {
                        fgCalls += 1
                        mode != CreateFailureMode.FOREGROUND_FAIL
                    },
                    hasHost = { mode != CreateFailureMode.MISSING_HOST },
                    initializeRuntime = {
                        initCalls += 1
                        if (mode == CreateFailureMode.INIT_EXCEPTION) {
                            throw SecurityException("receiver denied")
                        }
                    },
                    onStartupFailed = { err ->
                        startupFailedCalls += 1
                        capturedError = err
                    },
                )

                created.shouldBeFalse()
                guard.state shouldBe ServiceLifecycleState.FAILED_STOPPING
                guard.isOperational().shouldBeFalse()
                guard.canEnterStartCommand().shouldBeFalse()
                startupFailedCalls shouldBe 1
                fgCalls shouldBe 1
                initCalls shouldBe if (mode == CreateFailureMode.INIT_EXCEPTION) 1 else 0
                (capturedError is SecurityException) shouldBe (mode == CreateFailureMode.INIT_EXCEPTION)

                // Absorbing failure state: neither markStoppingIntentionally nor markReady can unlock re-entry.
                guard.markStoppingIntentionally().shouldBeFalse()
                guard.markReady().shouldBeFalse()
                guard.state shouldBe ServiceLifecycleState.FAILED_STOPPING

                // Repeated onStartCommand calls on the same failed instance MUST be rejected without re-running startForeground.
                repeat(reentryCount) {
                    val decision = guard.evaluateStartCommand(
                        action = reentryAction,
                        stopAction = RootCaptureService.ACTION_STOP,
                        wakeAction = RootEventCommandBuilder.wakeAction("com.evenau25.qingjian"),
                        hasHost = true,
                        preferencesLoaded = true,
                        shouldStayActive = true,
                        startForeground = {
                            fgCalls += 1
                            fgWouldNowSucceed
                        },
                        onDeactivateAndStop = { failed ->
                            failed.shouldBeTrue()
                            deactivateCalls += 1
                        },
                    )
                    decision shouldBe StartCommandDecision.REJECTED_FAILED
                    guard.state shouldBe ServiceLifecycleState.FAILED_STOPPING
                    guard.isOperational().shouldBeFalse()
                }
                fgCalls shouldBe 1
                deactivateCalls shouldBe reentryCount

                // Destroying a failed instance MUST NOT fire a false unexpected process-kill alert.
                guard.markDestroyedAndCheckUnexpected(stoppingIntentionally = true, shouldStayActive = true).shouldBeFalse()
                guard.state shouldBe ServiceLifecycleState.DESTROYED
            }
        }

    @Test
    fun `REG-15 onStartCommand failure clears active state, blocks re-entry, and allows fresh-instance recovery`() =
        runBugProperty(
            bugId = "REG-15",
            testName = "onStartCommandFailureBlocksReentryAndAllowsFreshRecovery",
            iterations = 60,
        ) { config ->
            val actionArb = Arb.element(
                RootCaptureService.ACTION_SYNC,
                RootEventCommandBuilder.wakeAction("com.evenau25.qingjian"),
                null,
            )
            checkAll(config, Arb.boolean(), actionArb, Arb.int(1..4)) {
                failViaForeground, subsequentAction, extraCalls ->
                val guard = RootCaptureServiceLifecycleGuard()
                var fgCalls = 0
                var deactivateFailedCount = 0

                // 1. Healthy onCreate() reaches READY.
                guard.runOnCreate(
                    startForeground = { fgCalls += 1; true },
                    hasHost = { true },
                    initializeRuntime = {},
                    onStartupFailed = { error("unexpected") },
                ).shouldBeTrue()
                guard.state shouldBe ServiceLifecycleState.READY
                guard.isOperational().shouldBeTrue()

                // 2. First onStartCommand fails (either foreground promotion or missing host).
                val firstDecision = guard.evaluateStartCommand(
                    action = RootCaptureService.ACTION_SYNC,
                    stopAction = RootCaptureService.ACTION_STOP,
                    wakeAction = RootEventCommandBuilder.wakeAction("com.evenau25.qingjian"),
                    hasHost = failViaForeground,
                    preferencesLoaded = true,
                    shouldStayActive = true,
                    startForeground = {
                        fgCalls += 1
                        !failViaForeground
                    },
                    onDeactivateAndStop = { failed ->
                        failed.shouldBeTrue()
                        deactivateFailedCount += 1
                    },
                )
                firstDecision shouldBe StartCommandDecision.STOP_FAILED
                guard.state shouldBe ServiceLifecycleState.FAILED_STOPPING
                guard.isOperational().shouldBeFalse()
                deactivateFailedCount shouldBe 1
                val fgCallsAfterFirstFailure = fgCalls

                // 3. Subsequent onStartCommand calls on the same instance are strictly blocked (zero extra startForeground).
                repeat(extraCalls) {
                    val nextDecision = guard.evaluateStartCommand(
                        action = subsequentAction,
                        stopAction = RootCaptureService.ACTION_STOP,
                        wakeAction = RootEventCommandBuilder.wakeAction("com.evenau25.qingjian"),
                        hasHost = true,
                        preferencesLoaded = true,
                        shouldStayActive = true,
                        startForeground = { fgCalls += 1; true },
                        onDeactivateAndStop = { failed ->
                            failed.shouldBeTrue()
                            deactivateFailedCount += 1
                        },
                    )
                    nextDecision shouldBe StartCommandDecision.REJECTED_FAILED
                }
                fgCalls shouldBe fgCallsAfterFirstFailure
                deactivateFailedCount shouldBe 1 + extraCalls

                // 4. onDestroy after startup failure is never misreported as unexpected kill.
                guard.markDestroyedAndCheckUnexpected(stoppingIntentionally = false, shouldStayActive = true).shouldBeFalse()
                guard.state shouldBe ServiceLifecycleState.DESTROYED

                // 5. A fresh service instance created after onDestroy recovers cleanly.
                val recoveredGuard = RootCaptureServiceLifecycleGuard()
                recoveredGuard.runOnCreate(
                    startForeground = { true },
                    hasHost = { true },
                    initializeRuntime = {},
                    onStartupFailed = { error("unexpected") },
                ).shouldBeTrue()
                val recoveredDecision = recoveredGuard.evaluateStartCommand(
                    action = RootCaptureService.ACTION_SYNC,
                    stopAction = RootCaptureService.ACTION_STOP,
                    wakeAction = RootEventCommandBuilder.wakeAction("com.evenau25.qingjian"),
                    hasHost = true,
                    preferencesLoaded = true,
                    shouldStayActive = true,
                    startForeground = { true },
                    onDeactivateAndStop = { error("unexpected") },
                )
                recoveredDecision shouldBe StartCommandDecision.RUN_ACTIVE
                recoveredGuard.isOperational().shouldBeTrue()
            }
        }

    @Test
    fun `REG-15 preserves legitimate fast OFF-ON restart, cold-start pref wait, ROOT_WAKE, and BUG-008a exit`() {
        val wake = RootEventCommandBuilder.wakeAction("com.evenau25.qingjian")
        val guard = RootCaptureServiceLifecycleGuard()
        var intentionalDeactivations = 0

        guard.runOnCreate(
            startForeground = { true },
            hasHost = { true },
            initializeRuntime = {},
            onStartupFailed = { error("unexpected") },
        ).shouldBeTrue()

        // 1. Cold-start prefs still loading -> WAIT_FOR_PREFS keeps READY.
        guard.evaluateStartCommand(
            action = RootCaptureService.ACTION_SYNC,
            stopAction = RootCaptureService.ACTION_STOP,
            wakeAction = wake,
            hasHost = true,
            preferencesLoaded = false,
            shouldStayActive = false,
            startForeground = { true },
            onDeactivateAndStop = { error("unexpected") },
        ) shouldBe StartCommandDecision.WAIT_FOR_PREFS
        guard.isOperational().shouldBeTrue()

        // 2. BUG-004c ROOT_WAKE while operational -> WAKE_STREAM.
        guard.evaluateStartCommand(
            action = wake,
            stopAction = RootCaptureService.ACTION_STOP,
            wakeAction = wake,
            hasHost = true,
            preferencesLoaded = true,
            shouldStayActive = true,
            startForeground = { true },
            onDeactivateAndStop = { error("unexpected") },
        ) shouldBe StartCommandDecision.WAKE_STREAM
        guard.isOperational().shouldBeTrue()

        // 3. Intentional stop (e.g. toggle OFF or BUG-008a revocation) -> STOPPING_INTENTIONALLY.
        guard.evaluateStartCommand(
            action = RootCaptureService.ACTION_STOP,
            stopAction = RootCaptureService.ACTION_STOP,
            wakeAction = wake,
            hasHost = true,
            preferencesLoaded = true,
            shouldStayActive = false,
            startForeground = { true },
            onDeactivateAndStop = { failed ->
                failed.shouldBeFalse()
                intentionalDeactivations += 1
            },
        ) shouldBe StartCommandDecision.STOP_INTENTIONAL
        guard.state shouldBe ServiceLifecycleState.STOPPING_INTENTIONALLY
        guard.isOperational().shouldBeFalse()
        intentionalDeactivations shouldBe 1

        // 4. Legitimate fast manual restart before onDestroy on the SAME initialized instance succeeds cleanly.
        guard.evaluateStartCommand(
            action = RootCaptureService.ACTION_SYNC,
            stopAction = RootCaptureService.ACTION_STOP,
            wakeAction = wake,
            hasHost = true,
            preferencesLoaded = true,
            shouldStayActive = true,
            startForeground = { true },
            onDeactivateAndStop = { error("unexpected") },
        ) shouldBe StartCommandDecision.RUN_ACTIVE
        guard.state shouldBe ServiceLifecycleState.READY
        guard.isOperational().shouldBeTrue()

        // 4b. ACTION_SYNC while Root revoked / capture disabled (BUG-008a / REG-09) stops intentionally and re-activates cleanly when re-enabled.
        guard.evaluateStartCommand(
            action = RootCaptureService.ACTION_SYNC,
            stopAction = RootCaptureService.ACTION_STOP,
            wakeAction = wake,
            hasHost = true,
            preferencesLoaded = true,
            shouldStayActive = false,
            startForeground = { true },
            onDeactivateAndStop = { failed ->
                failed.shouldBeFalse()
                intentionalDeactivations += 1
            },
        ) shouldBe StartCommandDecision.STOP_INTENTIONAL
        guard.state shouldBe ServiceLifecycleState.STOPPING_INTENTIONALLY
        intentionalDeactivations shouldBe 2
        guard.evaluateStartCommand(
            action = RootCaptureService.ACTION_SYNC,
            stopAction = RootCaptureService.ACTION_STOP,
            wakeAction = wake,
            hasHost = true,
            preferencesLoaded = true,
            shouldStayActive = true,
            startForeground = { true },
            onDeactivateAndStop = { error("unexpected") },
        ) shouldBe StartCommandDecision.RUN_ACTIVE
        guard.isOperational().shouldBeTrue()

        // 5. Unexpected OS destroy while READY & active still reports unexpected = true.
        guard.markDestroyedAndCheckUnexpected(stoppingIntentionally = false, shouldStayActive = true).shouldBeTrue()
        guard.state shouldBe ServiceLifecycleState.DESTROYED

        // 6. Calling evaluateStartCommand after DESTROYED is strictly rejected.
        var postDestroyDeactivate = 0
        guard.evaluateStartCommand(
            action = RootCaptureService.ACTION_SYNC,
            stopAction = RootCaptureService.ACTION_STOP,
            wakeAction = wake,
            hasHost = true,
            preferencesLoaded = true,
            shouldStayActive = true,
            startForeground = { error("must not run after destroy") },
            onDeactivateAndStop = { postDestroyDeactivate += 1 },
        ) shouldBe StartCommandDecision.REJECTED_FAILED
        postDestroyDeactivate shouldBe 1
    }

    @Test
    fun `REG-15 syncService clears stale non-operational active reference instead of looping on zombie`() =
        runBugProperty(
            bugId = "REG-15",
            testName = "syncServiceClearsStaleNonOperationalInstance",
            iterations = 60,
        ) { config ->
            checkAll(config, Arb.boolean(), Arb.boolean(), Arb.boolean(), Arb.boolean()) {
                shouldRun, hasOperationalActive, rawHasStaleActive, startThrows ->
                val hasStaleActive = !hasOperationalActive && rawHasStaleActive
                val calls = mutableListOf<String>()
                val outcome = RootCaptureServiceGuards.syncService(
                    shouldRun = shouldRun,
                    hasOperationalActive = hasOperationalActive,
                    hasStaleActive = hasStaleActive,
                    stopService = { calls += "stop" },
                    refreshActive = { calls += "refresh" },
                    clearStaleActive = { calls += "clear_stale" },
                    startForegroundService = {
                        calls += "start_fgs"
                        if (startThrows) throw IllegalStateException("bg fgs blocked")
                    },
                    recordStartFailure = { calls += "record_failure" },
                )

                when {
                    !shouldRun -> {
                        outcome shouldBe SyncDispatchOutcome.STOPPED_INACTIVE
                        calls shouldBe listOf("stop")
                    }
                    hasOperationalActive -> {
                        outcome shouldBe SyncDispatchOutcome.REFRESHED_ACTIVE
                        calls shouldBe listOf("refresh")
                    }
                    else -> {
                        val expectedPrefix = if (hasStaleActive) listOf("clear_stale", "start_fgs") else listOf("start_fgs")
                        if (startThrows) {
                            outcome shouldBe SyncDispatchOutcome.START_FAILED
                            calls shouldBe expectedPrefix + "record_failure"
                        } else {
                            outcome shouldBe SyncDispatchOutcome.STARTED_FOREGROUND
                            calls shouldBe expectedPrefix
                        }
                    }
                }
            }
        }

    @Test
    fun `P1-1 stream controller stops immediately on explicit revocation and pauses after repeated su unavailable`(): Unit =
        runBlocking {
            val revocationCases = listOf(
                RootCommandResult(13, "", ""),
                RootCommandResult(126, "", ""),
                RootCommandResult(1, "", "Permission denied"),
                RootCommandResult(255, "", "request rejected by SukiSU"),
                RootCommandResult(0, "uid=2000(shell) gid=2000(shell)", ""),
            )
            for (revokedResult in revocationCases) {
                val attempts = AtomicInteger(0)
                val revokedCallbacks = AtomicInteger(0)
                val fakeShell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult = revokedResult
                    override suspend fun streamLines(
                        command: String,
                        onLine: suspend (String) -> Unit,
                    ): RootCommandResult {
                        attempts.incrementAndGet()
                        return revokedResult
                    }
                }
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    var elapsed = 10_000L
                    val controller = RootEventStreamController(
                        ownPackage = "com.evenau25.qingjian",
                        scope = scope,
                        diagnostics = CaptureDiagnosticSink.NoOp,
                        shouldStayActive = { true },
                        desiredTargets = { setOf(PaymentApps.WECHAT) },
                        onEvent = { _, _ -> },
                        onRootRevoked = { revokedCallbacks.incrementAndGet() },
                        shell = fakeShell,
                        nowElapsedMs = { elapsed.also { elapsed += 10L } },
                        nowEpochMs = { 1_760_000_000_000L },
                        initialBackoffMs = 5L,
                        maxBackoffMs = 10L,
                    )
                    controller.ensureStarted()
                    kotlinx.coroutines.delay(100L)
                    controller.stop()
                    attempts.get() shouldBe 1
                    revokedCallbacks.get() shouldBe 1
                    controller.streamConnected.shouldBeFalse()
                } finally {
                    scope.cancel()
                }
            }

            // Repeated su unavailable MUST stop after bounded attempts rather than looping forever,
            // and MUST NOT invoke onRootRevoked (never clears KEY_ROOT_EVER_AUTHORIZED).
            val unavailAttempts = AtomicInteger(0)
            val unavailRevokedCallbacks = AtomicInteger(0)
            val unavailShell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(-1, "", "su unavailable")
                override suspend fun streamLines(
                    command: String,
                    onLine: suspend (String) -> Unit,
                ): RootCommandResult {
                    unavailAttempts.incrementAndGet()
                    return RootCommandResult(-1, "", "su unavailable")
                }
            }
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                var elapsed2 = 20_000L
                val controller = RootEventStreamController(
                    ownPackage = "com.evenau25.qingjian",
                    scope = scope2,
                    diagnostics = CaptureDiagnosticSink.NoOp,
                    shouldStayActive = { true },
                    desiredTargets = { setOf(PaymentApps.WECHAT) },
                    onEvent = { _, _ -> },
                    onRootRevoked = { unavailRevokedCallbacks.incrementAndGet() },
                    shell = unavailShell,
                    nowElapsedMs = { elapsed2.also { elapsed2 += 10L } },
                    nowEpochMs = { 1_760_000_000_000L },
                    initialBackoffMs = 5L,
                    maxBackoffMs = 10L,
                )
                controller.ensureStarted()
                kotlinx.coroutines.delay(150L)
                controller.stop()
                unavailAttempts.get() shouldBe RootEventStreamController.MAX_CONSECUTIVE_SU_UNAVAILABLE
                unavailRevokedCallbacks.get() shouldBe 0
                controller.lastStreamError shouldBe RootEventStreamController.SU_UNAVAILABLE_PAUSED_ERROR
                controller.streamConnected.shouldBeFalse()
            } finally {
                scope2.cancel()
            }
        }
}
