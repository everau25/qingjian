/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import android.content.Intent
import android.view.WindowManager
import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.RawDeepLinkExtras
import com.evenau25.qingjian.applySecureWindowFlag
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.resolveDeepLinkFromExtras
import com.evenau25.qingjian.shouldApplyFlagSecure
import com.evenau25.qingjian.shouldDispatchLaunchIntent
import com.evenau25.qingjian.ui.nav.AppDeepLink
import com.evenau25.qingjian.ui.nav.resolveOpenAddPrefill
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit & property-based tests covering:
 * - `P1-6`: Dynamic `WindowManager.LayoutParams.FLAG_SECURE` policy tied to
 *   `prefs.biometricLockEnabled` on `MainActivity` (which stays a `ComponentActivity`).
 * - `P1-1a`: `LedgerViewModel` midnight-aligned `clockTicker` (`computeDelayUntilNextMidnightMs` /
 *   `buildMidnightClockTicker`) and off-main `.flowOn(Dispatchers.Default)` pipeline.
 */
@OptIn(ExperimentalKotest::class, ExperimentalCoroutinesApi::class)
class MainActivityAndUiFlowPolicyTest {

    private companion object {
        val TEST_ZONES: List<ZoneId> = listOf(
            ZoneId.of("Asia/Shanghai"),
            ZoneOffset.UTC,
            ZoneId.of("America/Los_Angeles"),
            ZoneId.of("America/New_York"),
            ZoneId.of("Europe/Berlin"),
            ZoneId.of("America/Havana"),
            ZoneId.of("Asia/Kolkata"),
            ZoneId.of("Asia/Kathmandu"),
            ZoneId.of("Pacific/Chatham"),
            ZoneOffset.ofTotalSeconds(10),
        )
    }

    @Test
    fun `P1-6 shouldApplyFlagSecure and applySecureWindowFlag toggle FLAG_SECURE without disturbing other flags`() =
        runBugProperty(
            bugId = "P1-6",
            testName = "flag_secure_dynamic_toggle_policy",
        ) { config ->
            val secureFlag = WindowManager.LayoutParams.FLAG_SECURE

            checkAll(
                config.copy(iterations = 2),
                Exhaustive.boolean(),
            ) { lockEnabled ->
                shouldApplyFlagSecure(lockEnabled) shouldBe lockEnabled

                val added = mutableListOf<Int>()
                val cleared = mutableListOf<Int>()
                val result = applySecureWindowFlag(
                    biometricLockEnabled = lockEnabled,
                    addFlag = { added += it },
                    clearFlag = { cleared += it },
                )

                result shouldBe lockEnabled
                if (lockEnabled) {
                    added shouldContainExactly listOf(secureFlag)
                    cleared.shouldBeEmpty()
                } else {
                    added.shouldBeEmpty()
                    cleared shouldContainExactly listOf(secureFlag)
                }
            }

            // Arbitrary dynamic toggle sequences preserve all unrelated window flags.
            checkAll(
                config,
                Arb.int(),
                Arb.list(Arb.boolean(), 1..20),
            ) { rawInitialFlags, toggles ->
                val unrelatedMask = rawInitialFlags and secureFlag.inv()
                var currentFlags = rawInitialFlags

                for (enabled in toggles) {
                    applySecureWindowFlag(
                        biometricLockEnabled = enabled,
                        addFlag = { flag -> currentFlags = currentFlags or flag },
                        clearFlag = { flag -> currentFlags = currentFlags and flag.inv() },
                    ) shouldBe enabled

                    ((currentFlags and secureFlag) != 0) shouldBe enabled
                    (currentFlags and secureFlag.inv()) shouldBe unrelatedMask
                }
            }
        }

