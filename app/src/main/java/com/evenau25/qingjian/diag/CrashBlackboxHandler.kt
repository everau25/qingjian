/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

import android.content.Context
import android.os.Build
import com.evenau25.qingjian.BuildConfig
import com.evenau25.qingjian.core.ColorOsGuidance
import com.evenau25.qingjian.domain.model.CrashRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

/** Structured Zero-PII JSON-lines crash record written to `filesDir/diag/crash.log`. */
@Serializable
data class CrashLogEntry(
    val id: String = UUID.randomUUID().toString(),
    val timestamp: Long,
    val versionName: String,
    val versionCode: Int,
    val deviceModel: String,
    val sdkInt: Int,
    val threadName: String,
    val exceptionType: String = "",
    val summary: String = "",
    val stackTrace: String,
) {
    fun toCrashRecord(): CrashRecord = CrashRecord(
        id = id,
        occurredAtMs = timestamp,
        appVersion = versionName,
        versionCode = versionCode,
        deviceSummary = "$deviceModel (API $sdkInt)",
        threadName = threadName,
        exceptionType = exceptionType,
        summary = summary,
        stackTrace = stackTrace,
    )
}

/**
 * Pure-JVM, thread-safe JSON-lines crash log store that scrubs every appended entry and
 * maintains a strict rolling cap of at most [maxEntries] (default 10) lines.
 */
