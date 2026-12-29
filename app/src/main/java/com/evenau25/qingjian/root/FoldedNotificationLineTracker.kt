/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import java.util.LinkedHashMap

/**
 * Stable identity for an active notification record in Android's shade.
 * Intentionally excludes mutable timestamps (`postTimeMs` / `mUpdateTimeMs`) and folded summary
 * titles (e.g. `微信支付` -> `[2条] 微信支付`) so in-place refreshes map to the same tracker entry.
 */
internal data class ActiveNotificationKey(
    val userId: Int,
    val packageName: String,
    val recordKey: String,
) {
    companion object {
        fun from(record: ActiveNotificationRecord): ActiveNotificationKey = ActiveNotificationKey(
            userId = record.userId,
            packageName = record.packageName,
            recordKey = record.key,
        )
    }
}

/** Single delta line emitted for an active notification update. */
internal data class NotificationDeltaLine(
    val body: String,
    val lineIndex: Int,
    /**
     * 1-based committed occurrence index of [body] within this active notification lifecycle.
     * - `1`: first time this exact body appears in the active notification (preserves original
     *   `eventIdentity` for 15s redelivery dedup and cross-source merging).
     * - `>= 2`: genuine subsequent identical-text line appended to the same notification
     *   (e.g. `[A, B]` -> `[A, B, B]`), disambiguated so the 15s bucket never swallows it.
     */
    val occurrenceInNotification: Int,
    /**
     * True when the tracker encounters an already-populated multi-line folded notification for the
     * first time (e.g. after process restart) whose timestamp span exceeds 15s, so lines lacking an
     * explicit body timestamp should be routed to `REVIEW` rather than auto-posted blindly.
     */
    val uncertainColdHistory: Boolean,
)

/**
 * Stateful per-record delta plan that commits lines one-by-one ONLY after parse-ignore or
 * successful ingestion, preventing mid-batch exceptions or cancellations from poisoning retry.
 */
internal class NotificationDeltaPlan internal constructor(
    private val tracker: FoldedNotificationLineTracker,
    val key: ActiveNotificationKey,
    private val notificationId: Int?,
    private val creationTimeMs: Long,
    private val scanGen: Long,
    private val currentLines: List<String>,
    private val committedMask: BooleanArray,
    private val committedCounts: MutableMap<String, Int>,
    val deltaLines: List<NotificationDeltaLine>,
    private val shouldCommitOnEmptyDelta: Boolean,
) {
    fun commitNoDeltaIfNeeded() {
        if (shouldCommitOnEmptyDelta) {
            tracker.commitSnapshot(key, notificationId, creationTimeMs, scanGen, currentLines, committedCounts)
        }
    }

    fun commitLine(line: NotificationDeltaLine) {
        if (line.lineIndex !in committedMask.indices || committedMask[line.lineIndex]) return
        committedMask[line.lineIndex] = true
        val prevCount = committedCounts[line.body] ?: 0
        if (prevCount > 0 || committedCounts.size < FoldedNotificationLineTracker.MAX_TRACKED_BODIES_PER_RECORD) {
            committedCounts[line.body] = prevCount + 1
        }
        val snapshotLines = ArrayList<String>(currentLines.size)
        for (i in currentLines.indices) if (committedMask[i]) snapshotLines.add(currentLines[i])
        tracker.commitSnapshot(key, notificationId, creationTimeMs, scanGen, snapshotLines, committedCounts)
    }
}

