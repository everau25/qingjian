/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import android.os.OperationCanceledException
import android.util.Log
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.formatSanitizedErrorJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal const val SAF_TRUNCATE_WRITE_MODE: String = "wt"
internal val SAF_TRUNCATE_WRITE_MODES: List<String> = listOf(
    SAF_TRUNCATE_WRITE_MODE,
    "rwt",
    "w",
)
internal const val DOCUMENT_PICKER_UNAVAILABLE_MESSAGE: String =
    "当前设备未找到系统文件管理器，无法打开文件选择器"

private val UNRECOVERABLE_SAF_ERROR_TOKENS: List<String> = listOf(
    "enospc",
    "no space",
    "disk full",
    "edquot",
    "quota exceeded",
    "eacces",
    "eperm",
    "permission denied",
    "access denied",
    "operation not permitted",
    "erofs",
    "read-only",
    "read only",
    "enoent",
    "no such file",
    "does not exist",
    "not found",
    "no content provider",
    "eisdir",
    "is a directory",
    "enotdir",
    "ebadf",
    "bad file descriptor",
    "i/o error",
    "input/output error",
    "too many open files",
    "canceled",
    "cancelled",
)

private val EIO_WORD_REGEX: Regex = Regex("""\beio\b""")

private val RECOVERABLE_IO_MODE_TOKENS: List<String> = listOf(
    "mode",
    "truncat",
    "unsupported",
    "not supported",
    "einval",
    "invalid argument",
    "eopnotsupp",
    "operation not supported",
)

private val NON_SEEKABLE_TRUNCATE_TOKENS: List<String> = listOf(
    "espipe",
    "illegal seek",
    "einval",
    "invalid argument",
    "eopnotsupp",
    "operation not supported",
    "not seekable",
    "unseekable",
)

/**
 * Opens a SAF output stream trying `"wt"` first, then degrading to `"rwt"` and `"w"` (with explicit
 * `FileChannel.truncate(0L)` on `"w"` so shorter overwrites never leave trailing stale bytes; if
 * truncation fails on a demonstrably non-empty channel, the stream is closed and the error is
 * rethrown rather than corrupting the existing file).
 * Unrecoverable failures (cancellation, permission denial, disk full, read-only FS, missing target,
 * or unexpected runtime errors) are rethrown immediately without silent fallback.
 */
internal fun ContentResolver.openTruncatingOutputStream(uri: Uri): OutputStream? =
    openTruncatingOutputStreamWithFallback(
        openByMode = { mode -> openOutputStream(uri, mode) },
    )

internal fun openTruncatingOutputStreamWithFallback(
    openByMode: (mode: String) -> OutputStream?,
    truncateOnWriteOnlyFallback: (OutputStream) -> Unit = ::truncateFallbackOutputStream,
): OutputStream? {
    var suppressedFailures: MutableList<Throwable>? = null
    for (idx in SAF_TRUNCATE_WRITE_MODES.indices) {
        val mode = SAF_TRUNCATE_WRITE_MODES[idx]
        val isLastMode = idx == SAF_TRUNCATE_WRITE_MODES.lastIndex
        val stream = try {
            openByMode(mode)
        } catch (error: Throwable) {
            if (isLastMode || !isRecoverableSafModeFailure(error)) {
                suppressedFailures?.forEach { prev ->
                    if (prev !== error) error.addSuppressed(prev)
                }
                throw error
            }
            (suppressedFailures ?: mutableListOf<Throwable>().also { suppressedFailures = it }).add(error)
            null
        }
        if (stream != null) {
            if (!mode.contains('t')) {
                try {
                    truncateOnWriteOnlyFallback(stream)
                } catch (error: Throwable) {
                    runCatching { stream.close() }.onFailure { closeErr ->
                        if (closeErr !== error) error.addSuppressed(closeErr)
                    }
                    suppressedFailures?.forEach { prev ->
                        if (prev !== error) error.addSuppressed(prev)
                    }
                    throw error
                }
            }
            return stream
        }
    }
    return null
}

internal fun truncateFallbackOutputStream(stream: OutputStream) {
    val fileStream = stream as? FileOutputStream ?: return
    truncateFallbackFileChannel(fileStream.channel)
}

internal fun truncateFallbackFileChannel(channel: FileChannel) {
    try {
        channel.truncate(0L)
        channel.position(0L)
    } catch (error: IOException) {
        if (!isNonSeekableTruncateError(error) || !channel.isOpen) {
            throw error
        }
        val existingSize = probeChannelSizeOrNull(channel)
        if (!channel.isOpen || (existingSize != null && existingSize > 0L)) {
            throw error
        }
    }
}

private fun probeChannelSizeOrNull(channel: FileChannel): Long? = try {
    channel.size()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: IOException) {
    null
} catch (_: RuntimeException) {
    null
}

