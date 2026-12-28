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
}
