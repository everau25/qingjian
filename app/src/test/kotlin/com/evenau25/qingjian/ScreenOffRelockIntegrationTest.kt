/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.CancellationSignal
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.root.RootCaptureService
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Robolectric integration tests for B03:
 * - Process-level [ScreenOffRelockMonitor] receives real `Intent.ACTION_SCREEN_OFF` broadcasts
 *   completely independently of `RootCaptureService` (verified with `RootCaptureService` disabled/off).
 * - Home -> screen-off -> 10s return MUST relock and invalidate in-flight PIN/BiometricPrompt auth.
 * - Foreground direct screen-off (both event orders) MUST relock.
 * - Normal screen-on background switch returning within 30s does NOT falsely relock, while >= 30s relocks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ScreenOffRelockIntegrationTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `B03 Home then ACTION_SCREEN_OFF with RootCaptureService disabled relocks on 10s return and cancels in-flight auth`(): Unit =
        runBlocking {
            RootCaptureService.running.shouldBeFalse()
            RootCaptureService.current.shouldBeNull()

            val clock = TestClock(initialElapsedMs = 100_000L)
            val enteredVerify = CompletableDeferred<Unit>()
            val releaseVerify = CompletableDeferred<Unit>()
            val repo = SimpleLockRepo(
                correctPin = "1234",
                gateVerifyPin = { enteredVerify.complete(Unit); releaseVerify.await() },
            )
            val useCase = AppLockUseCase(repo = repo, clock = clock)
            // Initial unlock before gating verifyPin.
            repo.gatingEnabled = false
            (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
            useCase.currentState().isLocked.shouldBeFalse()

            val tracker = BackgroundRelockTracker()
            val monitor = ScreenOffRelockMonitor { tracker.onScreenOff(useCase) }
            val activeSignal = CancellationSignal()
            val promptAuthGen = tracker.currentAuthGeneration()
            val cancelListener: (Long) -> Unit = { invalidatedGen ->
                if (promptAuthGen < invalidatedGen) activeSignal.cancel()
            }
            tracker.addAuthInvalidationListener(cancelListener)
            monitor.register(context)
            // Idempotent re-register must not register a duplicate receiver.
            monitor.register(context)
            monitor.isRegistered().shouldBeTrue()
            try {
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()

                // Press Home while screen is ON -> enters 30s screen-on grace.
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()

                // Start an in-flight PIN verification & capture an in-flight biometric generation.
                val preOffLockGen = useCase.currentLockGeneration()
                repo.gatingEnabled = true
                val verifyJob = async(Dispatchers.Default) {
                    useCase.verifyPin("1234", expectedLockGeneration = preOffLockGen)
                }
                withTimeout(3_000L) { enteredVerify.await() }

                // 2s later, real Android ACTION_SCREEN_OFF fires with RootCaptureService completely off.
                clock.advanceMs(2_000L)
                context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                // Immediate lockGeneration bump + BiometricPrompt signal cancelled BEFORE verifyPin finishes.
                (useCase.currentLockGeneration() > preOffLockGen).shouldBeTrue()
                tracker.lockRefreshSeq.value shouldBe 1L
                activeSignal.isCanceled.shouldBeTrue()
                shouldDeliverBiometricSuccess(
                    isCurrentSignal = false,
                    isSignalCanceled = activeSignal.isCanceled,
                    promptAuthGeneration = promptAuthGen,
                    currentAuthGeneration = tracker.currentAuthGeneration(),
                    isFinishing = false,
                    isDestroyed = false,
                ).shouldBeFalse()

                // Release gated PBKDF2 verifyPin -> must return Stale and keep session locked.
                releaseVerify.complete(Unit)
                withTimeout(3_000L) { verifyJob.await() }.shouldBeInstanceOf<PinVerifyResult.Stale>()
                useCase.unlockWithBiometric(preOffLockGen).shouldBeInstanceOf<PinVerifyResult.Stale>()
                useCase.currentState().isLocked.shouldBeTrue()

                // Returning 8s later (10s total away, < 30s grace) MUST stay locked.
                clock.advanceMs(8_000L)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeTrue()
                tracker.lockRefreshSeq.value shouldBe 1L
            } finally {
                tracker.removeAuthInvalidationListener(cancelListener)
                monitor.unregister(context)
                monitor.isRegistered().shouldBeFalse()
            }
        }

    @Test
    fun `B03 foreground direct ACTION_SCREEN_OFF relocks in both orders and preserves 30s screen-on grace`(): Unit =
        runBlocking {
            RootCaptureService.running.shouldBeFalse()
            val clock = TestClock(initialElapsedMs = 200_000L)
            val useCase = AppLockUseCase(repo = SimpleLockRepo("1234"), clock = clock)
            val tracker = BackgroundRelockTracker()
            val monitor = ScreenOffRelockMonitor { tracker.onScreenOff(useCase) }
            monitor.register(context)
            try {
                // Order 1: ACTION_SCREEN_OFF arrives BEFORE onStop(isScreenInteractive = false).
                (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = false,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeTrue()
                clock.advanceMs(5_000L)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L)
                useCase.currentState().isLocked.shouldBeTrue()

                // Order 2: onStop(isScreenInteractive = false) arrives BEFORE ACTION_SCREEN_OFF.
                (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = false,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                useCase.currentState().isLocked.shouldBeTrue()
                clock.advanceMs(5_000L)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L)
                useCase.currentState().isLocked.shouldBeTrue()

                // Normal screen-on background switch (no ACTION_SCREEN_OFF): < 30s stays unlocked, >= 30s relocks.
                (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
                val seqBeforeBg = tracker.lockRefreshSeq.value
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                // Unrelated broadcast must not trigger false relock.
                context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                clock.advanceMs(29_999L)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()
                tracker.lockRefreshSeq.value shouldBe seqBeforeBg

                // Background switch >= 30s with screen ON still relocks.
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                clock.advanceMs(BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeTrue()
                useCase.currentState().isLocked.shouldBeTrue()
                tracker.lockRefreshSeq.value shouldBe (seqBeforeBg + 1L)
            } finally {
                monitor.unregister(context)
            }
        }

    @Test
    fun `B03 QingJianApp wires ScreenOffRelockMonitor independently of RootCaptureService`() {
        val repoRoot = locateRepoRoot()
        val appSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/QingJianApp.kt")
            .readText(Charsets.UTF_8)
        appSrc shouldContain "ScreenOffRelockMonitor"
        appSrc shouldContain "screenOffRelockMonitor.register(this)"
        appSrc shouldContain "relockTracker.onLockUseCaseReady(data.appLockUseCase)"

        val monitorSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ScreenOffRelockMonitor.kt")
            .readText(Charsets.UTF_8)
        val monitorCode = monitorSrc.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        monitorCode shouldContain "Intent.ACTION_SCREEN_OFF"
        monitorCode shouldContain "Context.RECEIVER_NOT_EXPORTED"
        monitorCode shouldNotContain "RootCaptureService"
        monitorCode shouldNotContain "com.evenau25.qingjian.root"

        val trackerSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/BackgroundRelockTracker.kt")
            .readText(Charsets.UTF_8)
        val trackerCode = trackerSrc.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        trackerCode shouldNotContain "RootCaptureService"
        trackerCode shouldNotContain "com.evenau25.qingjian.root"
    }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").isFile && File(current, "app/build.gradle.kts").isFile) {
                return current
            }
            val child = File(current, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                return child
            }
            current = current.parentFile
        }
        error("Unable to locate repository root")
    }

    private class TestClock(
        initialElapsedMs: Long,
        private var wallMs: Long = 1_760_000_000_000L,
    ) : ClockPort {
        private var elapsedMs: Long = initialElapsedMs
        fun advanceMs(deltaMs: Long) {
            elapsedMs += deltaMs
            wallMs += deltaMs
        }
        override fun nowMillis(): Long = wallMs
        override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(wallMs).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId = ZoneId.of("UTC")
        override fun elapsedRealtimeMs(): Long = elapsedMs
    }

    private class SimpleLockRepo(
        private val correctPin: String,
        private val gateVerifyPin: (suspend () -> Unit)? = null,
    ) : AppLockRepositoryPort {
        var gatingEnabled: Boolean = false
        private var enabled = true
        private var failed = 0
        private var wallUntil = 0L
        private var elapsedUntil = 0L
        override suspend fun isLockEnabled(): Boolean = enabled
        override suspend fun setLockEnabled(enabled: Boolean) { this.enabled = enabled }
        override suspend fun getFailedAttempts(): Int = failed
        override suspend fun getLockoutUntilMs(): Long = wallUntil
        override suspend fun getLockoutUntilElapsedMs(): Long = elapsedUntil
        override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) {
            failed = failedAttempts
            wallUntil = lockoutUntilMs
        }
        override suspend fun saveFailureState(
            failedAttempts: Int,
            lockoutUntilMs: Long,
            lockoutUntilElapsedMs: Long,
        ) {
            failed = failedAttempts
            wallUntil = lockoutUntilMs
            elapsedUntil = lockoutUntilElapsedMs
        }
        override suspend fun resetFailures() {
            failed = 0
            wallUntil = 0L
            elapsedUntil = 0L
        }
        override suspend fun verifyPin(pin: String): Boolean {
            if (gatingEnabled) gateVerifyPin?.invoke()
            return pin == correctPin
        }
    }
}