internal fun isRecoverableSafModeFailure(error: Throwable): Boolean {
    val chain = collectCauseChain(error)
    for (cause in chain) {
        if (cause is Error ||
            cause is CancellationException ||
            cause is SecurityException ||
            cause is OperationCanceledException ||
            cause.javaClass.name == "android.os.OperationCanceledException" ||
            cause.javaClass.name == "androidx.core.os.OperationCanceledException"
        ) {
            return false
        }
    }
    val combinedMsg = chain.mapNotNull { it.message?.lowercase(Locale.ROOT) }.joinToString(" | ")
    if (hasUnrecoverableSafToken(combinedMsg)) {
        return false
    }
    return when (error) {
        is IllegalArgumentException,
        is UnsupportedOperationException,
        is FileNotFoundException,
        -> true
        is IOException -> RECOVERABLE_IO_MODE_TOKENS.any { token -> token in combinedMsg }
        else -> false
    }
}

internal fun isNonSeekableTruncateError(error: IOException): Boolean {
    val combinedMsg = collectCauseChain(error)
        .mapNotNull { it.message?.lowercase(Locale.ROOT) }
        .joinToString(" | ")
    if (hasUnrecoverableSafToken(combinedMsg)) {
        return false
    }
    return NON_SEEKABLE_TRUNCATE_TOKENS.any { token -> token in combinedMsg }
}

private fun hasUnrecoverableSafToken(lowercaseMsg: String): Boolean =
    UNRECOVERABLE_SAF_ERROR_TOKENS.any { token -> token in lowercaseMsg } ||
        EIO_WORD_REGEX.containsMatchIn(lowercaseMsg)

private fun collectCauseChain(error: Throwable): List<Throwable> {
    val chain = ArrayList<Throwable>(4)
    var current: Throwable? = error
    while (current != null && chain.size < 8 && chain.none { it === current }) {
        chain.add(current)
        current = current.cause
    }
    return chain
}

/**
 * Safely invokes a SAF `ActivityResultLauncher.launch(...)` call, catching [ActivityNotFoundException]
 * and surfacing a clear user-facing error instead of crashing on stripped ROMs.
 */
internal inline fun launchSafPickerSafely(
    onUnavailable: (String) -> Unit,
    launchBlock: () -> Unit,
): Boolean = try {
    launchBlock()
    true
} catch (_: ActivityNotFoundException) {
    onUnavailable(DOCUMENT_PICKER_UNAVAILABLE_MESSAGE)
    false
}

/**
 * Runs durable IO work inside [appScope] (surviving back navigation and screen rotation) while
 * executing [onUiResult] strictly inside [uiScope] so disposed Compose screens never leak state
 * or crash after destruction.
 */
internal fun <T> runDurableForUi(
    appScope: CoroutineScope,
    uiScope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    work: suspend () -> T,
    onUiResult: suspend (Result<T>) -> Unit,
): Deferred<Result<T>> {
    val deferred = appScope.async(dispatcher) {
        try {
            Result.success(work())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }
    uiScope.launch {
        val outcome = deferred.await()
        onUiResult(outcome)
    }
    return deferred
}

/**
 * Launches durable persistence/sync work inside [appScope] so pressing Back mid-toggle never
 * cancels DataStore writes or `RootCaptureService` synchronization. Never swallows unexpected
 * exceptions silently: rethrows [CancellationException] and records Zero-PII diagnostics.
 */
internal fun launchDurableIo(
    appScope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    diagnostics: CaptureDiagnosticSink? = null,
    stage: String = "ui_durable_io",
    onError: ((Throwable) -> Unit)? = null,
    block: suspend () -> Unit,
): Job = appScope.launch(dispatcher) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        val detail = formatSanitizedErrorJson(error, stage)
        try {
            diagnostics?.recordEvent("ui", stage, "error", detail)
        } catch (diagCancelled: CancellationException) {
            throw diagCancelled
        } catch (diagErr: Throwable) {
            runCatching { Log.w("QingJianUiIo", "$detail (${diagErr.javaClass.simpleName})") }
        }
        onError?.invoke(error)
        if (diagnostics == null && onError == null) {
            runCatching { Log.w("QingJianUiIo", detail) }
        }
    }
}

/**
 * Process-scoped atomic busy gate for mutually exclusive durable operations (backup/restore,
 * CSV import/export, batch undo, Root one-tap setup). Prevents double-tap concurrency even
 * within the same Compose frame or across screen re-entry while an operation is still running.
 */
internal class DurableOperationGate {
    private val active = AtomicBoolean(false)
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun <T> runExclusive(
        appScope: CoroutineScope,
        uiScope: CoroutineScope,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        work: suspend () -> T,
        onUiResult: suspend (Result<T>) -> Unit,
    ): Deferred<Result<T>>? {
        if (!active.compareAndSet(false, true)) return null
        _busy.value = true
        val deferred = appScope.async(dispatcher) {
            try {
                Result.success(work())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            } finally {
                active.set(false)
                _busy.value = false
            }
        }
        uiScope.launch {
            val outcome = deferred.await()
            onUiResult(outcome)
        }
        return deferred
    }
}
