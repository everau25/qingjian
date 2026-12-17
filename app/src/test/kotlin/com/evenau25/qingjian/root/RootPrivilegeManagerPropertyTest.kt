/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.sync.Mutex
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * Property-based tests for [RootPrivilegeManager] covering `BUG-ROOT-04`.
 */
class RootPrivilegeManagerPropertyTest {

    private class FakeRootHost(
        override val packageName: String = "com.evenau25.qingjian",
        override val sdkInt: Int = 36,
    ) : RootHost {
        override var rootEverAuthorized: Boolean = false
        override var autoRestoreOnResume: Boolean = true
        override var autoRestoreOnBoot: Boolean = false
        override var lastActionSummary: String = ""
        override var lastActionAt: Long = 0L
        var wallMs: Long = 1_760_000_000_000L
        var elapsedMs: Long = 100_000L
        var captureEnabled: Boolean = true
        var serviceRunning: Boolean = false
        var syncResult: Boolean = true
        var syncCalls: Int = 0
        var stopCalls: Int = 0

        override fun nowMs(): Long = wallMs
        override fun elapsedRealtimeMs(): Long = elapsedMs
        override fun isOverlayAllowed(): Boolean = true
        override fun isRootServiceRunning(): Boolean = serviceRunning
        override fun isStreamConnected(): Boolean = serviceRunning
        override fun isBatteryExempt(): Boolean = true
        override fun areNotificationsEnabled(): Boolean = true
        override fun isPromotedNotificationsAllowed(): Boolean = true
        override fun isCaptureEnabled(): Boolean = captureEnabled
        override fun syncRootCaptureService(): Boolean {
            syncCalls += 1
            return syncResult
        }

        override fun stopRootCaptureService() {
            stopCalls += 1
        }

        override fun onPermissionsChanged() = Unit
        override fun logEvent(stage: String, outcome: String, ok: Boolean, summary: String) = Unit
    }

