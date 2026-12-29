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
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.stringPattern
import io.kotest.property.checkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Property-based tests for [PersistentRootShell] covering `BUG-ROOT-18`:
 * - Exact sentinel framing across arbitrary multi-line stdout/stderr/exit codes.
 * - Single process reused across sequential and concurrent commands.
 * - Timeout circuit-breaks and respawns a clean session for the next call.
 * - Idle timeout automatically reclaims the shell (zero idle power).
 */
class PersistentRootShellPropertyTest {

    private class SimulatedSuProcess(
        private val stderrDelayMs: (String) -> Long = { 0L },
        private val handler: (String) -> Triple<Int, String, String>,
    ) : Process() {
        private val stdinIn = PipedInputStream(64 * 1024)
        private val stdinOut = PipedOutputStream(stdinIn)
        private val stdoutOut = PipedOutputStream()
        private val stdoutIn = PipedInputStream(stdoutOut, 64 * 1024)
        private val stderrOut = PipedOutputStream()
        private val stderrIn = PipedInputStream(stderrOut, 64 * 1024)
        private val alive = AtomicBoolean(true)

        private val worker = Thread {
            try {
                BufferedReader(InputStreamReader(stdinIn, Charsets.UTF_8)).use { reader ->
                    var currentCmd = StringBuilder()
                    var inCmd = false
                    var errMarker = ""
                    while (alive.get()) {
                        val line = reader.readLine() ?: break
                        when {
                            line.startsWith("( ") -> {
                                inCmd = true
                                currentCmd = StringBuilder(line.removePrefix("( "))
                            }
                            inCmd && line == ")" -> {
                                inCmd = false
                            }
                            inCmd -> {
                                currentCmd.append('\n').append(line)
                            }
                            line.contains("__QJ_ERR_") -> {
                                errMarker = Regex("__QJ_ERR_[a-f0-9]+__").find(line)?.value.orEmpty()
                            }
                            line.contains("__QJ_OUT_") -> {
                                val outPrefix = Regex("__QJ_OUT_[a-f0-9]+__:").find(line)?.value.orEmpty()
                                val cmdText = currentCmd.toString().trim()
                                val (rc, out, err) = handler(cmdText)
                                val errWait = stderrDelayMs(cmdText)
                                if (errWait <= 0L) {
                                    if (err.isNotEmpty()) {
                                        stderrOut.write((err + "\n").toByteArray(Charsets.UTF_8))
                                    }
                                    stderrOut.write(("\n" + errMarker + "\n").toByteArray(Charsets.UTF_8))
                                    stderrOut.flush()
                                    if (out.isNotEmpty()) {
                                        stdoutOut.write((out + "\n").toByteArray(Charsets.UTF_8))
                                    }
                                    stdoutOut.write(("\n$outPrefix$rc\n").toByteArray(Charsets.UTF_8))
                                    stdoutOut.flush()
                                } else {
                                    // Emit stdout first, then emit stderr marker late to trigger stderr TimeoutException.
                                    if (out.isNotEmpty()) {
                                        stdoutOut.write((out + "\n").toByteArray(Charsets.UTF_8))
                                    }
                                    stdoutOut.write(("\n$outPrefix$rc\n").toByteArray(Charsets.UTF_8))
                                    stdoutOut.flush()
                                    Thread.sleep(errWait)
                                    if (alive.get()) {
                                        if (err.isNotEmpty()) {
                                            stderrOut.write((err + "\n").toByteArray(Charsets.UTF_8))
                                        }
                                        stderrOut.write(("\n" + errMarker + "\n").toByteArray(Charsets.UTF_8))
                                        stderrOut.flush()
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Pipe closed on destroy
            } finally {
                alive.set(false)
                runCatching { stdoutOut.close() }
                runCatching { stderrOut.close() }
            }
        }.apply {
            isDaemon = true
            start()
        }

        override fun getOutputStream(): OutputStream = stdinOut
        override fun getInputStream(): InputStream = stdoutIn
        override fun getErrorStream(): InputStream = stderrIn
        override fun isAlive(): Boolean = alive.get()
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive.get()
        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0
        override fun destroy() {
            alive.set(false)
            runCatching { stdinOut.close() }
            runCatching { stdinIn.close() }
            runCatching { stdoutOut.close() }
            runCatching { stderrOut.close() }
            worker.interrupt()
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }

    @Test
    fun `BUG-ROOT-18 persistent shell reuses single session and frames arbitrary stdout stderr and exit codes`() = runBugProperty(
        bugId = "BUG-ROOT-18",
        testName = "persistent_shell_reuse_and_sentinel_framing",
        iterations = 40,
    ) { config ->
        val spawnCount = AtomicInteger(0)
        val outputs = HashMap<String, Triple<Int, String, String>>()
        val shell = PersistentRootShell(
            processFactory = {
                spawnCount.incrementAndGet()
                SimulatedSuProcess { cmd -> outputs[cmd] ?: Triple(0, "ok:$cmd", "") }
            },
            idleTimeoutMs = 5_000L,
            terminator = { it.destroy() },
        )
        try {
            val lineArb = Arb.stringPattern("[a-zA-Z0-9_ :.=/-]{1,24}")
            val linesArb = Arb.list(lineArb, 0..4)
            checkAll(config, Arb.int(0..255), linesArb, linesArb) { rc, outLines, errLines ->
                val cmd = "cmd_${rc}_${outLines.size}_${errLines.size}"
                val expectedOut = outLines.joinToString("\n").trim()
                val expectedErr = errLines.joinToString("\n").trim()
                outputs[cmd] = Triple(rc, expectedOut, expectedErr)

                val res = shell.run(cmd, timeoutMs = 2_000L).shouldNotBeNull()
                res.timedOut.shouldBeFalse()
                res.exitCode shouldBe rc
                res.stdout shouldBe expectedOut
                res.stderr shouldBe expectedErr
            }
            // All commands ran inside the exact same single interactive su session!
            spawnCount.get() shouldBe 1
        } finally {
            shell.close()
        }
    }

    @Test
    fun `BUG-ROOT-18 concurrent calls serialize cleanly timeout circuit-breaks and idle timeout reclaims`() = runBugProperty(
        bugId = "BUG-ROOT-18",
        testName = "persistent_shell_concurrency_timeout_and_idle_reclaim",
        iterations = 1,
    ) { _ ->
        val spawnCount = AtomicInteger(0)
        val shell = PersistentRootShell(
            processFactory = {
                spawnCount.incrementAndGet()
                SimulatedSuProcess { cmd ->
                    if (cmd == "hang") {
                        Thread.sleep(2_000L)
                        Triple(0, "late", "")
                    } else {
                        Triple(0, "echo:$cmd", "")
                    }
                }
            },
            idleTimeoutMs = 80L,
            terminator = { it.destroy() },
        )
        try {
            // 1. Concurrent fan-out serializes cleanly on 1 session without corrupting frames.
            val results = coroutineScope {
                (1..8).map { i ->
                    async { shell.run("job_$i", timeoutMs = 2_000L).shouldNotBeNull() }
                }.awaitAll()
            }
            results.forEachIndexed { idx, res ->
                res.ok.shouldBeTrue()
                res.stdout shouldBe "echo:job_${idx + 1}"
            }
            spawnCount.get() shouldBe 1

            // 2. Timeout breaks circuit & next command transparently respawns a fresh session.
            val timedOut = shell.run("hang", timeoutMs = 120L).shouldNotBeNull()
            timedOut.timedOut.shouldBeTrue()
            val recovered = shell.run("after_timeout", timeoutMs = 2_000L).shouldNotBeNull()
            recovered.ok.shouldBeTrue()
            recovered.stdout shouldBe "echo:after_timeout"
            spawnCount.get() shouldBe 2

            // 3. Idle timeout automatically reclaims process so standby consumes 0 power.
            delay(180L)
            shell.hasActiveSession().shouldBeFalse()
        } finally {
            shell.close()
        }
    }

    @Test
    fun `BUG-006 stderr timeout invalidates session so subsequent command has zero stderr contamination`() = runBugProperty(
        bugId = "BUG-006",
        testName = "persistent_shell_stderr_timeout_invalidates_session",
        iterations = 1,
    ) { _ ->
        val spawnCount = AtomicInteger(0)
        val terminatedCount = AtomicInteger(0)
        val shell = PersistentRootShell(
            processFactory = {
                spawnCount.incrementAndGet()
                SimulatedSuProcess(
                    stderrDelayMs = { cmd -> if (cmd == "slow_stderr") 900L else 0L },
                ) { cmd ->
                    if (cmd == "slow_stderr") {
                        Triple(0, "ok_slow", "stale_stderr_from_slow")
                    } else {
                        Triple(0, "clean_out:$cmd", "clean_err:$cmd")
                    }
                }
            },
            idleTimeoutMs = 5_000L,
            terminator = { proc ->
                terminatedCount.incrementAndGet()
                proc.destroy()
            },
        )
        try {
            val first = shell.run("slow_stderr", timeoutMs = 2_000L).shouldNotBeNull()
            first.ok.shouldBeTrue()
            first.stdout shouldBe "ok_slow"
            first.stderr shouldBe ""
            // Session MUST be invalidated immediately upon stderr timeout (> 500ms).
            shell.hasActiveSession().shouldBeFalse()
            terminatedCount.get() shouldBe 1

            // Next command MUST spawn a fresh session with zero leftover stderr from the previous command.
            val next = shell.run("next_cmd", timeoutMs = 2_000L).shouldNotBeNull()
            next.ok.shouldBeTrue()
            next.stdout shouldBe "clean_out:next_cmd"
            next.stderr shouldBe "clean_err:next_cmd"
            spawnCount.get() shouldBe 2
        } finally {
            shell.close()
        }
    }

    @Test
    fun `BUG-006 cancelling in-flight run promptly terminates hung process and releases mutex`() = runBugProperty(
        bugId = "BUG-006",
        testName = "persistent_shell_coroutine_cancellation_releases_mutex_fast",
        iterations = 1,
    ) { _ ->
        val spawnCount = AtomicInteger(0)
        val terminatedCount = AtomicInteger(0)
        val startedHung = CountDownLatch(1)
        val shell = PersistentRootShell(
            processFactory = {
                spawnCount.incrementAndGet()
                SimulatedSuProcess { cmd ->
                    if (cmd == "hang_forever") {
                        startedHung.countDown()
                        Thread.sleep(10_000L)
                        Triple(0, "never", "")
                    } else {
                        Triple(0, "recovered:$cmd", "")
                    }
                }
            },
            idleTimeoutMs = 5_000L,
            terminator = { proc ->
                terminatedCount.incrementAndGet()
                proc.destroy()
            },
        )
        try {
            coroutineScope {
                val hungJob = launch(Dispatchers.Default) {
                    shell.run("hang_forever", timeoutMs = 8_000L)
                }
                startedHung.await(2, TimeUnit.SECONDS).shouldBeTrue()

                val cancelStartNs = System.nanoTime()
                hungJob.cancelAndJoin()
                val cancelElapsedMs = (System.nanoTime() - cancelStartNs) / 1_000_000L
                cancelElapsedMs shouldBeLessThan 200L
                terminatedCount.get() shouldBe 1
                shell.hasActiveSession().shouldBeFalse()

                val followStartNs = System.nanoTime()
                val followUp = shell.run("quick_after_cancel", timeoutMs = 2_000L).shouldNotBeNull()
                val followElapsedMs = (System.nanoTime() - followStartNs) / 1_000_000L
                followElapsedMs shouldBeLessThan 500L
                followUp.ok.shouldBeTrue()
                followUp.stdout shouldBe "recovered:quick_after_cancel"
                spawnCount.get() shouldBe 2
            }
        } finally {
            shell.close()
        }
    }

    private enum class IoFailureMode { STDOUT_EOF, BROKEN_PIPE }

    private class FailingInteractiveSuProcess(
        private val mode: IoFailureMode,
        private val deniedStderr: String = "Permission denied",
    ) : Process() {
        private val alive = AtomicBoolean(true)
        private val brokenPipeOut = object : OutputStream() {
            override fun write(b: Int): Unit = throw IOException("Broken pipe")
            override fun write(b: ByteArray, off: Int, len: Int): Unit = throw IOException("Broken pipe")
            override fun flush(): Unit = throw IOException("Broken pipe")
        }

        override fun getOutputStream(): OutputStream =
            if (mode == IoFailureMode.BROKEN_PIPE) brokenPipeOut else ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(deniedStderr.toByteArray(Charsets.UTF_8))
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

    private class OneShotFakeProcess(
        private val code: Int,
        private val out: String = "",
        private val err: String = "",
    ) : Process() {
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(out.toByteArray(Charsets.UTF_8))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(err.toByteArray(Charsets.UTF_8))
        override fun waitFor(): Int = code
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = code
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
    }

    @Test
    fun `REG-09 persistent EOF and Broken pipe return null and trigger SuShellRunner one-shot fallback`() =
        runBugProperty(
            bugId = "REG-09",
            testName = "persistent_shell_io_failure_returns_null_for_one_shot_fallback",
            iterations = 1,
        ) { _ ->
            val failurePairs = listOf(
                IoFailureMode.STDOUT_EOF to IoFailureMode.STDOUT_EOF,
                IoFailureMode.BROKEN_PIPE to IoFailureMode.BROKEN_PIPE,
                IoFailureMode.STDOUT_EOF to IoFailureMode.BROKEN_PIPE,
                IoFailureMode.BROKEN_PIPE to IoFailureMode.STDOUT_EOF,
            )
            for ((firstMode, secondMode) in failurePairs) {
                val spawns = AtomicInteger(0)
                val terminated = AtomicInteger(0)
                val shell = PersistentRootShell(
                    processFactory = {
                        val idx = spawns.incrementAndGet()
                        FailingInteractiveSuProcess(if (idx == 1) firstMode else secondMode)
                    },
                    idleTimeoutMs = 5_000L,
                    terminator = { proc ->
                        terminated.incrementAndGet()
                        proc.destroy()
                    },
                )
                try {
                    shell.run("id", timeoutMs = 2_000L).shouldBeNull()
                    spawns.get() shouldBe 2
                    terminated.get() shouldBe 2
                    shell.hasActiveSession().shouldBeFalse()
                } finally {
                    shell.close()
                }

                // End-to-end SuShellRunner.runWith fallback receives real exitCode & stderr from one-shot su -c.
                val runnerSpawns = AtomicInteger(0)
                val oneShotCommands = mutableListOf<String>()
                val runnerShell = PersistentRootShell(
                    processFactory = {
                        val idx = runnerSpawns.incrementAndGet()
                        FailingInteractiveSuProcess(if (idx == 1) firstMode else secondMode)
                    },
                    idleTimeoutMs = 5_000L,
                    terminator = { it.destroy() },
                )
                try {
                    val result = SuShellRunner.runWith(
                        command = "id",
                        timeoutMs = 2_000L,
                        persistent = runnerShell,
                        oneShot = { cmd ->
                            oneShotCommands += cmd
                            OneShotFakeProcess(code = 1, err = "Permission denied")
                        },
                    )
                    runnerSpawns.get() shouldBe 2
                    oneShotCommands shouldBe listOf("id")
                    result.ok.shouldBeFalse()
                    result.timedOut.shouldBeFalse()
                    result.exitCode shouldBe 1
                    result.stderr shouldBe "Permission denied"
                    runnerShell.hasActiveSession().shouldBeFalse()
                } finally {
                    runnerShell.close()
                }
            }

            // Single transient EOF / Broken pipe still retries once and succeeds without one-shot fallback.
            for (transientMode in IoFailureMode.entries) {
                val spawns = AtomicInteger(0)
                val oneShotCalls = AtomicInteger(0)
                val shell = PersistentRootShell(
                    processFactory = {
                        if (spawns.incrementAndGet() == 1) {
                            FailingInteractiveSuProcess(transientMode)
                        } else {
                            SimulatedSuProcess { Triple(0, "uid=0(root)", "") }
                        }
                    },
                    idleTimeoutMs = 5_000L,
                    terminator = { it.destroy() },
                )
                try {
                    val res = SuShellRunner.runWith(
                        command = "id",
                        timeoutMs = 2_000L,
                        persistent = shell,
                        oneShot = {
                            oneShotCalls.incrementAndGet()
                            OneShotFakeProcess(code = 1, err = "unexpected fallback")
                        },
                    )
                    res.ok.shouldBeTrue()
                    res.stdout shouldBe "uid=0(root)"
                    spawns.get() shouldBe 2
                    oneShotCalls.get() shouldBe 0
                } finally {
                    shell.close()
                }
            }

            // Real timeout in persistent shell returns non-null timedOut=true without double-waiting on fallback.
            val timeoutSpawns = AtomicInteger(0)
            val timeoutOneShotCalls = AtomicInteger(0)
            val timeoutShell = PersistentRootShell(
                processFactory = {
                    timeoutSpawns.incrementAndGet()
                    SimulatedSuProcess {
                        Thread.sleep(2_000L)
                        Triple(0, "late", "")
                    }
                },
                idleTimeoutMs = 5_000L,
                terminator = { it.destroy() },
            )
            try {
                val timedOut = SuShellRunner.runWith(
                    command = "id",
                    timeoutMs = 120L,
                    persistent = timeoutShell,
                    oneShot = {
                        timeoutOneShotCalls.incrementAndGet()
                        OneShotFakeProcess(code = 1, err = "Permission denied")
                    },
                )
                timedOut.timedOut.shouldBeTrue()
                timedOut.ok.shouldBeFalse()
                timeoutSpawns.get() shouldBe 1
                timeoutOneShotCalls.get() shouldBe 0
            } finally {
                timeoutShell.close()
            }
        }

    @Test
    fun `P2-5 close defers termination while command is in flight and terminates immediately once command finishes`() =
        runBugProperty(
            bugId = "P2-5",
            testName = "persistent_root_shell_close_defers_during_in_flight_command",
        ) { _ ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val terminateCalls = AtomicInteger(0)
            val shell = PersistentRootShell(
                processFactory = {
                    SimulatedSuProcess { cmd ->
                        started.countDown()
                        release.await(3, TimeUnit.SECONDS)
                        Triple(0, "ok:$cmd", "")
                    }
                },
                idleTimeoutMs = 60_000L,
                terminator = { proc ->
                    terminateCalls.incrementAndGet()
                    proc.destroy()
                },
            )

            coroutineScope {
                val running = async(Dispatchers.IO) {
                    shell.run("echo keepalive", timeoutMs = 4_000L)
                }
                started.await(2, TimeUnit.SECONDS).shouldBeTrue()

                // Closing while a command is actively executing must NOT kill the in-flight process yet.
                shell.close()
                terminateCalls.get() shouldBe 0

                release.countDown()
                val result = running.await().shouldNotBeNull()
                result.ok.shouldBeTrue()
                result.stdout shouldBe "ok:echo keepalive"

                // Immediately after the in-flight command completes, deferred close terminates the session.
                terminateCalls.get() shouldBe 1
                shell.hasActiveSession().shouldBeFalse()
            }
        }

    private class BlockingIoFailureProcess(
        private val mode: IoFailureMode,
        private val started: CountDownLatch,
        private val release: CountDownLatch,
    ) : Process() {
        private val alive = AtomicBoolean(true)
        private val blockingBrokenPipeOut = object : OutputStream() {
            private fun failAfterRelease(): Nothing {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
                throw IOException("Broken pipe")
            }

            override fun write(b: Int): Unit = failAfterRelease()
            override fun write(b: ByteArray, off: Int, len: Int): Unit = failAfterRelease()
            override fun flush(): Unit = failAfterRelease()
        }
        private val blockingEofIn = object : InputStream() {
            override fun read(): Int {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
                return -1
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
                return -1
            }
        }

        override fun getOutputStream(): OutputStream =
            if (mode == IoFailureMode.BROKEN_PIPE) blockingBrokenPipeOut else ByteArrayOutputStream()

        override fun getInputStream(): InputStream =
            if (mode == IoFailureMode.STDOUT_EOF) blockingEofIn else ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun isAlive(): Boolean = alive.get()
        override fun waitFor(): Int = 13
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive.get()
        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 13
        override fun destroy() {
            alive.set(false)
            release.countDown()
        }

        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }

    @Test
    fun `A09 deferred close survives broken pipe and stdout EOF retry and terminates reconnected process immediately once`() =
        runBugProperty(
            bugId = "A09",
            testName = "persistent_root_shell_deferred_close_survives_io_retry",
            iterations = 1,
        ) { _ ->
            for (mode in IoFailureMode.entries) {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val spawned = CopyOnWriteArrayList<Process>()
                val terms = ConcurrentHashMap<Process, AtomicInteger>()
                fun termCount(proc: Process): Int = terms[proc]?.get() ?: 0

                val shell = PersistentRootShell(
                    processFactory = {
                        val proc: Process = when (spawned.size) {
                            0 -> BlockingIoFailureProcess(mode, started, release)
                            1 -> SimulatedSuProcess { cmd -> Triple(0, "reconnected:$cmd", "") }
                            else -> SimulatedSuProcess { cmd -> Triple(0, "subsequent:$cmd", "") }
                        }
                        spawned.add(proc)
                        proc
                    },
                    idleTimeoutMs = PersistentRootShell.DEFAULT_IDLE_TIMEOUT_MS,
                    terminator = { proc ->
                        terms.computeIfAbsent(proc) { AtomicInteger(0) }.incrementAndGet()
                        proc.destroy()
                    },
                )
                try {
                    coroutineScope {
                        val running = async(Dispatchers.IO) {
                            shell.run("cmd_a09_${mode.name}", timeoutMs = 4_000L)
                        }
                        started.await(2, TimeUnit.SECONDS).shouldBeTrue()

                        // External close() while attempt 1 is in-flight must defer termination.
                        shell.close()
                        termCount(spawned[0]) shouldBe 0

                        // Unblock attempt 1 to fail with broken pipe / EOF, triggering reconnect + retry.
                        release.countDown()
                        val result = running.await().shouldNotBeNull()
                        result.ok.shouldBeTrue()
                        result.stdout shouldBe "reconnected:cmd_a09_${mode.name}"
                        spawned.size shouldBe 2

                        // Both old and newly spawned processes must be terminated immediately upon return, exactly once.
                        termCount(spawned[0]) shouldBe 1
                        termCount(spawned[1]) shouldBe 1
                        shell.hasActiveSession().shouldBeFalse()

                        // Extra close() calls must remain idempotent with zero double termination.
                        shell.close()
                        termCount(spawned[0]) shouldBe 1
                        termCount(spawned[1]) shouldBe 1

                        // A subsequent command after close() must NOT inherit a stale closePending flag.
                        val followUp = shell.run("after_close", timeoutMs = 2_000L).shouldNotBeNull()
                        followUp.ok.shouldBeTrue()
                        followUp.stdout shouldBe "subsequent:after_close"
                        spawned.size shouldBe 3
                        termCount(spawned[2]) shouldBe 0
                        shell.hasActiveSession().shouldBeTrue()
                    }
                } finally {
                    shell.close()
                }
                termCount(spawned[2]) shouldBe 1
                shell.hasActiveSession().shouldBeFalse()
            }
        }

    @Test
    fun `A09 close arriving during reconnect or between pipe break and reconnect terminates new process once`() =
        runBugProperty(
            bugId = "A09",
            testName = "persistent_root_shell_close_during_and_before_reconnect",
            iterations = 1,
        ) { _ ->
            // Case 1: close() called twice while retry processFactory() is actively spawning proc2.
            run {
                val reconnectEntered = CountDownLatch(1)
                val allowReconnect = CountDownLatch(1)
                val spawned = CopyOnWriteArrayList<Process>()
                val terms = ConcurrentHashMap<Process, AtomicInteger>()
                fun termCount(proc: Process): Int = terms[proc]?.get() ?: 0

                val shell = PersistentRootShell(
                    processFactory = {
                        val proc: Process = when (spawned.size) {
                            0 -> FailingInteractiveSuProcess(IoFailureMode.BROKEN_PIPE)
                            1 -> {
                                reconnectEntered.countDown()
                                allowReconnect.await(3, TimeUnit.SECONDS)
                                SimulatedSuProcess { cmd -> Triple(0, "during_reconnect:$cmd", "") }
                            }
                            else -> SimulatedSuProcess { cmd -> Triple(0, "after_reconnect:$cmd", "") }
                        }
                        spawned.add(proc)
                        proc
                    },
                    idleTimeoutMs = PersistentRootShell.DEFAULT_IDLE_TIMEOUT_MS,
                    terminator = { proc ->
                        terms.computeIfAbsent(proc) { AtomicInteger(0) }.incrementAndGet()
                        proc.destroy()
                    },
                )
                try {
                    coroutineScope {
                        val running = async(Dispatchers.IO) {
                            shell.run("cmd_reconnect", timeoutMs = 4_000L)
                        }
                        reconnectEntered.await(2, TimeUnit.SECONDS).shouldBeTrue()
                        termCount(spawned[0]) shouldBe 1

                        shell.close()
                        shell.close()
                        allowReconnect.countDown()

                        val result = running.await().shouldNotBeNull()
                        result.ok.shouldBeTrue()
                        result.stdout shouldBe "during_reconnect:cmd_reconnect"
                        spawned.size shouldBe 2
                        termCount(spawned[0]) shouldBe 1
                        termCount(spawned[1]) shouldBe 1
                        shell.hasActiveSession().shouldBeFalse()

                        val next = shell.run("next_after_reconnect", timeoutMs = 2_000L).shouldNotBeNull()
                        next.ok.shouldBeTrue()
                        next.stdout shouldBe "after_reconnect:next_after_reconnect"
                        spawned.size shouldBe 3
                        termCount(spawned[2]) shouldBe 0
                        shell.hasActiveSession().shouldBeTrue()
                    }
                } finally {
                    allowReconnect.countDown()
                    shell.close()
                }
                termCount(spawned[2]) shouldBe 1
            }

            // Case 2: close() arrives inside proc1 terminator (exact window between invalidateSession and retry acquire).
            run {
                val spawned = CopyOnWriteArrayList<Process>()
                val terms = ConcurrentHashMap<Process, AtomicInteger>()
                fun termCount(proc: Process): Int = terms[proc]?.get() ?: 0

                lateinit var shell: PersistentRootShell
                shell = PersistentRootShell(
                    processFactory = {
                        val proc: Process = when (spawned.size) {
                            0 -> FailingInteractiveSuProcess(IoFailureMode.BROKEN_PIPE)
                            1 -> SimulatedSuProcess { cmd -> Triple(0, "window_retry:$cmd", "") }
                            else -> SimulatedSuProcess { cmd -> Triple(0, "window_next:$cmd", "") }
                        }
                        spawned.add(proc)
                        proc
                    },
                    idleTimeoutMs = PersistentRootShell.DEFAULT_IDLE_TIMEOUT_MS,
                    terminator = { proc ->
                        terms.computeIfAbsent(proc) { AtomicInteger(0) }.incrementAndGet()
                        proc.destroy()
                        if (proc === spawned.firstOrNull()) {
                            shell.close()
                        }
                    },
                )
                try {
                    val result = shell.run("cmd_window", timeoutMs = 4_000L).shouldNotBeNull()
                    result.ok.shouldBeTrue()
                    result.stdout shouldBe "window_retry:cmd_window"
                    spawned.size shouldBe 2
                    termCount(spawned[0]) shouldBe 1
                    termCount(spawned[1]) shouldBe 1
                    shell.hasActiveSession().shouldBeFalse()

                    val next = shell.run("cmd_next", timeoutMs = 2_000L).shouldNotBeNull()
                    next.ok.shouldBeTrue()
                    next.stdout shouldBe "window_next:cmd_next"
                    spawned.size shouldBe 3
                    termCount(spawned[2]) shouldBe 0
                    shell.hasActiveSession().shouldBeTrue()
                } finally {
                    shell.close()
                }
                termCount(spawned[2]) shouldBe 1
            }
        }

    @Test
    fun `A09 deferred close handles retry failure null factory timeout and cancellation without double kill or stale flag`() =
        runBugProperty(
            bugId = "A09",
            testName = "persistent_root_shell_deferred_close_retry_failure_variants",
            iterations = 1,
        ) { _ ->
            // Case 1: Retry also hits broken pipe -> returns null, each process terminated once, next run stays alive.
            run {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val spawned = CopyOnWriteArrayList<Process>()
                val terms = ConcurrentHashMap<Process, AtomicInteger>()
                fun termCount(proc: Process): Int = terms[proc]?.get() ?: 0

                val shell = PersistentRootShell(
                    processFactory = {
                        val proc: Process = when (spawned.size) {
                            0 -> BlockingIoFailureProcess(IoFailureMode.BROKEN_PIPE, started, release)
                            1 -> FailingInteractiveSuProcess(IoFailureMode.BROKEN_PIPE)
                            else -> SimulatedSuProcess { cmd -> Triple(0, "after_double_fail:$cmd", "") }
                        }
                        spawned.add(proc)
                        proc
                    },
                    idleTimeoutMs = PersistentRootShell.DEFAULT_IDLE_TIMEOUT_MS,
                    terminator = { proc ->
                        terms.computeIfAbsent(proc) { AtomicInteger(0) }.incrementAndGet()
                        proc.destroy()
                    },
                )
                try {
                    coroutineScope {
                        val running = async(Dispatchers.IO) { shell.run("fail_twice", timeoutMs = 4_000L) }
                        started.await(2, TimeUnit.SECONDS).shouldBeTrue()
                        shell.close()
                        release.countDown()

                        running.await().shouldBeNull()
                        spawned.size shouldBe 2
                        termCount(spawned[0]) shouldBe 1
                        termCount(spawned[1]) shouldBe 1
                        shell.hasActiveSession().shouldBeFalse()

                        shell.close()
                        termCount(spawned[0]) shouldBe 1
                        termCount(spawned[1]) shouldBe 1

                        val next = shell.run("recover", timeoutMs = 2_000L).shouldNotBeNull()
                        next.ok.shouldBeTrue()
                        next.stdout shouldBe "after_double_fail:recover"
                        spawned.size shouldBe 3
                        termCount(spawned[2]) shouldBe 0
                        shell.hasActiveSession().shouldBeTrue()
                    }
                } finally {
                    shell.close()
                }
            }

            // Case 2: Retry processFactory() returns null under pending close -> clean null, next run stays alive.
            run {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val factoryCalls = AtomicInteger(0)
                val spawned = CopyOnWriteArrayList<Process>()
                val terms = ConcurrentHashMap<Process, AtomicInteger>()
                fun termCount(proc: Process): Int = terms[proc]?.get() ?: 0

                val shell = PersistentRootShell(
                    processFactory = {
                        when (factoryCalls.incrementAndGet()) {
                            1 -> BlockingIoFailureProcess(IoFailureMode.BROKEN_PIPE, started, release)
                                .also { spawned.add(it) }
                            2 -> null
                            else -> SimulatedSuProcess { cmd -> Triple(0, "after_null_retry:$cmd", "") }
                                .also { spawned.add(it) }
                        }
                    },
                    idleTimeoutMs = PersistentRootShell.DEFAULT_IDLE_TIMEOUT_MS,
                    terminator = { proc ->
                        terms.computeIfAbsent(proc) { AtomicInteger(0) }.incrementAndGet()
                        proc.destroy()
                    },
                )
                try {
                    coroutineScope {
                        val running = async(Dispatchers.IO) { shell.run("null_retry", timeoutMs = 4_000L) }
                        started.await(2, TimeUnit.SECONDS).shouldBeTrue()
                        shell.close()
                        release.countDown()

                        running.await().shouldBeNull()
                        factoryCalls.get() shouldBe 2
                        termCount(spawned[0]) shouldBe 1
                        shell.hasActiveSession().shouldBeFalse()

                        val next = shell.run("recover_null", timeoutMs = 2_000L).shouldNotBeNull()
                        next.ok.shouldBeTrue()
                        next.stdout shouldBe "after_null_retry:recover_null"
                        spawned.size shouldBe 2
                        termCount(spawned[1]) shouldBe 0
                        shell.hasActiveSession().shouldBeTrue()
                    }
                } finally {
                    shell.close()
                }
            }

            // Case 3: Initial processFactory() blocks, external close() arrives, factory returns null -> no stale closePending.
            run {
                val spawnEntered = CountDownLatch(1)
                val releaseSpawn = CountDownLatch(1)
                val factoryCalls = AtomicInteger(0)
                val spawned = CopyOnWriteArrayList<Process>()
                val terms = ConcurrentHashMap<Process, AtomicInteger>()
                fun termCount(proc: Process): Int = terms[proc]?.get() ?: 0

                val shell = PersistentRootShell(
                    processFactory = {
                        if (factoryCalls.incrementAndGet() == 1) {
                            spawnEntered.countDown()
                            releaseSpawn.await(3, TimeUnit.SECONDS)
                            null
                        } else {
                            SimulatedSuProcess { cmd -> Triple(0, "after_initial_null:$cmd", "") }
                                .also { spawned.add(it) }
                        }
                    },
                    idleTimeoutMs = PersistentRootShell.DEFAULT_IDLE_TIMEOUT_MS,
                    terminator = { proc ->
                        terms.computeIfAbsent(proc) { AtomicInteger(0) }.incrementAndGet()
                        proc.destroy()
                    },
                )
                try {
                    coroutineScope {
                        val running = async(Dispatchers.IO) { shell.run("initial_null", timeoutMs = 4_000L) }
                        spawnEntered.await(2, TimeUnit.SECONDS).shouldBeTrue()
                        shell.close()
                        releaseSpawn.countDown()

                        running.await().shouldBeNull()
                        shell.hasActiveSession().shouldBeFalse()

                        val next = shell.run("after_init_null", timeoutMs = 2_000L).shouldNotBeNull()
                        next.ok.shouldBeTrue()
                        next.stdout shouldBe "after_initial_null:after_init_null"
                        spawned.size shouldBe 1
                        termCount(spawned[0]) shouldBe 0
                        shell.hasActiveSession().shouldBeTrue()
                    }
                } finally {
                    releaseSpawn.countDown()
                    shell.close()
                }
            }

            // Case 4: Retry times out under pending close -> terminated exactly once, next run stays alive.
            run {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val spawned = CopyOnWriteArrayList<Process>()
                val terms = ConcurrentHashMap<Process, AtomicInteger>()
                fun termCount(proc: Process): Int = terms[proc]?.get() ?: 0

                val shell = PersistentRootShell(
                    processFactory = {
                        val proc: Process = when (spawned.size) {
                            0 -> BlockingIoFailureProcess(IoFailureMode.BROKEN_PIPE, started, release)
                            1 -> SimulatedSuProcess {
                                Thread.sleep(2_000L)
                                Triple(0, "late", "")
                            }
                            else -> SimulatedSuProcess { cmd -> Triple(0, "after_retry_timeout:$cmd", "") }
                        }
                        spawned.add(proc)
                        proc
                    },
                    idleTimeoutMs = PersistentRootShell.DEFAULT_IDLE_TIMEOUT_MS,
                    terminator = { proc ->
                        terms.computeIfAbsent(proc) { AtomicInteger(0) }.incrementAndGet()
                        proc.destroy()
                    },
                )
                try {
                    coroutineScope {
                        val running = async(Dispatchers.IO) { shell.run("hang_retry", timeoutMs = 150L) }
                        started.await(2, TimeUnit.SECONDS).shouldBeTrue()
                        shell.close()
                        release.countDown()

                        val timedOut = running.await().shouldNotBeNull()
                        timedOut.timedOut.shouldBeTrue()
                        spawned.size shouldBe 2
                        termCount(spawned[0]) shouldBe 1
                        termCount(spawned[1]) shouldBe 1
                        shell.hasActiveSession().shouldBeFalse()

                        val next = shell.run("recover_timeout", timeoutMs = 2_000L).shouldNotBeNull()
                        next.ok.shouldBeTrue()
                        next.stdout shouldBe "after_retry_timeout:recover_timeout"
                        spawned.size shouldBe 3
                        termCount(spawned[2]) shouldBe 0
                        shell.hasActiveSession().shouldBeTrue()
                    }
                } finally {
                    shell.close()
                }
            }

            // Case 5: Coroutine cancelled during retry under pending close -> terminated exactly once, next run stays alive.
            run {
                val started1 = CountDownLatch(1)
                val release1 = CountDownLatch(1)
                val started2 = CountDownLatch(1)
                val spawned = CopyOnWriteArrayList<Process>()
                val terms = ConcurrentHashMap<Process, AtomicInteger>()
                fun termCount(proc: Process): Int = terms[proc]?.get() ?: 0

                val shell = PersistentRootShell(
                    processFactory = {
                        val proc: Process = when (spawned.size) {
                            0 -> BlockingIoFailureProcess(IoFailureMode.BROKEN_PIPE, started1, release1)
                            1 -> SimulatedSuProcess {
                                started2.countDown()
                                Thread.sleep(10_000L)
                                Triple(0, "never", "")
                            }
                            else -> SimulatedSuProcess { cmd -> Triple(0, "after_retry_cancel:$cmd", "") }
                        }
                        spawned.add(proc)
                        proc
                    },
                    idleTimeoutMs = PersistentRootShell.DEFAULT_IDLE_TIMEOUT_MS,
                    terminator = { proc ->
                        terms.computeIfAbsent(proc) { AtomicInteger(0) }.incrementAndGet()
                        proc.destroy()
                    },
                )
                try {
                    coroutineScope {
                        val running = launch(Dispatchers.Default) {
                            shell.run("cancel_retry", timeoutMs = 4_000L)
                        }
                        started1.await(2, TimeUnit.SECONDS).shouldBeTrue()
                        shell.close()
                        release1.countDown()
                        started2.await(2, TimeUnit.SECONDS).shouldBeTrue()

                        running.cancelAndJoin()
                        spawned.size shouldBe 2
                        termCount(spawned[0]) shouldBe 1
                        termCount(spawned[1]) shouldBe 1
                        shell.hasActiveSession().shouldBeFalse()

                        val next = shell.run("recover_cancel", timeoutMs = 2_000L).shouldNotBeNull()
                        next.ok.shouldBeTrue()
                        next.stdout shouldBe "after_retry_cancel:recover_cancel"
                        spawned.size shouldBe 3
                        termCount(spawned[2]) shouldBe 0
                        shell.hasActiveSession().shouldBeTrue()
                    }
                } finally {
                    shell.close()
                }
            }
        }
}