class CrashLogStore(
    val logFile: File,
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1, got $maxEntries" }
    }

    private val lock = Any()

    /** Scrubs [entry], appends it, and atomically trims [logFile] to at most [maxEntries] entries. */
    fun append(
        entry: CrashLogEntry,
        extraSensitiveTerms: Iterable<String> = emptyList(),
    ): CrashLogEntry = synchronized(lock) {
        val sanitized = sanitizeEntry(entry, extraSensitiveTerms)
        val existing = readRawEntriesLocked()
        val kept = (existing + sanitized).takeLast(maxEntries)
        writeEntriesLocked(kept)
        sanitized
    }

    /** Formats and stores a [Throwable] with optional full exception-message redaction. */
    fun recordThrowable(
        throwable: Throwable,
        timestampMs: Long = System.currentTimeMillis(),
        versionName: String = "",
        versionCode: Int = 0,
        deviceModel: String = "",
        sdkInt: Int = 0,
        threadName: String = Thread.currentThread().name,
        redactMessages: Boolean = true,
        extraSensitiveTerms: Iterable<String> = emptyList(),
    ): CrashLogEntry {
        val exceptionType = throwable.javaClass.name
        val rawMsg = throwable.message.orEmpty()
        val summary = when {
            rawMsg.isBlank() -> throwable.javaClass.simpleName.ifBlank { exceptionType }
            redactMessages -> "${throwable.javaClass.simpleName.ifBlank { exceptionType }}: ${PiiScrubber.REDACTED}"
            else -> "${throwable.javaClass.simpleName.ifBlank { exceptionType }}: " +
                PiiScrubber.scrub(rawMsg, redactCjk = true, extraSensitiveTerms = extraSensitiveTerms, maxLength = 200)
        }
        val trace = formatSanitizedStackTrace(
            throwable = throwable,
            redactMessages = redactMessages,
            extraSensitiveTerms = extraSensitiveTerms,
        )
        return append(
            entry = CrashLogEntry(
                timestamp = timestampMs,
                versionName = versionName,
                versionCode = versionCode,
                deviceModel = deviceModel,
                sdkInt = sdkInt,
                threadName = threadName,
                exceptionType = exceptionType,
                summary = summary,
                stackTrace = trace,
            ),
            extraSensitiveTerms = extraSensitiveTerms,
        )
    }

    /** Returns stored entries ordered oldest to newest (at most [maxEntries]). */
    fun readAll(): List<CrashLogEntry> = synchronized(lock) {
        readRawEntriesLocked().takeLast(maxEntries)
    }

    /** Returns stored entries ordered newest first mapped to `:domain`'s [CrashRecord]. */
    fun readRecords(): List<CrashRecord> = readAll().asReversed().map { it.toCrashRecord() }

    fun clear() = synchronized(lock) {
        runCatching { logFile.delete() }
        Unit
    }

    private fun readRawEntriesLocked(): List<CrashLogEntry> {
        if (!logFile.isFile) return emptyList()
        return runCatching {
            logFile.readLines(Charsets.UTF_8)
                .asSequence()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .mapNotNull { line -> runCatching { json.decodeFromString<CrashLogEntry>(line) }.getOrNull() }
                .toList()
        }.getOrDefault(emptyList())
    }

    private fun writeEntriesLocked(entries: List<CrashLogEntry>) {
        logFile.parentFile?.mkdirs()
        val payload = buildString {
            for (entry in entries) {
                append(json.encodeToString(entry))
                append('\n')
            }
        }
        val tmp = File(logFile.parentFile, "${logFile.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        runCatching {
            Files.move(
                tmp.toPath(),
                logFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.getOrElse {
            Files.move(tmp.toPath(), logFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun sanitizeEntry(
        entry: CrashLogEntry,
        extraSensitiveTerms: Iterable<String>,
    ): CrashLogEntry = entry.copy(
        versionName = ColorOsGuidance.sanitize(entry.versionName, 48),
        deviceModel = ColorOsGuidance.sanitize(entry.deviceModel, 80),
        threadName = PiiScrubber.scrub(
            input = ColorOsGuidance.sanitize(entry.threadName, 80),
            redactCjk = true,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = 80,
        ),
        exceptionType = PiiScrubber.scrub(
            input = ColorOsGuidance.sanitize(entry.exceptionType, 160),
            redactCjk = true,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = 160,
        ),
        summary = PiiScrubber.scrub(
            input = entry.summary,
            redactCjk = true,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = MAX_SUMMARY_LENGTH,
        ),
        stackTrace = PiiScrubber.scrub(
            input = entry.stackTrace,
            redactCjk = true,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = MAX_STACK_LENGTH,
        ),
    )

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 10
        private const val MAX_SUMMARY_LENGTH = 256
        private const val MAX_STACK_LENGTH = 12_288
        private const val MAX_FRAMES_PER_THROWABLE = 64
        private const val MAX_CAUSE_DEPTH = 8

        private val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /**
         * Formats exception class names and stack frames (suitable for R8 `retrace` using the
         * archived `mapping.txt`) without leaking arbitrary exception messages or PII.
         */
        fun formatSanitizedStackTrace(
            throwable: Throwable,
            redactMessages: Boolean = true,
            extraSensitiveTerms: Iterable<String> = emptyList(),
        ): String {
            val sb = StringBuilder(1024)
            val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            appendThrowable(
                sb = sb,
                throwable = throwable,
                prefix = "",
                enclosingTrace = emptyArray(),
                seen = seen,
                depth = 0,
                redactMessages = redactMessages,
                extraSensitiveTerms = extraSensitiveTerms,
            )
            return sb.toString().trimEnd()
        }

        private fun appendThrowable(
            sb: StringBuilder,
            throwable: Throwable,
            prefix: String,
            enclosingTrace: Array<StackTraceElement>,
            seen: MutableSet<Throwable>,
            depth: Int,
            redactMessages: Boolean,
            extraSensitiveTerms: Iterable<String>,
        ) {
            if (depth > MAX_CAUSE_DEPTH || sb.length >= MAX_STACK_LENGTH) return
            sb.append(prefix).append(throwable.javaClass.name)
            val rawMsg = throwable.message
            if (!rawMsg.isNullOrBlank()) {
                sb.append(": ")
                if (redactMessages) {
                    sb.append(PiiScrubber.REDACTED)
                } else {
                    sb.append(
                        PiiScrubber.scrub(
                            input = rawMsg,
                            redactCjk = true,
                            extraSensitiveTerms = extraSensitiveTerms,
                            maxLength = MAX_SUMMARY_LENGTH,
                        ),
                    )
                }
            }
            sb.append('\n')
            if (!seen.add(throwable)) {
                sb.append("\t[CIRCULAR REFERENCE]\n")
                return
            }

            val trace = throwable.stackTrace
            var m = trace.lastIndex
            var n = enclosingTrace.lastIndex
            while (m >= 0 && n >= 0 && trace[m] == enclosingTrace[n]) {
                m--
                n--
            }
            val framesInCommon = trace.lastIndex - m
            val limit = minOf(m, MAX_FRAMES_PER_THROWABLE - 1)
            for (i in 0..limit) {
                sb.append("\tat ").append(trace[i].toString()).append('\n')
                if (sb.length >= MAX_STACK_LENGTH) break
            }
            if (m > limit) {
                sb.append("\t... ").append(m - limit).append(" frames truncated\n")
            }
            if (framesInCommon > 0) {
                sb.append("\t... ").append(framesInCommon).append(" more\n")
            }

            for (suppressed in throwable.suppressed) {
                appendThrowable(
                    sb = sb,
                    throwable = suppressed,
                    prefix = "\tSuppressed: ",
                    enclosingTrace = trace,
                    seen = seen,
                    depth = depth + 1,
                    redactMessages = redactMessages,
                    extraSensitiveTerms = extraSensitiveTerms,
                )
            }
            val cause = throwable.cause
            if (cause != null) {
                appendThrowable(
                    sb = sb,
                    throwable = cause,
                    prefix = "Caused by: ",
                    enclosingTrace = trace,
                    seen = seen,
                    depth = depth + 1,
                    redactMessages = redactMessages,
                    extraSensitiveTerms = extraSensitiveTerms,
                )
            }
        }
    }
}

/**
 * Uncaught exception interceptor that synchronously writes a scrubbed [CrashLogEntry] into
 * [store] and always delegates afterward to the previous [Thread.UncaughtExceptionHandler].
 */
class CrashBlackboxHandler(
    private val store: CrashLogStore,
    private val previousHandler: Thread.UncaughtExceptionHandler?,
    private val versionName: String,
    private val versionCode: Int,
    private val deviceModel: String,
    private val sdkInt: Int,
    private val redactMessages: Boolean = true,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : Thread.UncaughtExceptionHandler {

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        try {
            store.recordThrowable(
                throwable = throwable,
                timestampMs = clockMs(),
                versionName = versionName,
                versionCode = versionCode,
                deviceModel = deviceModel,
                sdkInt = sdkInt,
                threadName = thread.name,
                redactMessages = redactMessages,
            )
        } catch (_: Throwable) {
            // Never mask the original crash if disk storage is unavailable.
        } finally {
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        const val DIAG_DIR_NAME: String = "diag"
        const val CRASH_LOG_FILE_NAME: String = "crash.log"

        fun defaultLogFile(context: Context): File =
            File(File(context.applicationContext.filesDir, DIAG_DIR_NAME), CRASH_LOG_FILE_NAME)

        fun install(
            context: Context,
            versionName: String = BuildConfig.VERSION_NAME,
            versionCode: Int = BuildConfig.VERSION_CODE,
            maxEntries: Int = CrashLogStore.DEFAULT_MAX_ENTRIES,
        ): CrashLogStore {
            val store = CrashLogStore(defaultLogFile(context), maxEntries)
            val current = Thread.getDefaultUncaughtExceptionHandler()
            if (current !is CrashBlackboxHandler) {
                val model = listOf(Build.MANUFACTURER, Build.MODEL)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(" ")
                Thread.setDefaultUncaughtExceptionHandler(
                    CrashBlackboxHandler(
                        store = store,
                        previousHandler = current,
                        versionName = versionName,
                        versionCode = versionCode,
                        deviceModel = ColorOsGuidance.sanitize(model, 80),
                        sdkInt = Build.VERSION.SDK_INT,
                    ),
                )
            }
            return store
        }
    }
}
