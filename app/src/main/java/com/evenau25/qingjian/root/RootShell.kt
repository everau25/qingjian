/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-or-later).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.evenau25.qingjian.root

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Adler32
import java.util.zip.CRC32

/** Fast non-cryptographic frame identity for skipping decode+OCR on byte-identical static frames. */
data class FrameFingerprint(
    val size: Int,
    val crc32: Long,
    val adler32: Long,
)

/** Result of a single text Root shell invocation. */
data class RootCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
) {
    val ok: Boolean get() = !timedOut && exitCode == 0
}

/** Result of a binary Root shell invocation (e.g., `screencap -p` streamed purely in RAM). */
class RootBinaryResult(
    val exitCode: Int,
    val bytes: ByteArray,
    val stderr: String,
    val timedOut: Boolean = false,
    val truncated: Boolean = false,
) {
    val ok: Boolean get() = !timedOut && !truncated && exitCode == 0
}

/** Injectable Root shell execution boundary for pure JVM unit testing. */
interface ShellRunner {
    suspend fun run(command: String, timeoutMs: Long = 5_000L): RootCommandResult

    suspend fun runBytes(
        command: String,
        timeoutMs: Long = 5_000L,
        maxBytes: Int = DEFAULT_MAX_BINARY_BYTES,
    ): RootBinaryResult = RootBinaryResult(-1, ByteArray(0), "runBytes not implemented")

    suspend fun streamLines(
        command: String,
        onLine: suspend (String) -> Unit,
    ): RootCommandResult = RootCommandResult(-1, "", "streamLines not implemented")

    companion object {
        const val DEFAULT_MAX_BINARY_BYTES = 16 * 1024 * 1024
        private val PNG_MAGIC = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )

        fun isPng(bytes: ByteArray): Boolean {
            if (bytes.size < PNG_MAGIC.size) return false
            for (i in PNG_MAGIC.indices) {
                if (bytes[i] != PNG_MAGIC[i]) return false
            }
            return true
        }

        fun frameFingerprint(bytes: ByteArray): FrameFingerprint {
            val crc = CRC32().apply { update(bytes) }.value
            val adler = Adler32().apply { update(bytes) }.value
            return FrameFingerprint(bytes.size, crc, adler)
        }

        /**
         * Highest power-of-2 `inSampleSize` whose longest decoded edge remains at least [maxEdge],
         * avoiding unnecessary downscaling of small OCR text.
         */
        fun computeInSampleSize(rawWidth: Int, rawHeight: Int, maxEdge: Int): Int {
            if (rawWidth < 1 || rawHeight < 1 || maxEdge < 1) return 1
            val longest = maxOf(rawWidth, rawHeight)
            var sample = 1
            while (longest / (sample * 2) >= maxEdge) {
                sample *= 2
            }
            return sample
        }
    }
}

/**
 * Pure-App Root shell runner backed by `su -c`.
 * Executes strictly on [Dispatchers.IO] with bounded IO executor stream draining and
 * non-blocking asynchronous process termination on a dedicated daemon `terminatorExecutor`.
 */
object SuShellRunner : ShellRunner {
    private const val MAX_CAPTURE_BYTES = 256 * 1024
    private const val MAX_STDERR_BYTES = 64 * 1024
    private const val BUFFER_BYTES = 8192

    private val ioThreadSeq = AtomicInteger(1)
    private val ioExecutor: ExecutorService = ThreadPoolExecutor(
        0,
        12,
        15L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { runnable ->
            Thread(runnable, "root-shell-io-${ioThreadSeq.getAndIncrement()}").apply { isDaemon = true }
        },
        { runnable, _ ->
            Thread(runnable, "root-shell-io-overflow").apply { isDaemon = true }.start()
        },
    )

