/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.bookkeeping.RecurringSchedule
import com.evenau25.qingjian.domain.model.DomainConstraintException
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

/** Machine-readable, Zero-PII classification for per-rule failures during [RunRecurringUseCase.runDue]. */
enum class RecurringRuleFailureCode(val code: String) {
    ARCHIVED_ACCOUNT_AUTO_PAUSED("archived_account_auto_paused"),
    VALIDATION_FAILED("validation_failed"),
    CONSTRAINT_FAILED("constraint_failed"),
    EXECUTION_ERROR("execution_error"),
}

/** Per-rule failure detail captured during [RunRecurringUseCase.runDue] without aborting sibling rules. */
data class RecurringRuleFailure(
    val ruleId: Long,
    val ruleUid: String,
    val message: String,
    val reasonCode: RecurringRuleFailureCode = RecurringRuleFailureCode.EXECUTION_ERROR,
    val errorType: String = "",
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
 * - Re-reads the latest rule and recomputes eligibility & next due date strictly inside each
 *   per-occurrence [TransactionRunner.inTransaction] so mid-run schedule edits are never overwritten
 *   by a stale pre-transaction snapshot.
 * - Enforces `startEpochDay` as a hard lower bound via [RecurringSchedule.effectiveNextDueEpochDay]
 *   and preserves `anchorDay = 31` across short months with zero permanent date drift.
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

    private sealed interface OccurrenceStep {
        data object Stop : OccurrenceStep

        data class Executed(
            val createdTxId: Long?,
            val skippedDuplicate: Boolean,
            val hasMoreDue: Boolean,
        ) : OccurrenceStep

        data class PausedArchivedAccount(
            val ruleUid: String,
            val ruleName: String,
            val accountName: String,
        ) : OccurrenceStep
    }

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
                val pauseFailure = executeRuleLocked(
                    ruleId = rule.id,
                    upToDate = upToDate,
                    upToMinuteOfDay = clampedUpToMinute,
                    onCreated = { ruleCreatedIds += it },
                    onSkipped = { ruleSkipped += 1 },
                )
                if (pauseFailure != null) {
                    failedRules += pauseFailure
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val reasonCode = when (t) {
                    is DomainValidationException -> RecurringRuleFailureCode.VALIDATION_FAILED
                    is DomainConstraintException -> RecurringRuleFailureCode.CONSTRAINT_FAILED
                    else -> RecurringRuleFailureCode.EXECUTION_ERROR
                }
                failedRules += RecurringRuleFailure(
                    ruleId = rule.id,
                    ruleUid = rule.uid,
                    message = t.message?.takeIf { it.isNotBlank() }
                        ?: (t::class.simpleName ?: "周期规则执行失败"),
                    reasonCode = reasonCode,
                    errorType = t::class.simpleName.orEmpty(),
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
        ruleId: Long,
        upToDate: LocalDate,
        upToMinuteOfDay: Int,
        onCreated: (Long) -> Unit,
        onSkipped: () -> Unit,
    ): RecurringRuleFailure? {
        val zoneId = clock.zoneId()
        val upToEpochDay = upToDate.toEpochDay()
        var steps = 0

        while (steps < MAX_OCCURRENCES_PER_RULE) {
            val step = txRunner.inTransaction {
                val latestRule = recurringRepo.getById(ruleId) ?: return@inTransaction OccurrenceStep.Stop
                if (!latestRule.isEnabled) return@inTransaction OccurrenceStep.Stop

                val dueEpochDay = RecurringSchedule.effectiveNextDueEpochDay(
                    startEpochDay = latestRule.startEpochDay,
                    nextDueEpochDay = latestRule.nextDueEpochDay,
                )
                val ruleMinutes = latestRule.timeOfDayMinutes.coerceIn(0, END_OF_DAY_MINUTES)
                val maxDueEpochDay = if (ruleMinutes > upToMinuteOfDay) {
                    upToEpochDay - 1L
                } else {
                    upToEpochDay
                }
                val effectiveEndEpochDay = latestRule.endEpochDay?.let { minOf(maxDueEpochDay, it) }
                    ?: maxDueEpochDay
                if (dueEpochDay > effectiveEndEpochDay) {
                    return@inTransaction OccurrenceStep.Stop
                }

                val archivedAccount = accountRepo?.let { repo ->
                    findArchivedAccountForRecurring(latestRule.accountId, latestRule.toAccountId, repo)
                }
                if (archivedAccount != null) {
                    recurringRepo.upsert(latestRule.copy(isEnabled = false))
                    return@inTransaction OccurrenceStep.PausedArchivedAccount(
                        ruleUid = latestRule.uid,
                        ruleName = latestRule.name,
                        accountName = archivedAccount.name,
                    )
                }

                val dueDate = LocalDate.ofEpochDay(dueEpochDay)
                val createdTxId: Long?
                val skippedDuplicate: Boolean
                if (txRepo.existsRecurringOccurrence(latestRule.id, dueEpochDay)) {
                    createdTxId = null
                    skippedDuplicate = true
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
                    createdTxId = created.id
                    skippedDuplicate = false
                }

                val anchorDay = resolveAnchorDay(latestRule)
                val nextDueEpochDay = RecurringSchedule.advanceDueDate(
                    anchorDay = anchorDay,
                    currentDue = dueDate,
                    freq = latestRule.frequency,
                    interval = latestRule.intervalCount.coerceAtLeast(1),
                ).toEpochDay()
                recurringRepo.advanceSchedule(
                    ruleId = latestRule.id,
                    nextDueEpochDay = nextDueEpochDay,
                    lastExecutedEpochDay = dueEpochDay,
                )
                OccurrenceStep.Executed(
                    createdTxId = createdTxId,
                    skippedDuplicate = skippedDuplicate,
                    hasMoreDue = nextDueEpochDay > dueEpochDay && nextDueEpochDay <= effectiveEndEpochDay,
                )
            }

            when (step) {
                OccurrenceStep.Stop -> return null
                is OccurrenceStep.PausedArchivedAccount -> return RecurringRuleFailure(
                    ruleId = ruleId,
                    ruleUid = step.ruleUid,
                    message = "周期规则「${step.ruleName}」关联账户「${step.accountName}」已归档，已自动暂停",
                    reasonCode = RecurringRuleFailureCode.ARCHIVED_ACCOUNT_AUTO_PAUSED,
                    errorType = DomainValidationException::class.simpleName.orEmpty(),
                )
                is OccurrenceStep.Executed -> {
                    if (step.createdTxId != null) onCreated(step.createdTxId)
                    if (step.skippedDuplicate) onSkipped()
                    steps += 1
                    if (!step.hasMoreDue) return null
                }
            }
        }
        return null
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
        const val MAX_OCCURRENCES_PER_RULE: Int = 1_000
    }
}
