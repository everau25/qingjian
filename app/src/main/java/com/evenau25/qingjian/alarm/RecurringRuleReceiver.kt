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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
                withTimeoutOrNull(RECEIVER_TIMEOUT_MS) {
                    if (!host.awaitDatabaseReady()) return@withTimeoutOrNull
                    val runRecurring = host.runRecurringUseCase ?: return@withTimeoutOrNull
                    val recurringRepo = host.recurringRepository ?: return@withTimeoutOrNull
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
                }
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
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val RECEIVER_TIMEOUT_MS = 8_500L

        internal suspend fun executeRecurringSweep(
            runDue: suspend () -> RecurringRunSummary,
            recurringRepo: RecurringRepositoryPort,
            clock: ClockPort,
            diagnostics: CaptureDiagnosticSink,
            reschedule: (rules: List<RecurringRule>, nowZdt: ZonedDateTime, excludedRuleIds: Set<Long>) -> Long?,
        ): RecurringRunSummary? {
            var summary: RecurringRunSummary? = null
            var failedRuleIds: Set<Long> = emptySet()
            try {
                summary = runDue()
                failedRuleIds = summary.failedRuleIds
                if (summary.failedRules.isNotEmpty()) {
                    diagnostics.recordEvent(
                        category = "recurring",
                        stage = "run_due",
                        outcome = "partial_failure",
                        detailJson = formatFailuresJson(summary.failedRules),
                    )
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

            try {
                val nowZdt = ZonedDateTime.ofInstant(
                    Instant.ofEpochMilli(clock.nowMillis()),
                    clock.zoneId(),
                )
                reschedule(recurringRepo.getAll(), nowZdt, failedRuleIds)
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
            return summary
        }

        internal fun formatFailuresJson(failures: List<RecurringRuleFailure>): String {
            val items = failures.take(10).joinToString(",") { failure ->
                """{"ruleId":${failure.ruleId},"reason":"${escapeJson(failure.message.take(120))}"}"""
            }
            return """{"failedCount":${failures.size},"failures":[$items]}"""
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
