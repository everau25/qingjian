/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

@Serializable
data class ManualDebugEvent(
    val seq: Int,
    val atMs: Long,
    val offsetMs: Long,
    val kind: String,
    val pkg: String = "",
    val activity: String = "",
    val outcome: String = "",
    val reason: String = "",
    val durationMs: Long? = null,
    val extra: Map<String, String> = emptyMap(),
    val sanitizedLines: List<String> = emptyList(),
)

@Serializable
data class ManualDebugSessionBundle(
    val schemaVersion: Int = 1,
    val sessionId: String,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val stopReason: String,
    val includeSanitizedText: Boolean,
    val appVersion: DiagnosticAppVersion? = null,
    val device: DiagnosticDeviceInfo? = null,
    val rootStatus: DiagnosticRootStatus? = null,
    val eventsCount: Int,
    val events: List<ManualDebugEvent>,
)

data class ManualDebugUiState(
    val recording: Boolean = false,
    val sessionId: String = "",
    val startedAtMs: Long = 0L,
    val autoStopAtMs: Long = 0L,
    val includeSanitizedText: Boolean = false,
    val eventCount: Int = 0,
    val liveStatus: String = "未开始调试录制",
    val lastCompletedSession: ManualDebugSessionBundle? = null,
)

/**
 * Pure, thread-safe manual debug session recorder:
 * - Zero overhead when idle (no events buffered when `recording == false`).
 * - Bounded by [maxSessionDurationMs] (default 10 min) and [maxEvents] (1,000 events) so it can
 *   never leak memory or run forever if forgotten.
 * - Strictly separates everyday 100% Zero-PII diagnostic bundles from explicit user-triggered debug
 *   sessions, and NEVER stores text for sensitive/password pages even when `includeSanitizedText` is ON.
 */
