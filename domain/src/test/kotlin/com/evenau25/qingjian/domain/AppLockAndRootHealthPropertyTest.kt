/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.domain.model.AppLockStorageException
import com.evenau25.qingjian.domain.model.AppLockStorageFailureKind
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.usecase.AppLockPolicy
import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import com.evenau25.qingjian.domain.usecase.CorruptionRecoveryResult
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.domain.usecase.RootHealthConfig
import com.evenau25.qingjian.domain.usecase.RootHealthEvent
import com.evenau25.qingjian.domain.usecase.RootHealthSnapshot
import com.evenau25.qingjian.domain.usecase.RootHealthStateMachine
import com.evenau25.qingjian.domain.usecase.RootHealthStatus
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.enum
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * `BUG-DOM-11` (AppLock PIN/lockout) & `BUG-DOM-14` (RootHealthStateMachine) stateful property tests:
 * - Random PIN attempt traces with virtual [TestClockPort]: 1..4 fail -> retry (`remainingAttempts = 5 - n`),
 *   5th fail -> exact `30_000ms` lockout without extension during lockout, success -> reset to 0.
 * - Stateful `RootHealthStateMachine` traces: hitting failure threshold emits silent-death alert ONCE
 *   per outage (no duplicate spam), and `HealthyHeartbeat` resets counters & alert latch cleanly so
 *   a subsequent outage alerts again.
 */
class AppLockAndRootHealthPropertyTest {

    private sealed class LockStep {
        data class TryPin(val correct: Boolean, val advanceMs: Long) : LockStep()
        data class Biometric(val advanceMs: Long) : LockStep()
        data class LockSession(val advanceMs: Long) : LockStep()
    }

    private val lockStepArb: Arb<LockStep> = Arb.choice(
        Arb.bind(Arb.boolean(), Arb.element(0L, 1_000L, 5_000L, 15_000L, 29_999L, 30_000L, 60_000L)) { ok, dt ->
            LockStep.TryPin(ok, dt)
        },
        Arb.element(0L, 1_000L, 30_000L).map { LockStep.Biometric(it) },
        Arb.element(0L, 500L).map { LockStep.LockSession(it) },
    )

    @Test
    fun `BUG-DOM-11 AppLockUseCase matches exact 5-fail 30s lockout state machine across arbitrary traces`() = runBugProperty(
        bugId = "BUG-DOM-11",
        testName = "app_lock_5_fail_30s_lockout_model",
    ) { config ->
        checkAll(config, Arb.long(1_000_000L..9_000_000_000L), Arb.list(lockStepArb, 1..80)) { startMs, steps ->
            val clock = TestClockPort(initialEpochMs = startMs)
            val repo = FakeAppLockRepository(enabled = true, correctPin = "246810")
            val useCase = AppLockUseCase(repo = repo, clock = clock)

            // Reference model mirroring exact AppLockPolicy contract.
            var modelFailed = 0
            var modelLockUntil = 0L
            var modelUnlocked = false

            for (step in steps) {
                when (step) {
                    is LockStep.TryPin -> {
                        clock.advanceMillis(step.advanceMs)
                        val now = clock.nowMillis()
                        val callsBefore = repo.verifyPinCallCount
                        val pin = if (step.correct) "246810" else "000000"
                        val result = useCase.verifyPin(pin)

                        if (modelLockUntil > now) {
                            // Must short-circuit without invoking repo.verifyPin or extending lockout.
                            repo.verifyPinCallCount shouldBe callsBefore
                            val locked = result.shouldBeInstanceOf<PinVerifyResult.LockedOut>()
                            locked.state.isLocked.shouldBeTrue()
                            locked.state.isLockedOut.shouldBeTrue()
                            locked.state.lockoutUntilMs shouldBe modelLockUntil
                            locked.state.remainingLockoutMs shouldBe (modelLockUntil - now)
                        } else {
                            repo.verifyPinCallCount shouldBe (callsBefore + 1)
                            val prior = if (modelLockUntil > 0L && modelFailed >= AppLockPolicy.MAX_FAILED_ATTEMPTS) 0 else modelFailed
                            if (step.correct) {
                                modelFailed = 0
                                modelLockUntil = 0L
                                modelUnlocked = true
                                val ok = result.shouldBeInstanceOf<PinVerifyResult.Unlocked>()
                                ok.state.isLocked.shouldBeFalse()
                                ok.state.failedAttempts shouldBe 0
                                ok.state.remainingLockoutMs shouldBe 0L
                            } else {
                                val nextFailed = prior + 1
                                if (nextFailed >= AppLockPolicy.MAX_FAILED_ATTEMPTS) {
                                    modelFailed = AppLockPolicy.MAX_FAILED_ATTEMPTS
                                    modelLockUntil = now + AppLockPolicy.LOCKOUT_DURATION_MS
                                    modelUnlocked = false
                                    val locked = result.shouldBeInstanceOf<PinVerifyResult.LockedOut>()
                                    locked.state.isLocked.shouldBeTrue()
                                    locked.state.failedAttempts shouldBe 5
                                    locked.state.remainingLockoutMs shouldBe 30_000L
                                    locked.state.lockoutUntilMs shouldBe (now + 30_000L)
                                } else {
                                    modelFailed = nextFailed
                                    modelLockUntil = 0L
                                    modelUnlocked = false
                                    val wrong = result.shouldBeInstanceOf<PinVerifyResult.WrongPin>()
                                    wrong.state.isLocked.shouldBeTrue()
                                    wrong.state.isLockedOut.shouldBeFalse()
                                    wrong.state.failedAttempts shouldBe nextFailed
                                    wrong.remainingAttempts shouldBe (5 - nextFailed)
                                    wrong.state.lockoutUntilMs shouldBe 0L
                                }
                            }
                        }
                    }

                    is LockStep.Biometric -> {
                        clock.advanceMillis(step.advanceMs)
                        val now = clock.nowMillis()
                        val result = useCase.unlockWithBiometric()
                        if (modelLockUntil > now) {
                            val locked = result.shouldBeInstanceOf<PinVerifyResult.LockedOut>()
                            locked.state.remainingLockoutMs shouldBe (modelLockUntil - now)
                        } else {
                            modelFailed = 0
                            modelLockUntil = 0L
                            modelUnlocked = true
                            val ok = result.shouldBeInstanceOf<PinVerifyResult.Unlocked>()
                            ok.state.failedAttempts shouldBe 0
                            ok.state.isLocked.shouldBeFalse()
                        }
                    }

                    is LockStep.LockSession -> {
                        clock.advanceMillis(step.advanceMs)
                        modelUnlocked = false
                        useCase.lockSession()
                        useCase.currentState().isLocked.shouldBeTrue()
                    }
                }

                // Consistency check on currentState()
                val cur = useCase.currentState()
                cur.isLocked shouldBe !modelUnlocked
            }
        }
    }

