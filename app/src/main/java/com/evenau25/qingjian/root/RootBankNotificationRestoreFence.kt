/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.capture.CaptureProcessOutcome
import com.evenau25.qingjian.capture.CaptureProcessor
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.BankNotificationParseResult
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.util.runSuspendCatching
import java.util.LinkedHashMap

/** Snapshot of a bank notification event that arrived while restore capture fencing was active (P0-1). */
internal data class PausedNotificationEvent(
    val userId: Int,
    val packageName: String,
    val notificationId: Int,
    val eventTimeMs: Long,
)

/** Atomically drained dirty packages and paused notification event metadata from [RootBankNotificationRestoreFence]. */
internal data class DrainedRestoreFence(
    val packages: Set<String>,
    val pausedEvents: List<PausedNotificationEvent>,
)

/**
 * Bounded per-notification pre-restore taint index used under [FoldedNotificationLineTracker]'s lock (P0-1).
 * Tracks notifications that received unsampled pre-restore (or unknown-time) updates during restore
 * pause so mixed post-restore snapshots never auto-post unproven lines.
 */
internal class PreRestoreNotificationTaintTracker(private val maxEntries: Int) {
    private data class TaintEntry(
        var latestEventMs: Long,
        val clearedRecordKeys: MutableSet<String> = HashSet(),
    )

    private val tainted = object : LinkedHashMap<Triple<Int, String, Int>, TaintEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<Int, String, Int>, TaintEntry>?): Boolean =
            size > maxEntries
    }

    fun markPausedUpdates(
        events: List<PausedNotificationEvent>,
        restoreFloorMs: Long,
        findLastPostTime: (Triple<Int, String, Int>) -> Long?,
    ) {
        for (ev in events) {
            val notifKey = Triple(ev.userId, ev.packageName, ev.notificationId)
            val prevLastPostTime = findLastPostTime(notifKey)
            val preOrUnknown = ev.eventTimeMs <= 0L || (restoreFloorMs > 0L && ev.eventTimeMs in 1L..restoreFloorMs)
            val newerThanTracked = prevLastPostTime == null || ev.eventTimeMs <= 0L || ev.eventTimeMs > prevLastPostTime
            if (preOrUnknown && newerThanTracked) {
                val existing = tainted[notifKey]
                if (existing == null) {
                    tainted[notifKey] = TaintEntry(ev.eventTimeMs)
                } else {
                    existing.latestEventMs = maxOf(existing.latestEventMs, ev.eventTimeMs)
                    existing.clearedRecordKeys.clear()
                }
            }
        }
    }

    fun isTainted(key: ActiveNotificationKey, notificationId: Int?): Boolean =
        tainted.entries.any { (taintKey, entry) ->
            matches(key, notificationId, taintKey) && key.recordKey !in entry.clearedRecordKeys
        }

    fun clearForRecord(key: ActiveNotificationKey, notificationId: Int?) {
        if (tainted.isEmpty()) return
        for ((taintKey, entry) in tainted) {
            if (matches(key, notificationId, taintKey) && entry.clearedRecordKeys.size < MAX_CLEARED_KEYS_PER_ENTRY) {
                entry.clearedRecordKeys.add(key.recordKey)
            }
        }
    }

    fun clearIfCovered(key: ActiveNotificationKey, notificationId: Int?, postTimeMs: Long) {
        if (tainted.isEmpty()) return
        for ((taintKey, entry) in tainted) {
            if (matches(key, notificationId, taintKey) &&
                (entry.latestEventMs <= 0L || postTimeMs >= entry.latestEventMs) &&
                entry.clearedRecordKeys.size < MAX_CLEARED_KEYS_PER_ENTRY
            ) {
                entry.clearedRecordKeys.add(key.recordKey)
            }
        }
    }

    fun clearPackage(packageName: String) {
        if (tainted.isNotEmpty()) tainted.keys.removeAll { it.second == packageName }
    }

    fun onCancel(userId: Int, packageName: String, notificationId: Int) {
        tainted.remove(Triple(userId, packageName, notificationId))
    }

    fun onCancelAll(userId: Int?, packageName: String?) {
        if (tainted.isEmpty()) return
        val allUsers = userId == null || userId < 0
        val allPkgs = packageName.isNullOrBlank()
        if (allUsers && allPkgs) {
            tainted.clear()
        } else {
            tainted.keys.removeAll { (u, p, _) -> (allUsers || u == userId) && (allPkgs || p == packageName) }
        }
    }

    companion object {
        private const val MAX_CLEARED_KEYS_PER_ENTRY = 64

        fun matches(key: ActiveNotificationKey, notificationId: Int?, taintKey: Triple<Int, String, Int>): Boolean {
            if (key.userId != taintKey.first || key.packageName != taintKey.second) return false
            if (notificationId != null) return notificationId == taintKey.third
            return key.recordKey.contains("|${taintKey.second}|${taintKey.third}|") ||
                key.recordKey.contains("|id=${taintKey.third}|")
        }
    }
}

