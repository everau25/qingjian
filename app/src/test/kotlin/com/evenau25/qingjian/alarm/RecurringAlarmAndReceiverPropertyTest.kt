/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.alarm

import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.usecase.RecurringRuleFailure
import com.evenau25.qingjian.domain.usecase.RecurringRunSummary
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * `BUG-009`: Alarm scheduling & receiver fault-isolation tests.
 * - Rescheduling at 08:05 with a completed 08:00 rule (now next day) and an upcoming 22:00 rule
 *   schedules today at 22:00.
 * - Broken overdue rules passed via `excludedRuleIds` never trigger an infinite 1-minute alarm loop.
 * - `RecurringRuleReceiver.executeRecurringSweep` catches non-cancellation exceptions, records
 *   diagnostics, still reschedules healthy alarms, and propagates `CancellationException`.
 */
class RecurringAlarmAndReceiverPropertyTest {

    private class StubClock(private val epochMs: Long, private val zone: ZoneId) : ClockPort {
        override fun nowMillis(): Long = epochMs
        override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId = zone
        override fun elapsedRealtimeMs(): Long = 0L
    }

    private class StubRecurringRepo(
        private val rules: List<RecurringRule>,
        private val throwOnGetAll: Throwable? = null,
    ) : RecurringRepositoryPort {
        override fun observeAll(): Flow<List<RecurringRule>> = flowOf(rules)
        override suspend fun getAll(): List<RecurringRule> {
            throwOnGetAll?.let { throw it }
            return rules
        }
        override suspend fun getById(id: Long): RecurringRule? = rules.firstOrNull { it.id == id }
        override suspend fun getDueRules(upToEpochDay: Long): List<RecurringRule> =
            rules.filter { it.isEnabled && it.nextDueEpochDay <= upToEpochDay }
        override suspend fun upsert(rule: RecurringRule): Long = rule.id
        override suspend fun advanceSchedule(ruleId: Long, nextDueEpochDay: Long, lastExecutedEpochDay: Long) = Unit
        override suspend fun deleteById(id: Long) = Unit
        override suspend fun clearAll() = Unit
    }

    private fun sampleRule(
        id: Long,
        nextDueDate: LocalDate,
        timeOfDayMinutes: Int,
        enabled: Boolean = true,
    ): RecurringRule = RecurringRule(
        id = id,
        uid = "rule-$id",
        name = "规则$id",
        ledgerId = 1L,
        type = TransactionKind.EXPENSE,
        amountCents = 1_000L,
        accountId = 1L,
        frequency = RecurrenceFrequency.DAILY,
        startEpochDay = nextDueDate.toEpochDay(),
        nextDueEpochDay = nextDueDate.toEpochDay(),
        timeOfDayMinutes = timeOfDayMinutes,
        isEnabled = enabled,
    )

    @Test
    fun `BUG-009 alarm scheduler targets same-day 22-00 at 08-05 and excludes failed rules to prevent infinite loop`() = runBugProperty(
        bugId = "BUG-009",
        testName = "alarm_scheduler_same_day_evening_and_failed_rule_exclusion",
    ) { config ->
        val zone = ZoneId.of("Asia/Shanghai")
        checkAll(config, SyntheticArbs.localDate(2024, 2029)) { today ->
            val at0805 = ZonedDateTime.of(today, java.time.LocalTime.of(8, 5), zone)
            val expected2200Ms = ZonedDateTime.of(today, java.time.LocalTime.of(22, 0), zone).toInstant().toEpochMilli()

            val badOverdueRule = sampleRule(id = 1L, nextDueDate = today, timeOfDayMinutes = 8 * 60)
            val completedMorningRule = sampleRule(id = 2L, nextDueDate = today.plusDays(1), timeOfDayMinutes = 8 * 60)
            val pendingEveningRule = sampleRule(id = 3L, nextDueDate = today, timeOfDayMinutes = 22 * 60)

            // Healthy rules only -> 08:05 reschedules to today 22:00.
            AlarmScheduler.computeNextRecurringTriggerMs(
                rules = listOf(completedMorningRule, pendingEveningRule),
                nowZdt = at0805,
            ) shouldBe expected2200Ms

            // With bad overdue rule excluded after failure -> still schedules today 22:00 (no 1-min tight loop!).
            AlarmScheduler.computeNextRecurringTriggerMs(
                rules = listOf(badOverdueRule, completedMorningRule, pendingEveningRule),
                nowZdt = at0805,
                excludedRuleIds = setOf(badOverdueRule.id),
            ) shouldBe expected2200Ms

            // When the ONLY enabled rule failed -> returns null (cancels recurring alarm, zero infinite wakeup loop).
            AlarmScheduler.computeNextRecurringTriggerMs(
                rules = listOf(badOverdueRule),
                nowZdt = at0805,
                excludedRuleIds = setOf(badOverdueRule.id),
            ).shouldBeNull()
        }
    }

