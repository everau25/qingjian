/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.bookkeeping.RecurringSchedule
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.UUID

/** Summary of a single recurring catch-up or scheduled execution sweep. */
data class RecurringRunSummary(
    val evaluatedRules: Int,
    val createdTransactionIds: List<Long>,
    val skippedDuplicates: Int,
) {
    val createdCount: Int get() = createdTransactionIds.size
}

/**
 * Concurrency-safe, idempotent runner for due recurring bookkeeping rules.
 * - Serializes concurrent AlarmManager + app-launch invocations with a [Mutex].
 * - Double-checks idempotent `(ruleId, dueEpochDay)` uniqueness inside [TransactionRunner.inTransaction].
 * - Preserves `anchorDay = 31` across short months via [RecurringSchedule.dueDatesUpTo] &
 *   [RecurringSchedule.advanceDueDate] with zero permanent date drift.
 */
class RunRecurringUseCase(
    private val txRunner: TransactionRunner,
    private val recurringRepo: RecurringRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val commitTransaction: CommitTransactionUseCase,
    private val clock: ClockPort = SystemClockPort,
) {
    private val executionMutex = Mutex()

    suspend fun runDue(upToDate: LocalDate = clock.today()): RecurringRunSummary = executionMutex.withLock {
        val dueRules = recurringRepo.getDueRules(upToDate.toEpochDay())
        val createdIds = mutableListOf<Long>()
        var skippedDuplicates = 0

        for (rule in dueRules) {
            if (!rule.isEnabled) continue
            val outcome = executeRuleLocked(rule, upToDate)
            createdIds += outcome.createdIds
            skippedDuplicates += outcome.skippedDuplicates
        }

        RecurringRunSummary(
            evaluatedRules = dueRules.size,
            createdTransactionIds = createdIds,
            skippedDuplicates = skippedDuplicates,
        )
    }

    suspend fun runRule(ruleId: Long, upToDate: LocalDate = clock.today()): RecurringRunSummary =
        executionMutex.withLock {
            val rule = recurringRepo.getById(ruleId)
                ?: return@withLock RecurringRunSummary(0, emptyList(), 0)
            if (!rule.isEnabled) {
                return@withLock RecurringRunSummary(1, emptyList(), 0)
            }
            val outcome = executeRuleLocked(rule, upToDate)
            RecurringRunSummary(
                evaluatedRules = 1,
                createdTransactionIds = outcome.createdIds,
                skippedDuplicates = outcome.skippedDuplicates,
            )
        }

    private suspend fun executeRuleLocked(rule: RecurringRule, upToDate: LocalDate): RuleExecOutcome {
        val effectiveEndEpochDay = rule.endEpochDay?.let { minOf(upToDate.toEpochDay(), it) }
            ?: upToDate.toEpochDay()
        if (rule.nextDueEpochDay > effectiveEndEpochDay) {
            return RuleExecOutcome(emptyList(), 0)
        }

        val anchorDay = resolveAnchorDay(rule)
        val startDue = LocalDate.ofEpochDay(rule.nextDueEpochDay)
        val effectiveUpTo = LocalDate.ofEpochDay(effectiveEndEpochDay)
        val dueDates = RecurringSchedule.dueDatesUpTo(
            anchorDay = anchorDay,
            startDue = startDue,
            freq = rule.frequency,
            interval = rule.intervalCount.coerceAtLeast(1),
            upTo = effectiveUpTo,
        )
        if (dueDates.isEmpty()) return RuleExecOutcome(emptyList(), 0)

        val zoneId = clock.zoneId()
        val createdIds = mutableListOf<Long>()
        var skippedDuplicates = 0

        for (dueDate in dueDates) {
            val dueEpochDay = dueDate.toEpochDay()
            val nextDueDate = RecurringSchedule.advanceDueDate(
                anchorDay = anchorDay,
                currentDue = dueDate,
                freq = rule.frequency,
                interval = rule.intervalCount.coerceAtLeast(1),
            )
            txRunner.inTransaction {
                val latestRule = recurringRepo.getById(rule.id) ?: return@inTransaction
                if (!latestRule.isEnabled || latestRule.nextDueEpochDay > dueEpochDay) {
                    return@inTransaction
                }

                if (txRepo.existsRecurringOccurrence(latestRule.id, dueEpochDay)) {
                    skippedDuplicates += 1
                } else {
                    val occurredAtMs = computeOccurrenceEpochMs(dueDate, latestRule.timeOfDayMinutes, zoneId)
                    val deterministicUid = UUID.nameUUIDFromBytes(
                        "qingjian:recurring:${latestRule.uid}:$dueEpochDay".toByteArray(Charsets.UTF_8),
                    ).toString()
                    val reviewState = if (latestRule.autoPost) {
                        TransactionReviewState.POSTED
                    } else {
                        TransactionReviewState.REVIEW
                    }
                    val created = commitTransaction.addInTransaction(
                        TransactionDraft(
                            uid = deterministicUid,
                            ledgerId = latestRule.ledgerId,
                            type = latestRule.type,
                            amountCents = latestRule.amountCents,
                            categoryId = latestRule.categoryId,
                            accountId = latestRule.accountId,
                            toAccountId = latestRule.toAccountId,
                            merchant = latestRule.merchant.ifBlank { latestRule.name },
                            note = latestRule.note,
                            occurredAtMs = occurredAtMs,
                            timeExplicit = true,
                            source = TransactionSource.RECURRING,
                            origin = "recurring:${latestRule.uid}",
                            reviewState = reviewState,
                            recurringRuleId = latestRule.id,
                            recurringDueDay = dueEpochDay,
                        ),
                    )
                    createdIds += created.id
                }

                recurringRepo.advanceSchedule(
                    ruleId = latestRule.id,
                    nextDueEpochDay = nextDueDate.toEpochDay(),
                    lastExecutedEpochDay = dueEpochDay,
                )
            }
        }

        return RuleExecOutcome(createdIds, skippedDuplicates)
    }

    private fun resolveAnchorDay(rule: RecurringRule): Int {
        val raw = rule.dayOfMonth ?: LocalDate.ofEpochDay(rule.startEpochDay).dayOfMonth
        return raw.coerceIn(1, 31)
    }

    private fun computeOccurrenceEpochMs(
        dueDate: LocalDate,
        timeOfDayMinutes: Int,
        zoneId: java.time.ZoneId,
    ): Long {
        val clampedMinutes = timeOfDayMinutes.coerceIn(0, 23 * 60 + 59)
        val localTime = LocalTime.of(clampedMinutes / 60, clampedMinutes % 60)
        return ZonedDateTime.of(dueDate, localTime, zoneId).toInstant().toEpochMilli()
    }

    private data class RuleExecOutcome(
        val createdIds: List<Long>,
        val skippedDuplicates: Int,
    )
}