    @Test
    fun `BUG-DOM-11 exact boundary at 29999ms still locked and 30000ms unlocked for retry`() = runBugProperty(
        bugId = "BUG-DOM-11",
        testName = "app_lock_exact_30000ms_boundary",
    ) { config ->
        checkAll(config, Arb.long(1_000_000L..1_000_000_000L)) { t0 ->
            val clock = TestClockPort(initialEpochMs = t0)
            val repo = FakeAppLockRepository(enabled = true, correctPin = "9999")
            val useCase = AppLockUseCase(repo, clock)

            for (attempt in 1..4) {
                val res = useCase.verifyPin("1111").shouldBeInstanceOf<PinVerifyResult.WrongPin>()
                res.remainingAttempts shouldBe (5 - attempt)
            }
            val fifth = useCase.verifyPin("1111").shouldBeInstanceOf<PinVerifyResult.LockedOut>()
            fifth.state.remainingLockoutMs shouldBe 30_000L

            // Even correct PIN at t0 + 29_999ms must be rejected as LockedOut.
            clock.advanceMillis(29_999L)
            val stillLocked = useCase.verifyPin("9999").shouldBeInstanceOf<PinVerifyResult.LockedOut>()
            stillLocked.state.remainingLockoutMs shouldBe 1L

            // At exact t0 + 30_000ms, lockout expires and correct PIN unlocks cleanly with counter reset.
            clock.advanceMillis(1L)
            val unlocked = useCase.verifyPin("9999").shouldBeInstanceOf<PinVerifyResult.Unlocked>()
            unlocked.state.isLocked.shouldBeFalse()
            unlocked.state.failedAttempts shouldBe 0
            repo.failedAttempts shouldBe 0
            repo.lockoutUntilMs shouldBe 0L
        }
    }

