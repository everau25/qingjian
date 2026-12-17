/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

/** Parsed notification enqueue event from Android 14–16 `logcat -b events`. */
data class RootNotificationEvent(
    val userId: Int,
    val packageName: String,
    val notificationId: Int,
    val eventEpochMs: Long?,
)

/** Parsed active notification record from UID-0 `dumpsys notification --noredact`. */
data class ActiveNotificationRecord(
    val key: String,
    val packageName: String,
    val userId: Int,
    val postTimeMs: Long,
    val title: String,
    val text: String,
    val bigText: String,
) {
    /** Prefers un-truncated `bigText` over ellipsized `text` (e.g. "详情请..."). */
    val bestBody: String
        get() = when {
            bigText.isNotBlank() && bigText.length >= text.length -> bigText
            text.isNotBlank() -> text
            else -> bigText
        }
}

/**
 * Pure-JVM parser for Android 14–16 `logcat -b events` notification triggers and
 * UID-0 `dumpsys notification --noredact` records (zero `BIND_NOTIFICATION_LISTENER_SERVICE`).
 */
object RootNotificationDumpParser {
    private val NOTIF_EVENT_REGEX =
        Regex("""notification_(?:enqueue|posted)(?:\(\s*\d+\))?\s*:\s*\[([^\]]+)]""")
    private val RECORD_HEADER_REGEX =
        Regex("""NotificationRecord\([^)]*\bpkg=([a-zA-Z0-9_.]+)\b[^)]*\)""")
    private val USER_IN_HEADER_REGEX = Regex("""\buser=UserHandle\{(-?\d+)\}""")
    private val KEY_IN_HEADER_REGEX = Regex("""\bkey=([^\s)]+)""")
    private val POST_TIME_REGEX = Regex("""\b(?:mPostTimeMs|postTime|mUpdateTimeMs|when)\s*=\s*(\d{10,16})\b""")
    private val EXTRA_KEY_VALUE_REGEX =
        Regex("""^\s*(android\.(?:title|text|bigText|subText|tickerText))\s*=\s*(.+?)\s*$""")
    private val TYPED_EXTRA_VALUE_REGEX =
        Regex("""^(?:String|SpannableString|SpannedString|CharSequence)\s*\((.*)\)\s*$""")
    private val TICKER_TEXT_REGEX = Regex("""\btickerText\s*=\s*(.+?)\s*$""")

    fun isNotificationEventLine(line: String): Boolean =
        line.contains("notification_enqueue") || line.contains("notification_posted")

    /**
     * Parses `notification_enqueue: [uid,pid,pkg,id,tag,userid,notification,status]` (AOSP/ColorOS)
     * or shorter `[uid,pid,pkg,id,...]` variants, filtering strictly to [allowedUserIds].
     */
    fun parseNotificationEventLine(
        line: String,
        allowedUserIds: Set<Int> = RootEventParser.DEFAULT_ALLOWED_USER_IDS,
    ): RootNotificationEvent? = runCatching {
        if (!isNotificationEventLine(line)) return null
        val match = NOTIF_EVENT_REGEX.find(line) ?: return null
        val parts = match.groupValues[1].split(',', limit = 8)
        if (parts.size < 4) return null
        val pkg = parts[2].trim()
        if (runCatching { RootPrivilegeCommands.validatePackageName(pkg) }.isFailure) return null
        val notifId = parts[3].trim().toIntOrNull() ?: 0
        val userId = parts.getOrNull(5)?.trim()?.toIntOrNull() ?: 0
        if (userId !in allowedUserIds) return null
        val epochMs = RootEventParser.parseLeadingEpochMs(line)
        RootNotificationEvent(
            userId = userId,
            packageName = pkg,
            notificationId = notifId,
            eventEpochMs = epochMs,
        )
    }.getOrNull()

