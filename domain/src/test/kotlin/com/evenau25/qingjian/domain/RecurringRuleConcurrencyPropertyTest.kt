/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.RecurringSchedule
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.DomainConstraintException
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.usecase.RecurringRuleFailureCode
import com.evenau25.qingjian.domain.usecase.RunRecurringUseCase
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.pbt.runBugPropertySuspend
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Test
import java.time.LocalDate
import java.time.Year
import java.time.YearMonth
import java.time.ZoneId

/**
 * `BUG-DOM-06`: Recurring billing schedule & concurrency property tests.
 * - `anchorDay = 31` across leap and non-leap years (`Jan 31 -> Feb 28/29 -> Mar 31 -> Apr 30 -> May 31`).
 * - `2..16` concurrent `async { runDue(today) }` invocations under `runTest` (with forced suspension yields
 *   on writes) create EXACTLY 1 transaction and advance `nextDueEpochDay > today`.
 */
class RecurringRuleConcurrencyPropertyTest {

    @Test
    fun `BUG-DOM-06 anchorDay=31 advances without drift across leap and non-leap years`() = runBugProperty(
        bugId = "BUG-DOM-06",
        testName = "anchor_day_31_no_drift_leap_and_non_leap",
    ) { config ->
        val yearArb = Arb.element(2020, 2023, 2024, 2025, 2026, 2027, 2028, 2100)
        checkAll(config, yearArb, SyntheticArbs.realisticBillCents(), Arb.boolean()) { year, amount, catchUpAllAtOnce ->
            val zone = ZoneId.of("Asia/Shanghai")
            val start = LocalDate.of(year, 1, 31)
            val end = LocalDate.of(year, 12, 31)
            val clock = TestClockPort(
                initialEpochMs = start.atStartOfDay(zone).toInstant().toEpochMilli(),
                zone = zone,
            )
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val initBalance = 50_000_000L
            val acc = db.seedAccount("a", "房租卡", AccountType.ASSET, initBalance)

            val ruleId = db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rule_anchor31_$year",
                    name = "月底扣款",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = amount,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.MONTHLY,
                    intervalCount = 1,
                    dayOfMonth = 31,
                    startEpochDay = start.toEpochDay(),
                    nextDueEpochDay = start.toEpochDay(),
                ),
            )

            val expectedDates = (1..12).map { m -> YearMonth.of(year, m).atEndOfMonth() }
            if (catchUpAllAtOnce) {
                val res = fixture.recurring.runDue(end)
                res.createdCount shouldBe 12
                res.skippedDuplicates shouldBe 0
            } else {
                for (due in expectedDates) {
                    val res = fixture.recurring.runDue(due)
                    res.createdCount shouldBe 1
                    val updatedRule = db.recurringRepo.getById(ruleId)!!
                    updatedRule.nextDueEpochDay shouldBeGreaterThan due.toEpochDay()
                    // Re-running on same day is strictly idempotent.
                    fixture.recurring.runDue(due).createdCount shouldBe 0
                }
            }

            val createdDueDays = db.txRepo.getAll()
                .map { LocalDate.ofEpochDay(it.recurringDueDay!!) }
                .sorted()
            createdDueDays shouldBe expectedDates
            val expectedFeb = if (Year.isLeap(year.toLong())) 29 else 28
            createdDueDays[1] shouldBe LocalDate.of(year, 2, expectedFeb)
            createdDueDays[2] shouldBe LocalDate.of(year, 3, 31)
            createdDueDays[3] shouldBe LocalDate.of(year, 4, 30)
            createdDueDays[4] shouldBe LocalDate.of(year, 5, 31)