    private class RecordingShell(
        private val responder: (String) -> RootCommandResult,
    ) : ShellRunner {
        val commands = mutableListOf<String>()
        override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
            commands += command
            return responder(command)
        }
    }

    private fun newManager(host: FakeRootHost, shell: ShellRunner): RootPrivilegeManager =
        RootPrivilegeManager(
            host = host,
            shell = shell,
            lastAutoHealElapsedMs = AtomicLong(Long.MIN_VALUE),
            mutex = Mutex(),
        )

    @Test
    fun nonRootIdStopsImmediatelyAndNeverSetsAuthorized() = runBugProperty(
        bugId = "BUG-ROOT-04",
        testName = "nonRootIdStopsImmediatelyAndNeverSetsAuthorized",
    ) { config ->
        val nonRootStdoutArb = Arb.choice(
            Arb.of(
                "",
                "   ",
                "uid=2000(shell) gid=2000(shell)",
                "uid=10234(u0_a234) gid=10234(u0_a234)",
                "uid=100(fake) gid=0(root)",
                "myuid=0(root)",
                "uid=00(root)",
                "uid=0 root",
                "permission denied",
            ),
            Arb.int(1..65535).map { "uid=$it(user$it) gid=$it(user$it)" },
            Arb.string(0..40).map { it.replace("uid=0(", "uid=1(") },
        )
        val nonZeroExitArb = Arb.int(-127..255).map { if (it == 0) 1 else it }
            .withEdgecases(-1, 1, 13, 126, 127)

        checkAll(config, nonRootStdoutArb, nonZeroExitArb, Arb.boolean(), Arb.boolean()) {
            badStdout, badExit, exitZeroWithBadStdout, timedOut ->
            val host = FakeRootHost()
            val idResult = when {
                timedOut -> RootCommandResult(exitCode = -1, stdout = "uid=0(root)", stderr = "timeout", timedOut = true)
                exitZeroWithBadStdout -> RootCommandResult(exitCode = 0, stdout = badStdout, stderr = "")
                else -> RootCommandResult(exitCode = badExit, stdout = "uid=0(root)", stderr = "denied")
            }
            val shell = RecordingShell { cmd ->
                if (cmd == "id") idResult else RootCommandResult(0, "unexpected", "")
            }
            val manager = newManager(host, shell)

            val probe = manager.probeRoot()
            probe.ok.shouldBeFalse()
            host.rootEverAuthorized.shouldBeFalse()

            shell.commands.clear()
            val report = manager.applyPureRootSetup()
            shell.commands shouldContainExactly listOf("id")
            report.ok.shouldBeFalse()
            host.rootEverAuthorized.shouldBeFalse()
            host.syncCalls shouldBe 0
        }
    }

    @Test
    fun pureRootSetupOkMatchesSyncOrFallbackExitZero() = runBugProperty(
        bugId = "BUG-ROOT-04",
        testName = "pureRootSetupOkMatchesSyncOrFallbackExitZero",
    ) { config ->
        val fallbackExitArb = Arb.int(-1..255).withEdgecases(-1, 0, 1, 126, 255)
        val sdkArb = Arb.int(30..36).withEdgecases(30, 32, 33, 36)
        checkAll(config, Arb.boolean(), fallbackExitArb, Arb.boolean(), sdkArb, Arb.boolean()) {
            syncOk, fallbackExit, optionalFails, sdkInt, fallbackTimedOut ->
            val host = FakeRootHost(sdkInt = sdkInt).apply {
                captureEnabled = true
                syncResult = syncOk
            }
            val syncCmd = RootPrivilegeCommands.buildSyncServiceCommand(host.packageName)
            val shell = RecordingShell { cmd ->
                when {
                    cmd == "id" -> RootCommandResult(0, "uid=0(root) gid=0(root)", "")
                    cmd == syncCmd -> RootCommandResult(fallbackExit, "", "", timedOut = fallbackTimedOut)
                    cmd.contains("POST_PROMOTED_NOTIFICATIONS") && optionalFails ->
                        RootCommandResult(1, "", "unsupported")
                    else -> RootCommandResult(0, "ok", "")
                }
            }
            val manager = newManager(host, shell)
            val report = manager.applyPureRootSetup()
            val fallbackSucceeded = !fallbackTimedOut && fallbackExit == 0
            report.ok shouldBe (syncOk || fallbackSucceeded)
            host.rootEverAuthorized.shouldBeTrue()
            if (syncOk) {
                (syncCmd !in shell.commands).shouldBeTrue()
            } else {
                (syncCmd in shell.commands).shouldBeTrue()
            }
            shell.commands.shouldNotBeEmpty()
            shell.commands.none { it.lowercase().contains("accessibility") }.shouldBeTrue()
        }
    }

    @Test
    fun tryAutoHealOnResumeEnforcesFifteenSecondCooldownAndNeverTouchesAccessibility() = runBugProperty(
        bugId = "BUG-ROOT-04",
        testName = "tryAutoHealOnResumeEnforcesFifteenSecondCooldownAndNeverTouchesAccessibility",
    ) { config ->
        val cooldown = RootPrivilegeManager.AUTO_HEAL_COOLDOWN_MS
        val deltaArb = Arb.long(0L..60_000L).withEdgecases(
            0L,
            1L,
            cooldown - 1L,
            cooldown,
            cooldown + 1L,
            60_000L,
        )
        checkAll(config, deltaArb, Arb.boolean()) { delta, syncOk ->
            val host = FakeRootHost().apply {
                rootEverAuthorized = true
                autoRestoreOnResume = true
                captureEnabled = true
                serviceRunning = false
                syncResult = syncOk
                elapsedMs = 50_000L
            }
            val shell = RecordingShell { RootCommandResult(0, "uid=0(root)", "") }
            val manager = newManager(host, shell)

            val first = manager.tryAutoHealOnResume().shouldNotBeNull()
            first.ok shouldBe syncOk

            host.elapsedMs = 50_000L + delta
            val second = manager.tryAutoHealOnResume()
            if (delta < cooldown) {
                second.shouldBeNull()
                host.syncCalls shouldBe 1
            } else {
                second.shouldNotBeNull().ok shouldBe syncOk
                host.syncCalls shouldBe 2
            }

            // Pure Root auto-heal must never invoke su to enable accessibility
            shell.commands.none { it.lowercase().contains("accessibility") }.shouldBeTrue()
        }
    }
}