    @Test
    fun `BUG-009 receiver sweep logs partial failures, reschedules excluding failed rules, and isolates non-cancellation errors`() = runTest {
        val zone = ZoneId.of("Asia/Shanghai")
        val today = LocalDate.of(2026, 6, 15)
        val at0805 = ZonedDateTime.of(today, java.time.LocalTime.of(8, 5), zone)
        val clock = StubClock(at0805.toInstant().toEpochMilli(), zone)

        val badRule = sampleRule(id = 10L, nextDueDate = today, timeOfDayMinutes = 8 * 60)
        val eveningRule = sampleRule(id = 20L, nextDueDate = today, timeOfDayMinutes = 22 * 60)
        val repo = StubRecurringRepo(listOf(badRule, eveningRule))

        // 1. Partial failure in runDue records diagnostic and excludes bad rule when rescheduling.
        val events1 = mutableListOf<Triple<String, String, String>>()
        var capturedExcluded: Set<Long>? = null
        var capturedNextTrigger: Long? = null
        RecurringRuleReceiver.executeRecurringSweep(
            runDue = {
                RecurringRunSummary(
                    evaluatedRules = 2,
                    createdTransactionIds = emptyList(),
                    skippedDuplicates = 0,
                    failedRules = listOf(RecurringRuleFailure(10L, "rule-10", "所属账本不存在：999")),
                )
            },
            recurringRepo = repo,
            clock = clock,
            diagnostics = CaptureDiagnosticSink { _, stage, outcome, detail ->
                events1 += Triple(stage, outcome, detail)
            },
            reschedule = { rules, nowZdt, excluded ->
                capturedExcluded = excluded
                AlarmScheduler.computeNextRecurringTriggerMs(rules, nowZdt, excluded).also {
                    capturedNextTrigger = it
                }
            },
        )
        events1 shouldHaveSize 1
        events1.single().first shouldBe "run_due"
        events1.single().second shouldBe "partial_failure"
        capturedExcluded shouldBe setOf(10L)
        capturedNextTrigger shouldBe ZonedDateTime.of(today, java.time.LocalTime.of(22, 0), zone).toInstant().toEpochMilli()

        // 2. Unexpected non-cancellation throw in runDue is caught (no process crash) AND reschedule still runs.
        val events2 = mutableListOf<Pair<String, String>>()
        var rescheduleCalled = false
        RecurringRuleReceiver.executeRecurringSweep(
            runDue = { throw IllegalStateException("transient db error") },
            recurringRepo = repo,
            clock = clock,
            diagnostics = CaptureDiagnosticSink { _, stage, outcome, _ ->
                events2 += stage to outcome
            },
            reschedule = { _, _, _ ->
                rescheduleCalled = true
                null
            },
        )
        events2 shouldBe listOf("run_due" to "error")
        rescheduleCalled shouldBe true

        // 3. CancellationException is NEVER swallowed.
        shouldThrow<CancellationException> {
            RecurringRuleReceiver.executeRecurringSweep(
                runDue = { throw CancellationException("timeout") },
                recurringRepo = repo,
                clock = clock,
                diagnostics = CaptureDiagnosticSink.NoOp,
                reschedule = { _, _, _ -> null },
            )
        }
    }

    @Test
    fun `P1-6 runDue timeout still executes reschedule in finally with independent fallback budget and onReceive cancels temporary scope`() = runTest {
        val zone = ZoneId.of("Asia/Shanghai")
        val today = LocalDate.of(2026, 6, 15)
        val at0805 = ZonedDateTime.of(today, java.time.LocalTime.of(8, 5), zone)
        val clock = StubClock(at0805.toInstant().toEpochMilli(), zone)
        val eveningRule = sampleRule(id = 20L, nextDueDate = today, timeOfDayMinutes = 22 * 60)
        val repo = StubRecurringRepo(listOf(eveningRule))

        // 1. Even if runDue hangs past the old 8.5s receiver cap (e.g. 9s), runDue times out independently at 6s
        //    and reschedule() STILL runs inside finally so future recurring alarms are never permanently lost.
        val events = mutableListOf<Pair<String, String>>()
        var rescheduleCalled = false
        var scheduledTriggerMs: Long? = null
        withTimeoutOrNull(8_500L) {
            RecurringRuleReceiver.executeRecurringSweep(
                runDue = {
                    delay(9_000L)
                    RecurringRunSummary(1, emptyList(), 0)
                },
                recurringRepo = repo,
                clock = clock,
                diagnostics = CaptureDiagnosticSink { _, stage, outcome, _ ->
                    events += stage to outcome
                },
                reschedule = { rules, nowZdt, excluded ->
                    rescheduleCalled = true
                    AlarmScheduler.computeNextRecurringTriggerMs(rules, nowZdt, excluded).also {
                        scheduledTriggerMs = it
                    }
                },
            )
        }
        rescheduleCalled shouldBe true
        scheduledTriggerMs shouldBe ZonedDateTime.of(today, java.time.LocalTime.of(22, 0), zone).toInstant().toEpochMilli()
        events shouldBe listOf("run_due" to "timeout")

        // 2. Even on explicit CancellationException in runDue, finally still runs reschedule with NonCancellable and rethrows.
        var rescheduledOnCancel = false
        shouldThrow<CancellationException> {
            RecurringRuleReceiver.executeRecurringSweep(
                runDue = { throw CancellationException("external_cancel") },
                recurringRepo = repo,
                clock = clock,
                diagnostics = CaptureDiagnosticSink.NoOp,
                reschedule = { _, _, _ ->
                    rescheduledOnCancel = true
                    null
                },
            )
        }
        rescheduledOnCancel shouldBe true

        // 3. Source-level guard: RecurringRuleReceiver cancels its temporary CoroutineScope in finally.
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        var repoRoot: File? = null
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile) {
                repoRoot = dir
                break
            }
            val child = File(dir, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                repoRoot = child
                break
            }
            dir = dir.parentFile
        }
        val receiverSrc = File(
            requireNotNull(repoRoot),
            "app/src/main/java/com/evenau25/qingjian/alarm/RecurringRuleReceiver.kt",
        ).readText(Charsets.UTF_8)
        receiverSrc.contains("scope.cancel()") shouldBe true
        receiverSrc.contains("NonCancellable") shouldBe true
    }
}
