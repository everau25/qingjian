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

import android.os.SystemClock
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages the passive 24/7 UID-0 `logcat -b events` watcher for [RootCaptureService],
 * including dynamic 11-app target restarts, 3s `HB ready` watchdog, exponential backoff,
 * and health signaling into [RootHealthWatchdog].
 */
internal class RootEventStreamController(
    private val ownPackage: String,
    private val scope: CoroutineScope,
    private val diagnostics: CaptureDiagnosticSink,
    private val shouldStayActive: () -> Boolean,
    private val desiredTargets: () -> Set<String>,
    private val onEvent: (RootActivityEvent, Boolean) -> Unit,
    private val desiredBankNotificationTargets: () -> Set<String> = { emptySet() },
    private val onNotificationEvent: (RootNotificationEvent) -> Unit = {},
    private val onStreamReady: (Boolean) -> Unit = {},
    private val onRootRevoked: (RootCommandResult) -> Unit = {},
    private val healthWatchdog: RootHealthWatchdog? = null,
    private val shell: ShellRunner = SuShellRunner,
    private val nowElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
    private val watchdogMs: Long = STREAM_WATCHDOG_MS,
    private val initialBackoffMs: Long = INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = MAX_BACKOFF_MS,
    private val maxConsecutiveSuUnavailable: Int = MAX_CONSECUTIVE_SU_UNAVAILABLE,
) {
    private val rawLinesReceived = AtomicLong(0L)
    @Volatile private var streamJob: Job? = null
    @Volatile private var activeTargetPackages: Set<String> = emptySet()
    @Volatile private var activeBankNotificationPackages: Set<String> = emptySet()
    @Volatile var streamConnected: Boolean = false
        private set
    @Volatile private var lastRawLineAtElapsedMs: Long = -1L
    @Volatile private var lastHeartbeatAtElapsedMs: Long = Long.MIN_VALUE
    @Volatile var lastStreamError: String = ""
        private set

    val rawLinesCount: Long get() = rawLinesReceived.get()
    val activeTargetCount: Int get() = activeTargetPackages.size
    val lastRawLineAgeMs: Long
        get() = lastRawLineAtElapsedMs.let { at ->
            if (at < 0L) -1L else (nowElapsedMs() - at).coerceAtLeast(0L)
        }

    @Synchronized
    fun ensureStarted() {
        if (!shouldStayActive()) return

        val targets = desiredTargets()
        val bankTargets = desiredBankNotificationTargets()
        if (streamJob?.isActive == true) {
            if (!RootEventParser.shouldRestartEventStream(activeTargetPackages, targets) &&
                activeBankNotificationPackages == bankTargets
            ) return
            stop()
        }

        activeTargetPackages = targets
        activeBankNotificationPackages = bankTargets
        val streamCommand = RootEventCommandBuilder.buildEventStreamCommand(
            ownPackage = ownPackage,
            targetPackages = targets,
            bankNotificationPackages = bankTargets,
        )

        streamJob = scope.launch {
            val selfJob = coroutineContext[Job]
            var backoffMs = initialBackoffMs
            var attemptIndex = 0
            var consecutiveSuUnavailable = 0
            while (isActive && shouldStayActive()) {
                val isReconnect = attemptIndex++ > 0
                val startedAt = nowElapsedMs()
                val streamStartedEpochMs = nowEpochMs()
                val rawAtStart = rawLinesReceived.get()
                var candidateEventsInSession = 0L
                synchronized(this@RootEventStreamController) {
                    if (streamJob === selfJob) streamConnected = true
                }
                lastStreamError = ""
                recordDiag("started") {
                    JSONObject()
                        .put("rawLinesTotal", rawAtStart)
                        .put("targetCount", targets.size)
                        .put("reconnect", isReconnect)
                        .toString()
                }
                val result = coroutineScope {
                    val runner = async {
                        shell.streamLines(streamCommand) { line ->
                            consecutiveSuUnavailable = 0
                            val rawTotal = rawLinesReceived.incrementAndGet()
                            val now = nowElapsedMs()
                            lastRawLineAtElapsedMs = now
                            if (rawTotal == rawAtStart + 1L) {
                                lastHeartbeatAtElapsedMs = now
                                healthWatchdog?.recordHealthyHeartbeat(now)
                                onStreamReady(isReconnect)
                            } else if (lastHeartbeatAtElapsedMs == Long.MIN_VALUE ||
                                now - lastHeartbeatAtElapsedMs >= HEARTBEAT_THROTTLE_MS
                            ) {
                                lastHeartbeatAtElapsedMs = now
                                healthWatchdog?.recordHealthyHeartbeat(now)
                            }
                            if (line == "HB" || line.startsWith("HB ")) return@streamLines
                            if (RootNotificationDumpParser.isNotificationEventLine(line)) {
                                candidateEventsInSession += 1L
                                val notifEvent = RootNotificationDumpParser.parseNotificationEventLine(line)
                                    ?: return@streamLines
                                val isInitialTail = isInitialTailLine(
                                    candidateEventIndex = candidateEventsInSession,
                                    eventEpochMs = notifEvent.eventEpochMs,
                                    streamStartedEpochMs = streamStartedEpochMs,
                                )
                                if (!isInitialTail) {
                                    onNotificationEvent(notifEvent)
                                }
                                return@streamLines
                            }
                            if (!RootEventParser.isCandidateLine(line)) return@streamLines
                            candidateEventsInSession += 1L
                            val event = RootEventParser.parseLine(line) ?: return@streamLines
                            val isInitialTail = isInitialTailLine(
                                candidateEventIndex = candidateEventsInSession,
                                eventEpochMs = event.eventEpochMs,
                                streamStartedEpochMs = streamStartedEpochMs,
                            )
                            onEvent(event, isInitialTail)
                        }
                    }
                    val watchdog = launch {
                        delay(watchdogMs)
                        if (rawLinesReceived.get() == rawAtStart && runner.isActive) {
                            lastStreamError = "no_lines_timeout"
                            recordDiag("no_lines") {
                                JSONObject()
                                    .put("elapsedMs", (nowElapsedMs() - startedAt).coerceAtLeast(0L))
                                    .toString()
                            }
                            runner.cancel()
                        }
                    }
                    try {
                        runner.await()
                    } catch (cancelled: CancellationException) {
                        if (!isActive) throw cancelled
                        RootCommandResult(
                            exitCode = -1,
                            stdout = "",
                            stderr = lastStreamError.ifBlank { "no_lines_timeout" },
                            timedOut = true,
                        )
                    } finally {
                        watchdog.cancel()
                    }
                }
                synchronized(this@RootEventStreamController) {
                    if (streamJob === selfJob) streamConnected = false
                }
                if (!isActive || !shouldStayActive()) break
                val now = nowElapsedMs()
                lastStreamError = result.stderr.ifBlank { "stream_exit_${result.exitCode}" }
                if (!result.timedOut && RootPrivilegeManager.isExplicitRootRevocation(result)) {
                    healthWatchdog?.recordWatchdogRestart(lastStreamError.take(80), now)
                    recordDiag("revoked") {
                        JSONObject()
                            .put("exitCode", result.exitCode)
                            .put("stderr", lastStreamError.take(160))
                            .toString()
                    }
                    onRootRevoked(result)
                    break
                }
                if (RootPrivilegeManager.isSuUnavailable(result)) {
                    consecutiveSuUnavailable += 1
                    if (consecutiveSuUnavailable >= maxConsecutiveSuUnavailable) {
                        lastStreamError = SU_UNAVAILABLE_PAUSED_ERROR
                        healthWatchdog?.recordWatchdogRestart(lastStreamError, now)
                        recordDiag("su_unavailable_paused") {
                            JSONObject().put("attempts", consecutiveSuUnavailable).toString()
                        }
                        break
                    }
                } else {
                    consecutiveSuUnavailable = 0
                }
                healthWatchdog?.recordWatchdogRestart(lastStreamError.take(80), now)
                recordDiag("exited") {
                    JSONObject()
                        .put("exitCode", result.exitCode)
                        .put("timedOut", result.timedOut)
                        .put("rawLines", rawLinesReceived.get() - rawAtStart)
                        .put("stderr", lastStreamError.take(160))
                        .toString()
                }
                if (now - startedAt > maxBackoffMs) {
                    backoffMs = initialBackoffMs
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(maxBackoffMs)
            }
        }
    }

    @Synchronized
    fun stop() {
        streamConnected = false
        streamJob?.cancel()
        streamJob = null
    }

    private fun recordDiag(outcome: String, buildDetail: () -> String) {
        runCatching { diagnostics.recordEvent("system", "root_stream", outcome, buildDetail()) }
    }

    companion object {
        const val STREAM_WATCHDOG_MS = 3_000L
        const val INITIAL_BACKOFF_MS = 1_500L
        const val MAX_BACKOFF_MS = 15_000L
        const val MAX_CONSECUTIVE_SU_UNAVAILABLE = 3
        const val SU_UNAVAILABLE_PAUSED_ERROR = "su_unavailable_paused"
        internal const val INITIAL_TAIL_CLOCK_SKEW_MS = 50L
        private const val HEARTBEAT_THROTTLE_MS = 30_000L

        /**
         * Identifies whether a candidate `logcat -b events -T 1 -v epoch` line is the single
         * historical pre-start tail line rather than a real live event occurring immediately
         * after stream startup/reconnect.
         *
         * - Only the first candidate event (`candidateEventIndex == 1L`) can originate from `-T 1`.
         * - Requires a parsed `-v epoch` timestamp strictly earlier than
         *   `streamStartedEpochMs - INITIAL_TAIL_CLOCK_SKEW_MS`; live events immediately after
         *   startup (even within 1ms–150ms) and lines without epoch timestamps are never dropped.
         */
        internal fun isInitialTailLine(
            candidateEventIndex: Long,
            eventEpochMs: Long?,
            streamStartedEpochMs: Long,
        ): Boolean {
            if (candidateEventIndex != 1L) return false
            if (eventEpochMs == null) return false
            return eventEpochMs < streamStartedEpochMs - INITIAL_TAIL_CLOCK_SKEW_MS
        }
    }
}
