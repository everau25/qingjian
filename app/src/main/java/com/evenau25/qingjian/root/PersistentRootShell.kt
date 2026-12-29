/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Reusable interactive UID-0 `su` text shell with per-command UUID sentinel framing,
 * strict timeout circuit-breaking, and automatic idle reclamation (default 60s, 0 idle power).
 *
 * Only used for short text commands (`id`, `dumpsys`, `appops`, `am`); binary `screencap`
 * and long-lived `logcat` streams stay isolated on dedicated processes.
 */
internal class PersistentRootShell(
    private val processFactory: () -> Process? = ::startInteractiveSu,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val terminator: (Process) -> Unit = SuShellRunner::terminateAsync,
) {
    private data class Session(
        val process: Process,
        val writer: BufferedWriter,
        val stdout: BufferedReader,
        val stderr: BufferedReader,
        val terminated: AtomicBoolean = AtomicBoolean(false),
    )

    private val mutex = Mutex()
    private val stateLock = Any()
    private var session: Session? = null
    private var inUse: Boolean = false
    private var closePending: Boolean = false
    private var idleFuture: ScheduledFuture<*>? = null

    /**
     * Executes [command] inside the persistent UID-0 shell.
     * Returns `null` when `su` cannot be spawned or hits persistent IO failure (EOF / broken pipe),
     * letting the caller fall back to one-shot `su -c` for real exitCode and stderr.
     */
    suspend fun run(command: String, timeoutMs: Long = 5_000L): RootCommandResult? =
        withContext(Dispatchers.IO) {
            if (command.isBlank()) return@withContext RootCommandResult(-1, "", "empty command")
            val effectiveTimeoutMs = timeoutMs.coerceAtLeast(100L)
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                beginUse()
                try {
                    val active = ensureSession() ?: return@withLock null
                    try {
                        executeInSession(active, command, effectiveTimeoutMs)
                    } catch (cancelled: CancellationException) {
                        invalidateSession(active)
                        throw cancelled
                    } catch (_: IOException) {
                        invalidateSession(active)
                        currentCoroutineContext().ensureActive()
                        // Retry once on a fresh shell if the prior session died silently while idle.
                        val fresh = ensureSession() ?: return@withLock null
                        try {
                            executeInSession(fresh, command, effectiveTimeoutMs)
                        } catch (retryCancel: CancellationException) {
                            invalidateSession(fresh)
                            throw retryCancel
                        } catch (_: IOException) {
                            invalidateSession(fresh)
                            null
                        }
                    }
                } finally {
                    releaseUseAndScheduleIdle()
                }
            }
        }

    /** Immediately closes any idle interactive shell (or marks an active one for close on exit). */
    fun close() {
        val toTerminate = synchronized(stateLock) {
            idleFuture?.cancel(false)
            idleFuture = null
            if (inUse) {
                closePending = true
                null
            } else {
                closePending = false
                val existing = session
                session = null
                if (existing != null && existing.terminated.compareAndSet(false, true)) {
                    existing.process
                } else {
                    null
                }
            }
        }
        toTerminate?.let(terminator)
    }

    internal fun hasActiveSession(): Boolean = synchronized(stateLock) {
        session?.process?.isAlive == true
    }

    private fun beginUse() {
        synchronized(stateLock) {
            idleFuture?.cancel(false)
            idleFuture = null
            closePending = false
            inUse = true
        }
    }

    private fun ensureSession(): Session? {
        val staleToTerminate = synchronized(stateLock) {
            val existing = session
            if (existing != null && existing.process.isAlive) {
                return existing
            }
            session = null
            if (existing != null && existing.terminated.compareAndSet(false, true)) {
                existing.process
            } else {
                null
            }
        }
        staleToTerminate?.let(terminator)
        val proc = processFactory() ?: return null
        val created = try {
            Session(
                process = proc,
                writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8)),
                stdout = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)),
                stderr = BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)),
            )
        } catch (t: Throwable) {
            terminator(proc)
            throw t
        }
        synchronized(stateLock) {
            session = created
        }
        return created
    }

    private fun invalidateSession(target: Session) {
        val toKill = synchronized(stateLock) {
            idleFuture?.cancel(false)
            idleFuture = null
            if (session === target) {
                session = null
            }
            if (target.terminated.compareAndSet(false, true)) target.process else null
        }
        toKill?.let(terminator)
    }

    private fun releaseUseAndScheduleIdle() {
        val deferredTerminate = synchronized(stateLock) {
            inUse = false
            val active = session ?: run {
                closePending = false
                return
            }
            if (closePending) {
                closePending = false
                idleFuture?.cancel(false)
                idleFuture = null
                session = null
                if (active.terminated.compareAndSet(false, true)) active.process else null
            } else if (!active.process.isAlive) {
                session = null
                null
            } else {
                idleFuture?.cancel(false)
                val delayMs = idleTimeoutMs.coerceAtLeast(10L)
                idleFuture = idleReaper.schedule({
                    val toClose = synchronized(stateLock) {
                        if (inUse) {
                            null
                        } else {
                            idleFuture = null
                            val current = session
                            session = null
                            if (current != null && current.terminated.compareAndSet(false, true)) {
                                current.process
                            } else {
                                null
                            }
                        }
                    }
                    toClose?.let(terminator)
                }, delayMs, TimeUnit.MILLISECONDS)
                null
            }
        }
        deferredTerminate?.let(terminator)
    }

    private suspend fun executeInSession(
        active: Session,
        command: String,
        timeoutMs: Long,
    ): RootCommandResult = suspendCancellableCoroutine { cont ->
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        val outMarkerPrefix = "__QJ_OUT_${token}__:"
        val errMarker = "__QJ_ERR_${token}__"

        // Run command inside a subshell `( ... )` so an internal `exit` never terminates the shared su shell.
        val payload = buildString {
            append("( ")
            append(command)
            append("\n)\n")
            append("__qj_rc=\$?\n")
            append("printf '\\n")
            append(errMarker)
            append("\\n' >&2\n")
            append("printf '\\n")
            append(outMarkerPrefix)
            append("%d\\n' \"\$__qj_rc\"\n")
        }

        val stdoutRef = AtomicReference<Future<Pair<Int, String>>?>(null)
        val stderrRef = AtomicReference<Future<String>?>(null)
        val workerRef = AtomicReference<Future<*>?>(null)
        val cancelled = AtomicBoolean(false)

        cont.invokeOnCancellation {
            cancelled.set(true)
            stdoutRef.get()?.cancel(true)
            stderrRef.get()?.cancel(true)
            workerRef.get()?.cancel(true)
            invalidateSession(active)
        }

        val worker = streamReaderPool.submit {
            try {
                if (cancelled.get()) {
                    invalidateSession(active)
                    return@submit
                }
                active.writer.write(payload)
                active.writer.flush()

                val stdoutFuture = streamReaderPool.submit<Pair<Int, String>> {
                    readUntilOutMarker(active.stdout, outMarkerPrefix, MAX_STDOUT_CHARS)
                }
                val stderrFuture = streamReaderPool.submit<String> {
                    readUntilErrMarker(active.stderr, errMarker, MAX_STDERR_CHARS)
                }
                stdoutRef.set(stdoutFuture)
                stderrRef.set(stderrFuture)
                if (cancelled.get()) {
                    stdoutFuture.cancel(true)
                    stderrFuture.cancel(true)
                    invalidateSession(active)
                    return@submit
                }

                val (exitCode, stdoutText) = try {
                    stdoutFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    stdoutFuture.cancel(true)
                    stderrFuture.cancel(true)
                    invalidateSession(active)
                    if (cont.isActive) {
                        cont.resume(
                            RootCommandResult(
                                exitCode = -1,
                                stdout = "",
                                stderr = "command timed out after ${timeoutMs}ms",
                                timedOut = true,
                            ),
                        )
                    }
                    return@submit
                } catch (e: ExecutionException) {
                    stderrFuture.cancel(true)
                    val ioErr = (e.cause as? IOException) ?: IOException(e.cause?.message ?: "stdout read error", e.cause)
                    if (!cancelled.get() && cont.isActive) cont.resumeWithException(ioErr)
                    return@submit
                } catch (_: CancellationException) {
                    stdoutFuture.cancel(true)
                    stderrFuture.cancel(true)
                    invalidateSession(active)
                    return@submit
                } catch (_: InterruptedException) {
                    stdoutFuture.cancel(true)
                    stderrFuture.cancel(true)
                    invalidateSession(active)
                    Thread.currentThread().interrupt()
                    return@submit
                }

                val stderrText = try {
                    stderrFuture.get(minOf(timeoutMs, STDERR_TIMEOUT_MS), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    stderrFuture.cancel(true)
                    invalidateSession(active)
                    ""
                } catch (_: ExecutionException) {
                    invalidateSession(active)
                    ""
                } catch (_: CancellationException) {
                    stderrFuture.cancel(true)
                    invalidateSession(active)
                    return@submit
                } catch (_: InterruptedException) {
                    stderrFuture.cancel(true)
                    invalidateSession(active)
                    Thread.currentThread().interrupt()
                    return@submit
                }

                if (!cancelled.get() && cont.isActive) {
                    cont.resume(
                        RootCommandResult(
                            exitCode = exitCode,
                            stdout = stdoutText.trim(),
                            stderr = stderrText.trim(),
                        ),
                    )
                }
            } catch (e: IOException) {
                if (!cancelled.get() && cont.isActive) cont.resumeWithException(e)
            } catch (t: Throwable) {
                if (!cancelled.get() && cont.isActive) cont.resumeWithException(t)
            }
        }
        workerRef.set(worker)
        if (cancelled.get()) {
            worker.cancel(true)
            invalidateSession(active)
        }
    }

    private fun readUntilOutMarker(
        reader: BufferedReader,
        markerPrefix: String,
        maxChars: Int,
    ): Pair<Int, String> {
        val sb = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: throw IOException("persistent su stdout EOF")
            if (line.startsWith(markerPrefix)) {
                val code = line.removePrefix(markerPrefix).trim().toIntOrNull() ?: -1
                return code to sb.toString()
            }
            if (sb.length < maxChars) {
                if (sb.isNotEmpty()) sb.append('\n')
                val remaining = maxChars - sb.length
                if (remaining > 0) sb.append(line.take(remaining))
            }
        }
    }

    private fun readUntilErrMarker(
        reader: BufferedReader,
        marker: String,
        maxChars: Int,
    ): String {
        val sb = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: return sb.toString()
            if (line == marker) return sb.toString()
            if (sb.length < maxChars) {
                if (sb.isNotEmpty()) sb.append('\n')
                val remaining = maxChars - sb.length
                if (remaining > 0) sb.append(line.take(remaining))
            }
        }
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 60_000L
        private const val STDERR_TIMEOUT_MS: Long = 500L
        private const val MAX_STDOUT_CHARS: Int = 256 * 1024
        private const val MAX_STDERR_CHARS: Int = 64 * 1024

        private val streamReaderPool: ExecutorService = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "qingjian-persistent-su-io").apply { isDaemon = true }
        }

        private val idleReaper: ScheduledThreadPoolExecutor = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "qingjian-persistent-su-reaper").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
        }

        private fun startInteractiveSu(): Process? = try {
            ProcessBuilder("su").start()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
}
