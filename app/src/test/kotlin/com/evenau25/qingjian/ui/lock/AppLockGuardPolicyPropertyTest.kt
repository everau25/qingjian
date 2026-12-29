/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.lock

import android.hardware.biometrics.BiometricManager
import com.evenau25.qingjian.BackgroundRelockTracker
import com.evenau25.qingjian.MainActivity
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.resolveAllowedBiometricAuthenticators
import com.evenau25.qingjian.shouldDeliverBiometricSuccess
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.model.AppLockStorageFailureKind
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.mine.SecurityReauthActionPlan
import com.evenau25.qingjian.ui.mine.SecurityReauthMode
import com.evenau25.qingjian.ui.mine.SecuritySensitiveAction
import com.evenau25.qingjian.ui.mine.canEnableLockDirectly
import com.evenau25.qingjian.ui.mine.persistSecurityChangeInScope
import com.evenau25.qingjian.ui.mine.planSecuritySensitiveAction
import com.evenau25.qingjian.ui.mine.resolveEffectiveSecurityAction
import com.evenau25.qingjian.ui.mine.resolvePinRowAction
import com.evenau25.qingjian.ui.mine.resolveSecurityReauthMode
import com.evenau25.qingjian.ui.mine.shouldDisableLockOnClearPin
import com.evenau25.qingjian.ui.nav.AppLockUiGate
import com.evenau25.qingjian.ui.nav.resolveAppLockUiGate
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.enum
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Property-based tests for `BUG-007a`:
 * - Cold-start `lockState == null` and pending hot-relock states ALWAYS resolve to [AppLockUiGate.LOADING_MASK],
 *   preventing early `NavHost` leak, early `pendingDeepLink` consumption, and `AddTransactionSheet` bypass.
 * - [BackgroundRelockTracker] ignores configuration changes and active biometric prompts, relocks
 *   immediately on screen-off, and enforces exact 30s monotonic grace on normal backgrounding.
 */
class AppLockGuardPolicyPropertyTest {

    @Test
    fun `BUG-007a lock gate blocks NavHost, deep links, and AddTransactionSheet whenever loading or locked`() = runBugProperty(
        bugId = "BUG-007a",
        testName = "app_lock_ui_gate_blocks_leak_and_bypass",
    ) { config ->
        checkAll(config, Arb.boolean(), Arb.boolean(), Arb.boolean(), Arb.boolean()) { enabled, locked, relockPending, settingEnabled ->
            // Cold-start null lockState MUST always show LOADING_MASK when AppLockUseCase exists.
            resolveAppLockUiGate(
                lockState = null,
                hasLockUseCase = true,
                relockPending = relockPending,
                lockSettingEnabled = settingEnabled,
            ) shouldBe AppLockUiGate.LOADING_MASK

            val state = AppLockState(
                isEnabled = enabled,
                isLocked = locked,
                failedAttempts = 0,
                lockoutUntilMs = 0L,
                remainingLockoutMs = 0L,
            )
            val gate = resolveAppLockUiGate(
                lockState = state,
                hasLockUseCase = true,
                relockPending = relockPending,
                lockSettingEnabled = settingEnabled,
            )

            when {
                relockPending && (enabled || settingEnabled) -> gate shouldBe AppLockUiGate.LOADING_MASK
                enabled && locked -> gate shouldBe AppLockUiGate.LOCKED
                else -> gate shouldBe AppLockUiGate.UNLOCKED
            }
            // Neither LOADING_MASK nor LOCKED may allow deep-link / AddTransactionSheet bypass.
            if (enabled && locked) {
                (gate != AppLockUiGate.UNLOCKED).shouldBeTrue()
            }
        }
    }

    @Test
    fun `BUG-007a background relock tracker enforces 30s grace, immediate screen-off relock, and config or biometric exemptions`() = runBugProperty(
        bugId = "BUG-007a",
        testName = "background_relock_grace_and_exemptions",
    ) { config ->
        val grace = BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS
        val awayArb = Arb.long(-1_000L..120_000L).withEdgecases(-1L, 0L, 1_000L, grace - 1L, grace, grace + 1L)

        checkAll(
            config,
            Arb.long(10_000L..1_000_000L),
            awayArb,
            Arb.boolean(),
            Arb.boolean(),
            Arb.boolean(),
        ) { stopAt, awayMs, changingConfig, bioActive, screenInteractive ->
            val tracker = BackgroundRelockTracker(gracePeriodMs = grace)
            tracker.onStop(
                elapsedRealtimeMs = stopAt,
                isChangingConfigurations = changingConfig,
                isBiometricPromptActive = bioActive,
                isScreenInteractive = screenInteractive,
            )
            val shouldRelock = tracker.consumeShouldRelockOnStart(stopAt + awayMs)
            val expected = when {
                changingConfig || bioActive -> false
                !screenInteractive -> true
                else -> awayMs >= grace || awayMs < 0L
            }
            shouldRelock shouldBe expected

            // Consuming resets tracker cleanly so a redundant onStart never relocks again.
            tracker.consumeShouldRelockOnStart(stopAt + awayMs + grace * 2L).shouldBeFalse()
        }
    }

    @Test
    fun `BUG-007b keypad disables while verifying or locked out and error sequence always resets PIN dots`() = runBugProperty(
        bugId = "BUG-007b",
        testName = "pin_keypad_lock_and_error_seq_dot_reset",
    ) { config ->
        checkAll(config, Arb.boolean(), Arb.boolean(), Arb.long(0L..100L)) { lockedOut, isVerifying, seq ->
            isPinKeypadEnabled(lockedOut = lockedOut, isVerifying = isVerifying) shouldBe (!lockedOut && !isVerifying)

            // Every incremented errorSeq triggers dot reset even if errorText string is identical.
            if (seq > 0L) {
                shouldResetPinDots(errorSeq = seq, lastHandledSeq = seq - 1L, isLockedOut = false).shouldBeTrue()
            }
            // Same already-handled errorSeq does not clear while not locked out, but lockout ALWAYS clears.
            shouldResetPinDots(errorSeq = seq, lastHandledSeq = seq, isLockedOut = false).shouldBeFalse()
            shouldResetPinDots(errorSeq = seq, lastHandledSeq = seq, isLockedOut = true).shouldBeTrue()
        }
    }

    @Test
    fun `BUG-007c sensitive security actions require secondary verification and live biometric check prevents lockout`() = runBugProperty(
        bugId = "BUG-007c",
        testName = "security_reauth_and_live_biometric_lockout_guard",
    ) { config ->
        checkAll(config, Arb.enum<SecuritySensitiveAction>(), Arb.boolean(), Arb.boolean(), Arb.boolean()) {
            action, lockEnabled, hasPin, liveBio ->
            val mode = resolveSecurityReauthMode(action, lockEnabled, hasPin, liveBio)
            when (action) {
                SecuritySensitiveAction.DISABLE_LOCK -> {
                    if (!lockEnabled) {
                        mode shouldBe SecurityReauthMode.NONE
                    } else if (hasPin && liveBio) {
                        mode shouldBe SecurityReauthMode.PIN_OR_BIOMETRIC
                    } else if (hasPin) {
                        mode shouldBe SecurityReauthMode.PIN_ONLY
                    } else if (liveBio) {
                        mode shouldBe SecurityReauthMode.BIOMETRIC_ONLY
                    } else {
                        mode shouldBe SecurityReauthMode.NO_CREDENTIAL
                    }
                }
                SecuritySensitiveAction.SET_PIN,
                SecuritySensitiveAction.CHANGE_PIN,
                SecuritySensitiveAction.CLEAR_PIN,
                -> {
                    if (!hasPin && !lockEnabled) {
                        mode shouldBe SecurityReauthMode.NONE
                    } else if (hasPin && liveBio) {
                        mode shouldBe SecurityReauthMode.PIN_OR_BIOMETRIC
                    } else if (hasPin) {
                        mode shouldBe SecurityReauthMode.PIN_ONLY
                    } else if (liveBio) {
                        mode shouldBe SecurityReauthMode.BIOMETRIC_ONLY
                    } else {
                        mode shouldBe SecurityReauthMode.NO_CREDENTIAL
                    }
                }
            }

            // Clearing backup PIN while lock is enabled MUST disable active lock to avoid PIN-less lockout.
            shouldDisableLockOnClearPin(lockEnabled, liveBio) shouldBe lockEnabled
            // Enabling app lock ALWAYS requires a backup PIN even when biometrics are available.
            canEnableLockDirectly(hasPin, liveBio) shouldBe hasPin
        }
    }