    @Test
    fun `P1-6 MainActivity wires FLAG_SECURE to biometricLockEnabled and keeps ComponentActivity`() {
        val mainActivityFile = File(
            locateRepoRoot(),
            "app/src/main/java/com/evenau25/qingjian/MainActivity.kt",
        )
        require(mainActivityFile.isFile) { "Missing MainActivity.kt at ${mainActivityFile.absolutePath}" }
        val source = mainActivityFile.readText(Charsets.UTF_8)

        source shouldContain "class MainActivity : ComponentActivity()"
        source shouldContain "WindowManager.LayoutParams.FLAG_SECURE"
        source shouldContain "syncSecureWindowFlag(qingJianApp.preferencesRepository.current.biometricLockEnabled)"
        source shouldContain "syncSecureWindowFlag(prefs.biometricLockEnabled)"
        source shouldNotContain "window.attributes.y"
    }

    @Test
    fun `P1-1a computeDelayUntilNextMidnightMs handles normal times, 23-59-59, exact midnight, and DST transitions`() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val day = LocalDate.of(2026, 6, 15)

        // Normal daytime: 10:00:00.000 -> 14 hours exactly.
        val at1000 = ZonedDateTime.of(day, LocalTime.of(10, 0, 0), shanghai).toInstant().toEpochMilli()
        computeDelayUntilNextMidnightMs(at1000, shanghai) shouldBe 14L * 3_600_000L

        // Exact midnight: 00:00:00.000 -> full 24 hours.
        val atMidnight = day.atStartOfDay(shanghai).toInstant().toEpochMilli()
        computeDelayUntilNextMidnightMs(atMidnight, shanghai) shouldBe 24L * 3_600_000L

        // 23:59:59.000 -> exactly 1 second.
        val at235959 = ZonedDateTime.of(day, LocalTime.of(23, 59, 59), shanghai).toInstant().toEpochMilli()
        computeDelayUntilNextMidnightMs(at235959, shanghai) shouldBe 1_000L

        // Sub-second before midnight -> clamped to MIN_MIDNIGHT_TICK_DELAY_MS and lands on next day.
        for (extraMs in listOf(1L, 500L, 999L)) {
            val subSecondMs = at235959 + extraMs
            val delayMs = computeDelayUntilNextMidnightMs(subSecondMs, shanghai)
            delayMs shouldBe MIN_MIDNIGHT_TICK_DELAY_MS
            Instant.ofEpochMilli(subSecondMs + delayMs).atZone(shanghai).toLocalDate() shouldBe day.plusDays(1)
        }

        // DST spring-forward 23-hour day (America/Los_Angeles 2026-03-08: 02:00 -> 03:00).
        val la = ZoneId.of("America/Los_Angeles")
        val springDay = LocalDate.of(2026, 3, 8)
        val springMidnightMs = springDay.atStartOfDay(la).toInstant().toEpochMilli()
        computeDelayUntilNextMidnightMs(springMidnightMs, la) shouldBe 23L * 3_600_000L
        val spring0130Ms = ZonedDateTime.of(springDay, LocalTime.of(1, 30), la).toInstant().toEpochMilli()
        computeDelayUntilNextMidnightMs(spring0130Ms, la) shouldBe (21L * 3_600_000L + 30L * 60_000L)

        // DST fall-back 25-hour day (America/Los_Angeles 2026-11-01: 01:00..02:00 repeats).
        val fallDay = LocalDate.of(2026, 11, 1)
        val fallMidnightMs = fallDay.atStartOfDay(la).toInstant().toEpochMilli()
        computeDelayUntilNextMidnightMs(fallMidnightMs, la) shouldBe 25L * 3_600_000L
        val ambiguousLocal = LocalDateTime.of(fallDay, LocalTime.of(1, 30))
        val first0130Ms = ambiguousLocal.atZone(la).withEarlierOffsetAtOverlap().toInstant().toEpochMilli()
        val second0130Ms = ambiguousLocal.atZone(la).withLaterOffsetAtOverlap().toInstant().toEpochMilli()
        computeDelayUntilNextMidnightMs(first0130Ms, la) shouldBe (23L * 3_600_000L + 30L * 60_000L)
        computeDelayUntilNextMidnightMs(second0130Ms, la) shouldBe (22L * 3_600_000L + 30L * 60_000L)