            val finalRule = db.recurringRepo.getById(ruleId)!!
            finalRule.nextDueEpochDay shouldBe LocalDate.of(year + 1, 1, 31).toEpochDay()
            db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (initBalance - 12L * amount)
        }
    }

    @Test
    fun `BUG-DOM-06 concurrent async runDue calls create exactly one transaction and advance nextDueEpochDay past today`() = runTest {
        runBugPropertySuspend(
            bugId = "BUG-DOM-06",
            testName = "concurrent_run_due_single_execution",
        ) { config ->
            checkAll(
                config,
                Arb.int(2..16),
                SyntheticArbs.localDate(2020, 2030),
                SyntheticArbs.realisticBillCents(),
                Arb.int(1..31),
            ) { concurrency, today, amount, anchorDay ->
                val zone = ZoneId.of("Asia/Shanghai")
                val clock = TestClockPort(
                    initialEpochMs = today.atStartOfDay(zone).plusHours(9).toInstant().toEpochMilli(),
                    zone = zone,
                )
                val db = FakeDomainDatabase()
                // Inject yields on every write to maximize coroutine interleaving across callers.
                db.onBeforeWrite = { _, _ -> yield() }
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val initBalance = 5_000_000L
                val acc = db.seedAccount("a", "周期账户", AccountType.ASSET, initBalance)

                val ruleId = db.recurringRepo.upsert(
                    RecurringRule(
                        uid = "rule_concurrent_${today}_${anchorDay}",
                        name = "会员续费",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        frequency = RecurrenceFrequency.MONTHLY,
                        intervalCount = 1,
                        dayOfMonth = anchorDay,
                        startEpochDay = today.toEpochDay(),
                        nextDueEpochDay = today.toEpochDay(),
                    ),
                )

                val summaries = coroutineScope {
                    (1..concurrency).map {
                        async {
                            yield()
                            fixture.recurring.runDue(today)
                        }
                    }.awaitAll()
                }

                summaries.sumOf { it.createdCount } shouldBe 1
                val txs = db.txRepo.getAll()
                txs.size shouldBe 1
                txs.single().recurringRuleId shouldBe ruleId
                txs.single().recurringDueDay shouldBe today.toEpochDay()
                txs.single().amountCents shouldBe amount
                db.recurringRepo.getById(ruleId)!!.nextDueEpochDay shouldBeGreaterThan today.toEpochDay()
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (initBalance - amount)
            }
        }
    }

    @Test
    fun `BUG-DOM-06 pre-existing occurrence for (ruleId, dueDay) is skipped idempotently while advancing schedule`() = runBugProperty(
        bugId = "BUG-DOM-06",
        testName = "preexisting_occurrence_skipped_and_schedule_advanced",
    ) { config ->
        checkAll(config, SyntheticArbs.localDate(2022, 2029), SyntheticArbs.realisticBillCents()) { today, amount ->
            val zone = ZoneId.of("UTC")
            val clock = TestClockPort(today.atStartOfDay(zone).plusHours(8).toInstant().toEpochMilli(), zone)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("a", "钱包", AccountType.ASSET, 1_000_000L)

            val ruleId = db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rule_dup",
                    name = "水电费",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = amount,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.MONTHLY,
                    dayOfMonth = today.dayOfMonth,
                    startEpochDay = today.toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                ),
            )
            // First execution creates the occurrence.
            fixture.recurring.runDue(today).createdCount shouldBe 1
            // Simulate a stale rule whose nextDueEpochDay failed to advance (e.g. restored snapshot).
            db.recurringRepo.advanceSchedule(ruleId, today.toEpochDay(), today.minusMonths(1).toEpochDay())

            val retry = fixture.recurring.runDue(today)
            retry.createdCount shouldBe 0
            retry.skippedDuplicates shouldBe 1
            db.txRepo.getAll().size shouldBe 1
            db.recurringRepo.getById(ruleId)!!.nextDueEpochDay shouldBeGreaterThan today.toEpochDay()
        }
    }

    @Test
    fun `BUG-009 runDue isolates failing rules and respects timeOfDayMinutes on the current date`() = runBugProperty(
        bugId = "BUG-009",
        testName = "per_rule_fault_isolation_and_time_of_day_cutoff",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.localDate(2024, 2029),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
        ) { today, morningAmt, eveningAmt ->
            val zone = ZoneId.of("Asia/Shanghai")
            // Start at 08:00 local time.
            val clock = TestClockPort(
                initialEpochMs = today.atTime(8, 0).atZone(zone).toInstant().toEpochMilli(),
                zone = zone,
            )
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val initBalance = 5_000_000L
            val acc = db.seedAccount("a", "主账户", AccountType.ASSET, initBalance)

            // 1. Broken rule placed FIRST in repo (non-existent ledgerId) MUST NOT block healthy siblings.
            val badRuleId = db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rule_bad_$today",
                    name = "坏规则",
                    ledgerId = 999_999L,
                    type = TransactionKind.EXPENSE,
                    amountCents = morningAmt,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.DAILY,
                    startEpochDay = today.toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                    timeOfDayMinutes = 8 * 60,
                ),
            )
            // 2. Healthy 08:00 rule due immediately at 08:00.
            val morningRuleId = db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rule_morning_$today",
                    name = "早间订阅",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = morningAmt,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.DAILY,
                    startEpochDay = today.toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                    timeOfDayMinutes = 8 * 60,
                ),
            )
            // 3. Healthy 22:00 rule on the SAME day MUST NOT fire early at 08:00.
            val eveningRuleId = db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rule_evening_$today",
                    name = "晚间扣款",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = eveningAmt,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.DAILY,
                    startEpochDay = today.toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                    timeOfDayMinutes = 22 * 60,
                ),
            )

            // 08:00 sweep via default runDue() (clock-aware):
            val morningSummary = fixture.recurring.runDue()
            morningSummary.createdCount shouldBe 1
            morningSummary.failedRules.size shouldBe 1
            morningSummary.failedRules.single().ruleId shouldBe badRuleId
            morningSummary.failedRuleIds shouldBe setOf(badRuleId)
            db.txRepo.getAll().map { it.recurringRuleId } shouldBe listOf(morningRuleId)
            db.recurringRepo.getById(morningRuleId)!!.nextDueEpochDay shouldBe today.plusDays(1).toEpochDay()
            // 22:00 rule remains untouched for today!
            db.recurringRepo.getById(eveningRuleId)!!.nextDueEpochDay shouldBe today.toEpochDay()
            // Broken rule remains rolled back at today.
            db.recurringRepo.getById(badRuleId)!!.nextDueEpochDay shouldBe today.toEpochDay()

            // Advance clock to 22:00: evening rule now executes, bad rule still isolated.
            clock.setNow(today.atTime(22, 0).atZone(zone).toInstant().toEpochMilli())
            val eveningSummary = fixture.recurring.runDue()
            eveningSummary.createdCount shouldBe 1
            eveningSummary.failedRuleIds shouldBe setOf(badRuleId)
            db.txRepo.getAll().map { it.recurringRuleId } shouldBe listOf(morningRuleId, eveningRuleId)
            db.recurringRepo.getById(eveningRuleId)!!.nextDueEpochDay shouldBe today.plusDays(1).toEpochDay()
            db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (initBalance - morningAmt - eveningAmt)
        }
    }

    @Test
    fun `P1-13 runDue refuses to post to archived accounts auto-pauses the rule and isolates healthy siblings`() =
        runBugProperty(
            bugId = "P1-13",
            testName = "runDueBlocksArchivedAccountAutoPausesAndPreservesHealthySiblings",
            iterations = 50,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.localDate(2025, 2029),
                SyntheticArbs.realisticBillCents(),
                Arb.boolean(),
            ) { today, amount, archiveAsTransferTarget ->
                val zone = ZoneId.of("Asia/Shanghai")
                val clock = TestClockPort(
                    initialEpochMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                    zone = zone,
                )
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()

                val archivedBalance = 500_000L
                val activeBalance = 800_000L
                val archivedAcc = db.seedAccount("acc_arch", "已销招行卡", AccountType.ASSET, archivedBalance)
                db.accountRepo.upsert(archivedAcc.copy(isArchived = true))
                val activeAcc = db.seedAccount("acc_act", "主力卡", AccountType.ASSET, activeBalance)

                val archivedRuleId = db.recurringRepo.upsert(
                    RecurringRule(
                        uid = "rule_arch_${today}_$archiveAsTransferTarget",
                        name = "旧卡固定扣款",
                        ledgerId = basics.ledgerId,
                        type = if (archiveAsTransferTarget) TransactionKind.TRANSFER else TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = if (archiveAsTransferTarget) null else basics.foodCategoryId,
                        accountId = if (archiveAsTransferTarget) activeAcc.id else archivedAcc.id,
                        toAccountId = if (archiveAsTransferTarget) archivedAcc.id else null,
                        frequency = RecurrenceFrequency.MONTHLY,
                        dayOfMonth = today.dayOfMonth,
                        startEpochDay = today.toEpochDay(),
                        nextDueEpochDay = today.toEpochDay(),
                        isEnabled = true,
                    ),
                )
                val healthyRuleId = db.recurringRepo.upsert(
                    RecurringRule(
                        uid = "rule_ok_$today",
                        name = "正常订阅",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = basics.foodCategoryId,
                        accountId = activeAcc.id,
                        frequency = RecurrenceFrequency.MONTHLY,
                        dayOfMonth = today.dayOfMonth,
                        startEpochDay = today.toEpochDay(),
                        nextDueEpochDay = today.toEpochDay(),
                        isEnabled = true,
                    ),
                )

                val firstSweep = fixture.recurring.runDue(today)
                firstSweep.createdCount shouldBe 1
                firstSweep.failedRuleIds shouldBe setOf(archivedRuleId)
                firstSweep.failedRules.single().message.contains("已归档") shouldBe true
                db.txRepo.getAll().map { it.recurringRuleId } shouldBe listOf(healthyRuleId)
                db.accountRepo.getById(archivedAcc.id)!!.balanceCents shouldBe archivedBalance
                db.accountRepo.getById(activeAcc.id)!!.balanceCents shouldBe (activeBalance - amount)
                db.recurringRepo.getById(archivedRuleId)!!.isEnabled shouldBe false

                // Subsequent sweep MUST NOT keep failing or retrying the auto-paused rule.
                val secondSweep = fixture.recurring.runDue(today)
                secondSweep.createdCount shouldBe 0
                secondSweep.failedRules.size shouldBe 0
            }
        }

    @Test
    fun `B06 mid-run edit from DAILY to MONTHLY after getDueRules before tx advances nextDue to next month and posts zero tomorrow`() =
        runTest {
            val zone = ZoneId.of("Asia/Shanghai")
            val testDates = listOf(
                LocalDate.of(2026, 6, 15) to 15,
                LocalDate.of(2026, 1, 31) to 31,
                LocalDate.of(2024, 1, 31) to 31,
            )
            for ((today, anchorDay) in testDates) {
                val clock = TestClockPort(
                    initialEpochMs = today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli(),
                    zone = zone,
                )
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val initBalance = 500_000L
                val amount = 2_500L
                val acc = db.seedAccount("a_b06_$today", "日常卡", AccountType.ASSET, initBalance)

                val ruleId = fixture.manage.saveRecurringRule(
                    RecurringRule(
                        uid = "rule_b06_$today",
                        name = "每日转每月",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        frequency = RecurrenceFrequency.DAILY,
                        intervalCount = 1,
                        dayOfMonth = anchorDay,
                        timeOfDayMinutes = 9 * 60,
                        startEpochDay = today.toEpochDay(),
                        nextDueEpochDay = today.toEpochDay(),
                        autoPost = true,
                        isEnabled = true,
                    ),
                )

                val fetchedDueRules = CompletableDeferred<Unit>()
                val editCommitted = CompletableDeferred<Unit>()
                var armed = true
                val gatedRecurringRepo = object : RecurringRepositoryPort by db.recurringRepo {
                    override suspend fun getDueRules(upToEpochDay: Long): List<RecurringRule> {
                        val stale = db.recurringRepo.getDueRules(upToEpochDay)
                        if (armed) {
                            armed = false
                            fetchedDueRules.complete(Unit)
                            editCommitted.await()
                        }
                        return stale
                    }
                }
                val gatedRunRecurring = RunRecurringUseCase(
                    txRunner = db.txRunner,
                    recurringRepo = gatedRecurringRepo,
                    txRepo = db.txRepo,
                    commitTransaction = fixture.commit,
                    clock = clock,
                    accountRepo = db.accountRepo,
                )

                val todaySummary = coroutineScope {
                    val editJob = async {
                        fetchedDueRules.await()
                        val latest = db.recurringRepo.getById(ruleId)!!
                        fixture.manage.saveRecurringRule(latest.copy(frequency = RecurrenceFrequency.MONTHLY))
                        editCommitted.complete(Unit)
                    }
                    val runJob = async { gatedRunRecurring.runDue(today) }
                    val summary = runJob.await()
                    editJob.await()
                    summary
                }

                val expectedNextMonth = RecurringSchedule.advanceDueDate(
                    anchorDay = anchorDay,
                    currentDue = today,
                    freq = RecurrenceFrequency.MONTHLY,
                    interval = 1,
                )
                todaySummary.createdCount shouldBe 1
                todaySummary.failedRules.size shouldBe 0
                db.txRepo.getAll().size shouldBe 1
                db.recurringRepo.getById(ruleId)!!.nextDueEpochDay shouldBe expectedNextMonth.toEpochDay()

                // Tomorrow MUST record 0 transactions!
                val tomorrow = today.plusDays(1)
                val tomorrowSummary = gatedRunRecurring.runDue(tomorrow)
                tomorrowSummary.createdCount shouldBe 0
                db.txRepo.getAll().size shouldBe 1
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (initBalance - amount)
            }
        }

    @Test
    fun `B06 multi-day catch-up backlog honors mid-run edits across frequency endEpochDay disable delete timeOfDay fields and duplicates`() =
        runTest {
            val zone = ZoneId.of("Asia/Shanghai")
            val day1 = LocalDate.of(2026, 6, 10)
            val day5 = day1.plusDays(4)

            // 1. DAILY backlog Day 1..Day 5 edited after Day 1 to MONTHLY (keeping nextDue = Day 2) -> stops after Day 2!
            run {
                val clock = TestClockPort(day5.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), zone)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc1 = db.seedAccount("a1", "卡1", AccountType.ASSET, 500_000L)
                val acc2 = db.seedAccount("a2", "卡2", AccountType.ASSET, 500_000L)

                val ruleId = fixture.manage.saveRecurringRule(
                    RecurringRule(
                        uid = "rule_backlog_monthly",
                        name = "多日积压",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_000L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc1.id,
                        frequency = RecurrenceFrequency.DAILY,
                        dayOfMonth = day1.plusDays(1).dayOfMonth,
                        startEpochDay = day1.toEpochDay(),
                        nextDueEpochDay = day1.toEpochDay(),
                        autoPost = true,
                        isEnabled = true,
                    ),
                )
                var advances = 0
                val hookRepo = object : RecurringRepositoryPort by db.recurringRepo {
                    override suspend fun advanceSchedule(
                        ruleId: Long,
                        nextDueEpochDay: Long,
                        lastExecutedEpochDay: Long,
                    ) {
                        db.recurringRepo.advanceSchedule(ruleId, nextDueEpochDay, lastExecutedEpochDay)
                        advances += 1
                        if (advances == 1) {
                            val current = db.recurringRepo.getById(ruleId)!!
                            // Change frequency + amount + account + autoPost between occurrence 1 and 2.
                            db.recurringRepo.upsert(
                                current.copy(
                                    frequency = RecurrenceFrequency.MONTHLY,
                                    amountCents = 3_300L,
                                    accountId = acc2.id,
                                    autoPost = false,
                                ),
                            )
                        }
                    }
                }
                val runner = RunRecurringUseCase(db.txRunner, hookRepo, db.txRepo, fixture.commit, clock, db.accountRepo)
                val res = runner.runDue(day5)
                res.createdCount shouldBe 2
                val txs = db.txRepo.getAll().sortedBy { it.recurringDueDay }
                txs.map { it.recurringDueDay } shouldBe listOf(day1.toEpochDay(), day1.plusDays(1).toEpochDay())
                txs[0].amountCents shouldBe 1_000L
                txs[0].accountId shouldBe acc1.id
                txs[0].reviewState shouldBe TransactionReviewState.POSTED
                txs[1].amountCents shouldBe 3_300L
                txs[1].accountId shouldBe acc2.id
                txs[1].reviewState shouldBe TransactionReviewState.REVIEW
                db.recurringRepo.getById(ruleId)!!.nextDueEpochDay shouldBe day1.plusDays(1).plusMonths(1).toEpochDay()
            }

            // 2. DAILY backlog shortened via endEpochDay = Day 1 after Day 1 -> stops at Day 1 (never posts Day 2..5)!
            run {
                val clock = TestClockPort(day5.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), zone)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("a_end", "卡", AccountType.ASSET, 500_000L)
                val ruleId = fixture.manage.saveRecurringRule(
                    RecurringRule(
                        uid = "rule_backlog_end",
                        name = "截断结束日",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_000L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        frequency = RecurrenceFrequency.DAILY,
                        startEpochDay = day1.toEpochDay(),
                        nextDueEpochDay = day1.toEpochDay(),
                    ),
                )
                var shortened = false
                val hookRepo = object : RecurringRepositoryPort by db.recurringRepo {
                    override suspend fun advanceSchedule(
                        ruleId: Long,
                        nextDueEpochDay: Long,
                        lastExecutedEpochDay: Long,
                    ) {
                        db.recurringRepo.advanceSchedule(ruleId, nextDueEpochDay, lastExecutedEpochDay)
                        if (!shortened) {
                            shortened = true
                            val cur = db.recurringRepo.getById(ruleId)!!
                            db.recurringRepo.upsert(cur.copy(endEpochDay = day1.toEpochDay()))
                        }
                    }
                }
                val runner = RunRecurringUseCase(db.txRunner, hookRepo, db.txRepo, fixture.commit, clock, db.accountRepo)
                runner.runDue(day5).createdCount shouldBe 1
                db.txRepo.getAll().map { it.recurringDueDay } shouldBe listOf(day1.toEpochDay())
                db.recurringRepo.getById(ruleId)!!.nextDueEpochDay shouldBe day1.plusDays(1).toEpochDay()
            }

            // 3. WEEKLY -> DAILY mid-run expansion (before tx 1) catches up all 3 due days Day 1..Day 3 cleanly!
            run {
                val day3 = day1.plusDays(2)
                val clock = TestClockPort(day3.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), zone)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("a_exp", "卡", AccountType.ASSET, 500_000L)
                val ruleId = fixture.manage.saveRecurringRule(
                    RecurringRule(
                        uid = "rule_weekly_to_daily",
                        name = "周改日",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_000L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        frequency = RecurrenceFrequency.WEEKLY,
                        startEpochDay = day1.toEpochDay(),
                        nextDueEpochDay = day1.toEpochDay(),
                    ),
                )
                var switched = false
                val hookRepo = object : RecurringRepositoryPort by db.recurringRepo {
                    override suspend fun getDueRules(upToEpochDay: Long): List<RecurringRule> {
                        val stale = db.recurringRepo.getDueRules(upToEpochDay)
                        if (!switched) {
                            switched = true
                            val cur = db.recurringRepo.getById(ruleId)!!
                            db.recurringRepo.upsert(cur.copy(frequency = RecurrenceFrequency.DAILY))
                        }
                        return stale
                    }
                }
                val runner = RunRecurringUseCase(db.txRunner, hookRepo, db.txRepo, fixture.commit, clock, db.accountRepo)
                runner.runDue(day3).createdCount shouldBe 3
                db.txRepo.getAll().map { it.recurringDueDay } shouldBe
                    listOf(day1.toEpochDay(), day1.plusDays(1).toEpochDay(), day3.toEpochDay())
                db.recurringRepo.getById(ruleId)!!.nextDueEpochDay shouldBe day3.plusDays(1).toEpochDay()
            }

            // 4. Duplicate skip racing with DAILY -> MONTHLY still advances nextDue to next month!
            run {
                val clock = TestClockPort(day1.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), zone)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("a_dup", "卡", AccountType.ASSET, 500_000L)
                val ruleId = fixture.manage.saveRecurringRule(
                    RecurringRule(
                        uid = "rule_dup_race",
                        name = "重复跳过竞态",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_000L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        frequency = RecurrenceFrequency.DAILY,
                        dayOfMonth = day1.dayOfMonth,
                        startEpochDay = day1.toEpochDay(),
                        nextDueEpochDay = day1.toEpochDay(),
                    ),
                )
                fixture.recurring.runDue(day1).createdCount shouldBe 1
                // Roll back nextDue to day1 to simulate stale pointer on existing occurrence.
                db.recurringRepo.advanceSchedule(ruleId, day1.toEpochDay(), day1.minusDays(1).toEpochDay())
                var switched = false
                val hookRepo = object : RecurringRepositoryPort by db.recurringRepo {
                    override suspend fun getDueRules(upToEpochDay: Long): List<RecurringRule> {
                        val stale = db.recurringRepo.getDueRules(upToEpochDay)
                        if (!switched) {
                            switched = true
                            val cur = db.recurringRepo.getById(ruleId)!!
                            db.recurringRepo.upsert(cur.copy(frequency = RecurrenceFrequency.MONTHLY))
                        }
                        return stale
                    }
                }
                val runner = RunRecurringUseCase(db.txRunner, hookRepo, db.txRepo, fixture.commit, clock, db.accountRepo)
                val retry = runner.runDue(day1)
                retry.createdCount shouldBe 0
                retry.skippedDuplicates shouldBe 1
                db.recurringRepo.getById(ruleId)!!.nextDueEpochDay shouldBe day1.plusMonths(1).toEpochDay()
            }

            // 5. Mid-backlog disable, delete, and timeOfDayMinutes deferral each stop remaining days cleanly!
            for (mutation in listOf("disable", "delete", "deferTime")) {
                val clock = TestClockPort(day1.plusDays(1).atTime(10, 0).atZone(zone).toInstant().toEpochMilli(), zone)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("a_$mutation", "卡", AccountType.ASSET, 500_000L)
                val ruleId = fixture.manage.saveRecurringRule(
                    RecurringRule(
                        uid = "rule_mid_$mutation",
                        name = "中途变更_$mutation",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_000L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        frequency = RecurrenceFrequency.DAILY,
                        timeOfDayMinutes = 8 * 60,
                        startEpochDay = day1.toEpochDay(),
                        nextDueEpochDay = day1.toEpochDay(),
                    ),
                )
                var mutated = false
                val hookRepo = object : RecurringRepositoryPort by db.recurringRepo {
                    override suspend fun advanceSchedule(
                        ruleId: Long,
                        nextDueEpochDay: Long,
                        lastExecutedEpochDay: Long,
                    ) {
                        db.recurringRepo.advanceSchedule(ruleId, nextDueEpochDay, lastExecutedEpochDay)
                        if (!mutated) {
                            mutated = true
                            when (mutation) {
                                "disable" -> db.recurringRepo.upsert(
                                    db.recurringRepo.getById(ruleId)!!.copy(isEnabled = false),
                                )
                                "delete" -> db.recurringRepo.deleteById(ruleId)
                                "deferTime" -> db.recurringRepo.upsert(
                                    db.recurringRepo.getById(ruleId)!!.copy(timeOfDayMinutes = 22 * 60),
                                )
                            }
                        }
                    }
                }
                val runner = RunRecurringUseCase(db.txRunner, hookRepo, db.txRepo, fixture.commit, clock, db.accountRepo)
                runner.runDue().createdCount shouldBe 1
                db.txRepo.getAll().map { it.recurringDueDay } shouldBe listOf(day1.toEpochDay())
            }
        }

    @Test
    fun `B07 runtime runDue enforces startEpochDay lower bound on legacy on-disk rows without premature booking or backfill`() =
        runTest {
            val zone = ZoneId.of("Asia/Shanghai")
            val today = LocalDate.of(2026, 6, 15)
            val tomorrow = today.plusDays(1)
            val clock = TestClockPort(today.atTime(14, 0).atZone(zone).toInstant().toEpochMilli(), zone)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val initBalance = 300_000L
            val acc = db.seedAccount("a_b07_rt", "钱包", AccountType.ASSET, initBalance)

            // 1. Legacy on-disk corrupt row: start = tomorrow, nextDue = today (time already passed at 08:00).
            val futureStartId = db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rule_legacy_future_start",
                    name = "未到开始日",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 4_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.DAILY,
                    timeOfDayMinutes = 8 * 60,
                    startEpochDay = tomorrow.toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                    autoPost = true,
                    isEnabled = true,
                ),
            )
            // 2. Legacy on-disk corrupt row: start = today, nextDue = today - 3 (must NOT backfill 3 days before start!).
            val preStartBackfillId = db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rule_legacy_prestart_backfill",
                    name = "禁止回填开始日前",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.DAILY,
                    timeOfDayMinutes = 8 * 60,
                    startEpochDay = today.toEpochDay(),
                    nextDueEpochDay = today.minusDays(3).toEpochDay(),
                    autoPost = true,
                    isEnabled = true,
                ),
            )
            // 3. Completed historical rule: start = today - 30, end = today - 1, nextDue = today -> 0 tx.
            db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rule_completed_hist",
                    name = "历史已结束",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 9_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.DAILY,
                    timeOfDayMinutes = 8 * 60,
                    startEpochDay = today.minusDays(30).toEpochDay(),
                    endEpochDay = today.minusDays(1).toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                    autoPost = true,
                    isEnabled = true,
                ),
            )

            // Today (14:00): ONLY preStartBackfillId fires ONCE for today (never before startEpochDay!).
            val todaySummary = fixture.recurring.runDue()
            todaySummary.createdCount shouldBe 1
            db.txRepo.getAll().single().let { tx ->
                tx.recurringRuleId shouldBe preStartBackfillId
                tx.recurringDueDay shouldBe today.toEpochDay()
            }
            db.recurringRepo.getById(preStartBackfillId)!!.nextDueEpochDay shouldBe tomorrow.toEpochDay()

            // Advance to tomorrow (14:00): futureStartId fires for tomorrow & self-heals nextDue to tomorrow + 1.
            clock.setNow(tomorrow.atTime(14, 0).atZone(zone).toInstant().toEpochMilli())
            val tomorrowSummary = fixture.recurring.runDue()
            tomorrowSummary.createdCount shouldBe 2
            db.txRepo.getAll().filter { it.recurringRuleId == futureStartId }.map { it.recurringDueDay } shouldBe
                listOf(tomorrow.toEpochDay())
            db.recurringRepo.getById(futureStartId)!!.nextDueEpochDay shouldBe tomorrow.plusDays(1).toEpochDay()
            db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (initBalance - 2_000L - 2_000L - 4_000L)
        }

    @Test
    fun `A05 domain contract classifies archived-account pause with latestRule name plus validation constraint and runtime errors`() =
        runTest {
            val zone = ZoneId.of("Asia/Shanghai")
            val today = LocalDate.of(2026, 6, 15)
            val clock = TestClockPort(today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), zone)

            // 1. Pure English & mixed CJK-English archived account rules (primary + transfer target + mid-run rename).
            val namePairs = listOf(
                "AliceRent" to "AliceCard",
                "房租AliceRent" to "工资卡Bob_01",
            )
            for ((ruleName, accName) in namePairs) {
                for (asTransferTarget in listOf(false, true)) {
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    val basics = db.seedBasicLedgerAndCategories()
                    val activeAcc = db.seedAccount("act", "ActiveWallet", AccountType.ASSET, 100_000L)
                    val archivedAcc = db.seedAccount("arch", accName, AccountType.ASSET, 100_000L)
                    db.accountRepo.upsert(archivedAcc.copy(isArchived = true))

                    val ruleId = db.recurringRepo.upsert(
                        RecurringRule(
                            uid = "uid_${ruleName}_$asTransferTarget",
                            name = "StaleOldName",
                            ledgerId = basics.ledgerId,
                            type = if (asTransferTarget) TransactionKind.TRANSFER else TransactionKind.EXPENSE,
                            amountCents = 1_000L,
                            categoryId = if (asTransferTarget) null else basics.foodCategoryId,
                            accountId = if (asTransferTarget) activeAcc.id else archivedAcc.id,
                            toAccountId = if (asTransferTarget) archivedAcc.id else null,
                            frequency = RecurrenceFrequency.MONTHLY,
                            startEpochDay = today.toEpochDay(),
                            nextDueEpochDay = today.toEpochDay(),
                            isEnabled = true,
                        ),
                    )
                    // Rename rule after getDueRules snapshot to prove latestRule.name is reported!
                    var renamed = false
                    val hookRepo = object : RecurringRepositoryPort by db.recurringRepo {
                        override suspend fun getDueRules(upToEpochDay: Long): List<RecurringRule> {
                            val stale = db.recurringRepo.getDueRules(upToEpochDay)
                            if (!renamed) {
                                renamed = true
                                val cur = db.recurringRepo.getById(ruleId)!!
                                db.recurringRepo.upsert(cur.copy(name = ruleName))
                            }
                            return stale
                        }
                    }
                    val runner = RunRecurringUseCase(db.txRunner, hookRepo, db.txRepo, fixture.commit, clock, db.accountRepo)
                    val summary = runner.runDue(today)
                    summary.createdCount shouldBe 0
                    val failure = summary.failedRules.single()
                    failure.ruleId shouldBe ruleId
                    failure.reasonCode shouldBe RecurringRuleFailureCode.ARCHIVED_ACCOUNT_AUTO_PAUSED
                    failure.errorType shouldBe "DomainValidationException"
                    failure.message shouldBe "周期规则「$ruleName」关联账户「$accName」已归档，已自动暂停"
                    db.recurringRepo.getById(ruleId)!!.isEnabled shouldBe false
                }
            }

            // 2. DomainValidationException -> VALIDATION_FAILED; DomainConstraintException -> CONSTRAINT_FAILED;
            //    unexpected Throwable -> EXECUTION_ERROR.
            val db2 = FakeDomainDatabase()
            val fixture2 = db2.useCases(clock)
            db2.seedBasicLedgerAndCategories()
            val acc2 = db2.seedAccount("a2", "MainAcc", AccountType.ASSET, 100_000L)

            val missingLedgerRuleId = db2.recurringRepo.upsert(
                RecurringRule(
                    uid = "r_val",
                    name = "MissingLedger",
                    ledgerId = 999_999L,
                    type = TransactionKind.EXPENSE,
                    amountCents = 1_000L,
                    accountId = acc2.id,
                    frequency = RecurrenceFrequency.DAILY,
                    startEpochDay = today.toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                ),
            )
            val valSummary = fixture2.recurring.runDue(today)
            valSummary.failedRules.single().let { f ->
                f.ruleId shouldBe missingLedgerRuleId
                f.reasonCode shouldBe RecurringRuleFailureCode.VALIDATION_FAILED
                f.errorType shouldBe "DomainValidationException"
            }

            val constraintRepo = object : RecurringRepositoryPort by db2.recurringRepo {
                override suspend fun getById(id: Long): RecurringRule? {
                    throw DomainConstraintException("FK violated")
                }
            }
            val constraintRunner = RunRecurringUseCase(db2.txRunner, constraintRepo, db2.txRepo, fixture2.commit, clock, db2.accountRepo)
            constraintRunner.runDue(today).failedRules.single().let { f ->
                f.reasonCode shouldBe RecurringRuleFailureCode.CONSTRAINT_FAILED
                f.errorType shouldBe "DomainConstraintException"
            }

            val runtimeRepo = object : RecurringRepositoryPort by db2.recurringRepo {
                override suspend fun getById(id: Long): RecurringRule? {
                    throw IllegalStateException("SQLite failed on AliceCard")
                }
            }
            val runtimeRunner = RunRecurringUseCase(db2.txRunner, runtimeRepo, db2.txRepo, fixture2.commit, clock, db2.accountRepo)
            runtimeRunner.runDue(today).failedRules.single().let { f ->
                f.reasonCode shouldBe RecurringRuleFailureCode.EXECUTION_ERROR
                f.errorType shouldBe "IllegalStateException"
            }
        }
}
