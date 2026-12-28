/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.SystemClockPort

enum class RootHealthStatus {
    HEALTHY,
    DEGRADED,
    SILENT_DEATH_ALERTED,
}

/** Configuration thresholds for [RootHealthStateMachine]. */
data class RootHealthConfig(
    val failureThreshold: Int = 3,
    val heartbeatTimeoutMs: Long = 180_000L,
    val alertCooldownMs: Long = 0L,
) {
    init {
        require(failureThreshold >= 1) { "failureThreshold 必须大于等于 1" }
        require(heartbeatTimeoutMs >= 1_000L) { "heartbeatTimeoutMs 必须大于等于 1000ms" }
        require(alertCooldownMs >= 0L) { "alertCooldownMs 不可为负" }
    }
}

/** Input signals fed by `RootCaptureService` / `RootHealthWatchdog`. */
sealed class RootHealthEvent {
    abstract val atMs: Long

    data class ServiceFailure(val reason: String, override val atMs: Long) : RootHealthEvent()
    data class StreamWatchdogRestart(val reason: String, override val atMs: Long) : RootHealthEvent()
    data class ProcessKilled(val reason: String, override val atMs: Long) : RootHealthEvent()
    data class HealthyHeartbeat(override val atMs: Long) : RootHealthEvent()
}

/** Immutable snapshot of Pure-Root background health. */
data class RootHealthSnapshot(
    val status: RootHealthStatus = RootHealthStatus.HEALTHY,
    val consecutiveFailures: Int = 0,
    val totalFailuresSinceRecovery: Int = 0,
    val alertActive: Boolean = false,
    val lastFailureReason: String? = null,
    val lastFailureAtMs: Long? = null,
    val lastHealthyAtMs: Long? = null,
    val lastAlertAtMs: Long? = null,
)

/** Deterministic output of a single state-machine step. */
data class RootHealthTransition(
    val snapshot: RootHealthSnapshot,
    val shouldEmitAlert: Boolean = false,
    val alertReason: String? = null,
    val recoveredFromAlert: Boolean = false,
)

/**
 * Pure state machine tracking consecutive `RootCaptureService` failures, stream watchdog restarts,
 * and ColorOS process kills:
 * - Escalates to [RootHealthStatus.SILENT_DEATH_ALERTED] once consecutive failures hit `failureThreshold`.
 * - Fires the silent-death alert callback ONCE per outage (zero duplicate alert spam while unhealthy).
 * - Resets failure counter & alert latch cleanly on [RootHealthEvent.HealthyHeartbeat], allowing
 *   fresh outages later to alert normally.
 */