/**
 * Single Source of Truth (SSOT) tracking active folded/single-line notifications per
 * `(userId, packageName, stableKey)`.
 *
 * Guarantees:
 * - In-place folded refreshes (`[A]` -> `[A, B]` -> `[A, B, B]`) emit ONLY newly added lines; old
 *   retained lines (even without body timestamps) are never re-emitted when timestamps refresh.
 * - Rolling InboxStyle evictions (`[A, B, C]` -> `[B, C, D]`, `[B, C, C]`) and prepends
 *   (`[A]` -> `[B, A]`) emit genuine new additions via LCS matching, while frequency-gated reorder
 *   protection prevents in-place reorders/rotations (`[A, B]` -> `[B, A, C]`) from re-booking lines.
 * - Shrinks (`[A, B]` -> `[A]`) emit nothing and contract the baseline so a later fresh `B` works.
 * - Cleared notifications (via healthy dump reconciliation, passive `notification_cancel(_all)`,
 *   or `mCreationTimeMs` recreation change) reset cleanly so a subsequent fresh `[A]` is processed.
 * - Generation fencing prevents an in-flight scan from resurrecting an entry cancelled mid-scan.
 */
internal class FoldedNotificationLineTracker(
    private val watcherStartedAtMs: Long,
    private val maxTrackedNotifications: Int = MAX_TRACKED_NOTIFICATIONS,
) {
    private data class TrackedState(
        val notificationId: Int?,
        val creationTimeMs: Long,
        val lines: List<String>,
        val committedCounts: Map<String, Int>,
    )

    private val lock = Any()
    private var generation: Long = 0L
    private var lastCancelAllGen: Long = 0L

    private val active = object : LinkedHashMap<ActiveNotificationKey, TrackedState>(
        maxTrackedNotifications.coerceAtLeast(16), 0.75f, true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ActiveNotificationKey, TrackedState>?): Boolean =
            size > maxTrackedNotifications
    }
    private val cancelledKeyGen = object : LinkedHashMap<ActiveNotificationKey, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ActiveNotificationKey, Long>?): Boolean =
            size > MAX_CANCEL_FENCES
    }
    private val cancelledPkgNotifGen = object : LinkedHashMap<Triple<Int, String, Int>, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<Int, String, Int>, Long>?): Boolean =
            size > MAX_CANCEL_FENCES
    }
    private val cancelledPkgAllGen = object : LinkedHashMap<Pair<Int, String>, Long>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Int, String>, Long>?): Boolean =
            size > MAX_CANCEL_FENCES
    }

    fun beginScan(): Long = synchronized(lock) { ++generation }

    fun trackedCount(): Int = synchronized(lock) { active.size }

    fun seedBaseline(records: List<ActiveNotificationRecord>) {
        if (records.isEmpty()) return
        synchronized(lock) {
            for (record in records) {
                val bounded = record.expandedBodies().takeLast(MAX_LINES_PER_RECORD)
                if (bounded.isEmpty()) continue
                val key = ActiveNotificationKey.from(record)
                active[key] = TrackedState(
                    notificationId = record.notificationId,
                    creationTimeMs = record.creationTimeMs,
                    lines = bounded,
                    committedCounts = buildCountMap(bounded),
                )
            }
        }
    }

    fun seedStaleRecord(record: ActiveNotificationRecord, bodies: List<String>, scanGen: Long) {
        val bounded = bodies.takeLast(MAX_LINES_PER_RECORD)
        if (bounded.isEmpty()) return
        val key = ActiveNotificationKey.from(record)
        synchronized(lock) {
            if (isFencedOutLocked(key, record.notificationId, scanGen)) return
            val existing = active[key]
            val recreated = existing != null && isRecreated(existing.creationTimeMs, record.creationTimeMs)
            if (existing == null || recreated) {
                active[key] = TrackedState(
                    notificationId = record.notificationId,
                    creationTimeMs = record.creationTimeMs,
                    lines = bounded,
                    committedCounts = buildCountMap(bounded),
                )
            } else {
                val mergedCounts = LinkedHashMap<String, Int>(existing.committedCounts)
                for (line in bounded) {
                    if (line !in mergedCounts && mergedCounts.size < MAX_TRACKED_BODIES_PER_RECORD) {
                        mergedCounts[line] = 1
                    }
                }
                active[key] = TrackedState(
                    notificationId = record.notificationId ?: existing.notificationId,
                    creationTimeMs = record.creationTimeMs.takeIf { it > 0L } ?: existing.creationTimeMs,
                    lines = bounded,
                    committedCounts = mergedCounts,
                )
            }
        }
    }

    fun planDelta(
        record: ActiveNotificationRecord,
        bodies: List<String>,
        scanGen: Long,
    ): NotificationDeltaPlan {
        val bounded = bodies.takeLast(MAX_LINES_PER_RECORD)
        val key = ActiveNotificationKey.from(record)
        val prev = synchronized(lock) {
            val existing = active[key]
            if (existing != null && isRecreated(existing.creationTimeMs, record.creationTimeMs)) {
                active.remove(key)
                null
            } else {
                existing
            }
        }

        if (prev == null) {
            val uncertainColdHistory = isUncertainColdFoldedRecord(record, bounded.size)
            val plannedCounts = LinkedHashMap<String, Int>()
            val deltas = ArrayList<NotificationDeltaLine>(bounded.size)
            for (idx in bounded.indices) {
                val body = bounded[idx]
                val occ = (plannedCounts[body] ?: 0) + 1
                plannedCounts[body] = occ
                deltas.add(
                    NotificationDeltaLine(
                        body = body,
                        lineIndex = idx,
                        occurrenceInNotification = occ,
                        uncertainColdHistory = uncertainColdHistory,
                    ),
                )
            }
            return NotificationDeltaPlan(
                tracker = this,
                key = key,
                notificationId = record.notificationId,
                creationTimeMs = record.creationTimeMs,
                scanGen = scanGen,
                currentLines = bounded,
                committedMask = BooleanArray(bounded.size),
                committedCounts = LinkedHashMap(),
                deltaLines = deltas,
                shouldCommitOnEmptyDelta = false,
            )
        }

        if (bounded == prev.lines) {
            val needMetaUpdate = (record.creationTimeMs > 0L && prev.creationTimeMs == 0L) ||
                (record.notificationId != null && prev.notificationId == null)
            return NotificationDeltaPlan(
                tracker = this,
                key = key,
                notificationId = record.notificationId ?: prev.notificationId,
                creationTimeMs = record.creationTimeMs.takeIf { it > 0L } ?: prev.creationTimeMs,
                scanGen = scanGen,
                currentLines = bounded,
                committedMask = BooleanArray(bounded.size) { true },
                committedCounts = LinkedHashMap(prev.committedCounts),
                deltaLines = emptyList(),
                shouldCommitOnEmptyDelta = needMetaUpdate,
            )
        }

        val matchedMask = computeMatchedMask(prev.lines, bounded)
        val plannedCounts = LinkedHashMap(prev.committedCounts)
        val deltas = ArrayList<NotificationDeltaLine>()
        for (idx in bounded.indices) {
            if (!matchedMask[idx]) {
                val body = bounded[idx]
                val occ = (plannedCounts[body] ?: 0) + 1
                plannedCounts[body] = occ
                deltas.add(
                    NotificationDeltaLine(
                        body = body,
                        lineIndex = idx,
                        occurrenceInNotification = occ,
                        uncertainColdHistory = false,
                    ),
                )
            }
        }
        return NotificationDeltaPlan(
            tracker = this,
            key = key,
            notificationId = record.notificationId ?: prev.notificationId,
            creationTimeMs = record.creationTimeMs.takeIf { it > 0L } ?: prev.creationTimeMs,
            scanGen = scanGen,
            currentLines = bounded,
            committedMask = matchedMask,
            committedCounts = LinkedHashMap(prev.committedCounts),
            deltaLines = deltas,
            shouldCommitOnEmptyDelta = deltas.isEmpty(),
        )
    }

    internal fun commitSnapshot(
        key: ActiveNotificationKey,
        notificationId: Int?,
        creationTimeMs: Long,
        scanGen: Long,
        committedLines: List<String>,
        committedCounts: Map<String, Int>,
    ) {
        synchronized(lock) {
            if (isFencedOutLocked(key, notificationId, scanGen)) return
            active[key] = TrackedState(
                notificationId = notificationId,
                creationTimeMs = creationTimeMs,
                lines = committedLines,
                committedCounts = LinkedHashMap(committedCounts),
            )
        }
    }

    fun reconcilePackage(packageName: String, activeKeysInDump: Set<ActiveNotificationKey>) {
        synchronized(lock) {
            val it = active.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.packageName == packageName && entry.key !in activeKeysInDump) {
                    it.remove()
                }
            }
        }
    }

    fun onCancel(userId: Int, packageName: String, notificationId: Int) {
        synchronized(lock) {
            val gen = ++generation
            cancelledPkgNotifGen[Triple(userId, packageName, notificationId)] = gen
            val idToken = "|$packageName|$notificationId|"
            val it = active.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val key = entry.key
                if (key.userId == userId && key.packageName == packageName &&
                    (entry.value.notificationId == notificationId || key.recordKey.contains(idToken))
                ) {
                    cancelledKeyGen[key] = gen
                    it.remove()
                }
            }
        }
    }

    fun onCancelAll(userId: Int?, packageName: String?) {
        synchronized(lock) {
            val gen = ++generation
            val allUsers = userId == null || userId < 0
            val allPkgs = packageName.isNullOrBlank()
            if (allUsers && allPkgs) {
                lastCancelAllGen = gen
                active.clear()
                return
            }
            if (!allPkgs) {
                val pkg = packageName.orEmpty()
                if (allUsers) {
                    cancelledPkgAllGen[Pair(-1, pkg)] = gen
                } else {
                    cancelledPkgAllGen[Pair(userId ?: 0, pkg)] = gen
                }
            } else {
                cancelledPkgAllGen[Pair(userId ?: 0, "*")] = gen
            }
            val it = active.entries.iterator()
            while (it.hasNext()) {
                val key = it.next().key
                val userMatch = allUsers || key.userId == userId
                val pkgMatch = allPkgs || key.packageName == packageName
                if (userMatch && pkgMatch) {
                    cancelledKeyGen[key] = gen
                    it.remove()
                }
            }
        }
    }

    private fun isFencedOutLocked(key: ActiveNotificationKey, notificationId: Int?, scanGen: Long): Boolean {
        if (lastCancelAllGen > scanGen) return true
        val keyCancel = cancelledKeyGen[key]
        if (keyCancel != null && keyCancel > scanGen) return true
        if (notificationId != null) {
            val idCancel = cancelledPkgNotifGen[Triple(key.userId, key.packageName, notificationId)]
            if (idCancel != null && idCancel > scanGen) return true
        }
        val pkgUserCancel = cancelledPkgAllGen[Pair(key.userId, key.packageName)]
        if (pkgUserCancel != null && pkgUserCancel > scanGen) return true
        val pkgAllUsersCancel = cancelledPkgAllGen[Pair(-1, key.packageName)]
        if (pkgAllUsersCancel != null && pkgAllUsersCancel > scanGen) return true
        val userAllPkgsCancel = cancelledPkgAllGen[Pair(key.userId, "*")]
        if (userAllPkgsCancel != null && userAllPkgsCancel > scanGen) return true
        return false
    }

    private fun isRecreated(prevCreationMs: Long, nextCreationMs: Long): Boolean =
        prevCreationMs > 0L && nextCreationMs > 0L && prevCreationMs != nextCreationMs

    private fun isUncertainColdFoldedRecord(record: ActiveNotificationRecord, lineCount: Int): Boolean {
        if (lineCount <= 1) return false
        val spanExceeded = record.earliestTimeMs > 0L &&
            record.postTimeMs > 0L &&
            (record.postTimeMs - record.earliestTimeMs) > COLD_FOLDED_SPAN_GRACE_MS
        val createdBeforeWatcher = record.creationTimeMs > 0L &&
            record.creationTimeMs < watcherStartedAtMs - COLD_FOLDED_SPAN_GRACE_MS
        return spanExceeded || createdBeforeWatcher
    }

    private fun buildCountMap(lines: List<String>): LinkedHashMap<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        for (line in lines) {
            val prev = counts[line] ?: 0
            if (prev > 0 || counts.size < MAX_TRACKED_BODIES_PER_RECORD) {
                counts[line] = prev + 1
            }
        }
        return counts
    }

    companion object {
        const val MAX_TRACKED_NOTIFICATIONS = 256
        const val MAX_LINES_PER_RECORD = 64
        const val MAX_TRACKED_BODIES_PER_RECORD = 128
        private const val MAX_CANCEL_FENCES = 256
        private const val MAX_LCS_CELLS = 4_096
        private const val COLD_FOLDED_SPAN_GRACE_MS = 15_000L

        /**
         * Returns a boolean mask over [curr] marking elements already accounted for in [prev].
         * Uses LCS when `prev.size * curr.size <= 4096` and applies a post-LCS frequency guard so
         * in-place reorders/rotations without a count increase (`[A, B]` -> `[B, A, C]`,
         * `[A, B, C]` -> `[B, C, A]`) are accounted as already-seen while genuine duplicate appends
         * (`[A, B]` -> `[A, B, B]`), sliding-window arrivals (`[A, B, C]` -> `[B, C, D]`), prepends,
         * and shrinks remain exact. Falls back to multiset matching for oversized lists.
         */
        internal fun computeMatchedMask(prev: List<String>, curr: List<String>): BooleanArray {
            val matched = BooleanArray(curr.size)
            if (prev.isEmpty() || curr.isEmpty()) return matched
            if (prev.size.toLong() * curr.size.toLong() > MAX_LCS_CELLS) {
                return computeMultisetMatchedMask(prev, curr)
            }
            val n = prev.size
            val m = curr.size
            val dp = Array(n + 1) { IntArray(m + 1) }
            for (i in n - 1 downTo 0) {
                val p = prev[i]
                val row = dp[i]
                val nextRow = dp[i + 1]
                for (j in m - 1 downTo 0) {
                    row[j] = if (p == curr[j]) {
                        nextRow[j + 1] + 1
                    } else {
                        maxOf(nextRow[j], row[j + 1])
                    }
                }
            }
            var i = 0
            var j = 0
            while (i < n && j < m) {
                if (prev[i] == curr[j]) {
                    matched[j] = true
                    i++
                    j++
                } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                    i++
                } else {
                    j++
                }
            }
            val prevCounts = HashMap<String, Int>(n * 2)
            for (line in prev) prevCounts[line] = (prevCounts[line] ?: 0) + 1
            val matchedCounts = HashMap<String, Int>(m * 2)
            for (k in curr.indices) {
                if (matched[k]) matchedCounts[curr[k]] = (matchedCounts[curr[k]] ?: 0) + 1
            }
            for (k in curr.indices) {
                if (!matched[k]) {
                    val body = curr[k]
                    val already = matchedCounts[body] ?: 0
                    if (already < (prevCounts[body] ?: 0)) {
                        matched[k] = true
                        matchedCounts[body] = already + 1
                    }
                }
            }
            return matched
        }

        private fun computeMultisetMatchedMask(prev: List<String>, curr: List<String>): BooleanArray {
            val remaining = HashMap<String, Int>(prev.size * 2)
            for (line in prev) {
                remaining[line] = (remaining[line] ?: 0) + 1
            }
            val matched = BooleanArray(curr.size)
            for (j in curr.indices) {
                val body = curr[j]
                val count = remaining[body] ?: 0
                if (count > 0) {
                    matched[j] = true
                    remaining[body] = count - 1
                }
            }
            return matched
        }
    }
}