    /**
     * Extracts active notification records belonging to [targetPackage] (for `u0`/`u999`) from
     * `dumpsys notification --noredact` output without crashing on arbitrary OEM formatting.
     */
    fun parseActiveNotifications(
        dumpOutput: String,
        targetPackage: String,
        allowedUserIds: Set<Int> = RootEventParser.DEFAULT_ALLOWED_USER_IDS,
    ): List<ActiveNotificationRecord> {
        if (dumpOutput.isBlank() || targetPackage.isBlank()) return emptyList()
        val results = ArrayList<ActiveNotificationRecord>()
        var inTargetRecord = false
        var currentPkg = ""
        var currentUser = 0
        var currentKey = ""
        var currentPostTime = 0L
        var currentTitle = ""
        var currentText = ""
        var currentBigText = ""
        var currentTicker = ""
        var activeBlockCount = 0

        fun flushCurrent() {
            if (!inTargetRecord) return
            if (currentUser in allowedUserIds) {
                val effectiveText = currentText.ifBlank { currentTicker }
                if (currentTitle.isNotBlank() || effectiveText.isNotBlank() || currentBigText.isNotBlank()) {
                    results.add(
                        ActiveNotificationRecord(
                            key = currentKey.ifBlank { "$currentUser|$currentPkg|$currentPostTime|$activeBlockCount" },
                            packageName = currentPkg,
                            userId = currentUser,
                            postTimeMs = currentPostTime,
                            title = currentTitle,
                            text = effectiveText,
                            bigText = currentBigText,
                        ),
                    )
                }
            }
            inTargetRecord = false
            currentPkg = ""
            currentUser = 0
            currentKey = ""
            currentPostTime = 0L
            currentTitle = ""
            currentText = ""
            currentBigText = ""
            currentTicker = ""
        }

        for (rawLine in dumpOutput.lineSequence()) {
            val trimmed = rawLine.trim()
            // Stop parsing once we hit the historical archive section so old cleared notifications are never replayed.
            if (trimmed.startsWith("mArchive:") || trimmed.startsWith("Notification History:") ||
                trimmed.startsWith("Historical Notifications:")
            ) {
                flushCurrent()
                break
            }

            val headerMatch = RECORD_HEADER_REGEX.find(rawLine)
            if (headerMatch != null) {
                flushCurrent()
                val pkg = headerMatch.groupValues[1]
                if (pkg == targetPackage) {
                    activeBlockCount++
                    inTargetRecord = true
                    currentPkg = pkg
                    currentUser = USER_IN_HEADER_REGEX.find(rawLine)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    currentKey = KEY_IN_HEADER_REGEX.find(rawLine)?.groupValues?.get(1).orEmpty()
                }
                continue
            }

            if (!inTargetRecord) continue

            if (currentPostTime == 0L) {
                POST_TIME_REGEX.find(rawLine)?.let { pm ->
                    val v = pm.groupValues[1].toLongOrNull() ?: 0L
                    if (v >= 1_000_000_000_000L) currentPostTime = v
                }
            }

            val extraMatch = EXTRA_KEY_VALUE_REGEX.matchEntire(rawLine)
            if (extraMatch != null) {
                val key = extraMatch.groupValues[1]
                val value = unwrapExtraValue(extraMatch.groupValues[2])
                when (key) {
                    "android.title" -> if (value.isNotBlank()) currentTitle = value
                    "android.text" -> if (value.isNotBlank()) currentText = value
                    "android.bigText" -> if (value.isNotBlank()) currentBigText = value
                    "android.tickerText" -> if (value.isNotBlank()) currentTicker = value
                }
                continue
            }

            if (currentTicker.isBlank() && trimmed.startsWith("tickerText=")) {
                TICKER_TEXT_REGEX.find(trimmed)?.let { tm ->
                    val candidate = unwrapExtraValue(tm.groupValues[1])
                    if (candidate.isNotBlank() && !candidate.equals("null", ignoreCase = true)) {
                        currentTicker = candidate
                    }
                }
            }
        }
        flushCurrent()
        return results
    }

    internal fun unwrapExtraValue(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.equals("null", ignoreCase = true)) return ""
        val typed = TYPED_EXTRA_VALUE_REGEX.matchEntire(trimmed)
        val inner = if (typed != null) typed.groupValues[1] else trimmed
        // Strip trailing "[length=xx]" metadata sometimes emitted by OEM builds.
        return inner
            .replace(Regex("""\s*\(length=\d+\)\s*$"""), "")
            .trim()
            .removeSurrounding("\"")
            .trim()
    }
}