    @Test
    fun `BUG-007c setPin persistence on applicationScope survives immediate UI screen back-navigation cancellation`() = runBugProperty(
        bugId = "BUG-007c",
        testName = "set_pin_application_scope_survives_ui_cancel",
        iterations = 1,
    ) { _ ->
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val persisted = AtomicBoolean(false)
        try {
            val writeJob = persistSecurityChangeInScope(appScope, Dispatchers.IO) {
                gate.await()
                persisted.set(true)
            }
            val uiWaiter = uiScope.launch { writeJob.join() }

            // User presses Back immediately after clicking Save, cancelling the UI scope mid-PBKDF2 write.
            uiScope.cancel()
            uiWaiter.isCancelled.shouldBeTrue()
            writeJob.isActive.shouldBeTrue()

            // Persistence completes cleanly on applicationScope despite UI scope cancellation.
            gate.complete(Unit)
            withTimeout(3_000L) { writeJob.join() }
            persisted.get().shouldBeTrue()
        } finally {
            appScope.cancel()
        }
    }

    @Test
    fun `REG-02 BackgroundRelockTracker is hoisted to QingJianApp process scope and absent from MainActivity instance`() {
        QingJianApp::class.java.declaredFields
            .any { it.type == BackgroundRelockTracker::class.java }
            .shouldBeTrue()
        MainActivity::class.java.declaredFields
            .none { it.type == BackgroundRelockTracker::class.java }
            .shouldBeTrue()
    }

    @Test
    fun `REG-02 Activity recreation preserves screen-off 0s and screen-on 30s relock while keeping lt 30s grace`() = runBugProperty(
        bugId = "REG-02",
        testName = "process_scoped_tracker_survives_activity_recreation",
    ) { config ->
        val grace = BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS
        val awayArb = Arb.long(0L..120_000L).withEdgecases(0L, 1L, 5_000L, grace - 1L, grace, grace + 1L)

        checkAll(
            config,
            Arb.long(10_000L..1_000_000L),
            awayArb,
            Arb.boolean(),
            Arb.boolean(),
        ) { stopAt, awayMs, screenInteractive, destroyForConfigChange ->
            val clock = MutableRelockClock(initialElapsedMs = stopAt)
            val useCase = createUnlockedAppLockUseCase(clock)
            val processTracker = BackgroundRelockTracker(gracePeriodMs = grace)

            // MainActivity#1 goes to background (screen-off or screen-on).
            processTracker.onStop(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                isChangingConfigurations = false,
                isBiometricPromptActive = false,
                isScreenInteractive = screenInteractive,
            )

            // MainActivity#1 is destroyed while process stays alive (reclamation or background config change).
            val destroyedLocked = processTracker.onActivityDestroy(
                isFinishing = false,
                isChangingConfigurations = destroyForConfigChange,
                lockUseCase = useCase,
            )
            destroyedLocked.shouldBeFalse()
            useCase.currentState().isLocked.shouldBeFalse()
            processTracker.lockRefreshSeq.value shouldBe 0L

            // New MainActivity#2 starts later against the same process-level tracker and AppLockUseCase.
            clock.advanceMs(awayMs)
            val relockedOnStart = processTracker.onActivityStart(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                lockUseCase = useCase,
            )
            val expectedRelock = !screenInteractive || awayMs >= grace
            relockedOnStart shouldBe expectedRelock
            useCase.currentState().isLocked shouldBe expectedRelock
            processTracker.lockRefreshSeq.value shouldBe if (expectedRelock) 1L else 0L
        }
    }

    @Test
    fun `REG-02 isChangingConfigurations true never mistakenly locks on stop, destroy, or Activity2 start`() = runBugProperty(
        bugId = "REG-02",
        testName = "config_change_never_mistakenly_locks",
    ) { config ->
        val awayArb = Arb.long(0L..120_000L).withEdgecases(0L, 50L, 30_000L, 60_000L)

        checkAll(
            config,
            Arb.long(10_000L..1_000_000L),
            awayArb,
            Arb.boolean(),
            Arb.boolean(),
        ) { stopAt, awayMs, screenInteractive, isFinishingFlag ->
            val clock = MutableRelockClock(initialElapsedMs = stopAt)
            val useCase = createUnlockedAppLockUseCase(clock)
            val processTracker = BackgroundRelockTracker()

            // Foreground configuration change on MainActivity#1.
            processTracker.onStop(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                isChangingConfigurations = true,
                isBiometricPromptActive = false,
                isScreenInteractive = screenInteractive,
            )
            processTracker.onActivityDestroy(
                isFinishing = isFinishingFlag,
                isChangingConfigurations = true,
                lockUseCase = useCase,
            ).shouldBeFalse()
            useCase.currentState().isLocked.shouldBeFalse()

            // Recreated MainActivity#2 starts without locking.
            clock.advanceMs(awayMs)
            processTracker.onActivityStart(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                lockUseCase = useCase,
            ).shouldBeFalse()
            useCase.currentState().isLocked.shouldBeFalse()
            processTracker.lockRefreshSeq.value shouldBe 0L
        }
    }

    @Test
    fun `REG-02 non-config Activity finish immediately relocks even when screen-on and elapsed lt 30s`() = runBugProperty(
        bugId = "REG-02",
        testName = "non_config_activity_finish_relocks_immediately",
    ) { config ->
        val grace = BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS
        val shortAwayArb = Arb.long(0L..(grace - 1L)).withEdgecases(0L, 1_000L, 5_000L, grace - 1L)

        checkAll(
            config,
            Arb.long(10_000L..1_000_000L),
            shortAwayArb,
            Arb.boolean(),
        ) { stopAt, reopenDelayMs, hadPriorStop ->
            val clock = MutableRelockClock(initialElapsedMs = stopAt)
            val useCase = createUnlockedAppLockUseCase(clock)
            val processTracker = BackgroundRelockTracker(gracePeriodMs = grace)

            if (hadPriorStop) {
                processTracker.onStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                )
            }

            // Genuine finish (e.g. Back exit from Home) immediately locks session & synchronizes tracker.
            processTracker.onActivityDestroy(
                isFinishing = true,
                isChangingConfigurations = false,
                lockUseCase = useCase,
            ).shouldBeTrue()
            useCase.currentState().isLocked.shouldBeTrue()
            processTracker.lockRefreshSeq.value shouldBe 1L

            // Re-opening MainActivity#2 within < 30s remains locked cleanly with no stale tracker state.
            clock.advanceMs(reopenDelayMs)
            processTracker.onActivityStart(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                lockUseCase = useCase,
            ).shouldBeFalse()
            useCase.currentState().isLocked.shouldBeTrue()
            processTracker.lockRefreshSeq.value shouldBe 1L

            // After unlocking MainActivity#2, a short screen-on SAF trip (< 30s) still obeys 30s grace.
            (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
            useCase.currentState().isLocked.shouldBeFalse()
            processTracker.onStop(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                isChangingConfigurations = false,
                isBiometricPromptActive = false,
                isScreenInteractive = true,
            )
            clock.advanceMs(5_000L)
            processTracker.onActivityStart(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                lockUseCase = useCase,
            ).shouldBeFalse()
            useCase.currentState().isLocked.shouldBeFalse()
        }
    }