/**
 * Freezes [bankWatcher] synchronously BEFORE waiting on [cancelAndDrainProbe] so debouncing bank
 * notification workers can never wake during probe drain, exit on global pause, and lose events
 * across a rolled-back restore (R05/F03/P0-2).
 */
internal suspend fun pauseAndDrainRootProducersForRestore(
    bankWatcher: RootBankNotificationWatcher?,
    cancelAndDrainProbe: suspend () -> Unit,
    resetClaims: () -> Unit,
) {
    val watcherJobs = bankWatcher?.beginPauseAndCollectJobsForRestore().orEmpty()
    cancelAndDrainProbe()
    resetClaims()
    bankWatcher?.awaitRestoreDrain(watcherJobs)
}

/**
 * Thread-safe restore-fencing state and debug-parse logging helpers for [RootBankNotificationWatcher] (R05).
 * Tracks packages and paused event timestamps arriving (or cancelled mid-debounce/mid-scan) while
 * full JSON restore was in progress so:
 * - On restore success, pre-floor (`postTimeMs <= restoreFloorMs`, including missing timestamps)
 *   notifications are baseline-seeded; post-floor records and dirty events during seeding are
 *   drained and scanned atomically once unpaused, with unsampled pre-restore updates taint-fenced (F02/P0-1).
 * - On restore failure/rollback, paused AND interrupted packages are re-scheduled without loss (F03/P0-2).
 */
internal class RootBankNotificationRestoreFence {
    private data class PendingEventEntry(
        val seq: Long,
        val event: PausedNotificationEvent,
    )

    private val lock = Any()
    @Volatile
    var isPaused: Boolean = false
        private set
    private var pendingSeq: Long = 0L
    private val dirtyDuringRestore = LinkedHashSet<String>()
    private val pausedEvents = ArrayList<PausedNotificationEvent>()
    private val pendingByPackage = HashMap<String, ArrayList<PendingEventEntry>>()

    fun beginPause() {
        synchronized(lock) {
            isPaused = true
            harvestAllPendingLocked()
        }
    }

    fun currentPendingSeq(): Long = synchronized(lock) { pendingSeq }

    fun recordPendingEvent(event: RootNotificationEvent, nowWallMs: Long) = synchronized(lock) {
        val pausedEvent = PausedNotificationEvent(
            userId = event.userId,
            packageName = event.packageName,
            notificationId = event.notificationId,
            eventTimeMs = event.eventEpochMs ?: nowWallMs,
        )
        if (isPaused) {
            dirtyDuringRestore.add(event.packageName)
            appendPausedEventLocked(pausedEvent)
            return@synchronized
        }
        val list = pendingByPackage.getOrPut(event.packageName) { ArrayList() }
        if (list.size >= MAX_PENDING_PER_PACKAGE) list.removeAt(0)
        list.add(PendingEventEntry(++pendingSeq, pausedEvent))
    }

    fun clearPendingEventsUpTo(packageName: String, maxSeq: Long) = synchronized(lock) {
        val list = pendingByPackage[packageName] ?: return@synchronized
        list.removeAll { it.seq <= maxSeq }
        if (list.isEmpty()) pendingByPackage.remove(packageName)
    }

