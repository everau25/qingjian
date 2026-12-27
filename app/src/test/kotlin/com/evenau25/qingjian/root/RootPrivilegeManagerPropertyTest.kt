/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
        var permissionsChangedCalls: Int = 0
        var revokedEvents: Int = 0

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

        override fun onPermissionsChanged() {
            permissionsChangedCalls += 1
        }

        override fun logEvent(stage: String, outcome: String, ok: Boolean, summary: String) {
            if (stage == "root_probe" && outcome == "revoked") {
                revokedEvents += 1
            }
        }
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

    private fun newManager(host: RootHost, shell: ShellRunner): RootPrivilegeManager =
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

    @Test
    fun `BUG-008a probeRoot clears authorization only on explicit revocation and preserves on transient errors`() =
        runBugProperty(
            bugId = "BUG-008a",
            testName = "probeRootClearsOnlyOnExplicitRevocation",
        ) { config ->
            val explicitRevocationArb = Arb.of(
                RootCommandResult(0, "uid=10234(u0_a234) gid=10234(u0_a234)", ""),
                RootCommandResult(0, "uid=2000(shell) gid=2000(shell)", ""),
                RootCommandResult(13, "", ""),
                RootCommandResult(126, "", ""),
                RootCommandResult(1, "", "Permission denied"),
                RootCommandResult(1, "", "su: access denied"),
                RootCommandResult(1, "", "Operation not permitted"),
                RootCommandResult(1, "", "Not allowed"),
                RootCommandResult(255, "", "request rejected by SukiSU"),
                RootCommandResult(1, "", "no root"),
            )
            val transientFailureArb = Arb.of(
                RootCommandResult(-1, "", "su unavailable"),
                RootCommandResult(-1, "", "command timed out after 5000ms", timedOut = true),
                RootCommandResult(13, "", "Permission denied", timedOut = true),
                RootCommandResult(-1, "", "io error"),
                RootCommandResult(-1, "", "persistent su io error"),
                RootCommandResult(-1, "", "interrupted"),
                RootCommandResult(-1, "", "stdout read error"),
                RootCommandResult(137, "", "Killed"),
                RootCommandResult(143, "", "Terminated"),
                RootCommandResult(1, "", ""),
                RootCommandResult(0, "", ""),
                RootCommandResult(0, "garbage without uid", ""),
            )

            checkAll(config, explicitRevocationArb, transientFailureArb, Arb.boolean()) {
                revokedRes, transientRes, wasServiceRunning ->
                // Transient error must preserve prior authorization and never stop service
                val transientHost = FakeRootHost().apply {
                    rootEverAuthorized = true
                    serviceRunning = wasServiceRunning
                }
                val transientMgr = newManager(transientHost, RecordingShell { transientRes })
                val probeTransient = transientMgr.probeRoot()
                probeTransient.ok.shouldBeFalse()
                transientHost.rootEverAuthorized.shouldBeTrue()
                transientHost.syncCalls shouldBe 0

                // Explicit revocation clears rootEverAuthorized and stops running service if active
                val revokedHost = FakeRootHost().apply {
                    rootEverAuthorized = true
                    serviceRunning = wasServiceRunning
                }
                val revokedMgr = newManager(revokedHost, RecordingShell { revokedRes })
                val probeRevoked = revokedMgr.probeRoot()
                probeRevoked.ok.shouldBeFalse()
                revokedHost.rootEverAuthorized.shouldBeFalse()
                revokedHost.syncCalls shouldBe if (wasServiceRunning) 1 else 0
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `BUG-008a autoRestoreOnBoot stays unified across read and write via preferences repository`() = runTest {
        val backingStore = object : DataStore<Preferences> {
            private val state = MutableStateFlow(emptyPreferences())
            override val data: Flow<Preferences> = state
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                val updated = transform(state.value)
                state.value = updated
                return updated
            }
        }
        val repo = AppPreferencesRepository(dataStore = backingStore, scope = backgroundScope)
        advanceUntilIdle()
        repo.current.bootAutoRestoreEnabled.shouldBeTrue()

        val unifiedHost = object : RootHost by FakeRootHost() {
            override var autoRestoreOnBoot: Boolean
                get() = repo.current.bootAutoRestoreEnabled
                set(value) {
                    repo.setBootAutoRestoreEnabledAsync(value)
                }
        }
        val manager = newManager(unifiedHost, RecordingShell { RootCommandResult(0, "uid=0(root)", "") })

        manager.autoRestoreOnBoot = false
        manager.autoRestoreOnBoot.shouldBeFalse()
        advanceUntilIdle()
        repo.current.bootAutoRestoreEnabled.shouldBeFalse()
        manager.readStatus(checkRootLive = false).autoRestoreOnBoot.shouldBeFalse()

        manager.autoRestoreOnBoot = true
        manager.autoRestoreOnBoot.shouldBeTrue()
        advanceUntilIdle()
        repo.current.bootAutoRestoreEnabled.shouldBeTrue()
        manager.readStatus(checkRootLive = false).autoRestoreOnBoot.shouldBeTrue()
    }

    private class FailingPersistentSuProcess(
        private val brokenPipeOnWrite: Boolean,
    ) : Process() {
        private val alive = AtomicBoolean(true)
        private val failingOut = object : OutputStream() {
            override fun write(b: Int): Unit = throw IOException("Broken pipe")
            override fun write(b: ByteArray, off: Int, len: Int): Unit = throw IOException("Broken pipe")
            override fun flush(): Unit = throw IOException("Broken pipe")
        }

        override fun getOutputStream(): OutputStream =
            if (brokenPipeOnWrite) failingOut else ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream =
            ByteArrayInputStream("Permission denied\n".toByteArray(Charsets.UTF_8))

        override fun isAlive(): Boolean = alive.get()
        override fun waitFor(): Int = 13
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = 13
        override fun destroy() { alive.set(false) }
        override fun destroyForcibly(): Process {
            alive.set(false)
            return this
        }
    }

    private class FallbackSuProcess(
        private val code: Int,
        private val stdout: String = "",
        private val stderr: String = "",
        private val hangMs: Long = 0L,
        private val throwIoOnStreams: Boolean = false,
    ) : Process() {
        private val alive = AtomicBoolean(hangMs > 0L)
        private val releaseLatch = CountDownLatch(1)
        private val failingStream = object : InputStream() {
            override fun read(): Int = throw IOException("Broken pipe")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("Broken pipe")
        }

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream =
            if (throwIoOnStreams) failingStream else ByteArrayInputStream(stdout.toByteArray(Charsets.UTF_8))

        override fun getErrorStream(): InputStream =
            if (throwIoOnStreams) failingStream else ByteArrayInputStream(stderr.toByteArray(Charsets.UTF_8))

        override fun waitFor(): Int {
            if (hangMs > 0L) releaseLatch.await(hangMs, TimeUnit.MILLISECONDS)
            return code
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (hangMs <= 0L || !alive.get()) return true
            val waitMs = minOf(hangMs, unit.toMillis(timeout).coerceAtLeast(1L))
            releaseLatch.await(waitMs, TimeUnit.MILLISECONDS)
            return !alive.get()
        }

        override fun exitValue(): Int = code

        override fun destroy() {
            alive.set(false)
            releaseLatch.countDown()
        }

        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }

    @Test
    fun `REG-09 persistent IO failure falls back to one-shot su and preserves BUG-008a revocation rules`() =
        runBugProperty(
            bugId = "REG-09",
            testName = "persistent_io_fallback_preserves_bug008a_revocation_contract",
            iterations = 1,
        ) { _ ->
            suspend fun runProbeWithFallback(
                brokenPipeOnWrite: Boolean,
                serviceRunning: Boolean,
                timeoutCapMs: Long = 2_000L,
                oneShotFactory: (String) -> Process?,
            ): Pair<FakeRootHost, Triple<RootCommandResult, Int, Int>> {
                val persistentSpawns = AtomicInteger(0)
                val oneShotCalls = AtomicInteger(0)
                val persistent = PersistentRootShell(
                    processFactory = {
                        persistentSpawns.incrementAndGet()
                        FailingPersistentSuProcess(brokenPipeOnWrite)
                    },
                    idleTimeoutMs = 5_000L,
                    terminator = { it.destroy() },
                )
                val host = FakeRootHost().apply {
                    rootEverAuthorized = true
                    this.serviceRunning = serviceRunning
                }
                val shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                        SuShellRunner.runWith(
                            command = command,
                            timeoutMs = minOf(timeoutMs, timeoutCapMs),
                            persistent = persistent,
                            oneShot = { cmd ->
                                oneShotCalls.incrementAndGet()
                                oneShotFactory(cmd)
                            },
                        )
                }
                return try {
                    val result = newManager(host, shell).probeRoot()
                    host to Triple(result, persistentSpawns.get(), oneShotCalls.get())
                } finally {
                    persistent.close()
                }
            }

            // 1. Explicit revocation from one-shot fallback clears rootEverAuthorized and stops running service.
            val revocationFactories: List<() -> Process?> = listOf(
                { FallbackSuProcess(code = 1, stderr = "Permission denied") },
                { FallbackSuProcess(code = 13, stderr = "") },
                { FallbackSuProcess(code = 126, stderr = "") },
                { FallbackSuProcess(code = 255, stderr = "request rejected by SukiSU") },
                { FallbackSuProcess(code = 0, stdout = "uid=2000(shell) gid=2000(shell)") },
            )
            for (brokenPipe in listOf(false, true)) {
                for (wasRunning in listOf(false, true)) {
                    for (factory in revocationFactories) {
                        val (host, outcome) = runProbeWithFallback(
                            brokenPipeOnWrite = brokenPipe,
                            serviceRunning = wasRunning,
                            oneShotFactory = { factory() },
                        )
                        val (probe, persistentSpawns, oneShotCalls) = outcome
                        persistentSpawns shouldBe 2
                        oneShotCalls shouldBe 1
                        probe.ok.shouldBeFalse()
                        host.rootEverAuthorized.shouldBeFalse()
                        host.syncCalls shouldBe if (wasRunning) 1 else 0
                        host.permissionsChangedCalls shouldBe 1
                        host.revokedEvents shouldBe 1
                    }
                }
            }

            // 2. Transient IO / signal kill / su unavailable from one-shot fallback MUST preserve rootEverAuthorized.
            val transientFactories: List<() -> Process?> = listOf(
                { null }, // early boot / su not mounted -> "su unavailable" (P1-1)
                { FallbackSuProcess(code = -1, stderr = "io error") },
                { FallbackSuProcess(code = -1, stderr = "Broken pipe") },
                { FallbackSuProcess(code = 137, stderr = "Killed") },
                { FallbackSuProcess(code = 1, stderr = "") },
                { FallbackSuProcess(code = 1, throwIoOnStreams = true) },
            )
            for (brokenPipe in listOf(false, true)) {
                for (wasRunning in listOf(false, true)) {
                    for (factory in transientFactories) {
                        val (host, outcome) = runProbeWithFallback(
                            brokenPipeOnWrite = brokenPipe,
                            serviceRunning = wasRunning,
                            oneShotFactory = { factory() },
                        )
                        val (probe, persistentSpawns, oneShotCalls) = outcome
                        persistentSpawns shouldBe 2
                        oneShotCalls shouldBe 1
                        probe.ok.shouldBeFalse()
                        host.rootEverAuthorized.shouldBeTrue()
                        host.syncCalls shouldBe 0
                        host.permissionsChangedCalls shouldBe 0
                        host.revokedEvents shouldBe 0
                    }
                }
            }

            // 3. Timeout on one-shot fallback (even with denial stderr) MUST preserve rootEverAuthorized (BUG-008a).
            val timeoutCases = listOf(
                Triple(false, "", true),
                Triple(true, "Permission denied", true),
            )
            for ((brokenPipe, stderr, wasRunning) in timeoutCases) {
                val (host, outcome) = runProbeWithFallback(
                    brokenPipeOnWrite = brokenPipe,
                    serviceRunning = wasRunning,
                    timeoutCapMs = 120L,
                    oneShotFactory = { FallbackSuProcess(code = 13, stderr = stderr, hangMs = 2_000L) },
                )
                val (probe, persistentSpawns, oneShotCalls) = outcome
                persistentSpawns shouldBe 2
                oneShotCalls shouldBe 1
                probe.ok.shouldBeFalse()
                probe.timedOut.shouldBeTrue()
                host.rootEverAuthorized.shouldBeTrue()
                host.syncCalls shouldBe 0
                host.permissionsChangedCalls shouldBe 0
                host.revokedEvents shouldBe 0
            }

            // 4. Healthy one-shot fallback after persistent shell IO failure succeeds and preserves authorization.
            for (brokenPipe in listOf(false, true)) {
                val (host, outcome) = runProbeWithFallback(
                    brokenPipeOnWrite = brokenPipe,
                    serviceRunning = true,
                    oneShotFactory = { FallbackSuProcess(code = 0, stdout = "uid=0(root) gid=0(root)") },
                )
                val (probe, persistentSpawns, oneShotCalls) = outcome
                persistentSpawns shouldBe 2
                oneShotCalls shouldBe 1
                probe.ok.shouldBeTrue()
                host.rootEverAuthorized.shouldBeTrue()
                host.syncCalls shouldBe 0
            }
        }

    @Test
    fun `P1-1 su unavailable is treated as not-ready rather than explicit revocation and preserves KEY_ROOT_EVER_AUTHORIZED`() =
        runBugProperty(
            bugId = "P1-1",
            testName = "suUnavailableNeverClearsRootAuthorization",
            iterations = 40,
        ) { config ->
            val unavailArb = Arb.of(
                RootCommandResult(-1, "", "su unavailable"),
                RootCommandResult(1, "", "su unavailable"),
                RootCommandResult(-1, "", "SU UNAVAILABLE"),
            )
            checkAll(config, unavailArb, Arb.boolean()) { unavailRes, wasServiceRunning ->
                RootPrivilegeManager.isExplicitRootRevocation(unavailRes).shouldBeFalse()
                RootPrivilegeManager.isSuUnavailable(unavailRes).shouldBeTrue()
                val host = FakeRootHost().apply {
                    rootEverAuthorized = true
                    serviceRunning = wasServiceRunning
                }
                val mgr = newManager(host, RecordingShell { unavailRes })
                val probe = mgr.probeRoot()
                probe.ok.shouldBeFalse()
                host.rootEverAuthorized.shouldBeTrue()
                host.syncCalls shouldBe 0
            }
        }
}
