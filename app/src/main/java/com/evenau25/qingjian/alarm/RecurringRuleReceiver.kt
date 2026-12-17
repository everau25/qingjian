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
        if (!host.isDatabaseAvailable) return
        val runRecurring = host.runRecurringUseCase ?: return
        val recurringRepo = host.recurringRepository ?: return

        val pendingResult = goAsync()
        val scope = CoroutineScope(SupervisorJob() + host.ioDispatcher)
        scope.launch {
            try {
                withTimeoutOrNull(RECEIVER_TIMEOUT_MS) {
                    runRecurring.runDue()
                    val nowZdt = ZonedDateTime.ofInstant(
                        Instant.ofEpochMilli(host.clock.nowMillis()),
                        host.clock.zoneId(),
                    )
                    host.alarmScheduler.rescheduleRecurring(recurringRepo.getAll(), nowZdt)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val RECEIVER_TIMEOUT_MS = 8_500L
    }
}