    fun clearAllPendingEvents() = synchronized(lock) {
        pendingByPackage.clear()
    }

    fun recordIfPaused(packageName: String, externallyPaused: Boolean = false): Boolean = synchronized(lock) {
        if (!isPaused && !externallyPaused) return@synchronized false
        dirtyDuringRestore.add(packageName)
        harvestPendingForPackageLocked(packageName)
        true
    }

    fun recordIfPaused(
        event: RootNotificationEvent,
        externallyPaused: Boolean = false,
        nowWallMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(lock) {
        if (!isPaused && !externallyPaused) return@synchronized false
        dirtyDuringRestore.add(event.packageName)
        harvestPendingForPackageLocked(event.packageName)
        appendPausedEventLocked(
            PausedNotificationEvent(
                userId = event.userId,
                packageName = event.packageName,
                notificationId = event.notificationId,
                eventTimeMs = event.eventEpochMs ?: nowWallMs,
            ),
        )
        true
    }

    fun onCancel(userId: Int, packageName: String, notificationId: Int) = synchronized(lock) {
        if (pausedEvents.isNotEmpty()) {
            pausedEvents.removeAll { it.userId == userId && it.packageName == packageName && it.notificationId == notificationId }
        }
        val pending = pendingByPackage[packageName]
        if (pending != null) {
            pending.removeAll { it.event.userId == userId && it.event.notificationId == notificationId }
            if (pending.isEmpty()) pendingByPackage.remove(packageName)
        }
    }

    fun onCancelAll(userId: Int?, packageName: String?) = synchronized(lock) {
        val allUsers = userId == null || userId < 0
        val allPkgs = packageName.isNullOrBlank()
        if (pausedEvents.isNotEmpty()) {
            if (allUsers && allPkgs) {
                pausedEvents.clear()
            } else {
                pausedEvents.removeAll { ev -> (allUsers || ev.userId == userId) && (allPkgs || ev.packageName == packageName) }
            }
        }
        if (pendingByPackage.isNotEmpty()) {
            if (allUsers && allPkgs) {
                pendingByPackage.clear()
            } else {
                val it = pendingByPackage.entries.iterator()
                while (it.hasNext()) {
                    val (pkg, list) = it.next()
                    if (allPkgs || pkg == packageName) {
                        if (allUsers) {
                            it.remove()
                        } else {
                            list.removeAll { entry -> entry.event.userId == userId }
                            if (list.isEmpty()) it.remove()
                        }
                    }
                }
            }
        }
    }

    /** Preserves package names and unfinished events whose workers were cancelled when pausing for restore (F03/P0-1). */
    fun recordInterruptedPackages(packages: Collection<String>) {
        if (packages.isEmpty()) return
        synchronized(lock) {
            dirtyDuringRestore.addAll(packages)
            for (pkg in packages) harvestPendingForPackageLocked(pkg)
        }
    }

    private fun appendPausedEventLocked(event: PausedNotificationEvent) {
        if (pausedEvents.size < MAX_PAUSED_EVENTS) pausedEvents.add(event)
    }

    private fun harvestPendingForPackageLocked(packageName: String) {
        val entries = pendingByPackage.remove(packageName) ?: return
        for (entry in entries) appendPausedEventLocked(entry.event)
    }

    private fun harvestAllPendingLocked() {
        if (pendingByPackage.isEmpty()) return
        for ((pkg, entries) in pendingByPackage) {
            dirtyDuringRestore.add(pkg)
            for (entry in entries) appendPausedEventLocked(entry.event)
        }
        pendingByPackage.clear()
    }

    fun takeDirtyPackages(): Set<String> = takeDirtyAndPausedEvents().packages

    fun takeDirtyAndPausedEvents(): DrainedRestoreFence = synchronized(lock) {
        val pkgs = if (dirtyDuringRestore.isEmpty()) emptySet() else LinkedHashSet(dirtyDuringRestore).also { dirtyDuringRestore.clear() }
        val evs = if (pausedEvents.isEmpty()) emptyList() else ArrayList(pausedEvents).also { pausedEvents.clear() }
        DrainedRestoreFence(pkgs, evs)
    }

    /** Atomically clears local pause and drains every dirty package accumulated during seeding/pause (F02/F03). */
    fun endPauseAndTakeDirtyPackages(): Set<String> = endPauseAndTakeDirtyAndPausedEvents().packages

    fun endPauseAndTakeDirtyAndPausedEvents(): DrainedRestoreFence = synchronized(lock) {
        isPaused = false
        val pkgs = if (dirtyDuringRestore.isEmpty()) emptySet() else LinkedHashSet(dirtyDuringRestore).also { dirtyDuringRestore.clear() }
        val evs = if (pausedEvents.isEmpty()) emptyList() else ArrayList(pausedEvents).also { pausedEvents.clear() }
        DrainedRestoreFence(pkgs, evs)
    }

    fun endPause() {
        synchronized(lock) {
            isPaused = false
        }
    }

    companion object {
        private const val MAX_PAUSED_EVENTS = 256
        private const val MAX_PENDING_PER_PACKAGE = 64
        fun defaultIngestWithAck(
            host: CaptureRuntimeHost,
        ): suspend (ParsedBankNotification, Long, () -> Boolean) -> Boolean {
            val processor = CaptureProcessor(host)
            return { parsed, captureGen, allowed ->
                if (!host.isDatabaseAvailable || host.isCapturePausedForRestore()) {
                    false
                } else {
                    when (
                        val outcome = processor.processBankNotification(
                            parsed = parsed,
                            allowed = allowed,
                            expectedGeneration = captureGen,
                        )
                    ) {
                        is CaptureProcessOutcome.Skipped ->
                            outcome.reason != CaptureProcessor.DATABASE_UNAVAILABLE_MESSAGE &&
                                outcome.reason != CaptureProcessor.NOTIFY_DISABLED_MESSAGE &&
                                outcome.reason != CaptureGenerationPort.RESTORE_FENCE_MESSAGE
                        else -> host.isDatabaseAvailable && !host.isCapturePausedForRestore()
                    }
                }
            }
        }

        /**
         * Seeds pre-floor records (`postTimeMs <= restoreFloorMs`, treating missing-timestamp
         * `postTimeMs <= 0L` records under an active floor as pre-restore baseline) via
         * scan-generation-fenced `seedStaleRecord` so concurrent cancellations and existing folded
         * line histories are respected (F02/P0-1). Returns `true` only when the dump contains a
         * strictly post-floor record (`postTimeMs > restoreFloorMs`) or failed/degraded dump output
         * requiring normal post-unpause incremental scanning.
         */
        suspend fun seedPackageBaselineOnly(
            packageName: String,
            restoreFloorMs: Long,
            shell: ShellRunner,
            lineTracker: FoldedNotificationLineTracker,
            dumpTimeoutMs: Long,
        ): Boolean {
            val isWechat = packageName == PaymentApps.WECHAT
            val isEcommerce = BankNotificationApp.byPackage(packageName)?.isEcommerceNotify == true
            val cmd = RootEventCommandBuilder.buildScopedNotificationDumpCommand(
                targetPackage = packageName,
                wechatPaymentKeywordFilter = isWechat,
                ecommerceRefundKeywordFilter = isEcommerce,
            )
            val scanGen = lineTracker.beginScan()
            val dumpRes = shell.run(command = cmd, timeoutMs = dumpTimeoutMs)
            if (!dumpRes.ok) return true
            if (dumpRes.stdout.isBlank()) return dumpRes.stderr.isNotBlank()
            val records = RootNotificationDumpParser.parseActiveNotifications(dumpRes.stdout, packageName)
            if (records.isEmpty()) {
                return !RootNotificationDumpParser.hasValidDumpHeader(dumpRes.stdout)
            }
            var needsPostRestoreScan = false
            for (record in records) {
                val bodies = record.expandedBodies()
                if (bodies.isEmpty()) continue
                if (restoreFloorMs > 0L && record.postTimeMs <= restoreFloorMs) {
                    lineTracker.seedStaleRecord(record, bodies, scanGen)
                } else {
                    needsPostRestoreScan = true
                }
            }
            return needsPostRestoreScan
        }

        /**
         * Applies folded occurrence disambiguation and restore-boundary / missing-timestamp /
         * cold-history guardrails (P0-1). Returns `null` when an explicit body timestamp proves
         * the line predates [restoreFloorMs] (caller commits and skips); forces `requireReview = true`
         * whenever provenance across the restore boundary is unproven and body time is implicit.
         */
        fun resolveRestoreFencedNotification(
            baseParsed: ParsedBankNotification,
            delta: NotificationDeltaLine,
            recordPostTimeMs: Long,
            restoreFloorMs: Long,
        ): ParsedBankNotification? {
            val disambiguated = baseParsed.disambiguateFoldedOccurrence(delta.occurrenceInNotification)
            val missingTimestampUnderFloor = restoreFloorMs > 0L && recordPostTimeMs <= 0L
            if (delta.uncertainRestoreBoundary || missingTimestampUnderFloor) {
                if (disambiguated.timeExplicit && disambiguated.occurredAtMs <= restoreFloorMs) return null
                return if (!disambiguated.timeExplicit) disambiguated.copy(requireReview = true) else disambiguated
            }
            if (delta.uncertainColdHistory) {
                if (restoreFloorMs > 0L && disambiguated.timeExplicit && disambiguated.occurredAtMs <= restoreFloorMs) {
                    return null
                }
                return if (!disambiguated.timeExplicit) disambiguated.copy(requireReview = true) else disambiguated
            }
            return disambiguated
        }

        /** Seeds pre-floor baselines for [dirtyPackages] and collects any packages needing post-unpause scan. */
        suspend fun seedDirtyPackagesForRestoreSuccess(
            dirtyPackages: Set<String>,
            enabledPackages: Set<String>,
            restoreFloorMs: Long,
            shell: ShellRunner,
            lineTracker: FoldedNotificationLineTracker,
            dumpTimeoutMs: Long,
            postFloorPackages: MutableSet<String>,
        ) {
            for (pkg in dirtyPackages) {
                if (pkg !in enabledPackages) continue
                val needsScan = runSuspendCatching {
                    seedPackageBaselineOnly(pkg, restoreFloorMs, shell, lineTracker, dumpTimeoutMs)
                }.getOrDefault(true)
                if (needsScan) postFloorPackages.add(pkg)
            }
        }

        /**
         * Records a bank/wallet/SMS notification parse outcome into [ManualDebugRecorder] AFTER
         * [com.evenau25.qingjian.core.bank.BankNotificationParser.parse] has consumed the raw text.
         * Sensitive bank/SMS packages and OTP/auth texts always drop `rawLines` (`isSensitive=true`).
         */
        fun recordDebugNotificationParse(
            recorder: ManualDebugRecorder?,
            packageName: String,
            title: String,
            body: String,
            result: BankNotificationParseResult,
            durationMs: Long,
        ) {
            if (recorder == null || !recorder.isRecording) return
            val rawLines = listOf(title, body).filter(String::isNotBlank)
            val isSensitive = CapturePrivacy.isSensitiveForDebug(
                pkg = packageName,
                activity = "",
                texts = rawLines,
            )
            val parsed = result.parsed
            if (parsed == null) {
                recorder.record(
                    kind = "bank_notify_parse",
                    pkg = packageName,
                    outcome = "ignored",
                    reason = result.reason,
                    durationMs = durationMs,
                    rawLines = if (isSensitive) emptyList() else rawLines,
                    isSensitive = isSensitive,
                    liveHint = if (isSensitive) "通知跳过 · 敏感已脱敏" else "通知跳过 · ${result.reason}",
                )
            } else {
                recorder.record(
                    kind = "bank_notify_parse",
                    pkg = packageName,
                    outcome = "matched",
                    reason = "${parsed.bankId} ${parsed.direction.name} hasTail=${parsed.cardTail != null}",
                    durationMs = durationMs,
                    rawLines = if (isSensitive) emptyList() else rawLines,
                    isSensitive = isSensitive,
                    liveHint = "${parsed.bankId} 命中通知",
                )
            }
        }
    }
}