    private val terminatorExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "root-shell-terminator").apply { isDaemon = true }
    }

    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
        withContext(Dispatchers.IO) {
            if (command.isBlank()) return@withContext RootCommandResult(-1, "", "empty command")
            val effectiveTimeoutMs = timeoutMs.coerceAtLeast(100L)
            val process = startSuProcess(command)
                ?: return@withContext RootCommandResult(-1, "", "su unavailable")
            runCatching { process.outputStream.close() }

            val stdoutRef = AtomicReference("")
            val stderrRef = AtomicReference("")
            val stdoutDrain = submitTextDrain(process.inputStream, MAX_CAPTURE_BYTES, stdoutRef)
            val stderrDrain = submitTextDrain(process.errorStream, MAX_STDERR_BYTES, stderrRef)
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) terminateAsync(process)
            }
            try {
                val finished = process.waitFor(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
                currentCoroutineContext().ensureActive()
                if (!finished) {
                    terminate(process)
                    awaitQuietly(stdoutDrain, 300L)
                    awaitQuietly(stderrDrain, 300L)
                    return@withContext RootCommandResult(
                        exitCode = -1,
                        stdout = stdoutRef.get().trim(),
                        stderr = stderrRef.get().trim()
                            .ifEmpty { "command timed out after ${effectiveTimeoutMs}ms" },
                        timedOut = true,
                    )
                }
                awaitQuietly(stdoutDrain, 1_000L)
                awaitQuietly(stderrDrain, 1_000L)
                RootCommandResult(
                    exitCode = process.exitValue(),
                    stdout = stdoutRef.get().trim(),
                    stderr = stderrRef.get().trim(),
                )
            } catch (e: CancellationException) {
                terminateAsync(process)
                throw e
            } catch (e: InterruptedException) {
                terminateAsync(process)
                Thread.currentThread().interrupt()
                RootCommandResult(-1, stdoutRef.get().trim(), e.message ?: "interrupted")
            } catch (e: IOException) {
                terminateAsync(process)
                RootCommandResult(-1, stdoutRef.get().trim(), e.message ?: "io error")
            } finally {
                cancelHandle?.dispose()
            }
        }

    override suspend fun runBytes(
        command: String,
        timeoutMs: Long,
        maxBytes: Int,
    ): RootBinaryResult = withContext(Dispatchers.IO) {
        if (command.isBlank()) return@withContext RootBinaryResult(-1, ByteArray(0), "empty command")
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(100L)
        val effectiveMaxBytes = maxBytes.coerceAtLeast(1024)
        val process = startSuProcess(command)
            ?: return@withContext RootBinaryResult(-1, ByteArray(0), "su unavailable")
        runCatching { process.outputStream.close() }

        val bytesRef = AtomicReference(ByteArray(0))
        val truncatedRef = AtomicBoolean(false)
        val stderrRef = AtomicReference("")
        val stdoutDrain = submitBinaryDrain(process.inputStream, effectiveMaxBytes, bytesRef, truncatedRef)
        val stderrDrain = submitTextDrain(process.errorStream, MAX_STDERR_BYTES, stderrRef)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) terminateAsync(process)
        }
        try {
            val finished = process.waitFor(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
            currentCoroutineContext().ensureActive()
            if (!finished) {
                terminate(process)
                awaitQuietly(stdoutDrain, 300L)
                awaitQuietly(stderrDrain, 300L)
                return@withContext RootBinaryResult(
                    exitCode = -1,
                    bytes = ByteArray(0),
                    stderr = stderrRef.get().trim()
                        .ifEmpty { "command timed out after ${effectiveTimeoutMs}ms" },
                    timedOut = true,
                    truncated = truncatedRef.get(),
                )
            }
            awaitQuietly(stdoutDrain, 1_500L)
            awaitQuietly(stderrDrain, 1_000L)
            RootBinaryResult(
                exitCode = process.exitValue(),
                bytes = if (truncatedRef.get()) ByteArray(0) else bytesRef.get(),
                stderr = stderrRef.get().trim(),
                truncated = truncatedRef.get(),
            )
        } catch (e: CancellationException) {
            terminateAsync(process)
            throw e
        } catch (e: InterruptedException) {
            terminateAsync(process)
            Thread.currentThread().interrupt()
            RootBinaryResult(-1, ByteArray(0), e.message ?: "interrupted")
        } catch (e: IOException) {
            terminateAsync(process)
            RootBinaryResult(-1, ByteArray(0), e.message ?: "io error")
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun streamLines(
        command: String,
        onLine: suspend (String) -> Unit,
    ): RootCommandResult = withContext(Dispatchers.IO) {
        if (command.isBlank()) return@withContext RootCommandResult(-1, "", "empty command")
        val process = startSuProcess(command)
            ?: return@withContext RootCommandResult(-1, "", "su unavailable")
        runCatching { process.outputStream.close() }

        val stderrRef = AtomicReference("")
        val stderrDrain = submitTextDrain(process.errorStream, MAX_STDERR_BYTES, stderrRef)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) terminateAsync(process)
        }
        try {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    currentCoroutineContext().ensureActive()
                    onLine(line)
                }
            }
            process.waitFor(1_000L, TimeUnit.MILLISECONDS)
            awaitQuietly(stderrDrain, 500L)
            val exitCode = runCatching { process.exitValue() }.getOrDefault(-1)
            RootCommandResult(exitCode, "", stderrRef.get().trim())
        } catch (e: CancellationException) {
            terminateAsync(process)
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            terminateAsync(process)
            awaitQuietly(stderrDrain, 300L)
            RootCommandResult(-1, "", stderrRef.get().trim().ifEmpty { e.message ?: "stream io error" })
        } finally {
            cancelHandle?.dispose()
            terminateAsync(process)
        }
    }

    /** Schedules process destruction off the caller thread (returns immediately, `< 50ms`). */
    fun terminateAsync(process: Process, onCompleted: (() -> Unit)? = null) {
        runCatching {
            terminatorExecutor.execute {
                try {
                    terminate(process)
                } finally {
                    onCompleted?.invoke()
                }
            }
        }.onFailure {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.destroyForcibly() }
            onCompleted?.invoke()
        }
    }

    private fun startSuProcess(command: String): Process? = try {
        ProcessBuilder("su", "-c", command).start()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun submitTextDrain(
        stream: InputStream,
        maxBytes: Int,
        target: AtomicReference<String>,
    ): Future<*> = ioExecutor.submit {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        var captured = 0
        try {
            stream.use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    val remaining = maxBytes - captured
                    if (remaining > 0) {
                        val toWrite = minOf(count, remaining)
                        out.write(buffer, 0, toWrite)
                        captured += toWrite
                    }
                }
            }
        } catch (_: IOException) {
            // Stream closed on timeout or process termination.
        } finally {
            target.set(out.toString(Charsets.UTF_8.name()))
        }
    }

    private fun submitBinaryDrain(
        stream: InputStream,
        maxBytes: Int,
        target: AtomicReference<ByteArray>,
        truncated: AtomicBoolean,
    ): Future<*> = ioExecutor.submit {
        val out = ByteArrayOutputStream(64 * 1024)
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0
        try {
            stream.use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (total + count <= maxBytes) {
                        out.write(buffer, 0, count)
                    } else {
                        truncated.set(true)
                    }
                    total += count
                }
            }
        } catch (_: IOException) {
            // Stream closed on timeout or process termination.
        } finally {
            target.set(if (truncated.get()) ByteArray(0) else out.toByteArray())
        }
    }

    private fun terminate(process: Process) {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.destroy() }
        val exited = runCatching { process.waitFor(150L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!exited) {
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(350L, TimeUnit.MILLISECONDS) }
        }
    }

    private fun awaitQuietly(future: Future<*>, timeoutMs: Long) {
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
        } catch (_: ExecutionException) {
            // Drain errors are already captured as truncated/empty output.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