        // DST spring-forward AT MIDNIGHT (America/Havana 2026-03-08 starts at 01:00-04:00).
        val havana = ZoneId.of("America/Havana")
        val havanaBeforeMidnight = ZonedDateTime.of(
            LocalDate.of(2026, 3, 7),
            LocalTime.of(23, 59, 59),
            havana,
        ).toInstant().toEpochMilli()
        val havanaBoundaryDelay = computeDelayUntilNextMidnightMs(havanaBeforeMidnight, havana)
        havanaBoundaryDelay shouldBe 1_000L
        Instant.ofEpochMilli(havanaBeforeMidnight + havanaBoundaryDelay).atZone(havana).toLocalDate() shouldBe
            LocalDate.of(2026, 3, 8)
        val havanaSpringStart = LocalDate.of(2026, 3, 8).atStartOfDay(havana).toInstant().toEpochMilli()
        computeDelayUntilNextMidnightMs(havanaSpringStart, havana) shouldBe 23L * 3_600_000L

        // Non-integer and non-30s-aligned offsets.
        for (zone in listOf(ZoneId.of("Asia/Kolkata"), ZoneId.of("Asia/Kathmandu"), ZoneOffset.ofTotalSeconds(10))) {
            val nowMs = ZonedDateTime.of(day, LocalTime.of(18, 15, 30), zone).toInstant().toEpochMilli()
            val delayMs = computeDelayUntilNextMidnightMs(nowMs, zone)
            val expectedMs = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - nowMs
            delayMs shouldBe expectedMs
            Instant.ofEpochMilli(nowMs + delayMs).atZone(zone).toLocalDate() shouldBe day.plusDays(1)
        }
    }

    @Test
    fun `P1-1a computeDelayUntilNextMidnightMs always lands on next local day with safe floor across timezones`() =
        runBugProperty(
            bugId = "P1-1a",
            testName = "midnight_delay_next_day_and_floor_invariant",
        ) { config ->
            val zoneArb = Arb.element(TEST_ZONES)
            val subSecondMsArb = Arb.long(0L..999L).withEdgecases(0L, 1L, 500L, 999L)

            checkAll(
                config,
                zoneArb,
                SyntheticArbs.localDateTime2000To2099(),
                subSecondMsArb,
            ) { zone, localDateTime, subSecondMs ->
                val nowMs = localDateTime.atZone(zone).toInstant().toEpochMilli() + subSecondMs
                val resolvedDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
                val nextDayStartMs = resolvedDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val rawDelay = nextDayStartMs - nowMs

                val delayMs = computeDelayUntilNextMidnightMs(nowMs, zone)

                delayMs shouldBeGreaterThanOrEqual MIN_MIDNIGHT_TICK_DELAY_MS
                delayMs shouldBeLessThanOrEqual (26L * 3_600_000L)
                delayMs shouldBe maxOf(rawDelay, MIN_MIDNIGHT_TICK_DELAY_MS)
                Instant.ofEpochMilli(nowMs + delayMs).atZone(zone).toLocalDate() shouldBe resolvedDate.plusDays(1)
            }
        }

    @Test
    fun `P1-1a buildMidnightClockTicker suspends until local midnight without 30s idle polling`() = runTest {
        val zone = ZoneId.of("Asia/Shanghai")
        val day = LocalDate.of(2026, 6, 15)
        val startMs = ZonedDateTime.of(day, LocalTime.of(10, 0, 0), zone).toInstant().toEpochMilli()
        val ticker = buildMidnightClockTicker(
            nowMillis = { startMs + testScheduler.currentTime },
            zoneId = { zone },
        )

        val emissions = mutableListOf<Long>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            ticker.collect { emissions += it }
        }

        // Immediate initial emission.
        emissions shouldHaveSize 1
        Instant.ofEpochMilli(emissions.last()).atZone(zone).toLocalDate() shouldBe day

        // No 30-second idle polling for the entire remaining 14 hours before midnight.
        advanceTimeBy(30_000L)
        runCurrent()
        emissions shouldHaveSize 1

        advanceTimeBy(14L * 3_600_000L - 30_000L - 1L)
        runCurrent()
        emissions shouldHaveSize 1

        // Crosses exact local midnight -> fires once for the next day.
        advanceTimeBy(1L)
        runCurrent()
        emissions shouldHaveSize 2
        Instant.ofEpochMilli(emissions.last()).atZone(zone).toLocalDate() shouldBe day.plusDays(1)

        // Remains quiet across the entire next 24-hour day until the following midnight.
        advanceTimeBy(24L * 3_600_000L - 1L)
        runCurrent()
        emissions shouldHaveSize 2

        advanceTimeBy(1L)
        runCurrent()
        emissions shouldHaveSize 3
        Instant.ofEpochMilli(emissions.last()).atZone(zone).toLocalDate() shouldBe day.plusDays(2)

        collector.cancel()
    }

    @Test
    fun `P1-1a LedgerViewModel uiState offloads projection via flowOn(Dispatchers Default) and removes 30s polling`() {
        // Runtime check: applying .flowOn(Dispatchers.Default) runs buildRecoverableUiStateFlow upstream off caller thread.
        val callerThread = Thread.currentThread().name
        val upstreamThread = AtomicReference<String?>(null)
        val initial = MainUiState(isLoaded = false)

        val state = runBlocking {
            buildRecoverableUiStateFlow(
                initialState = initial,
                streamEpoch = MutableStateFlow(0L),
                errorMessage = MutableStateFlow<String?>(null),
                upstreamFailed = AtomicBoolean(false),
            ) {
                flow {
                    upstreamThread.set(Thread.currentThread().name)
                    emit(initial.copy(isLoaded = true, viewKey = "off-main"))
                }
            }
                .flowOn(Dispatchers.Default)
                .first { it.isLoaded }
        }

        state.isLoaded.shouldBeTrue()
        state.viewKey shouldBe "off-main"
        val workerThread = upstreamThread.get()
        workerThread shouldNotBe null
        workerThread shouldNotBe callerThread
        workerThread.orEmpty() shouldContain "DefaultDispatcher"

        // Source-level wiring check on LedgerViewModel.kt.
        val vmFile = File(
            locateRepoRoot(),
            "app/src/main/java/com/evenau25/qingjian/ui/state/LedgerViewModel.kt",
        )
        require(vmFile.isFile) { "Missing LedgerViewModel.kt at ${vmFile.absolutePath}" }
        val source = vmFile.readText(Charsets.UTF_8)

        source shouldNotContain "CLOCK_TICK_MS"
        source shouldNotContain "30_000L"
        source shouldContain "buildMidnightClockTicker("
        source shouldContain "computeDelayUntilNextMidnightMs("

        val flowOnIdx = source.indexOf(".flowOn(Dispatchers.Default)")
        val stateInIdx = source.indexOf(".stateIn(")
        (flowOnIdx > 0 && stateInIdx > flowOnIdx).shouldBeTrue()
    }

    @Test
    fun `P1-5 MainActivity consumes launch Intent only when savedInstanceState is null, strips extras, and defers prefill token until unlock`() =
        runBugProperty(
            bugId = "P1-5",
            testName = "launch_intent_recreation_guard_and_deferred_prefill_token",
        ) { config ->
            // 1. Property test: shouldDispatchLaunchIntent is true iff savedInstanceState == null AND not from history.
            checkAll(
                config,
                Arb.boolean(),
                Arb.int(),
            ) { hasSavedState, flags ->
                val fromHistory = (flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
                shouldDispatchLaunchIntent(hasSavedState, flags) shouldBe (!hasSavedState && !fromHistory)
            }

            // 2. resolveDeepLinkFromExtras defers prefillToken without eager consumption; resolveOpenAddPrefill consumes once on unlock.
            var seq = 0L
            val openAddLink = resolveDeepLinkFromExtras(
                RawDeepLinkExtras(openAdd = true, prefillToken = 77L),
            ) { ++seq }
            openAddLink shouldBe AppDeepLink.OpenAdd(id = 1L, prefill = null, prefillToken = 77L)

            val storedPrefill = CaptureAddPrefill(
                type = TransactionKind.EXPENSE,
                amountCents = 2_500L,
                ledgerId = 1L,
                categoryId = 2L,
                accountId = 3L,
                refundOfId = null,
                merchant = "测试商户",
                note = "",
                occurredAtMs = 1_760_000_000_000L,
            )
            val consumedTokens = mutableListOf<Long>()
            val resolved = resolveOpenAddPrefill(openAddLink as AppDeepLink.OpenAdd) { token ->
                consumedTokens += token
                if (token == 77L) storedPrefill else null
            }
            resolved shouldBe storedPrefill
            consumedTokens shouldContainExactly listOf(77L)

            // Direct prefill bypasses token lookup.
            val directLink = AppDeepLink.OpenAdd(id = 2L, prefill = storedPrefill, prefillToken = 88L)
            val consumedOnDirect = mutableListOf<Long>()
            resolveOpenAddPrefill(directLink) { token -> consumedOnDirect += token; null } shouldBe storedPrefill
            consumedOnDirect.shouldBeEmpty()

            // Priority order: editTxId > openRootCenter > openAdd/prefillToken > null.
            resolveDeepLinkFromExtras(RawDeepLinkExtras(editTxId = 9L, openRootCenter = true, openAdd = true)) { ++seq } shouldBe
                AppDeepLink.EditTransaction(id = 2L, transactionId = 9L)
            resolveDeepLinkFromExtras(RawDeepLinkExtras(openRootCenter = true, openAdd = true)) { ++seq } shouldBe
                AppDeepLink.OpenRootCenter(id = 3L)
            resolveDeepLinkFromExtras(RawDeepLinkExtras()) { ++seq } shouldBe null

            val repoRoot = locateRepoRoot()
            val mainActivitySrc = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/MainActivity.kt",
            ).readText(Charsets.UTF_8)
            val appRootSrc = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/nav/AppRoot.kt",
            ).readText(Charsets.UTF_8)

            // MainActivity.onCreate MUST only dispatch launch intent when savedInstanceState == null.
            val onCreateStart = mainActivitySrc.indexOf("override fun onCreate(")
            val onCreateEnd = mainActivitySrc.indexOf("setContent {", startIndex = onCreateStart)
            val onCreatePrefix = mainActivitySrc.substring(onCreateStart, onCreateEnd)
            onCreatePrefix shouldContain "savedInstanceState == null"
            onCreatePrefix shouldContain "shouldDispatchLaunchIntent("

            // MainActivity MUST clear one-shot extras after reading and MUST NOT consume prefill token early.
            mainActivitySrc shouldContain "removeExtra(CaptureRuntimeHost.EXTRA_EDIT_TX_ID)"
            mainActivitySrc shouldContain "removeExtra(CaptureRuntimeHost.EXTRA_OPEN_ROOT_CENTER)"
            mainActivitySrc shouldContain "removeExtra(CaptureRuntimeHost.EXTRA_OPEN_ADD)"
            mainActivitySrc shouldContain "removeExtra(QingJianApp.EXTRA_PREFILL_TOKEN)"
            mainActivitySrc shouldNotContain "consumeCapturePrefill("
            mainActivitySrc shouldContain "override fun onSaveInstanceState("

            // AppRoot MUST consume prefillToken strictly after lockGate == AppLockUiGate.UNLOCKED.
            val deepLinkEffectStart = appRootSrc.indexOf("LaunchedEffect(pendingDeepLink?.id, lockGate)")
            val deepLinkEffectEnd = appRootSrc.indexOf("onConsumeDeepLink(link.id)", startIndex = deepLinkEffectStart)
            val deepLinkEffectBody = appRootSrc.substring(deepLinkEffectStart, deepLinkEffectEnd)
            val unlockGuardIdx = deepLinkEffectBody.indexOf("if (lockGate != AppLockUiGate.UNLOCKED) return@LaunchedEffect")
            val consumeIdx = deepLinkEffectBody.indexOf("consumeCapturePrefill")
            (unlockGuardIdx >= 0 && consumeIdx > unlockGuardIdx).shouldBeTrue()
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
