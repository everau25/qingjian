/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.bookkeeping.RecurringSchedule
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.UUID

/** Per-rule failure detail captured during [RunRecurringUseCase.runDue] without aborting sibling rules. */
data class RecurringRuleFailure(
    val ruleId: Long,
    val ruleUid: String,
    val message: String,
)

/** Summary of a single recurring catch-up or scheduled execution sweep. */
data class RecurringRunSummary(
    val evaluatedRules: Int,
    val createdTransactionIds: List<Long>,
    val skippedDuplicates: Int,
    val failedRules: List<RecurringRuleFailure> = emptyList(),
) {
    val createdCount: Int get() = createdTransactionIds.size
    val failedRuleIds: Set<Long>
        get() = failedRules.mapTo(LinkedHashSet(failedRules.size)) { it.ruleId }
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
    private val accountRepo: AccountRepositoryPort? = null,
) {
    private val executionMutex = Mutex()

    /**
     * Executes all recurring rules due up to the current instant reported by [clock]
     * (honoring each rule's `timeOfDayMinutes` on the current date).
     */
    suspend fun runDue(): RecurringRunSummary {
        val nowZdt = Instant.ofEpochMilli(clock.nowMillis()).atZone(clock.zoneId())
        return runDue(
            upToDate = nowZdt.toLocalDate(),
            upToMinuteOfDay = nowZdt.hour * 60 + nowZdt.minute,
        )
    }

    /**
     * Executes due recurring rules up to [upToDate] and [upToMinuteOfDay] (inclusive).
     * Defaults [upToMinuteOfDay] to end-of-day (`23:59`) so explicit date-only callers keep
     * full-day catch-up behavior while time-aware callers never fire later-in-day rules early.
     * Each rule is isolated so a single broken rule records a [RecurringRuleFailure] without
     * blocking healthy sibling rules or downstream alarm rescheduling.
     */
    suspend fun runDue(
        upToDate: LocalDate,
        upToMinuteOfDay: Int = END_OF_DAY_MINUTES,
    ): RecurringRunSummary = executionMutex.withLock {
        val clampedUpToMinute = upToMinuteOfDay.coerceIn(0, END_OF_DAY_MINUTES)
        val dueRules = recurringRepo.getDueRules(upToDate.toEpochDay())
        val createdIds = mutableListOf<Long>()
        val failedRules = mutableListOf<RecurringRuleFailure>()
        var skippedDuplicates = 0

        for (rule in dueRules) {
            if (!rule.isEnabled) continue
            val ruleCreatedIds = mutableListOf<Long>()
            var ruleSkipped = 0
            try {
                executeRuleLocked(
                    rule = rule,
                    upToDate = upToDate,
                    upToMinuteOfDay = clampedUpToMinute,
                    onCreated = { ruleCreatedIds += it },
                    onSkipped = { ruleSkipped += 1 },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                failedRules += RecurringRuleFailure(
                    ruleId = rule.id,
                    ruleUid = rule.uid,
                    message = t.message?.takeIf { it.isNotBlank() }
                        ?: (t::class.simpleName ?: "周期规则执行失败"),
                )
            } finally {
                createdIds += ruleCreatedIds
                skippedDuplicates += ruleSkipped
            }
        }

        RecurringRunSummary(
            evaluatedRules = dueRules.size,
            createdTransactionIds = createdIds,
            skippedDuplicates = skippedDuplicates,
            failedRules = failedRules,
        )
    }

    private suspend fun executeRuleLocked(
        rule: RecurringRule,
        upToDate: LocalDate,
        upToMinuteOfDay: Int,
        onCreated: (Long) -> Unit,
        onSkipped: () -> Unit,
    ) {
        val ruleMinutes = rule.timeOfDayMinutes.coerceIn(0, END_OF_DAY_MINUTES)
        val maxDueEpochDay = if (ruleMinutes > upToMinuteOfDay) {
            upToDate.toEpochDay() - 1L
        } else {
            upToDate.toEpochDay()
        }
        val effectiveEndEpochDay = rule.endEpochDay?.let { minOf(maxDueEpochDay, it) }
            ?: maxDueEpochDay
        if (rule.nextDueEpochDay > effectiveEndEpochDay) {
            return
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
        if (dueDates.isEmpty()) return

        val zoneId = clock.zoneId()

        for (dueDate in dueDates) {
            val dueEpochDay = dueDate.toEpochDay()
            val nextDueDate = RecurringSchedule.advanceDueDate(
                anchorDay = anchorDay,
                currentDue = dueDate,
                freq = rule.frequency,
                interval = rule.intervalCount.coerceAtLeast(1),
            )
            var pausedArchivedAccountName: String? = null
            txRunner.inTransaction {
                val latestRule = recurringRepo.getById(rule.id) ?: return@inTransaction
                if (!latestRule.isEnabled || latestRule.nextDueEpochDay > dueEpochDay) {
                    return@inTransaction
                }
                if (dueEpochDay == upToDate.toEpochDay() &&
                    latestRule.timeOfDayMinutes.coerceIn(0, END_OF_DAY_MINUTES) > upToMinuteOfDay
                ) {
                    return@inTransaction
                }

                val archivedAccount = accountRepo?.let { repo ->
                    findArchivedAccountForRecurring(latestRule.accountId, latestRule.toAccountId, repo)
                }
                if (archivedAccount != null) {
                    recurringRepo.upsert(latestRule.copy(isEnabled = false))
                    pausedArchivedAccountName = archivedAccount.name
                    return@inTransaction
                }

                if (txRepo.existsRecurringOccurrence(latestRule.id, dueEpochDay)) {
                    onSkipped()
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
                    onCreated(created.id)
                }

                recurringRepo.advanceSchedule(
                    ruleId = latestRule.id,
                    nextDueEpochDay = nextDueDate.toEpochDay(),
                    lastExecutedEpochDay = dueEpochDay,
                )
            }
            if (pausedArchivedAccountName != null) {
                throw DomainValidationException(
                    "周期规则「${rule.name}」关联账户「$pausedArchivedAccountName」已归档，已自动暂停",
                )
            }
        }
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
        val clampedMinutes = timeOfDayMinutes.coerceIn(0, END_OF_DAY_MINUTES)
        val localTime = LocalTime.of(clampedMinutes / 60, clampedMinutes % 60)
        return ZonedDateTime.of(dueDate, localTime, zoneId).toInstant().toEpochMilli()
    }

    companion object {
        const val END_OF_DAY_MINUTES: Int = 23 * 60 + 59
    }
}