class RootHealthStateMachine(
    private val config: RootHealthConfig = RootHealthConfig(),
    private val clock: ClockPort = SystemClockPort,
    private val onSilentDeathAlert: ((RootHealthSnapshot, String) -> Unit)? = null,
    private val onRecovered: ((RootHealthSnapshot) -> Unit)? = null,
    initialState: RootHealthSnapshot = RootHealthSnapshot(),
) {
    private var state: RootHealthSnapshot = initialState

    @Synchronized
    fun currentSnapshot(): RootHealthSnapshot = state

    @Synchronized
    fun record(event: RootHealthEvent): RootHealthTransition {
        val transition = reduce(state, event, config)
        state = transition.snapshot
        if (transition.shouldEmitAlert && transition.alertReason != null) {
            onSilentDeathAlert?.invoke(transition.snapshot, transition.alertReason)
        } else if (transition.recoveredFromAlert) {
            onRecovered?.invoke(transition.snapshot)
        }
        return transition
    }

    fun recordServiceFailure(reason: String, atMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition =
        record(RootHealthEvent.ServiceFailure(reason = reason, atMs = atMs))

    fun recordWatchdogRestart(reason: String, atMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition =
        record(RootHealthEvent.StreamWatchdogRestart(reason = reason, atMs = atMs))

    fun recordProcessKill(reason: String, atMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition =
        record(RootHealthEvent.ProcessKilled(reason = reason, atMs = atMs))

    fun recordHealthyHeartbeat(atMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition =
        record(RootHealthEvent.HealthyHeartbeat(atMs = atMs))

    /** Checks whether heartbeat staleness alone indicates silent background death. */
    @Synchronized
    fun checkStaleness(nowMs: Long = clock.elapsedRealtimeMs()): RootHealthTransition {
        val lastHealthy = state.lastHealthyAtMs
            ?: return RootHealthTransition(snapshot = state)
        val elapsed = nowMs - lastHealthy
        if (elapsed < config.heartbeatTimeoutMs) {
            return RootHealthTransition(snapshot = state)
        }
        val reason = "heartbeat_timeout:${elapsed}ms"
        val lastAlertAtMs = state.lastAlertAtMs
        val cooldownReady = lastAlertAtMs == null || (nowMs - lastAlertAtMs) >= config.alertCooldownMs
        val emit = !state.alertActive && cooldownReady
        val next = state.copy(
            status = if (emit || state.alertActive) RootHealthStatus.SILENT_DEATH_ALERTED else RootHealthStatus.DEGRADED,
            alertActive = state.alertActive || emit,
            lastFailureReason = reason,
            lastFailureAtMs = nowMs,
            lastAlertAtMs = if (emit) nowMs else state.lastAlertAtMs,
        )
        state = next
        if (emit) {
            onSilentDeathAlert?.invoke(next, reason)
        }
        return RootHealthTransition(
            snapshot = next,
            shouldEmitAlert = emit,
            alertReason = if (emit) reason else null,
        )
    }

    @Synchronized
    fun reset() {
        state = RootHealthSnapshot()
    }

    companion object {
        /** Pure, stateless reducer directly testable with Kotest PBT over arbitrary event sequences. */
        fun reduce(
            current: RootHealthSnapshot,
            event: RootHealthEvent,
            config: RootHealthConfig = RootHealthConfig(),
        ): RootHealthTransition = when (event) {
            is RootHealthEvent.HealthyHeartbeat -> {
                val recovered = current.alertActive
                val next = current.copy(
                    status = RootHealthStatus.HEALTHY,
                    consecutiveFailures = 0,
                    totalFailuresSinceRecovery = 0,
                    alertActive = false,
                    lastHealthyAtMs = event.atMs,
                )
                RootHealthTransition(
                    snapshot = next,
                    shouldEmitAlert = false,
                    alertReason = null,
                    recoveredFromAlert = recovered,
                )
            }

            is RootHealthEvent.ServiceFailure ->
                reduceFailure(current, "service_failure:${event.reason}", event.atMs, config)

            is RootHealthEvent.StreamWatchdogRestart ->
                reduceFailure(current, "watchdog_restart:${event.reason}", event.atMs, config)

            is RootHealthEvent.ProcessKilled ->
                reduceFailure(current, "process_killed:${event.reason}", event.atMs, config)
        }

        private fun reduceFailure(
            current: RootHealthSnapshot,
            reason: String,
            atMs: Long,
            config: RootHealthConfig,
        ): RootHealthTransition {
            val nextConsecutive = current.consecutiveFailures + 1
            val nextTotal = current.totalFailuresSinceRecovery + 1
            val thresholdReached = nextConsecutive >= config.failureThreshold
            val cooldownSatisfied = current.lastAlertAtMs == null ||
                (atMs - current.lastAlertAtMs) >= config.alertCooldownMs
            val emitAlert = thresholdReached && !current.alertActive && cooldownSatisfied
            val nextAlertActive = current.alertActive || emitAlert
            val nextStatus = if (nextAlertActive) {
                RootHealthStatus.SILENT_DEATH_ALERTED
            } else {
                RootHealthStatus.DEGRADED
            }
            val next = current.copy(
                status = nextStatus,
                consecutiveFailures = nextConsecutive,
                totalFailuresSinceRecovery = nextTotal,
                alertActive = nextAlertActive,
                lastFailureReason = reason,
                lastFailureAtMs = atMs,
                lastAlertAtMs = if (emitAlert) atMs else current.lastAlertAtMs,
            )
            return RootHealthTransition(
                snapshot = next,
                shouldEmitAlert = emitAlert,
                alertReason = if (emitAlert) reason else null,
                recoveredFromAlert = false,
            )
        }
    }
}
