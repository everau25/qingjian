/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.RootHealthConfig
import com.evenau25.qingjian.domain.usecase.RootHealthSnapshot
import com.evenau25.qingjian.domain.usecase.RootHealthStatus
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Property-based tests for persisted [RootHealthWatchdog] failure streaks across simulated
 * ColorOS SIGKILL restarts (`BUG-ROOT-20`).
 */
class RootHealthPersistencePropertyTest {

    private class MemoryHealthStore : RootHealthStore {
        var persisted: RootHealthSnapshot = RootHealthSnapshot()
        override fun load(): RootHealthSnapshot = persisted
        override fun save(snapshot: RootHealthSnapshot) {
            persisted = snapshot
        }
        override fun clear() {
            persisted = RootHealthSnapshot()
        }
    }

    private class CountingNotifier : RootHealthNotifier {
        var alertsShown = 0
        var alertsCancelled = 0
        override fun showRecoveryAlert(reason: String) {
            alertsShown++
        }
        override fun cancelRecoveryAlert() {
            alertsCancelled++
        }
    }

    private class FixedClock(var elapsed: Long = 10_000L) : ClockPort {
        override fun nowMillis(): Long = 1_760_000_000_000L + elapsed
        override fun today(zoneId: ZoneId): LocalDate = LocalDate.of(2026, 12, 24)
        override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
        override fun elapsedRealtimeMs(): Long = elapsed
    }

    @Test
    fun `BUG-ROOT-20 consecutive kills persist across process restarts and clear on recovery heartbeat`() = runBugProperty(
        bugId = "BUG-ROOT-20",
        testName = "root_health_persists_across_sigkill_and_clears_on_recovery",
    ) { config ->
        checkAll(config, Arb.int(2..6)) { threshold ->
            val store = MemoryHealthStore()
            val notifier = CountingNotifier()
            val clock = FixedClock()
            val cfg = RootHealthConfig(failureThreshold = threshold)

            // Simulate (threshold - 1) process kills across separate process lifetimes
            repeat(threshold - 1) { step ->
                val watchdog = RootHealthWatchdog(notifier = notifier, config = cfg, clock = clock, store = store)
                val tr = watchdog.recordProcessKill("sigkill_$step", atMs = clock.elapsed)
                tr.shouldEmitAlert.shouldBeFalse()
                tr.snapshot.consecutiveFailures shouldBe (step + 1)
                clock.elapsed += 5_000L
            }
            notifier.alertsShown shouldBe 0

            // Next restart hits threshold -> alert fires exactly once
            val finalWatchdog = RootHealthWatchdog(notifier = notifier, config = cfg, clock = clock, store = store)
            val alerted = finalWatchdog.recordProcessKill("sigkill_final", atMs = clock.elapsed)
            alerted.shouldEmitAlert.shouldBeTrue()
            alerted.snapshot.status shouldBe RootHealthStatus.SILENT_DEATH_ALERTED
            notifier.alertsShown shouldBe 1

            // Healthy heartbeat clears persisted streak and cancels alert
            val recovered = finalWatchdog.recordHealthyHeartbeat(atMs = clock.elapsed + 1_000L)
            recovered.recoveredFromAlert.shouldBeTrue()
            notifier.alertsCancelled shouldBe 1
            store.load().consecutiveFailures shouldBe 0
            store.load().alertActive.shouldBeFalse()
        }
    }
}
