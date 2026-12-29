/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.content.Intent
import com.evenau25.qingjian.BackgroundRelockTracker
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.model.AppLockStorageException
import com.evenau25.qingjian.domain.model.AppLockStorageFailureKind
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.root.RootHealthWatchdog
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression unit tests for `P1-5` ([CaptureNotificationActionReceiver]):
 * - Undo terminal notices are dispatched exclusively via `host.captureFeedback.showTerminalNotice`
 *   (once per undo attempt) and NEVER directly via `host.liveUpdate.showNotice`.
 * - Eliminates duplicate undo notifications and respects `FeedbackStyle.OVERLAY_ONLY`.
 * - Propagates `CancellationException` cleanly without swallowing it.
 */
class NotificationUndoDedupeTest {

    private class RecordingFeedback(
        private val onTerminalNotice: (String) -> Unit = {},
    ) : CaptureFeedbackPort {
        val terminalNotices = CopyOnWriteArrayList<String>()

        override fun showLoading(taskId: Long, message: String) = Unit

        override fun showPendingOverlay(
            taskId: Long,
            candidate: PendingCaptureCandidate,
            countdownSec: Int,
            onCommit: (CaptureUserOverrides?) -> Unit,
            onDismiss: () -> Unit,
            onHandoffToFullEdit: () -> Unit,
        ) = Unit

        override fun showSavedFeedback(saved: CaptureIngestResult.Saved) = Unit

        override fun showTerminalNotice(message: String) {
            terminalNotices += message
            onTerminalNotice(message)
        }

        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    private class StubUndoLedgerPort(
        private val onUndo: suspend (Long, String) -> Boolean,
    ) : CaptureLedgerPort {
        val undoCalls = CopyOnWriteArrayList<Pair<Long, String>>()

        override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
        override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
        override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null

        override suspend fun prepareCandidate(
            capture: Capture,
            bill: ParsedBill,
            eventKey: String?,
            requireReview: Boolean,
        ): CapturePrepOutcome = error("Unexpected prepareCandidate")

        override suspend fun commitCandidate(
            candidate: PendingCaptureCandidate,
            overrides: CaptureUserOverrides?,
        ): CaptureIngestResult = error("Unexpected commitCandidate")

        override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit

        override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean {
            undoCalls += transactionId to expectedUid
            return onUndo(transactionId, expectedUid)
        }
    }

    private class SpyUndoRuntimeHost(
        override val captureLedger: CaptureLedgerPort,
        override val captureFeedback: CaptureFeedbackPort,
        private val onEvaluateUndoAccess: suspend () -> NotificationUndoAccess = { NotificationUndoAccess.ALLOWED },
    ) : CaptureRuntimeHost {
        val liveUpdateAccessCount = AtomicInteger(0)
        val stateChangedCount = AtomicInteger(0)

        override suspend fun evaluateNotificationUndoAccess(): NotificationUndoAccess = onEvaluateUndoAccess()

        override val applicationScope: CoroutineScope
            get() = error("Unexpected applicationScope access")
        override val recognitionTasks: RecognitionTaskPort
            get() = error("Unexpected recognitionTasks access")
        override val ocrClient: OcrClient
            get() = error("Unexpected ocrClient access")
        override val captureQueue: PaymentRecognitionQueue
            get() = error("Unexpected captureQueue access")
        override val rootHealthWatchdog: RootHealthWatchdog
            get() = error("Unexpected rootHealthWatchdog access")
        override val liveUpdate: RecognitionLiveUpdate
            get() {
                liveUpdateAccessCount.incrementAndGet()
                throw AssertionError("Undo must not call host.liveUpdate directly")
            }
        override val alarmRescheduler: AlarmRescheduleCallback
            get() = error("Unexpected alarmRescheduler access")
        override val diagnostics: CaptureDiagnosticSink
            get() = error("Unexpected diagnostics access")
        override val taskRecovery: Deferred<Unit>
            get() = error("Unexpected taskRecovery access")

        override fun settingsSnapshot(): CaptureSettingsSnapshot = error("Unexpected settingsSnapshot")
        override fun createMainActivityIntent(): Intent = error("Unexpected createMainActivityIntent")
        override fun createEditTransactionIntent(transactionId: Long): Intent = error("Unexpected createEditTransactionIntent")
        override fun createRootCenterIntent(): Intent = error("Unexpected createRootCenterIntent")

        override fun onCaptureStateChanged() {
            stateChangedCount.incrementAndGet()
        }
    }

    @Test
    fun `P1-5 undo success dispatches notice once through captureFeedback without touching liveUpdate`() = runTest {
        val ledger = StubUndoLedgerPort { _, _ -> true }
        val feedback = RecordingFeedback()
        val host = SpyUndoRuntimeHost(ledger, feedback)

        val undone = CaptureNotificationActionReceiver.executeUndo(
            host = host,
            txId = 42L,
            txUid = "tx-42",
        )

        undone.shouldBeTrue()
        ledger.undoCalls shouldContainExactly listOf(42L to "tx-42")
        feedback.terminalNotices shouldContainExactly listOf(CaptureNotificationActionReceiver.MSG_UNDO_SUCCESS)
        host.liveUpdateAccessCount.get() shouldBe 0
        host.stateChangedCount.get() shouldBe 1
    }

    @Test
    fun `P1-5 undo unavailable and timeout dispatch notice once without state refresh or liveUpdate`() = runTest {
        // Case 1: transaction already deleted / mismatched UID -> returns false
        val unavailableFeedback = RecordingFeedback()
        val unavailableHost = SpyUndoRuntimeHost(
            captureLedger = StubUndoLedgerPort { _, _ -> false },
            captureFeedback = unavailableFeedback,
        )
        CaptureNotificationActionReceiver.executeUndo(
            host = unavailableHost,
            txId = 7L,
            txUid = "tx-missing",
        ).shouldBeFalse()
        unavailableFeedback.terminalNotices shouldContainExactly listOf(
            CaptureNotificationActionReceiver.MSG_UNDO_UNAVAILABLE,
        )
        unavailableHost.liveUpdateAccessCount.get() shouldBe 0
        unavailableHost.stateChangedCount.get() shouldBe 0

        // Case 2: undo exceeds timeoutMs -> treated as unavailable without double notice
        val timeoutFeedback = RecordingFeedback()
        val timeoutHost = SpyUndoRuntimeHost(
            captureLedger = StubUndoLedgerPort { _, _ ->
                delay(2_000L)
                true
            },
            captureFeedback = timeoutFeedback,
        )
        CaptureNotificationActionReceiver.executeUndo(
            host = timeoutHost,
            txId = 8L,
            txUid = "tx-slow",
            timeoutMs = 200L,
        ).shouldBeFalse()
        timeoutFeedback.terminalNotices shouldContainExactly listOf(
            CaptureNotificationActionReceiver.MSG_UNDO_UNAVAILABLE,
        )
        timeoutHost.liveUpdateAccessCount.get() shouldBe 0
        timeoutHost.stateChangedCount.get() shouldBe 0
    }

    @Test
    fun `P1-5 undo non-cancellation exception dispatches failure notice once and propagates cancellation`() = runTest {
        val errorFeedback = RecordingFeedback()
        val errorHost = SpyUndoRuntimeHost(
            captureLedger = StubUndoLedgerPort { _, _ -> throw IllegalStateException("db busy") },
            captureFeedback = errorFeedback,
        )
        CaptureNotificationActionReceiver.executeUndo(
            host = errorHost,
            txId = 9L,
            txUid = "tx-err",
        ).shouldBeFalse()
        errorFeedback.terminalNotices shouldContainExactly listOf(
            CaptureNotificationActionReceiver.MSG_UNDO_FAILED,
        )
        errorHost.liveUpdateAccessCount.get() shouldBe 0
        errorHost.stateChangedCount.get() shouldBe 0

        val cancelFeedback = RecordingFeedback()
        val cancelHost = SpyUndoRuntimeHost(
            captureLedger = StubUndoLedgerPort { _, _ -> throw CancellationException("cancelled") },
            captureFeedback = cancelFeedback,
        )
        shouldThrow<CancellationException> {
            CaptureNotificationActionReceiver.executeUndo(
                host = cancelHost,
                txId = 10L,
                txUid = "tx-cancel",
            )
        }
        cancelFeedback.terminalNotices.shouldBeEmpty()
        cancelHost.liveUpdateAccessCount.get() shouldBe 0
        cancelHost.stateChangedCount.get() shouldBe 0
    }

    @Test
    fun `P1-5 undo respects FeedbackStyle routing with zero duplicate live notices and silence in OVERLAY_ONLY`() = runTest {
        for (style in FeedbackStyle.entries) {
            val liveNotices = mutableListOf<String>()
            var liveCancelCount = 0
            val feedback = RecordingFeedback { msg ->
                // Mirrors OverlayFeedbackController.showTerminalNotice routing policy.
                if (style != FeedbackStyle.OVERLAY_ONLY) {
                    liveNotices += msg
                } else {
                    liveCancelCount++
                }
            }
            val host = SpyUndoRuntimeHost(
                captureLedger = StubUndoLedgerPort { _, _ -> true },
                captureFeedback = feedback,
            )

            CaptureNotificationActionReceiver.executeUndo(host, txId = 100L, txUid = "tx-100").shouldBeTrue()
            host.liveUpdateAccessCount.get() shouldBe 0
            feedback.terminalNotices shouldContainExactly listOf(CaptureNotificationActionReceiver.MSG_UNDO_SUCCESS)

            if (style == FeedbackStyle.OVERLAY_ONLY) {
                liveNotices.shouldBeEmpty()
                liveCancelCount shouldBe 1
            } else {
                liveNotices shouldContainExactly listOf(CaptureNotificationActionReceiver.MSG_UNDO_SUCCESS)
                liveCancelCount shouldBe 0
            }
        }

        // Source-level regression guard: receiver must never invoke liveUpdate.showNotice directly.
        val receiverFile = File(
            locateRepoRoot(),
            "app/src/main/java/com/evenau25/qingjian/capture/CaptureNotificationActionReceiver.kt",
        )
        require(receiverFile.isFile) { "Missing receiver at ${receiverFile.absolutePath}" }
        val source = receiverFile.readText(Charsets.UTF_8)
        source shouldNotContain "liveUpdate.showNotice"
        source shouldNotContain "host.liveUpdate"
        source shouldContain "host.captureFeedback.showTerminalNotice"
    }

    @Test
    fun `B04 B2b receiver blocks undo fail-closed on LOCKED, CONFIG_ERROR, timeout, and error without touching liveUpdate`() =
        runTest {
            // 1. LOCKED -> refuses undo, zero ledger calls, single feedback notice.
            val lockedLedger = StubUndoLedgerPort { _, _ -> true }
            val lockedFeedback = RecordingFeedback()
            val lockedHost = SpyUndoRuntimeHost(lockedLedger, lockedFeedback) { NotificationUndoAccess.LOCKED }
            CaptureNotificationActionReceiver.executeUndo(lockedHost, 42L, "tx-42").shouldBeFalse()
            lockedLedger.undoCalls.shouldBeEmpty()
            lockedFeedback.terminalNotices shouldContainExactly listOf(CaptureNotificationActionReceiver.MSG_UNDO_LOCKED)
            lockedHost.liveUpdateAccessCount.get() shouldBe 0
            lockedHost.stateChangedCount.get() shouldBe 0

            // 2. B02 CONFIG_ERROR -> refuses undo fail-closed, zero ledger calls, single config-error notice.
            val errCfgLedger = StubUndoLedgerPort { _, _ -> true }
            val errCfgFeedback = RecordingFeedback()
            val errCfgHost = SpyUndoRuntimeHost(errCfgLedger, errCfgFeedback) { NotificationUndoAccess.CONFIG_ERROR }
            CaptureNotificationActionReceiver.executeUndo(errCfgHost, 43L, "tx-43").shouldBeFalse()
            errCfgLedger.undoCalls.shouldBeEmpty()
            errCfgFeedback.terminalNotices shouldContainExactly listOf(
                CaptureNotificationActionReceiver.MSG_UNDO_CONFIG_ERROR,
            )
            errCfgHost.liveUpdateAccessCount.get() shouldBe 0
            errCfgHost.stateChangedCount.get() shouldBe 0

            // 3. Access check timeout -> treated as unavailable without invoking undoTransaction.
            val timeoutLedger = StubUndoLedgerPort { _, _ -> true }
            val timeoutFeedback = RecordingFeedback()
            val timeoutHost = SpyUndoRuntimeHost(timeoutLedger, timeoutFeedback) {
                delay(2_000L)
                NotificationUndoAccess.ALLOWED
            }
            CaptureNotificationActionReceiver.executeUndo(timeoutHost, 44L, "tx-44", timeoutMs = 150L).shouldBeFalse()
            timeoutLedger.undoCalls.shouldBeEmpty()
            timeoutFeedback.terminalNotices shouldContainExactly listOf(
                CaptureNotificationActionReceiver.MSG_UNDO_UNAVAILABLE,
            )

            // 4. Non-cancellation exception during access check -> fails closed; CancellationException propagates.
            val failLedger = StubUndoLedgerPort { _, _ -> true }
            val failFeedback = RecordingFeedback()
            val failHost = SpyUndoRuntimeHost(failLedger, failFeedback) { throw IllegalStateException("lock read boom") }
            CaptureNotificationActionReceiver.executeUndo(failHost, 45L, "tx-45").shouldBeFalse()
            failLedger.undoCalls.shouldBeEmpty()
            failFeedback.terminalNotices shouldContainExactly listOf(CaptureNotificationActionReceiver.MSG_UNDO_FAILED)

            val cancelLedger = StubUndoLedgerPort { _, _ -> true }
            val cancelFeedback = RecordingFeedback()
            val cancelHost = SpyUndoRuntimeHost(cancelLedger, cancelFeedback) { throw CancellationException("cancelled") }
            shouldThrow<CancellationException> {
                CaptureNotificationActionReceiver.executeUndo(cancelHost, 46L, "tx-46")
            }
            cancelLedger.undoCalls.shouldBeEmpty()
            cancelFeedback.terminalNotices.shouldBeEmpty()
        }

    @Test
    fun `B04 B2b pure policy matrix enforces fail-closed visibility and access across unloaded prefs, B02 storageFailure, and B03 relock`() =
        runTest {
            val bools = listOf(false, true)
            for (prefsLoaded in bools) {
                for (lockEnabled in bools) {
                    for (hasLockUseCase in bools) {
                        for (sessionUnlocked in bools) {
                            for (bgRelockPending in bools) {
                                for (observedStorageFailure in bools) {
                                    val expected = prefsLoaded &&
                                        !observedStorageFailure &&
                                        (!lockEnabled || (hasLockUseCase && sessionUnlocked && !bgRelockPending))
                                    shouldIncludeNotificationUndoAction(
                                        preferencesLoaded = prefsLoaded,
                                        lockEnabled = lockEnabled,
                                        hasLockUseCase = hasLockUseCase,
                                        sessionUnlocked = sessionUnlocked,
                                        backgroundRelockPending = bgRelockPending,
                                        hasObservedStorageFailure = observedStorageFailure,
                                    ) shouldBe expected
                                }
                            }
                        }
                    }
                }
            }

            // resolveNotificationUndoAccess matrix (null, IO_ERROR, CORRUPTED, locked, unlocked, disabled).
            resolveNotificationUndoAccess(null, lockSettingEnabled = true) shouldBe NotificationUndoAccess.LOCKED
            resolveNotificationUndoAccess(null, lockSettingEnabled = false) shouldBe NotificationUndoAccess.ALLOWED
            for (kind in AppLockStorageFailureKind.entries) {
                val errState = AppLockState(true, true, 0, 0L, 0L, storageFailure = kind)
                resolveNotificationUndoAccess(errState, lockSettingEnabled = false) shouldBe NotificationUndoAccess.CONFIG_ERROR
                resolveNotificationUndoAccess(errState, lockSettingEnabled = true) shouldBe NotificationUndoAccess.CONFIG_ERROR
            }
            resolveNotificationUndoAccess(AppLockState(true, true, 0, 0L, 0L), lockSettingEnabled = true) shouldBe
                NotificationUndoAccess.LOCKED
            resolveNotificationUndoAccess(AppLockState(true, false, 0, 0L, 0L), lockSettingEnabled = true) shouldBe
                NotificationUndoAccess.ALLOWED
            resolveNotificationUndoAccess(AppLockState(false, false, 0, 0L, 0L), lockSettingEnabled = false) shouldBe
                NotificationUndoAccess.ALLOWED

            // Real AppLockUseCase B02 storageFailure tracking (IO_ERROR & CORRUPTED) + recovery clear.
            var injectedFailure: AppLockStorageFailureKind? = AppLockStorageFailureKind.IO_ERROR
            val clock = object : ClockPort {
                var elapsedMs: Long = 100_000L
                override fun nowMillis(): Long = 1_785_000_000_000L + elapsedMs
                override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(nowMillis()).atZone(zoneId).toLocalDate()
                override fun zoneId(): ZoneId = ZoneId.of("UTC")
                override fun elapsedRealtimeMs(): Long = elapsedMs
            }
            val dynamicRepo = object : AppLockRepositoryPort {
                override suspend fun isLockEnabled(): Boolean {
                    injectedFailure?.let { throw AppLockStorageException(it, "simulated $it") }
                    return true
                }
                override suspend fun getFailedAttempts(): Int = 0
                override suspend fun getLockoutUntilMs(): Long = 0L
                override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) = Unit
                override suspend fun resetFailures() = Unit
                override suspend fun verifyPin(pin: String): Boolean = pin == "1234"
            }
            val lockUseCase = AppLockUseCase(repo = dynamicRepo, clock = clock)

            for (kind in listOf(AppLockStorageFailureKind.IO_ERROR, AppLockStorageFailureKind.CORRUPTED)) {
                injectedFailure = kind
                val st = lockUseCase.currentState()
                st.storageFailure shouldBe kind
                lockUseCase.hasObservedStorageFailure().shouldBeTrue()
                resolveNotificationUndoAccess(st, lockSettingEnabled = false) shouldBe NotificationUndoAccess.CONFIG_ERROR
            }

            // Once storage recovers and PIN unlocks, storage failure flag clears and 30s background expiry still gates undo.
            injectedFailure = null
            (lockUseCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
            lockUseCase.hasObservedStorageFailure().shouldBeFalse()
            lockUseCase.isSessionUnlockedSnapshot().shouldBeTrue()

            val tracker = BackgroundRelockTracker()
            tracker.onActivityStart(clock.elapsedRealtimeMs(), lockUseCase, instanceId = 1L)
            tracker.onActivityStop(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                isChangingConfigurations = false,
                isBiometricPromptActive = false,
                isScreenInteractive = true,
                isFinishing = false,
                lockUseCase = lockUseCase,
                instanceId = 1L,
            )
            clock.elapsedMs += BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS - 1L
            tracker.isBackgroundRelockPending(clock.elapsedRealtimeMs()).shouldBeFalse()
            tracker.enforceRelockIfBackgroundExpired(clock.elapsedRealtimeMs(), lockUseCase).shouldBeFalse()
            lockUseCase.isSessionUnlockedSnapshot().shouldBeTrue()

            clock.elapsedMs += 1L
            tracker.isBackgroundRelockPending(clock.elapsedRealtimeMs()).shouldBeTrue()
            tracker.enforceRelockIfBackgroundExpired(clock.elapsedRealtimeMs(), lockUseCase).shouldBeTrue()
            lockUseCase.isSessionUnlockedSnapshot().shouldBeFalse()
            resolveNotificationUndoAccess(lockUseCase.currentState(), lockSettingEnabled = true) shouldBe
                NotificationUndoAccess.LOCKED

            // Cold-start pendingScreenOffRelock with null lockUseCase fails closed & relocks once ready.
            (lockUseCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
            val coldTracker = BackgroundRelockTracker()
            coldTracker.onScreenOff(lockUseCase = null).shouldBeFalse()
            coldTracker.isBackgroundRelockPending(clock.elapsedRealtimeMs()).shouldBeTrue()
            coldTracker.enforceRelockIfBackgroundExpired(clock.elapsedRealtimeMs(), lockUseCase).shouldBeTrue()
            lockUseCase.isSessionUnlockedSnapshot().shouldBeFalse()
        }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (isRepoRoot(current)) return current
            val child = File(current, "qingjian")
            if (isRepoRoot(child)) return child
            current = current.parentFile
        }
        error("Unable to locate QingJian repository root from user.dir=${System.getProperty("user.dir")}")
    }

    private fun isRepoRoot(dir: File): Boolean =
        File(dir, "settings.gradle.kts").isFile &&
            File(dir, "LICENSE").isFile &&
            File(dir, "app/build.gradle.kts").isFile
}
