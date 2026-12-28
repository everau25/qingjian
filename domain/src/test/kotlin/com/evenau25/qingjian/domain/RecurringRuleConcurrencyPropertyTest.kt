/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.RecurringRule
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
}