class ManualDebugRecorder(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxSessionDurationMs: Long = DEFAULT_MAX_DURATION_MS,
    private val maxEvents: Int = DEFAULT_MAX_EVENTS,
) {
    private val lock = Any()
    private val _uiState = MutableStateFlow(ManualDebugUiState())
    val uiState: StateFlow<ManualDebugUiState> = _uiState.asStateFlow()

    private var activeSessionId: String = ""
    private var activeStartedAtMs: Long = 0L
    private var activeAutoStopAtMs: Long = 0L
    private var activeIncludeText: Boolean = false
    private var activeEvents = ArrayList<ManualDebugEvent>()
    private var lastCompleted: ManualDebugSessionBundle? = null

    val isRecording: Boolean
        get() = synchronized(lock) {
            if (activeSessionId.isEmpty()) return false
            if (clockMs() >= activeAutoStopAtMs) {
                stopLocked(reason = "timeout_10m")
                return false
            }
            true
        }

    fun start(includeSanitizedText: Boolean): ManualDebugUiState = synchronized(lock) {
        val now = clockMs()
        activeSessionId = UUID.randomUUID().toString().take(8)
        activeStartedAtMs = now
        activeAutoStopAtMs = now + maxSessionDurationMs
        activeIncludeText = includeSanitizedText
        activeEvents = ArrayList(64)
        val banner = if (includeSanitizedText) "录制中(含去敏文本) · 等待事件…" else "录制中(零文本) · 等待事件…"
        publishStateLocked(banner)
    }

    /**
     * Records one event into the active debug session (no-op when idle).
     * If [isSensitive] is true, [rawLines] are ALWAYS discarded regardless of `includeSanitizedText`.
     */
    fun record(
        kind: String,
        pkg: String = "",
        activity: String = "",
        outcome: String = "",
        reason: String = "",
        durationMs: Long? = null,
        extra: Map<String, String> = emptyMap(),
        rawLines: List<String> = emptyList(),
        isSensitive: Boolean = false,
        liveHint: String? = null,
    ) {
        synchronized(lock) {
            if (activeSessionId.isEmpty()) return
            val now = clockMs()
            if (now >= activeAutoStopAtMs) {
                stopLocked(reason = "timeout_10m")
                return
            }
            val safeLines = if (activeIncludeText && !isSensitive && rawLines.isNotEmpty()) {
                rawLines.take(MAX_LINES_PER_EVENT).mapNotNull { line ->
                    PiiScrubber.scrubForDebugText(line, maxLength = 200).takeIf { it.isNotBlank() }
                }
            } else {
                emptyList()
            }
            val safeExtra = extra.entries.associate { (k, v) ->
                k.take(40) to if (activeIncludeText && !isSensitive) {
                    PiiScrubber.scrubForDebugText(v, maxLength = 180)
                } else {
                    PiiScrubber.scrub(v, redactCjk = true, maxLength = 160)
                }
            }
            val event = ManualDebugEvent(
                seq = activeEvents.size + 1,
                atMs = now,
                offsetMs = (now - activeStartedAtMs).coerceAtLeast(0L),
                kind = kind.take(40),
                pkg = pkg.take(96),
                activity = activity.take(140),
                outcome = outcome.take(64),
                reason = reason.take(120),
                durationMs = durationMs,
                extra = safeExtra,
                sanitizedLines = safeLines,
            )
            if (activeEvents.size >= maxEvents) {
                activeEvents.removeAt(0)
            }
            activeEvents.add(event)
            val status = liveHint ?: formatLiveStatus(event)
            publishStateLocked(status)
        }
    }

    fun stop(
        reason: String = "manual_stop",
        appVersion: DiagnosticAppVersion? = null,
        device: DiagnosticDeviceInfo? = null,
        rootStatus: DiagnosticRootStatus? = null,
    ): ManualDebugSessionBundle? = synchronized(lock) {
        if (activeSessionId.isEmpty()) return lastCompleted
        stopLocked(reason, appVersion, device, rootStatus)
    }

    /** Enriches the most recently completed session with device/version/root metadata for export. */
    fun attachMetadataToLastCompleted(
        appVersion: DiagnosticAppVersion,
        device: DiagnosticDeviceInfo,
        rootStatus: DiagnosticRootStatus,
    ): ManualDebugSessionBundle? = synchronized(lock) {
        val current = lastCompleted ?: return null
        val enriched = current.copy(appVersion = appVersion, device = device, rootStatus = rootStatus)
        lastCompleted = enriched
        _uiState.value = _uiState.value.copy(lastCompletedSession = enriched)
        enriched
    }

    fun clearLastCompleted() = synchronized(lock) {
        lastCompleted = null
        _uiState.value = _uiState.value.copy(lastCompletedSession = null)
    }

    fun checkAutoStop(): ManualDebugSessionBundle? = synchronized(lock) {
        if (activeSessionId.isNotEmpty() && clockMs() >= activeAutoStopAtMs) {
            stopLocked(reason = "timeout_10m")
        } else {
            null
        }
    }

    private fun stopLocked(
        reason: String,
        appVersion: DiagnosticAppVersion? = null,
        device: DiagnosticDeviceInfo? = null,
        rootStatus: DiagnosticRootStatus? = null,
    ): ManualDebugSessionBundle {
        val now = clockMs()
        val bundle = ManualDebugSessionBundle(
            sessionId = activeSessionId,
            startedAtMs = activeStartedAtMs,
            stoppedAtMs = now,
            stopReason = reason,
            includeSanitizedText = activeIncludeText,
            appVersion = appVersion,
            device = device,
            rootStatus = rootStatus,
            eventsCount = activeEvents.size,
            events = activeEvents.toList(),
        )
        lastCompleted = bundle
        activeSessionId = ""
        activeStartedAtMs = 0L
        activeAutoStopAtMs = 0L
        activeEvents = ArrayList()
        _uiState.value = ManualDebugUiState(
            recording = false,
            sessionId = "",
            startedAtMs = 0L,
            autoStopAtMs = 0L,
            includeSanitizedText = activeIncludeText,
            eventCount = bundle.eventsCount,
            liveStatus = "已停止 · 共 ${bundle.eventsCount} 条记录",
            lastCompletedSession = bundle,
        )
        return bundle
    }

    private fun publishStateLocked(liveStatus: String): ManualDebugUiState {
        val state = ManualDebugUiState(
            recording = activeSessionId.isNotEmpty(),
            sessionId = activeSessionId,
            startedAtMs = activeStartedAtMs,
            autoStopAtMs = activeAutoStopAtMs,
            includeSanitizedText = activeIncludeText,
            eventCount = activeEvents.size,
            liveStatus = liveStatus,
            lastCompletedSession = lastCompleted,
        )
        _uiState.value = state
        return state
    }

    private fun formatLiveStatus(event: ManualDebugEvent): String {
        val shortAct = event.activity.substringAfterLast('.').ifBlank { event.pkg.substringAfterLast('.') }
        val detail = event.reason.ifBlank { event.outcome }
        return if (shortAct.isNotBlank() && detail.isNotBlank()) {
            "$shortAct · $detail"
        } else {
            detail.ifBlank { event.kind }
        }.take(42)
    }

    companion object {
        const val DEFAULT_MAX_DURATION_MS: Long = 10 * 60_000L
        const val DEFAULT_MAX_EVENTS: Int = 1_000
        private const val MAX_LINES_PER_EVENT: Int = 60

        private val prettyJson: Json = Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        fun toJson(bundle: ManualDebugSessionBundle): String = prettyJson.encodeToString(bundle) + "\n"

        /** Writes [bundle] atomically into `filesDir/diag/` for FileProvider sharing. */
        fun exportToFile(outputDir: File, bundle: ManualDebugSessionBundle): File {
            outputDir.mkdirs()
            val target = File(outputDir, "qingjian-debug-${bundle.stoppedAtMs}-${bundle.sessionId}.json")
            val tmp = File(outputDir, "${target.name}.tmp")
            tmp.writeText(toJson(bundle), Charsets.UTF_8)
            runCatching {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }.getOrElse {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return target
        }

        fun buildReadablePreview(bundle: ManualDebugSessionBundle): String = buildString {
            appendLine("会话 #${bundle.sessionId} · 共 ${bundle.eventsCount} 条事件 · 模式=${if (bundle.includeSanitizedText) "含去敏文本" else "Zero-PII 零文本"}")
            appendLine("结束原因：${bundle.stopReason}")
            appendLine("--------------------------------")
            for (ev in bundle.events.takeLast(120)) {
                val sec = "%.1fs".format(ev.offsetMs / 1000.0)
                val shortAct = ev.activity.substringAfterLast('.').ifBlank { ev.pkg }
                append("+$sec [${ev.kind}] $shortAct -> ${ev.outcome}")
                if (ev.reason.isNotBlank()) append(" (${ev.reason})")
                if (ev.durationMs != null) append(" ${ev.durationMs}ms")
                appendLine()
                if (ev.sanitizedLines.isNotEmpty()) {
                    appendLine("   文本: ${ev.sanitizedLines.take(8).joinToString(" | ")}")
                }
            }
        }
    }
}