    @Test
    fun `BUG-007b concurrent verifyPin calls serialize via Mutex and short-circuit once locked out`() = runBugProperty(
        bugId = "BUG-007b",
        testName = "app_lock_verify_pin_mutex_serialization",
        iterations = 10,
    ) { _ ->
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val verifyCalls = AtomicInteger(0)
        val slowRepo = object : AppLockRepositoryPort {
            var failed = 0
            var wallUntil = 0L
            var elapsedUntil = 0L
            override suspend fun isLockEnabled(): Boolean = true
            override suspend fun getFailedAttempts(): Int = failed
            override suspend fun getLockoutUntilMs(): Long = wallUntil
            override suspend fun getLockoutUntilElapsedMs(): Long = elapsedUntil
            override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) {
                failed = failedAttempts
                wallUntil = lockoutUntilMs
            }
            override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long, lockoutUntilElapsedMs: Long) {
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
                val cur = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(cur, ::maxOf)
                verifyCalls.incrementAndGet()
                try {
                    delay(5L)
                    return pin == "2468"
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
        val clock = TestClockPort(initialEpochMs = 1_760_000_000_000L, initialElapsedMs = 50_000L)
        val useCase = AppLockUseCase(slowRepo, clock)

        val results = coroutineScope {
            List(8) {
                async(Dispatchers.Default) { useCase.verifyPin("0000") }
            }.awaitAll()
        }

        // Strict mutual exclusion: at most 1 PBKDF2 verification executes at any instant.
        maxInFlight.get() shouldBe 1
        // Exactly 5 calls run verification; the remaining 3 short-circuit as LockedOut.
        verifyCalls.get() shouldBe 5
        results.count { it is PinVerifyResult.WrongPin } shouldBe 4
        results.count { it is PinVerifyResult.LockedOut } shouldBe 4
        useCase.currentState().remainingLockoutMs shouldBe AppLockPolicy.LOCKOUT_DURATION_MS
    }

    @Test
    fun `BUG-007b lockout resists forward wall-clock jumps and backward rollbacks in-process and across cold restart`() = runBugProperty(
        bugId = "BUG-007b",
        testName = "app_lock_monotonic_clock_tamper_resistance",
    ) { config ->
        val tamperShiftArb = Arb.long(-365L * 86_400_000L..365L * 86_400_000L).withEdgecases(
            -86_400_000L,
            -60_000L,
            -30_000L,
            30_000L,
            60_000L,
            3_600_000L,
            365L * 86_400_000L,
        )
        val monoStepArb = Arb.long(0L..29_999L).withEdgecases(0L, 1_000L, 15_000L, 29_999L)

        checkAll(config, Arb.long(1_700_000_000_000L..1_800_000_000_000L), tamperShiftArb, monoStepArb) { t0, wallShift, monoStep ->
            val clock = TestClockPort(initialEpochMs = t0, initialElapsedMs = 100_000L)
            val persistedRepo = object : AppLockRepositoryPort {
                var failed = 0
                var wallUntil = 0L
                var elapsedUntil = 0L
                override suspend fun isLockEnabled(): Boolean = true
                override suspend fun getFailedAttempts(): Int = failed
                override suspend fun getLockoutUntilMs(): Long = wallUntil
                override suspend fun getLockoutUntilElapsedMs(): Long = elapsedUntil
                override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) {
                    failed = failedAttempts
                    wallUntil = lockoutUntilMs
                }
                override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long, lockoutUntilElapsedMs: Long) {
                    failed = failedAttempts
                    wallUntil = lockoutUntilMs
                    elapsedUntil = lockoutUntilElapsedMs
                }
                override suspend fun resetFailures() {
                    failed = 0
                    wallUntil = 0L
                    elapsedUntil = 0L
                }
                override suspend fun verifyPin(pin: String): Boolean = pin == "4321"
            }

            val useCase = AppLockUseCase(persistedRepo, clock)
            repeat(5) { useCase.verifyPin("0000") }

            // User tampers with system clock (either forward jump or backward rollback) while real elapsed advances < 30s.
            clock.setNow(t0 + wallShift)
            clock.advanceElapsed(monoStep)
            val expectedRem = AppLockPolicy.LOCKOUT_DURATION_MS - monoStep

            // In-process check: neither forward jump bypasses lockout nor backward rollback extends beyond 30s.
            val lockedInProc = useCase.verifyPin("4321").shouldBeInstanceOf<PinVerifyResult.LockedOut>()
            lockedInProc.state.remainingLockoutMs shouldBe expectedRem
            lockedInProc.state.remainingLockoutMs shouldBeLessThanOrEqual AppLockPolicy.LOCKOUT_DURATION_MS

            // Cold-restart check (fresh AppLockUseCase on same boot): persisted monotonic deadline still blocks bypass.
            val restarted = AppLockUseCase(persistedRepo, clock)
            val lockedCold = restarted.verifyPin("4321").shouldBeInstanceOf<PinVerifyResult.LockedOut>()
            lockedCold.state.remainingLockoutMs shouldBe expectedRem

            // Once remaining real monotonic time genuinely passes, valid PIN unlocks cleanly regardless of wall clock.
            clock.advanceElapsed(expectedRem)
            val unlocked = restarted.verifyPin("4321").shouldBeInstanceOf<PinVerifyResult.Unlocked>()
            unlocked.state.isLocked.shouldBeFalse()
            unlocked.state.failedAttempts shouldBe 0
        }
    }

    @Test
    fun `P0-2 markSessionUnlockedOnEnable keeps foreground session unlocked after enable while honoring concurrent lockSession and lockout`() =
        runBugProperty(
            bugId = "P0-2",
            testName = "app_lock_mark_session_unlocked_on_enable_and_race_guard",
            iterations = 1,
        ) { _ ->
            val clock = TestClockPort(initialEpochMs = 1_760_000_000_000L, initialElapsedMs = 20_000L)
            val repo = FakeAppLockRepository(enabled = false, correctPin = "1234", pinPresent = true)
            val useCase = AppLockUseCase(repo = repo, clock = clock)

            // Cold start with lock OFF -> unlocked.
            useCase.currentState().isLocked.shouldBeFalse()

            // Enabling lock + marking session unlocked on the same lock generation stays unlocked (survives rotation).
            val genBeforeEnable = useCase.currentLockGeneration()
            repo.setLockEnabled(true)
            val stateAfterEnable = useCase.markSessionUnlockedOnEnable(genBeforeEnable)
            stateAfterEnable.isEnabled.shouldBeTrue()
            stateAfterEnable.isLocked.shouldBeFalse()
            useCase.currentState().isLocked.shouldBeFalse()

            // A genuine lockSession() (exit / screen-off / >=30s background) still relocks immediately.
            useCase.lockSession()
            useCase.currentState().isLocked.shouldBeTrue()

            // Stale generation from before lockSession() must NEVER overwrite a concurrent relock.
            val staleResult = useCase.markSessionUnlockedOnEnable(genBeforeEnable)
            staleResult.isLocked.shouldBeTrue()
            useCase.currentState().isLocked.shouldBeTrue()

            // Active 30s lockout must also block markSessionUnlockedOnEnable even with a fresh generation.
            repeat(5) { useCase.verifyPin("0000") }
            val lockedOutGen = useCase.currentLockGeneration()
            val duringLockout = useCase.markSessionUnlockedOnEnable(lockedOutGen)
            duringLockout.isLocked.shouldBeTrue()
            duringLockout.isLockedOut.shouldBeTrue()
        }

    @OptIn(ExperimentalKotest::class)
    @Test
    fun `P0-2 recoverFromNoCredentialDeadlock only disables legacy PIN-less lock without biometrics and never bypasses valid credentials`() =
        runBugProperty(
            bugId = "P0-2",
            testName = "app_lock_no_credential_deadlock_recovery_fail_closed",
        ) { config ->
            checkAll(
                config.copy(iterations = 8),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
            ) { lockEnabled, hasPin, canUseBiometric ->
                val clock = TestClockPort(initialEpochMs = 1_760_000_000_000L, initialElapsedMs = 30_000L)
                val repo = FakeAppLockRepository(
                    enabled = lockEnabled,
                    correctPin = "2468",
                    pinPresent = hasPin,
                )
                val useCase = AppLockUseCase(repo = repo, clock = clock)
                val beforeLocked = useCase.currentState().isLocked
                beforeLocked shouldBe lockEnabled

                val recovered = useCase.recoverFromNoCredentialDeadlock(canUseBiometric = canUseBiometric)
                val expectedRecover = lockEnabled && !hasPin && !canUseBiometric

                recovered shouldBe expectedRecover
                if (expectedRecover) {
                    repo.enabled.shouldBeFalse()
                    useCase.currentState().isEnabled.shouldBeFalse()
                    useCase.currentState().isLocked.shouldBeFalse()
                } else {
                    // Fail-closed: NEVER disables lock or unlocks when PIN exists or biometric/screen-lock exists.
                    repo.enabled shouldBe lockEnabled
                    useCase.currentState().isLocked shouldBe beforeLocked
                }
            }
        }

    @Test
    fun `P1-15 verifyPin with relockOnFailure false preserves unlocked session on 1 to 4 failures, locks on 5th, and never unlocks locked session`() =
        runBugProperty(
            bugId = "P1-15",
            testName = "settings_reauth_wrong_pin_preserves_unlocked_session_until_lockout",
        ) { config ->
            checkAll(config, Arb.long(1_000_000L..1_000_000_000L), Arb.int(1..4)) { t0, wrongCount ->
                val clock = TestClockPort(initialEpochMs = t0, initialElapsedMs = 50_000L)
                val repo = FakeAppLockRepository(enabled = true, correctPin = "2468", pinPresent = true)
                val useCase = AppLockUseCase(repo = repo, clock = clock)

                // Unlock foreground session normally first.
                useCase.verifyPin("2468").shouldBeInstanceOf<PinVerifyResult.Unlocked>()
                useCase.currentState().isLocked.shouldBeFalse()

                // 1..4 wrong attempts during settings secondary verification must NOT relock the foreground session.
                for (attempt in 1..wrongCount) {
                    val wrong = useCase.verifyPin("0000", relockOnFailure = false)
                        .shouldBeInstanceOf<PinVerifyResult.WrongPin>()
                    wrong.remainingAttempts shouldBe (AppLockPolicy.MAX_FAILED_ATTEMPTS - attempt)
                    wrong.state.failedAttempts shouldBe attempt
                    wrong.state.isLocked.shouldBeFalse()
                    useCase.currentState().isLocked.shouldBeFalse()
                    useCase.currentState().failedAttempts shouldBe attempt
                }

                // Remaining wrong attempts up to the 5th MUST still trigger 30s lockout and force lock.
                for (attempt in (wrongCount + 1) until AppLockPolicy.MAX_FAILED_ATTEMPTS) {
                    val wrong = useCase.verifyPin("0000", relockOnFailure = false)
                        .shouldBeInstanceOf<PinVerifyResult.WrongPin>()
                    wrong.remainingAttempts shouldBe (AppLockPolicy.MAX_FAILED_ATTEMPTS - attempt)
                    useCase.currentState().isLocked.shouldBeFalse()
                }
                val lockedOut = useCase.verifyPin("0000", relockOnFailure = false)
                    .shouldBeInstanceOf<PinVerifyResult.LockedOut>()
                lockedOut.state.isLocked.shouldBeTrue()
                lockedOut.state.remainingLockoutMs shouldBe AppLockPolicy.LOCKOUT_DURATION_MS
                useCase.currentState().isLocked.shouldBeTrue()

                // After lockout expires, session is still locked; wrong attempt with relockOnFailure=false stays locked.
                clock.advanceMillis(AppLockPolicy.LOCKOUT_DURATION_MS)
                val stillLockedWrong = useCase.verifyPin("0000", relockOnFailure = false)
                    .shouldBeInstanceOf<PinVerifyResult.WrongPin>()
                stillLockedWrong.state.isLocked.shouldBeTrue()
                useCase.currentState().isLocked.shouldBeTrue()

                // Valid PIN unlocks and resets failure counter cleanly.
                val ok = useCase.verifyPin("2468", relockOnFailure = false)
                    .shouldBeInstanceOf<PinVerifyResult.Unlocked>()
                ok.state.isLocked.shouldBeFalse()
                ok.state.failedAttempts shouldBe 0
            }
        }

    private enum class StorageScenario { HEALTHY_LOCKED, HEALTHY_UNLOCKED, IO_ERROR, CORRUPTED }

    @OptIn(ExperimentalKotest::class)
    @Test
    fun `B02 AppLockUseCase fails closed on storage errors and enforces anti-bypass corruption recovery across all states`() =
        runBugProperty(
            bugId = "B02",
            testName = "app_lock_storage_failure_fail_closed_and_corruption_recovery_invariants",
        ) { config ->
            // 1. All operations fail closed under both IO_ERROR and CORRUPTED.
            for ((failure, expectedKind) in listOf(
                IOException("raw disk io") to AppLockStorageFailureKind.IO_ERROR,
                AppLockStorageException(AppLockStorageFailureKind.IO_ERROR, "io") to AppLockStorageFailureKind.IO_ERROR,
                AppLockStorageException(AppLockStorageFailureKind.CORRUPTED, "corrupt") to AppLockStorageFailureKind.CORRUPTED,
            )) {
                val clock = TestClockPort(initialEpochMs = 1_760_000_000_000L, initialElapsedMs = 50_000L)
                val failingRepo = object : AppLockRepositoryPort {
                    override suspend fun isLockEnabled(): Boolean = throw failure
                    override suspend fun hasPin(): Boolean = throw failure
                    override suspend fun getFailedAttempts(): Int = throw failure
                    override suspend fun getLockoutUntilMs(): Long = throw failure
                    override suspend fun getLockoutUntilElapsedMs(): Long = throw failure
                    override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) = throw failure
                    override suspend fun resetFailures() = throw failure
                    override suspend fun verifyPin(pin: String): Boolean = throw failure
                }
                val uc = AppLockUseCase(repo = failingRepo, clock = clock)

                val st = uc.currentState()
                st.isEnabled.shouldBeTrue()
                st.isLocked.shouldBeTrue()
                st.storageFailure shouldBe expectedKind
                st.hasStorageFailure.shouldBeTrue()

                uc.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.StorageError>().failure shouldBe expectedKind
                uc.verifyPin("1234", relockOnFailure = false).shouldBeInstanceOf<PinVerifyResult.StorageError>().failure shouldBe expectedKind
                uc.unlockWithBiometric().shouldBeInstanceOf<PinVerifyResult.StorageError>().failure shouldBe expectedKind
                uc.markSessionUnlockedOnEnable().storageFailure shouldBe expectedKind
                uc.recoverFromNoCredentialDeadlock(canUseBiometric = false).shouldBeFalse()
            }

            // 2. Exhaustive 64-state matrix for recoverFromCorruptedStorage anti-bypass & anti-lockout invariants.
            checkAll(
                config.copy(iterations = 64),
                Exhaustive.enum<StorageScenario>(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
            ) { scenario, canUseBio, systemAuthVerified, staleGen, activeInMemLockout ->
                val clock = TestClockPort(initialEpochMs = 1_760_000_000_000L, initialElapsedMs = 50_000L)
                var currentScenario = scenario
                var resetCallCount = 0
                val dynamicRepo = object : AppLockRepositoryPort {
                    var failed = 0
                    var wallUntil = 0L
                    var elapsedUntil = 0L
                    override suspend fun isLockEnabled(): Boolean = when (currentScenario) {
                        StorageScenario.HEALTHY_LOCKED -> true
                        StorageScenario.HEALTHY_UNLOCKED -> false
                        StorageScenario.IO_ERROR -> throw AppLockStorageException(AppLockStorageFailureKind.IO_ERROR, "io")
                        StorageScenario.CORRUPTED -> throw AppLockStorageException(AppLockStorageFailureKind.CORRUPTED, "corrupt")
                    }
                    override suspend fun hasPin(): Boolean = currentScenario == StorageScenario.HEALTHY_LOCKED
                    override suspend fun getFailedAttempts(): Int = failed
                    override suspend fun getLockoutUntilMs(): Long = wallUntil
                    override suspend fun getLockoutUntilElapsedMs(): Long = elapsedUntil
                    override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) {
                        failed = failedAttempts; wallUntil = lockoutUntilMs
                    }
                    override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long, lockoutUntilElapsedMs: Long) {
                        failed = failedAttempts; wallUntil = lockoutUntilMs; elapsedUntil = lockoutUntilElapsedMs
                    }
                    override suspend fun resetFailures() { failed = 0; wallUntil = 0L; elapsedUntil = 0L }
                    override suspend fun verifyPin(pin: String): Boolean = pin == "2468"
                    override suspend fun resetCorruptedStorage(): Boolean {
                        resetCallCount += 1
                        return when (currentScenario) {
                            StorageScenario.CORRUPTED -> {
                                currentScenario = StorageScenario.HEALTHY_UNLOCKED
                                true
                            }
                            StorageScenario.IO_ERROR ->
                                throw AppLockStorageException(AppLockStorageFailureKind.IO_ERROR, "io")
                            StorageScenario.HEALTHY_LOCKED,
                            StorageScenario.HEALTHY_UNLOCKED,
                            -> false
                        }
                    }
                }
                val uc = AppLockUseCase(repo = dynamicRepo, clock = clock)

                if (activeInMemLockout) {
                    val savedScenario = currentScenario
                    currentScenario = StorageScenario.HEALTHY_LOCKED
                    repeat(5) { uc.verifyPin("0000") }
                    currentScenario = savedScenario
                }

                val gen = uc.currentLockGeneration()
                if (staleGen) {
                    uc.lockSession()
                }

                val result = uc.recoverFromCorruptedStorage(
                    systemAuthVerified = systemAuthVerified,
                    canUseBiometric = canUseBio,
                    expectedLockGeneration = gen,
                )

                when {
                    staleGen -> {
                        result shouldBe CorruptionRecoveryResult.StaleGeneration
                        resetCallCount shouldBe 0
                    }
                    activeInMemLockout -> {
                        result.shouldBeInstanceOf<CorruptionRecoveryResult.LockedOut>()
                        resetCallCount shouldBe 0
                    }
                    canUseBio && !systemAuthVerified -> {
                        result shouldBe CorruptionRecoveryResult.RequiresSystemAuth
                        resetCallCount shouldBe 0
                    }
                    scenario == StorageScenario.IO_ERROR -> {
                        result.shouldBeInstanceOf<CorruptionRecoveryResult.Failed>()
                            .failure shouldBe AppLockStorageFailureKind.IO_ERROR
                        uc.currentState().isLocked.shouldBeTrue()
                    }
                    scenario == StorageScenario.HEALTHY_LOCKED -> {
                        val notCorrupt = result.shouldBeInstanceOf<CorruptionRecoveryResult.NotCorrupted>()
                        notCorrupt.state.isEnabled.shouldBeTrue()
                        notCorrupt.state.isLocked.shouldBeTrue()
                        currentScenario shouldBe StorageScenario.HEALTHY_LOCKED
                    }
                    scenario == StorageScenario.HEALTHY_UNLOCKED -> {
                        val notCorrupt = result.shouldBeInstanceOf<CorruptionRecoveryResult.NotCorrupted>()
                        notCorrupt.state.isEnabled.shouldBeFalse()
                        notCorrupt.state.isLocked.shouldBeFalse()
                    }
                    scenario == StorageScenario.CORRUPTED -> {
                        val ok = result.shouldBeInstanceOf<CorruptionRecoveryResult.Recovered>()
                        ok.state.isEnabled.shouldBeFalse()
                        ok.state.isLocked.shouldBeFalse()
                        ok.state.storageFailure.shouldBeNull()
                        currentScenario shouldBe StorageScenario.HEALTHY_UNLOCKED
                    }
                }
            }
        }

    @Test
    fun `B03 verifyPin racing with mid-flight lockSession must not unlock session`() = runBugProperty(
        bugId = "B03",
        testName = "verify_pin_mid_flight_lock_session_cannot_unlock",
        iterations = 1,
    ) { _ ->
        val enteredVerify = CompletableDeferred<Unit>()
        val releaseVerify = CompletableDeferred<Unit>()
        val gatedRepo = object : AppLockRepositoryPort {
            var failed = 0
            var wallUntil = 0L
            var elapsedUntil = 0L
            override suspend fun isLockEnabled(): Boolean = true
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
                enteredVerify.complete(Unit)
                releaseVerify.await()
                return pin == "1234"
            }
        }
        val clock = TestClockPort(initialEpochMs = 1_760_000_000_000L, initialElapsedMs = 50_000L)
        val useCase = AppLockUseCase(repo = gatedRepo, clock = clock)

        coroutineScope {
            val verifyJob = async(Dispatchers.Default) { useCase.verifyPin("1234") }
            withTimeout(3_000L) { enteredVerify.await() }
            // Screen turns off mid-PBKDF2 -> process-level screen-off listener calls lockSession().
            useCase.lockSession()
            releaseVerify.complete(Unit)
            val res = withTimeout(3_000L) { verifyJob.await() }
            val stale = res.shouldBeInstanceOf<PinVerifyResult.Stale>()
            stale.state.isLocked.shouldBeTrue()
            useCase.currentState().isLocked.shouldBeTrue()
            gatedRepo.failed shouldBe 0
        }

        // Stale generation passed to unlockWithBiometric, verifyPin(relockOnFailure=false), and recoverFromNoCredentialDeadlock.
        val staleGen = useCase.currentLockGeneration()
        useCase.lockSession()

        val staleBio = useCase.unlockWithBiometric(expectedLockGeneration = staleGen)
            .shouldBeInstanceOf<PinVerifyResult.Stale>()
        staleBio.state.isLocked.shouldBeTrue()
        useCase.currentState().isLocked.shouldBeTrue()

        val staleReauth = useCase.verifyPin("1234", relockOnFailure = false, expectedLockGeneration = staleGen)
            .shouldBeInstanceOf<PinVerifyResult.Stale>()
        staleReauth.state.isLocked.shouldBeTrue()
        useCase.currentState().isLocked.shouldBeTrue()

        // Fresh generation still unlocks cleanly.
        val freshGen = useCase.currentLockGeneration()
        val ok = useCase.verifyPin("1234", expectedLockGeneration = freshGen)
            .shouldBeInstanceOf<PinVerifyResult.Unlocked>()
        ok.state.isLocked.shouldBeFalse()
        useCase.currentState().isLocked.shouldBeFalse()

        // Concurrent Dispatchers.Default race: lockSession() must NEVER lose to an earlier-gen unlock.
        val fastRepo = FakeAppLockRepository(enabled = true, correctPin = "1234", pinPresent = true)
        val stressUseCase = AppLockUseCase(repo = fastRepo, clock = clock)
        repeat(60) { iter ->
            stressUseCase.lockSession()
            val gen = stressUseCase.currentLockGeneration()
            coroutineScope {
                val unlockJob = async(Dispatchers.Default) {
                    when (iter % 3) {
                        0 -> stressUseCase.verifyPin("1234", expectedLockGeneration = gen)
                        1 -> stressUseCase.unlockWithBiometric(expectedLockGeneration = gen)
                        else -> stressUseCase.markSessionUnlockedOnEnable(expectedLockGeneration = gen)
                    }
                }
                val lockJob = async(Dispatchers.Default) {
                    stressUseCase.lockSession()
                }
                unlockJob.await()
                lockJob.await()
            }
            // Regardless of thread scheduling, because lockSession() always ran with gen -> gen+1,
            // an attempt bound to `gen` can NEVER leave the session unlocked after lockJob completes.
            stressUseCase.currentState().isLocked.shouldBeTrue()
        }
    }

    private sealed class HealthStep {
        data class Fail(val kind: Int, val dtMs: Long) : HealthStep()
        data class Heartbeat(val dtMs: Long) : HealthStep()
        data class CheckStaleness(val dtMs: Long) : HealthStep()
    }

    private val healthStepArb: Arb<HealthStep> = Arb.choice(
        Arb.bind(Arb.int(0..2), Arb.element(1_000L, 10_000L, 60_000L)) { k, dt -> HealthStep.Fail(k, dt) },
        Arb.element(1_000L, 10_000L, 60_000L).map { HealthStep.Heartbeat(it) },
        Arb.element(1_000L, 100_000L, 200_000L).map { HealthStep.CheckStaleness(it) },
    )

    @Test
    fun `BUG-DOM-14 RootHealthStateMachine emits alert at most once per outage and resets cleanly on heartbeat`() = runBugProperty(
        bugId = "BUG-DOM-14",
        testName = "root_health_state_machine_once_per_outage",
    ) { config ->
        checkAll(
            config,
            Arb.int(1..6),
            Arb.element(30_000L, 120_000L, 180_000L),
            Arb.list(healthStepArb, 1..100),
        ) { threshold, timeoutMs, steps ->
            val clock = TestClockPort(initialElapsedMs = 1_000L)
            val alerts = mutableListOf<String>()
            var recoveries = 0
            val sm = RootHealthStateMachine(
                config = RootHealthConfig(
                    failureThreshold = threshold,
                    heartbeatTimeoutMs = timeoutMs,
                    alertCooldownMs = 0L,
                ),
                clock = clock,
                onSilentDeathAlert = { _, reason -> alerts += reason },
                onRecovered = { recoveries += 1 },
            )

            var alertsInCurrentOutage = 0
            var wasAlerted = false
            var consecutiveFails = 0

            for (step in steps) {
                when (step) {
                    is HealthStep.Fail -> {
                        clock.advanceElapsed(step.dtMs)
                        val transition = when (step.kind) {
                            0 -> sm.recordServiceFailure("io")
                            1 -> sm.recordWatchdogRestart("eof")
                            else -> sm.recordProcessKill("oom")
                        }
                        consecutiveFails += 1
                        transition.snapshot.consecutiveFailures shouldBe consecutiveFails
                        transition.recoveredFromAlert.shouldBeFalse()
                        if (transition.shouldEmitAlert) {
                            transition.alertReason.shouldNotBeNull()
                            alertsInCurrentOutage += 1
                            alertsInCurrentOutage shouldBe 1 // NEVER spam within one outage!
                            wasAlerted.shouldBeFalse()
                        }
                        if (consecutiveFails >= threshold) {
                            transition.snapshot.status shouldBe RootHealthStatus.SILENT_DEATH_ALERTED
                            transition.snapshot.alertActive.shouldBeTrue()
                            // Must have emitted exactly once once threshold reached in this outage.
                            alertsInCurrentOutage shouldBe 1
                            wasAlerted = true
                        }
                    }

                    is HealthStep.Heartbeat -> {
                        clock.advanceElapsed(step.dtMs)
                        val prevRecoveries = recoveries
                        val transition = sm.recordHealthyHeartbeat()
                        transition.shouldEmitAlert.shouldBeFalse()
                        transition.alertReason.shouldBeNull()
                        transition.snapshot.status shouldBe RootHealthStatus.HEALTHY
                        transition.snapshot.consecutiveFailures shouldBe 0
                        transition.snapshot.totalFailuresSinceRecovery shouldBe 0
                        transition.snapshot.alertActive.shouldBeFalse()
                        if (wasAlerted) {
                            transition.recoveredFromAlert.shouldBeTrue()
                            recoveries shouldBe (prevRecoveries + 1)
                        } else {
                            transition.recoveredFromAlert.shouldBeFalse()
                            recoveries shouldBe prevRecoveries
                        }
                        consecutiveFails = 0
                        alertsInCurrentOutage = 0
                        wasAlerted = false
                    }

                    is HealthStep.CheckStaleness -> {
                        clock.advanceElapsed(step.dtMs)
                        val beforeLastHealthy = sm.currentSnapshot().lastHealthyAtMs
                        val transition = sm.checkStaleness()
                        if (transition.shouldEmitAlert) {
                            alertsInCurrentOutage += 1
                            alertsInCurrentOutage shouldBe 1
                            wasAlerted.shouldBeFalse()
                            wasAlerted = true
                            transition.snapshot.alertActive.shouldBeTrue()
                            transition.snapshot.status shouldBe RootHealthStatus.SILENT_DEATH_ALERTED
                        } else if (beforeLastHealthy != null && (clock.elapsedRealtimeMs() - beforeLastHealthy) >= timeoutMs) {
                            // Already alerted in this outage -> no spam.
                            wasAlerted.shouldBeTrue()
                            transition.snapshot.alertActive.shouldBeTrue()
                        }
                    }
                }
            }

            // Pure reducer invariant: fresh outage after heartbeat resets & alerts identically.
            val recoveredSnap = RootHealthStateMachine.reduce(
                sm.currentSnapshot(),
                RootHealthEvent.HealthyHeartbeat(clock.elapsedRealtimeMs() + 1_000L),
                RootHealthConfig(failureThreshold = threshold),
            ).snapshot
            recoveredSnap.status shouldBe RootHealthStatus.HEALTHY
            recoveredSnap.consecutiveFailures shouldBe 0
            recoveredSnap.alertActive.shouldBeFalse()

            var cur: RootHealthSnapshot = recoveredSnap
            var freshAlerts = 0
            repeat(threshold + 3) { idx ->
                val tr = RootHealthStateMachine.reduce(
                    cur,
                    RootHealthEvent.ServiceFailure("again", clock.elapsedRealtimeMs() + 2_000L + idx * 100L),
                    RootHealthConfig(failureThreshold = threshold),
                )
                if (tr.shouldEmitAlert) freshAlerts += 1
                cur = tr.snapshot
            }
            freshAlerts shouldBe 1
            // Total alerts triggered equals recoveries + (1 if currently alerted else 0).
            alerts.size shouldBe (recoveries + if (wasAlerted) 1 else 0)
        }
    }
}