    @Test
    fun `REG-02 in-app BiometricPrompt exemption remains intact across stop, reclamation, and start`() = runBugProperty(
        bugId = "REG-02",
        testName = "biometric_prompt_exemption_preserved_at_process_scope",
    ) { config ->
        val awayArb = Arb.long(0L..120_000L).withEdgecases(0L, 30_000L, 60_000L)

        checkAll(
            config,
            Arb.long(10_000L..1_000_000L),
            awayArb,
            Arb.boolean(),
            Arb.boolean(),
        ) { stopAt, awayMs, screenInteractive, reclaimedWhilePromptActive ->
            val clock = MutableRelockClock(initialElapsedMs = stopAt)
            val useCase = createUnlockedAppLockUseCase(clock)
            val processTracker = BackgroundRelockTracker()

            processTracker.onStop(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                isChangingConfigurations = false,
                isBiometricPromptActive = true,
                isScreenInteractive = screenInteractive,
            )
            if (reclaimedWhilePromptActive) {
                processTracker.onActivityDestroy(
                    isFinishing = false,
                    isChangingConfigurations = false,
                    lockUseCase = useCase,
                ).shouldBeFalse()
            }

            clock.advanceMs(awayMs)
            processTracker.onActivityStart(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                lockUseCase = useCase,
            ).shouldBeFalse()
            useCase.currentState().isLocked.shouldBeFalse()
            processTracker.lockRefreshSeq.value shouldBe 0L
        }
    }

