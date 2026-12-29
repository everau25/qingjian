/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.usecase.RecurringRuleFailure
import com.evenau25.qingjian.domain.usecase.RecurringRunSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZonedDateTime

/** Executes due recurring bookkeeping rules idempotently and reschedules the next alarm. */
class RecurringRuleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val host = AlarmServiceHost.from(context) ?: return
        val pendingResult = goAsync() ?: return
        val scope = CoroutineScope(SupervisorJob() + host.ioDispatcher)
        scope.launch {
            var diagnostics = CaptureDiagnosticSink.NoOp
            try {
                val dbReady = withTimeoutOrNull(DB_WAIT_TIMEOUT_MS) {
                    host.awaitDatabaseReady()
                } == true
                if (!dbReady) return@launch
                val runRecurring = host.runRecurringUseCase ?: return@launch
                val recurringRepo = host.recurringRepository ?: return@launch
                diagnostics = CaptureRuntimeHost.from(context)?.diagnostics ?: CaptureDiagnosticSink.NoOp
                executeRecurringSweep(
                    runDue = { runRecurring.runDue() },
                    recurringRepo = recurringRepo,
                    clock = host.clock,
                    diagnostics = diagnostics,
                    reschedule = { rules, nowZdt, excludedRuleIds ->
                        host.alarmScheduler.rescheduleRecurring(
                            rules = rules,
                            nowZdt = nowZdt,
                            excludedRuleIds = excludedRuleIds,
                        )
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                diagnostics.recordEvent(
                    category = "recurring",
                    stage = "receiver_sweep",
                    outcome = "error",
                    detailJson = """{"error":"${escapeJson(t::class.simpleName ?: "Throwable")}"}""",
                )
            } finally {
                try {
                    runCatching { pendingResult.finish() }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    companion object {
        internal const val DB_WAIT_TIMEOUT_MS = 1_500L
        internal const val RUN_DUE_TIMEOUT_MS = 6_000L
        internal const val RESCHEDULE_TIMEOUT_MS = 2_000L

        internal suspend fun executeRecurringSweep(
            runDue: suspend () -> RecurringRunSummary,
            recurringRepo: RecurringRepositoryPort,
            clock: ClockPort,
            diagnostics: CaptureDiagnosticSink,
            reschedule: (rules: List<RecurringRule>, nowZdt: ZonedDateTime, excludedRuleIds: Set<Long>) -> Long?,
            runDueTimeoutMs: Long = RUN_DUE_TIMEOUT_MS,
            rescheduleTimeoutMs: Long = RESCHEDULE_TIMEOUT_MS,
        ): RecurringRunSummary? {
            var summary: RecurringRunSummary? = null
            var failedRuleIds: Set<Long> = emptySet()
            try {
                try {
                    val completed = withTimeoutOrNull(runDueTimeoutMs) {
                        runDue()
                    }
                    if (completed == null) {
                        diagnostics.recordEvent(
                            category = "recurring",
                            stage = "run_due",
                            outcome = "timeout",
                            detailJson = """{"timeoutMs":$runDueTimeoutMs}""",
                        )
                    } else {
                        summary = completed
                        failedRuleIds = completed.failedRuleIds
                        if (completed.failedRules.isNotEmpty()) {
                            diagnostics.recordEvent(
                                category = "recurring",
                                stage = "run_due",
                                outcome = "partial_failure",
                                detailJson = formatFailuresJson(completed.failedRules),
                            )
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    diagnostics.recordEvent(
                        category = "recurring",
                        stage = "run_due",
                        outcome = "error",
                        detailJson = """{"error":"${escapeJson(t::class.simpleName ?: "Throwable")}"}""",
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    try {
                        val rescheduled = withTimeoutOrNull(rescheduleTimeoutMs) {
                            val nowZdt = ZonedDateTime.ofInstant(
                                Instant.ofEpochMilli(clock.nowMillis()),
                                clock.zoneId(),
                            )
                            reschedule(recurringRepo.getAll(), nowZdt, failedRuleIds)
                            true
                        }
                        if (rescheduled != true) {
                            diagnostics.recordEvent(
                                category = "recurring",
                                stage = "reschedule",
                                outcome = "timeout",
                                detailJson = """{"timeoutMs":$rescheduleTimeoutMs}""",
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        diagnostics.recordEvent(
                            category = "recurring",
                            stage = "reschedule",
                            outcome = "error",
                            detailJson = """{"error":"${escapeJson(t::class.simpleName ?: "Throwable")}"}""",
                        )
                    }
                }
            }
            return summary
        }

        internal fun formatFailuresJson(failures: List<RecurringRuleFailure>): String {
            val items = failures.take(10).joinToString(",") { failure ->
                val safeCode = sanitizeAsciiToken(failure.reasonCode.code, maxLength = 64)
                    .ifEmpty { "execution_error" }
                val safeErrorType = sanitizeAsciiToken(failure.errorType, maxLength = 64)
                if (safeErrorType.isNotEmpty()) {
                    """{"ruleId":${failure.ruleId},"reasonCode":"${escapeJson(safeCode)}","errorType":"${escapeJson(safeErrorType)}"}"""
                } else {
                    """{"ruleId":${failure.ruleId},"reasonCode":"${escapeJson(safeCode)}"}"""
                }
            }
            return """{"failedCount":${failures.size},"failures":[$items]}"""
        }

        private fun sanitizeAsciiToken(value: String, maxLength: Int): String =
            buildString(minOf(value.length, maxLength)) {
                for (ch in value) {
                    if (length >= maxLength) break
                    if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '$' || ch == '-') {
                        append(ch)
                    }
                }
            }

        private fun escapeJson(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code >= 0x20) append(ch)
                }
            }
        }
    }
}