    @OptIn(ExperimentalKotest::class)
    @Test
    fun `REG-11 biometric-only lock adding backup PIN enforces biometric re-auth and allows legitimate pass-through`() =
        runBugProperty(
            bugId = "REG-11",
            testName = "biometric_only_set_pin_requires_reauth_and_preserves_legitimate_passthrough",
        ) { config ->
            // Exact REG-11 interception: biometric-only lock active -> adding backup PIN MUST prompt biometric.
            resolvePinRowAction(hasPin = false) shouldBe SecuritySensitiveAction.SET_PIN
            resolvePinRowAction(hasPin = true) shouldBe SecuritySensitiveAction.CHANGE_PIN
            resolveEffectiveSecurityAction(SecuritySensitiveAction.SET_PIN, liveHasPin = false) shouldBe
                SecuritySensitiveAction.SET_PIN
            resolveEffectiveSecurityAction(SecuritySensitiveAction.SET_PIN, liveHasPin = true) shouldBe
                SecuritySensitiveAction.CHANGE_PIN

            resolveSecurityReauthMode(
                action = SecuritySensitiveAction.SET_PIN,
                lockEnabled = true,
                hasPin = false,
                canUseBiometric = true,
            ) shouldBe SecurityReauthMode.BIOMETRIC_ONLY
            planSecuritySensitiveAction(
                action = SecuritySensitiveAction.SET_PIN,
                lockEnabled = true,
                hasPin = false,
                canUseBiometric = true,
            ) shouldBe SecurityReauthActionPlan.PROMPT_BIOMETRIC_ONLY

            // Fail-closed when lock is enabled, no PIN is set, and biometric is unavailable.
            resolveSecurityReauthMode(
                action = SecuritySensitiveAction.SET_PIN,
                lockEnabled = true,
                hasPin = false,
                canUseBiometric = false,
            ) shouldBe SecurityReauthMode.NO_CREDENTIAL
            planSecuritySensitiveAction(
                action = SecuritySensitiveAction.SET_PIN,
                lockEnabled = true,
                hasPin = false,
                canUseBiometric = false,
            ) shouldBe SecurityReauthActionPlan.BLOCK_NO_CREDENTIAL

            // Legitimate pass-through: lock OFF and no PIN set -> can add initial backup PIN directly.
            for (liveBio in listOf(false, true)) {
                resolveSecurityReauthMode(
                    action = SecuritySensitiveAction.SET_PIN,
                    lockEnabled = false,
                    hasPin = false,
                    canUseBiometric = liveBio,
                ) shouldBe SecurityReauthMode.NONE
                planSecuritySensitiveAction(
                    action = SecuritySensitiveAction.SET_PIN,
                    lockEnabled = false,
                    hasPin = false,
                    canUseBiometric = liveBio,
                ) shouldBe SecurityReauthActionPlan.EXECUTE_DIRECTLY
            }

            // Exhaustive invariant over all 32 (action, lockEnabled, hasPin, liveBio) combinations.
            checkAll(
                config.copy(iterations = SecuritySensitiveAction.entries.size * 8),
                Exhaustive.enum<SecuritySensitiveAction>(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
            ) { action, lockEnabled, hasPin, liveBio ->
                val mode = resolveSecurityReauthMode(action, lockEnabled, hasPin, liveBio)
                val plan = planSecuritySensitiveAction(action, lockEnabled, hasPin, liveBio)

                if (lockEnabled) {
                    (mode != SecurityReauthMode.NONE).shouldBeTrue()
                    (plan != SecurityReauthActionPlan.EXECUTE_DIRECTLY).shouldBeTrue()
                }
                if (mode == SecurityReauthMode.NO_CREDENTIAL) {
                    val expectedNoCredPlan = if (action == SecuritySensitiveAction.DISABLE_LOCK) {
                        SecurityReauthActionPlan.DISABLE_LOCK_NO_CREDENTIAL
                    } else {
                        SecurityReauthActionPlan.BLOCK_NO_CREDENTIAL
                    }
                    plan shouldBe expectedNoCredPlan
                }
                if (action != SecuritySensitiveAction.DISABLE_LOCK && hasPin) {
                    val expectedPinPlan = if (liveBio) {
                        SecurityReauthActionPlan.PROMPT_PIN_OR_BIOMETRIC
                    } else {
                        SecurityReauthActionPlan.PROMPT_PIN_ONLY
                    }
                    plan shouldBe expectedPinPlan
                }
            }
        }

    @Test
    fun `REG-11 biometric re-auth respects lockout and SecurityPrefsScreen wires PIN row through requestSensitiveAction`() =
        runBugProperty(
            bugId = "REG-11",
            testName = "biometric_reauth_lockout_and_security_prefs_wiring",
            iterations = 1,
        ) { _ ->
            // Lockout enforcement during biometric re-auth pass-through vs legitimate unlock.
            val clock = MutableRelockClock(initialElapsedMs = 50_000L)
            val useCase = AppLockUseCase(repo = InMemoryAppLockRepo(correctPin = "1234"), clock = clock)
            repeat(5) { useCase.verifyPin("0000") }
            (useCase.unlockWithBiometric() is PinVerifyResult.LockedOut).shouldBeTrue()

            clock.advanceMs(30_000L)
            (useCase.unlockWithBiometric() is PinVerifyResult.Unlocked).shouldBeTrue()

            // Verify SecurityPrefsScreen routes the PIN settings row unconditionally through requestSensitiveAction
            // and preserves REG-03 dialog isolation + BUG-007a MainActivity BiometricPrompt binding.
            val repoRoot = locateRepoRoot()
            val securityPrefs = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/mine/SecurityPrefsScreen.kt",
            ).readText(Charsets.UTF_8)
            securityPrefs shouldContain "requestSensitiveAction(resolvePinRowAction(hasPin))"
            securityPrefs shouldContain "SecuritySensitiveAction.SET_PIN"
            securityPrefs shouldContain "SecurityReauthActionPlan.PROMPT_BIOMETRIC_ONLY"
            securityPrefs shouldContain "SecurityReauthActionPlan.BLOCK_NO_CREDENTIAL"
            securityPrefs shouldContain "LocalAppLocked.current"
            securityPrefs shouldContain "shouldClearSensitiveSecurityDialogs(appLocked)"
            Regex("""if\s*\(\s*hasPin\s*\)\s*\{\s*requestSensitiveAction\(SecuritySensitiveAction\.CHANGE_PIN\)\s*\}\s*else""")
                .containsMatchIn(securityPrefs)
                .shouldBeFalse()

            val mainActivity = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/MainActivity.kt",
            ).readText(Charsets.UTF_8)
            mainActivity shouldContain "BiometricPrompt.Builder(this)"
            mainActivity shouldContain "isBiometricPromptActive = activePromptSignal != null"
        }

    @Test
    fun `REG-22 non-config finish synchronously relocks before deferred stop or destroy even on lt 30s reopen`() =
        runBugProperty(
            bugId = "REG-22",
            testName = "synchronous_non_config_finish_relock_before_reopen",
        ) { config ->
            val grace = BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS
            val shortAwayArb = Arb.long(0L..(grace - 1L)).withEdgecases(0L, 50L, 1_000L, grace - 1L)

            checkAll(
                config,
                Arb.long(10_000L..1_000_000L),
                shortAwayArb,
                Arb.boolean(),
                Arb.boolean(),
            ) { startAt, reopenDelayMs, screenInteractive, viaFinishHook ->
                val clock = MutableRelockClock(initialElapsedMs = startAt)
                val useCase = createUnlockedAppLockUseCase(clock)
                val tracker = BackgroundRelockTracker(gracePeriodMs = grace)

                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()

                // Non-config finish (or onStop(isFinishing=true) fallback) relocks IMMEDIATELY before onDestroy.
                val relocked = if (viaFinishHook) {
                    tracker.onActivityFinish(
                        isChangingConfigurations = false,
                        lockUseCase = useCase,
                        instanceId = 1L,
                    )
                } else {
                    tracker.onActivityStop(
                        elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                        isChangingConfigurations = false,
                        isBiometricPromptActive = false,
                        isScreenInteractive = screenInteractive,
                        isFinishing = true,
                        lockUseCase = useCase,
                        instanceId = 1L,
                    )
                }
                relocked.shouldBeTrue()
                useCase.currentState().isLocked.shouldBeTrue()
                tracker.lockRefreshSeq.value shouldBe 1L

                // Idempotent duplicate finish() on the same instance never double-bumps lockRefreshSeq.
                tracker.onActivityFinish(
                    isChangingConfigurations = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                tracker.lockRefreshSeq.value shouldBe 1L

                // Reopening Activity#2 within <30s BEFORE deferred #1.onStop/#1.onDestroy MUST see locked session.
                clock.advanceMs(reopenDelayMs)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeTrue()
                tracker.lockRefreshSeq.value shouldBe 1L

                // Deferred #1.onStop and #1.onDestroy are cleanly ignored.
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = screenInteractive,
                    isFinishing = true,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                tracker.onActivityDestroy(
                    isFinishing = true,
                    isChangingConfigurations = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeTrue()
                tracker.lockRefreshSeq.value shouldBe 1L
            }
        }

    @Test
    fun `REG-22 Path A overlapping unlocked Activity1 finish and Activity2 start never pollutes stop timestamp or relocks Activity2`() =
        runBugProperty(
            bugId = "REG-22",
            testName = "path_a_overlapping_unlocked_finish_and_new_start",
        ) { config ->
            val grace = BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS
            val shortAwayArb = Arb.long(0L..(grace - 1L)).withEdgecases(0L, 200L, 5_000L, grace - 1L)

            checkAll(
                config,
                Arb.long(10_000L..1_000_000L),
                shortAwayArb,
                shortAwayArb,
                Arb.boolean(),
                Arb.boolean(),
            ) { startAt, reopenDelayMs, secondBgAwayMs, staleStopInteractive, unlockBeforeDeferredCallbacks ->
                val clock = MutableRelockClock(initialElapsedMs = startAt)
                val useCase = createUnlockedAppLockUseCase(clock)
                val tracker = BackgroundRelockTracker(gracePeriodMs = grace)

                // Activity#1 starts unlocked, then calls non-config finish().
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                tracker.onActivityFinish(
                    isChangingConfigurations = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeTrue()
                useCase.currentState().isLocked.shouldBeTrue()
                tracker.lockRefreshSeq.value shouldBe 1L

                // Activity#2 starts before Activity#1 finishes onStop/onDestroy.
                clock.advanceMs(reopenDelayMs)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeTrue()

                if (unlockBeforeDeferredCallbacks) {
                    (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
                    useCase.currentState().isLocked.shouldBeFalse()
                }

                // Deferred #1.onStop arrives (even with screen-off or old timestamp): MUST NOT pollute or relock.
                tracker.onActivityStop(
                    elapsedRealtimeMs = startAt,
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = staleStopInteractive,
                    isFinishing = true,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()

                if (!unlockBeforeDeferredCallbacks) {
                    (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
                    useCase.currentState().isLocked.shouldBeFalse()
                }

                // Deferred #1.onDestroy arrives AFTER Activity#2 is unlocked: MUST NOT relock Activity#2.
                tracker.onActivityDestroy(
                    isFinishing = true,
                    isChangingConfigurations = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()
                tracker.lockRefreshSeq.value shouldBe 1L

                // Verify backgroundedAtElapsedMs/forceImmediateRelock stayed unpolluted:
                // Activity#2 taking a <30s screen-on SAF trip remains unlocked.
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 2L,
                ).shouldBeFalse()
                clock.advanceMs(secondBgAwayMs)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()
                tracker.lockRefreshSeq.value shouldBe 1L
            }
        }

    @Test
    fun `REG-22 Path B overlapping locked Activity1 finish and Activity2 unlock ignores stale Activity1 stop and destroy`() =
        runBugProperty(
            bugId = "REG-22",
            testName = "path_b_overlapping_locked_finish_and_activity2_unlock",
        ) { config ->
            val grace = BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS
            val shortAwayArb = Arb.long(0L..(grace - 1L)).withEdgecases(0L, 100L, 4_000L, grace - 1L)

            checkAll(
                config,
                Arb.long(10_000L..1_000_000L),
                shortAwayArb,
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
            ) { startAt, reopenDelayMs, useFinishHook, staleStopInteractive, activity2BackgroundedBeforeDestroy ->
                val clock = MutableRelockClock(initialElapsedMs = startAt)
                val useCase = AppLockUseCase(repo = InMemoryAppLockRepo(correctPin = "1234"), clock = clock)
                useCase.currentState().isLocked.shouldBeTrue()
                val tracker = BackgroundRelockTracker(gracePeriodMs = grace)

                // Activity#1 is started while LOCKED (AppLockOverlay visible).
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                if (useFinishHook) {
                    // User exits locked overlay via onExitApp = { finish() }.
                    tracker.onActivityFinish(
                        isChangingConfigurations = false,
                        lockUseCase = useCase,
                        instanceId = 1L,
                    ).shouldBeTrue()
                }
                val seqAfterExit = tracker.lockRefreshSeq.value

                // Activity#2 launches and user unlocks it before deferred #1.onStop/#1.onDestroy fire.
                clock.advanceMs(reopenDelayMs)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeFalse()
                (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
                useCase.currentState().isLocked.shouldBeFalse()

                // Deferred #1.onStop MUST NOT pollute backgroundedAtElapsedMs/forceImmediateRelock or relock #2.
                tracker.onActivityStop(
                    elapsedRealtimeMs = startAt,
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = staleStopInteractive,
                    isFinishing = true,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()

                if (activity2BackgroundedBeforeDestroy) {
                    // Even if #2 moves to background before stale #1.onDestroy arrives, #1.onDestroy MUST NOT
                    // relock #2 or wipe #2's pending 30s background timer.
                    tracker.onActivityStop(
                        elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                        isChangingConfigurations = false,
                        isBiometricPromptActive = false,
                        isScreenInteractive = true,
                        isFinishing = false,
                        lockUseCase = useCase,
                        instanceId = 2L,
                    ).shouldBeFalse()
                }

                // Deferred #1.onDestroy MUST NOT relock #2.
                tracker.onActivityDestroy(
                    isFinishing = true,
                    isChangingConfigurations = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()
                tracker.lockRefreshSeq.value shouldBe seqAfterExit

                if (activity2BackgroundedBeforeDestroy) {
                    // Returning to #2 after >= 30s still relocks cleanly via #2's uncorrupted timer.
                    clock.advanceMs(grace)
                    tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeTrue()
                    useCase.currentState().isLocked.shouldBeTrue()
                    tracker.lockRefreshSeq.value shouldBe (seqAfterExit + 1L)
                } else {
                    // #2 screen-on <30s trip stays unlocked; screen-off 0s still relocks (BUG-007a intact).
                    tracker.onActivityStop(
                        elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                        isChangingConfigurations = false,
                        isBiometricPromptActive = false,
                        isScreenInteractive = true,
                        isFinishing = false,
                        lockUseCase = useCase,
                        instanceId = 2L,
                    ).shouldBeFalse()
                    clock.advanceMs(5_000L)
                    tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeFalse()
                    useCase.currentState().isLocked.shouldBeFalse()

                    tracker.onActivityStop(
                        elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                        isChangingConfigurations = false,
                        isBiometricPromptActive = false,
                        isScreenInteractive = false,
                        isFinishing = false,
                        lockUseCase = useCase,
                        instanceId = 2L,
                    ).shouldBeFalse()
                    tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeTrue()
                    useCase.currentState().isLocked.shouldBeTrue()
                }
            }
        }

    @Test
    fun `REG-22 config-change recreation in sequential and overlapping orders preserves unlocked session and MainActivity wiring`() =
        runBugProperty(
            bugId = "REG-22",
            testName = "config_change_overlap_and_main_activity_wiring",
        ) { config ->
            val grace = BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS
            val awayArb = Arb.long(0L..120_000L).withEdgecases(0L, 1_000L, grace, grace + 1_000L)

            checkAll(
                config,
                Arb.long(10_000L..1_000_000L),
                awayArb,
                Arb.boolean(),
                Arb.boolean(),
            ) { startAt, delayMs, screenInteractive, overlapStartBeforeDestroy ->
                val clock = MutableRelockClock(initialElapsedMs = startAt)
                val useCase = createUnlockedAppLockUseCase(clock)
                val tracker = BackgroundRelockTracker(gracePeriodMs = grace)

                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                tracker.onActivityFinish(
                    isChangingConfigurations = true,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()

                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = true,
                    isBiometricPromptActive = false,
                    isScreenInteractive = screenInteractive,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()

                if (overlapStartBeforeDestroy) {
                    clock.advanceMs(delayMs)
                    tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeFalse()
                    tracker.onActivityDestroy(
                        isFinishing = false,
                        isChangingConfigurations = true,
                        lockUseCase = useCase,
                        instanceId = 1L,
                    ).shouldBeFalse()
                } else {
                    tracker.onActivityDestroy(
                        isFinishing = false,
                        isChangingConfigurations = true,
                        lockUseCase = useCase,
                        instanceId = 1L,
                    ).shouldBeFalse()
                    clock.advanceMs(delayMs)
                    tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeFalse()
                }

                useCase.currentState().isLocked.shouldBeFalse()
                tracker.lockRefreshSeq.value shouldBe 0L

                // After config-change recreation, normal BUG-007a 30s grace still works on Activity#2.
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 2L,
                ).shouldBeFalse()
                clock.advanceMs(grace - 1L)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()

                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 2L,
                ).shouldBeFalse()
                clock.advanceMs(grace)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeTrue()
                useCase.currentState().isLocked.shouldBeTrue()
            }

            // Source-level wiring verification for MainActivity lifecycle hooks & BiometricPrompt safety.
            val mainActivity = File(
                locateRepoRoot(),
                "app/src/main/java/com/evenau25/qingjian/MainActivity.kt",
            ).readText(Charsets.UTF_8)
            mainActivity shouldContain "override fun finish()"
            mainActivity shouldContain "override fun finishAffinity()"
            mainActivity shouldContain "override fun finishAndRemoveTask()"
            mainActivity shouldContain "onActivityFinish("
            mainActivity shouldContain "onActivityStop("
            mainActivity shouldContain "instanceId = activityInstanceId"
            mainActivity shouldContain "isFinishing || isDestroyed"
            mainActivity shouldContain "BiometricPrompt.Builder(this)"
        }

    @OptIn(ExperimentalKotest::class)
    @Test
    fun `P0-2 enabling lock requires backup PIN, clearing PIN disables active lock, and no-credential deadlock has safe recovery`() =
        runBugProperty(
            bugId = "P0-2",
            testName = "app_lock_backup_pin_mandatory_and_deadlock_recovery",
        ) { config ->
            // New activations must always require a backup PIN even when biometrics are enrolled.
            canEnableLockDirectly(hasPin = false, liveCanUseBiometric = true).shouldBeFalse()
            canEnableLockDirectly(hasPin = false, liveCanUseBiometric = false).shouldBeFalse()
            canEnableLockDirectly(hasPin = true, liveCanUseBiometric = true).shouldBeTrue()
            canEnableLockDirectly(hasPin = true, liveCanUseBiometric = false).shouldBeTrue()

            // Clearing backup PIN while lock is enabled must disable lock regardless of biometric state.
            shouldDisableLockOnClearPin(lockEnabled = true, liveCanUseBiometric = true).shouldBeTrue()
            shouldDisableLockOnClearPin(lockEnabled = true, liveCanUseBiometric = false).shouldBeTrue()
            shouldDisableLockOnClearPin(lockEnabled = false, liveCanUseBiometric = true).shouldBeFalse()
            shouldDisableLockOnClearPin(lockEnabled = false, liveCanUseBiometric = false).shouldBeFalse()

            // Exhaustive overlay mode resolution guarantees zero dead fingerprint / misleading PIN screen.
            checkAll(
                config.copy(iterations = 4),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
            ) { hasPin, canUseBio ->
                val expectedMode = when {
                    hasPin && canUseBio -> AppLockOverlayMode.PIN_AND_BIOMETRIC
                    hasPin -> AppLockOverlayMode.PIN_ONLY
                    canUseBio -> AppLockOverlayMode.BIOMETRIC_ONLY
                    else -> AppLockOverlayMode.NO_CREDENTIAL_RECOVERY
                }
                resolveAppLockOverlayMode(hasPin = hasPin, canUseBiometric = canUseBio) shouldBe expectedMode
            }

            // Platform authenticator resolution prefers BIOMETRIC_STRONG|DEVICE_CREDENTIAL,
            // falls back to DEVICE_CREDENTIAL alone when strong biometric fails, and returns null only when both fail.
            val strongOrCred = BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
            val credOnly = BiometricManager.Authenticators.DEVICE_CREDENTIAL
            val ok = BiometricManager.BIOMETRIC_SUCCESS
            val errNone = BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED

            resolveAllowedBiometricAuthenticators(
                canAuthenticate = { mask -> if (mask == strongOrCred) ok else errNone },
            ) shouldBe strongOrCred
            resolveAllowedBiometricAuthenticators(
                canAuthenticate = { mask -> if (mask == credOnly) ok else errNone },
            ) shouldBe credOnly
            resolveAllowedBiometricAuthenticators(
                canAuthenticate = { mask ->
                    if (mask == strongOrCred) throw SecurityException("sensor unavailable") else ok
                },
            ) shouldBe credOnly
            resolveAllowedBiometricAuthenticators(
                canAuthenticate = { errNone },
            ) shouldBe null

            // End-to-end enable-lock -> config-change stays unlocked, while screen-off / 30s bg / finish still relock.
            val clock = MutableRelockClock(initialElapsedMs = 40_000L)
            val repo = InMemoryAppLockRepo(correctPin = "1234", initialEnabled = false)
            val useCase = AppLockUseCase(repo = repo, clock = clock)
            val tracker = BackgroundRelockTracker()

            tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
            useCase.currentState().isLocked.shouldBeFalse()

            val lockGen = useCase.currentLockGeneration()
            repo.setLockEnabled(true)
            useCase.markSessionUnlockedOnEnable(lockGen).isLocked.shouldBeFalse()

            // Rotation / dark-mode config change immediately after enabling lock MUST NOT trigger lock overlay.
            tracker.onActivityStop(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                isChangingConfigurations = true,
                isBiometricPromptActive = false,
                isScreenInteractive = true,
                isFinishing = false,
                lockUseCase = useCase,
                instanceId = 1L,
            ).shouldBeFalse()
            tracker.onActivityDestroy(
                isFinishing = false,
                isChangingConfigurations = true,
                lockUseCase = useCase,
                instanceId = 1L,
            ).shouldBeFalse()
            tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeFalse()
            useCase.currentState().isLocked.shouldBeFalse()

            // Normal >=30s background still relocks.
            tracker.onActivityStop(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                isChangingConfigurations = false,
                isBiometricPromptActive = false,
                isScreenInteractive = true,
                isFinishing = false,
                lockUseCase = useCase,
                instanceId = 2L,
            ).shouldBeFalse()
            clock.advanceMs(BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS)
            tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeTrue()
            useCase.currentState().isLocked.shouldBeTrue()

            // Unlock again, then screen-off still relocks immediately.
            (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
            tracker.onActivityStop(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                isChangingConfigurations = false,
                isBiometricPromptActive = false,
                isScreenInteractive = false,
                isFinishing = false,
                lockUseCase = useCase,
                instanceId = 2L,
            ).shouldBeFalse()
            tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 2L).shouldBeTrue()
            useCase.currentState().isLocked.shouldBeTrue()

            val repoRoot = locateRepoRoot()
            val securityPrefs = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/mine/SecurityPrefsScreen.kt",
            ).readText(Charsets.UTF_8)
            securityPrefs shouldContain "markSessionUnlockedOnEnable"

            val lockOverlay = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/lock/AppLockOverlay.kt",
            ).readText(Charsets.UTF_8)
            lockOverlay shouldContain "resolveAppLockOverlayMode"
            lockOverlay shouldContain "onRecoverNoCredential"

            val appRoot = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/nav/AppRoot.kt",
            ).readText(Charsets.UTF_8)
            appRoot shouldContain "recoverFromNoCredentialDeadlock"
            appRoot shouldContain "Lifecycle.Event.ON_RESUME"

            val mainActivity = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/MainActivity.kt",
            ).readText(Charsets.UTF_8)
            mainActivity shouldContain "resolveAllowedBiometricAuthenticators"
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

    @Test
    fun `P1-15 SecurityPrefsScreen secondary PIN verification passes relockOnFailure false while AppRoot keeps default relock`() =
        runBugProperty(
            bugId = "P1-15",
            testName = "security_prefs_reauth_wrong_pin_survives_theme_or_rotation_recreation",
            iterations = 1,
        ) { _ ->
            val repoRoot = locateRepoRoot()
            val securityPrefs = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/mine/SecurityPrefsScreen.kt",
            ).readText(Charsets.UTF_8)
            val appRoot = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/nav/AppRoot.kt",
            ).readText(Charsets.UTF_8)

            securityPrefs shouldContain "lockUseCase.verifyPin(entered, relockOnFailure = false, expectedLockGeneration = attemptGen)"
            appRoot shouldContain "uc.verifyPin(entered, expectedLockGeneration = attemptGen)"
            appRoot.contains("uc.verifyPin(entered, relockOnFailure = false").shouldBeFalse()

            // Simulate unlocked user mistyping PIN once in settings, cancelling, then toggling theme / rotating screen.
            val clock = MutableRelockClock(initialElapsedMs = 50_000L)
            val useCase = createUnlockedAppLockUseCase(clock)
            val tracker = BackgroundRelockTracker()

            val wrong = useCase.verifyPin("9999", relockOnFailure = false)
            (wrong is PinVerifyResult.WrongPin).shouldBeTrue()
            useCase.currentState().isLocked.shouldBeFalse()

            // Activity recreates due to theme switch / rotation (isChangingConfigurations = true).
            tracker.onActivityStop(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                isChangingConfigurations = true,
                isBiometricPromptActive = false,
                isScreenInteractive = true,
                isFinishing = false,
                lockUseCase = useCase,
                instanceId = 1L,
            ).shouldBeFalse()
            tracker.onActivityDestroy(
                isFinishing = false,
                isChangingConfigurations = true,
                lockUseCase = useCase,
                instanceId = 1L,
            ).shouldBeFalse()
            tracker.onActivityStart(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                lockUseCase = useCase,
                instanceId = 2L,
            ).shouldBeFalse()

            // Recreated AppRoot queries lockUseCase.currentState() -> stays UNLOCKED instead of flashing lock screen.
            val stateAfterRecreate = useCase.currentState()
            stateAfterRecreate.isLocked.shouldBeFalse()
            resolveAppLockUiGate(
                lockState = stateAfterRecreate,
                hasLockUseCase = true,
                relockPending = false,
                lockSettingEnabled = true,
            ) shouldBe AppLockUiGate.UNLOCKED
        }

    @OptIn(ExperimentalKotest::class)
    @Test
    fun `B02 storageFailure always resolves to CONFIG_ERROR veil and IO_ERROR never exposes corruption reset`() =
        runBugProperty(
            bugId = "B02",
            testName = "app_lock_config_error_gate_and_recovery_mode_policy",
        ) { config ->
            // 1. Any storageFailure MUST resolve to CONFIG_ERROR regardless of other flags.
            checkAll(
                config,
                Arb.enum<AppLockStorageFailureKind>(),
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
            ) { failure, enabled, locked, relockPending, settingEnabled ->
                val state = AppLockState(
                    isEnabled = enabled,
                    isLocked = locked,
                    failedAttempts = 0,
                    lockoutUntilMs = 0L,
                    remainingLockoutMs = 0L,
                    storageFailure = failure,
                )
                val gate = resolveAppLockUiGate(
                    lockState = state,
                    hasLockUseCase = true,
                    relockPending = relockPending,
                    lockSettingEnabled = settingEnabled,
                )
                gate shouldBe AppLockUiGate.CONFIG_ERROR
                isAppLockedForGate(gate).shouldBeTrue()
                shouldShowLockDialog(gate).shouldBeTrue()
                shouldDismissHostImeForGate(gate).shouldBeTrue()
                shouldShowInAppModal(appLocked = isAppLockedForGate(gate), requested = true).shouldBeFalse()
            }

            // 2. Exhaustive error-mode matrix: IO_ERROR -> retry only; CORRUPTED gated by live canUseBiometric.
            checkAll(
                config.copy(iterations = 4),
                Exhaustive.enum<AppLockStorageFailureKind>(),
                Exhaustive.boolean(),
            ) { failure, canUseBio ->
                val expected = when (failure) {
                    AppLockStorageFailureKind.IO_ERROR -> AppLockConfigErrorMode.IO_RETRY_ONLY
                    AppLockStorageFailureKind.CORRUPTED -> if (canUseBio) {
                        AppLockConfigErrorMode.CORRUPTION_BIOMETRIC_RESET
                    } else {
                        AppLockConfigErrorMode.CORRUPTION_NO_CREDENTIAL_RESET
                    }
                }
                resolveAppLockConfigErrorMode(failure, canUseBio) shouldBe expected
            }

            // 3. Source wiring verification for B02->B03 generation capture & confirmStep reset key.
            val repoRoot = locateRepoRoot()
            val appRoot = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/nav/AppRoot.kt")
                .readText(Charsets.UTF_8)
            appRoot shouldContain "resetConfirmKey = lockRefreshSeq"
            appRoot shouldContain "val attemptGen = uc.currentLockGeneration()"
            appRoot shouldContain "executeLockCorruptionRecovery("
            val bioRecoverStart = appRoot.indexOf("onRecoverCorruptedWithBiometric = {")
            val bioLaunchIdx = appRoot.indexOf("onLaunchBiometric(\"验证系统身份\"", startIndex = bioRecoverStart)
            val attemptGenIdx = appRoot.indexOf("val attemptGen = uc.currentLockGeneration()", startIndex = bioRecoverStart)
            (bioRecoverStart >= 0 && attemptGenIdx in (bioRecoverStart + 1) until bioLaunchIdx).shouldBeTrue()
        }

    @Test
    fun `B03 Home then screen-off relocks immediately within 30s and invalidates in-flight auth callbacks`() =
        runBugProperty(
            bugId = "B03",
            testName = "home_then_screen_off_relocks_and_invalidates_auth",
        ) { config ->
            val grace = BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS
            val shortAwayArb = Arb.long(0L..(grace - 1L)).withEdgecases(0L, 1_000L, 10_000L, grace - 1L)

            checkAll(
                config,
                Arb.long(10_000L..1_000_000L),
                Arb.long(0L..5_000L).withEdgecases(0L, 500L, 2_000L),
                shortAwayArb,
            ) { startAt, beforeOffMs, returnAfterOffMs ->
                val clock = MutableRelockClock(initialElapsedMs = startAt)
                val useCase = createUnlockedAppLockUseCase(clock)
                val tracker = BackgroundRelockTracker(gracePeriodMs = grace)
                val invalidatedGens = mutableListOf<Long>()
                val listener: (Long) -> Unit = { invalidatedGens += it }
                tracker.addAuthInvalidationListener(listener)

                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                val preOffAuthGen = tracker.currentAuthGeneration()
                val preOffLockGen = useCase.currentLockGeneration()

                // Press Home while screen is ON -> enters 30s grace window.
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

                // Screen turns OFF while in background -> MUST lock immediately & notify auth listeners.
                clock.advanceMs(beforeOffMs)
                tracker.onScreenOff(useCase).shouldBeTrue()
                useCase.currentState().isLocked.shouldBeTrue()
                tracker.lockRefreshSeq.value shouldBe 1L
                (tracker.currentAuthGeneration() > preOffAuthGen).shouldBeTrue()
                invalidatedGens shouldBe listOf(tracker.currentAuthGeneration())

                // Late in-flight biometric/PIN callbacks from before screen-off MUST NOT unlock.
                (useCase.unlockWithBiometric(preOffLockGen) is PinVerifyResult.Stale).shouldBeTrue()
                (useCase.verifyPin("1234", expectedLockGeneration = preOffLockGen) is PinVerifyResult.Stale).shouldBeTrue()
                useCase.currentState().isLocked.shouldBeTrue()

                // Return within < 30s (e.g. 10s) -> STILL locked, zero bypass.
                clock.advanceMs(returnAfterOffMs)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeTrue()
                tracker.lockRefreshSeq.value shouldBe 1L

                // After genuine re-unlock, normal screen-on < 30s trip stays unlocked and >= 30s relocks.
                (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
                useCase.currentState().isLocked.shouldBeFalse()
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                clock.advanceMs(10_000L)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()

                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                clock.advanceMs(grace)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeTrue()
                useCase.currentState().isLocked.shouldBeTrue()
                tracker.removeAuthInvalidationListener(listener)
            }
        }

    @Test
    fun `B03 foreground screen-off in both event orders and cold-start screen-off race always relock cleanly`() =
        runBugProperty(
            bugId = "B03",
            testName = "foreground_screen_off_both_orders_and_cold_start_race",
        ) { config ->
            val grace = BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS
            checkAll(
                config,
                Arb.long(10_000L..1_000_000L),
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
            ) { startAt, screenOffBeforeStop, biometricActiveAtStop, configChangeAtStop ->
                val clock = MutableRelockClock(initialElapsedMs = startAt)
                val useCase = createUnlockedAppLockUseCase(clock)
                val tracker = BackgroundRelockTracker(gracePeriodMs = grace)

                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                if (screenOffBeforeStop) {
                    tracker.onScreenOff(useCase).shouldBeTrue()
                    tracker.onActivityStop(
                        elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                        isChangingConfigurations = configChangeAtStop,
                        isBiometricPromptActive = biometricActiveAtStop,
                        isScreenInteractive = false,
                        isFinishing = false,
                        lockUseCase = useCase,
                        instanceId = 1L,
                    ).shouldBeFalse()
                } else {
                    tracker.onActivityStop(
                        elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                        isChangingConfigurations = configChangeAtStop,
                        isBiometricPromptActive = biometricActiveAtStop,
                        isScreenInteractive = false,
                        isFinishing = false,
                        lockUseCase = useCase,
                        instanceId = 1L,
                    ).shouldBeFalse()
                    tracker.onScreenOff(useCase).shouldBeTrue()
                }

                // Immediately locked regardless of event order or active biometric/config flags.
                useCase.currentState().isLocked.shouldBeTrue()

                // Returning 5s later remains locked cleanly.
                clock.advanceMs(5_000L)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L)
                useCase.currentState().isLocked.shouldBeTrue()

                // Subsequent unlock + normal screen-on < 30s background trip still preserves grace.
                (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
                tracker.onActivityStop(
                    elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = useCase,
                    instanceId = 1L,
                ).shouldBeFalse()
                clock.advanceMs(10_000L)
                tracker.onActivityStart(clock.elapsedRealtimeMs(), useCase, instanceId = 1L).shouldBeFalse()
                useCase.currentState().isLocked.shouldBeFalse()
            }

            // Cold-start race: ACTION_SCREEN_OFF fires before readyData/AppLockUseCase is ready,
            // even if onActivityStart(lockUseCase = null) runs in between.
            val coldClock = MutableRelockClock(initialElapsedMs = 20_000L)
            val coldTracker = BackgroundRelockTracker(gracePeriodMs = grace)
            val preUnlockedUseCase = createUnlockedAppLockUseCase(coldClock)
            coldTracker.onScreenOff(lockUseCase = null).shouldBeFalse()
            coldTracker.onActivityStart(coldClock.elapsedRealtimeMs(), lockUseCase = null, instanceId = 1L).shouldBeFalse()
            coldTracker.onLockUseCaseReady(preUnlockedUseCase).shouldBeTrue()
            preUnlockedUseCase.currentState().isLocked.shouldBeTrue()
            coldTracker.lockRefreshSeq.value shouldBe 1L
            // Idempotent: second call is a no-op.
            coldTracker.onLockUseCaseReady(preUnlockedUseCase).shouldBeFalse()

            // Normal cold-start with NO prior screen-off: onLockUseCaseReady is a no-op.
            val cleanTracker = BackgroundRelockTracker(gracePeriodMs = grace)
            val cleanUseCase = createUnlockedAppLockUseCase(coldClock)
            cleanTracker.onLockUseCaseReady(cleanUseCase).shouldBeFalse()
            cleanUseCase.currentState().isLocked.shouldBeFalse()
            cleanTracker.lockRefreshSeq.value shouldBe 0L
        }

    @OptIn(ExperimentalKotest::class)
    @Test
    fun `B03 resolvePinVerifyUiUpdate and shouldDeliverBiometricSuccess reject stale or canceled callbacks`() =
        runBugProperty(
            bugId = "B03",
            testName = "ui_update_and_biometric_callback_fencing",
        ) { config ->
            val unlockedState = AppLockState(true, false, 0, 0L, 0L)
            val lockedState = AppLockState(true, true, 0, 0L, 0L)
            val errorState = AppLockState(true, true, 0, 0L, 0L, storageFailure = AppLockStorageFailureKind.IO_ERROR)

            // Fresh Unlocked applies; stale Unlocked is dropped (returns null) so UI never reverts to unlocked.
            resolvePinVerifyUiUpdate(PinVerifyResult.Unlocked(unlockedState), attemptGeneration = 3L, currentGeneration = 3L) shouldBe
                LockVerifyUiUpdate(unlockedState, nextErrorText = null, bumpErrorSeq = false)
            resolvePinVerifyUiUpdate(PinVerifyResult.Unlocked(unlockedState), attemptGeneration = 3L, currentGeneration = 4L) shouldBe null

            // Stale & StorageError stay locked with zero fake error vibration.
            resolvePinVerifyUiUpdate(PinVerifyResult.Stale(lockedState), attemptGeneration = 3L, currentGeneration = 4L) shouldBe
                LockVerifyUiUpdate(lockedState, nextErrorText = null, bumpErrorSeq = false)
            resolvePinVerifyUiUpdate(
                PinVerifyResult.StorageError(errorState, AppLockStorageFailureKind.IO_ERROR),
                attemptGeneration = 3L,
                currentGeneration = 3L,
            ) shouldBe LockVerifyUiUpdate(errorState, nextErrorText = null, bumpErrorSeq = false)

            // WrongPin & LockedOut bump errorSeq cleanly.
            val wrongUpd = resolvePinVerifyUiUpdate(
                PinVerifyResult.WrongPin(lockedState, remainingAttempts = 3),
                attemptGeneration = 3L,
                currentGeneration = 3L,
            )
            wrongUpd shouldBe LockVerifyUiUpdate(lockedState, nextErrorText = "PIN 码错误，还可重试 3 次", bumpErrorSeq = true)
            resolvePinVerifyUiUpdate(
                PinVerifyResult.LockedOut(lockedState),
                attemptGeneration = 3L,
                currentGeneration = 3L,
            ) shouldBe LockVerifyUiUpdate(lockedState, nextErrorText = "已临时锁定，请稍后再试", bumpErrorSeq = true)

            // Exhaustive BiometricPrompt success callback guard.
            checkAll(
                config.copy(iterations = 32),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
            ) { isCurrent, isCanceled, genMatches, finishing, destroyed ->
                val expected = isCurrent && !isCanceled && genMatches && !finishing && !destroyed
                shouldDeliverBiometricSuccess(
                    isCurrentSignal = isCurrent,
                    isSignalCanceled = isCanceled,
                    promptAuthGeneration = 7L,
                    currentAuthGeneration = if (genMatches) 7L else 8L,
                    isFinishing = finishing,
                    isDestroyed = destroyed,
                ) shouldBe expected
            }
        }

    private suspend fun createUnlockedAppLockUseCase(clock: ClockPort): AppLockUseCase {
        val useCase = AppLockUseCase(repo = InMemoryAppLockRepo(correctPin = "1234"), clock = clock)
        (useCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
        useCase.currentState().isLocked.shouldBeFalse()
        return useCase
    }

    private class MutableRelockClock(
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

    private class InMemoryAppLockRepo(
        private val correctPin: String,
        initialEnabled: Boolean = true,
    ) : AppLockRepositoryPort {
        private var enabled: Boolean = initialEnabled
        private var failedAttempts: Int = 0
        private var lockoutUntilWallMs: Long = 0L
        private var lockoutUntilElapsedMs: Long = 0L

        override suspend fun isLockEnabled(): Boolean = enabled
        override suspend fun setLockEnabled(enabled: Boolean) {
            this.enabled = enabled
        }
        override suspend fun getFailedAttempts(): Int = failedAttempts
        override suspend fun getLockoutUntilMs(): Long = lockoutUntilWallMs
        override suspend fun getLockoutUntilElapsedMs(): Long = lockoutUntilElapsedMs

        override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) {
            this.failedAttempts = failedAttempts
            this.lockoutUntilWallMs = lockoutUntilMs
        }

        override suspend fun saveFailureState(
            failedAttempts: Int,
            lockoutUntilMs: Long,
            lockoutUntilElapsedMs: Long,
        ) {
            this.failedAttempts = failedAttempts
            this.lockoutUntilWallMs = lockoutUntilMs
            this.lockoutUntilElapsedMs = lockoutUntilElapsedMs
        }

        override suspend fun resetFailures() {
            failedAttempts = 0
            lockoutUntilWallMs = 0L
            lockoutUntilElapsedMs = 0L
        }

        override suspend fun verifyPin(pin: String): Boolean = pin == correctPin
    }
}
