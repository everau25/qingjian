/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

/** Parsed notification lifecycle event from Android 14–16 `logcat -b events`. */
data class RootNotificationEvent(
    val userId: Int,
    val packageName: String,
    val notificationId: Int,
    val eventEpochMs: Long?,
    val isCancel: Boolean = false,
    val isCancelAll: Boolean = false,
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
    val textLines: List<String> = emptyList(),
    val notificationId: Int? = null,
    val creationTimeMs: Long = 0L,
    val earliestTimeMs: Long = 0L,
) {
    /** Prefers un-truncated `bigText` over ellipsized `text` (e.g. "详情请..."). */
    val bestBody: String
        get() = when {
            bigText.isNotBlank() && bigText.length >= text.length -> bigText
            text.isNotBlank() -> text
            else -> bigText
        }

    /**
     * Expands folded InboxStyle `android.textLines` into individual candidate message bodies
     * when present; otherwise returns the single [bestBody].
     */
    fun expandedBodies(): List<String> {
        val cleanLines = textLines.map(String::trim).filter(String::isNotBlank)
        if (cleanLines.isNotEmpty()) return cleanLines
        val single = bestBody.trim()
        return if (single.isNotEmpty()) listOf(single) else emptyList()
    }
}

/**
 * Pure-JVM parser for Android 14–16 `logcat -b events` notification triggers and
 * UID-0 `dumpsys notification --noredact` records (zero `BIND_NOTIFICATION_LISTENER_SERVICE`).
 * Supports multi-line `android.bigText`, folded InboxStyle `android.textLines`, and
 * `uid / 100000` userId derivation when `tag` contains commas.
 */
object RootNotificationDumpParser {
    private val NOTIF_EVENT_REGEX =
        Regex("""(notification_(?:enqueue|posted|cancel_all|cancel))(?:\(\s*\d+\))?\s*:\s*\[([^\]]+)]""")
    private val RECORD_HEADER_REGEX =
        Regex("""NotificationRecord\([^)]*\bpkg=([a-zA-Z0-9_.]+)\b[^)]*\)""")
    private val USER_IN_HEADER_REGEX = Regex("""\buser=UserHandle\{(-?\d+)\}""")
    private val KEY_IN_HEADER_REGEX = Regex("""\bkey=([^\s)]+)""")
    private val ID_IN_HEADER_REGEX = Regex("""\bid=(-?\d+)\b""")
    private val TAG_IN_HEADER_REGEX = Regex("""\btag=([^\s)]+)""")
    private val POST_TIME_REGEX = Regex("""\b(?:mPostTimeMs|postTime|mUpdateTimeMs|when)\s*=\s*(\d{10,16})\b""")
    private val CREATION_TIME_REGEX = Regex("""\bmCreationTimeMs\s*=\s*(\d{10,16})\b""")
    private val EXTRA_KEY_VALUE_REGEX =
        Regex("""^\s*(android\.(?:title|text|bigText|subText|tickerText|textLines))\s*=\s*(.+?)\s*$""")
    private val ANY_EXTRA_KEY_REGEX = Regex("""^\s*android\.[a-zA-Z0-9_.]+\s*=""")
    private val TYPED_EXTRA_VALUE_REGEX =
        Regex("""^(?:String|SpannableString|SpannedString|CharSequence)\s*\((.*)\)\s*$""", RegexOption.DOT_MATCHES_ALL)
    private val TYPED_OPEN_PREFIX_REGEX =
        Regex("""^(?:String|SpannableString|SpannedString|CharSequence)\s*\((.*)$""")
    private val TEXT_LINES_ARRAY_REGEX =
        Regex("""^(?:CharSequence\[\]|\[L[^;]+;|ArrayList|List)?\s*(?:\(\s*)?\[(.*)]\s*\)?$""")
    private val TEXT_LINES_INDEX_ITEM = Regex("""^\s*\[\d+]\s*[:=]\s*(.+?)\s*$""")
    private val TICKER_TEXT_REGEX = Regex("""\btickerText\s*=\s*(.+?)\s*$""")
    private const val MAX_MULTILINE_CONTINUATION = 12
    private const val MAX_MULTILINE_CHARS = 1_500

    fun isNotificationEventLine(line: String): Boolean =
        line.contains("notification_enqueue") ||
            line.contains("notification_posted") ||
            line.contains("notification_cancel")

    /**
     * Checks whether non-blank [dumpOutput] carries a recognizable `dumpsys notification` header
     * or record marker (used to distinguish a healthy empty/filtered dump from error garbage).
     */
    fun hasValidDumpHeader(dumpOutput: String): Boolean {
        if (dumpOutput.isBlank()) return false
        return dumpOutput.contains("NotificationRecord(") ||
            dumpOutput.contains("Notification List:") ||
            dumpOutput.contains("Current Notification Manager state:") ||
            dumpOutput.contains("mNotificationList") ||
            dumpOutput.contains("mArchive:") ||
            dumpOutput.contains("Notification History:")
    }

    /**
     * Parses `notification_enqueue` / `notification_posted` / `notification_cancel` /
     * `notification_cancel_all` lines from Android 14–16 `logcat -b events`, falling back to
     * `uid / 100000` when `tag` contains commas.
     */
    fun parseNotificationEventLine(
        line: String,
        allowedUserIds: Set<Int> = RootEventParser.DEFAULT_ALLOWED_USER_IDS,
    ): RootNotificationEvent? = runCatching {
        if (!isNotificationEventLine(line)) return null
        val match = NOTIF_EVENT_REGEX.find(line) ?: return null
        val kind = match.groupValues[1]
        val parts = match.groupValues[2].split(',', limit = 8)
        val epochMs = RootEventParser.parseLeadingEpochMs(line)

        if (kind == "notification_cancel_all") {
            if (parts.size < 4) return null
            val uid = parts[0].trim().toIntOrNull()
            val rawPkg = parts[2].trim()
            val pkg = if (rawPkg.isEmpty() || rawPkg.equals("NULL", ignoreCase = true)) {
                ""
            } else {
                if (runCatching { RootPrivilegeCommands.validatePackageName(rawPkg) }.isFailure) return null
                rawPkg
            }
            val explicitUser = parts[3].trim().toIntOrNull()
            val derivedUser = uid?.takeIf { it >= 0 }?.div(100_000)
            val userId = explicitUser ?: derivedUser ?: -1
            if (userId >= 0 && userId !in allowedUserIds) return null
            return RootNotificationEvent(
                userId = userId,
                packageName = pkg,
                notificationId = 0,
                eventEpochMs = epochMs,
                isCancel = true,
                isCancelAll = true,
            )
        }

        if (parts.size < 4) return null
        val uid = parts[0].trim().toIntOrNull()
        val pkg = parts[2].trim()
        if (runCatching { RootPrivilegeCommands.validatePackageName(pkg) }.isFailure) return null
        val notifId = parts[3].trim().toIntOrNull() ?: 0
        val explicitUser = parts.getOrNull(5)?.trim()?.toIntOrNull()
        val derivedUser = uid?.takeIf { it >= 0 }?.div(100_000)
        val userId = explicitUser ?: derivedUser ?: 0
        if (userId !in allowedUserIds) return null
        val isCancel = kind == "notification_cancel"
        RootNotificationEvent(
            userId = userId,
            packageName = pkg,
            notificationId = notifId,
            eventEpochMs = epochMs,
            isCancel = isCancel,
            isCancelAll = false,
        )
    }.getOrNull()

    /**
     * Extracts active notification records belonging to [targetPackage] (for `u0`/`u999`) from
     * full or shell-pruned `dumpsys notification --noredact` output without crashing on OEM formats.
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
        var currentNotifId: Int? = null
        var currentTag = ""
        var currentPostTime = 0L
        var currentEarliestTime = 0L
        var currentCreationTime = 0L
        var currentTitle = ""
        var currentText = ""
        var currentBigText = ""
        var currentTicker = ""
        val currentTextLines = ArrayList<String>()
        var activeBlockCount = 0

        // Multi-line continuation accumulator for `android.bigText` / `android.text`
        var pendingKey: String? = null
        val pendingBuf = StringBuilder()
        var pendingLineCount = 0
        var pendingParenDepth = 0
        var readingTextLinesBlock = false

        fun commitPendingExtra() {
            val key = pendingKey ?: return
            val unwrapped = unwrapExtraValue(pendingBuf.toString())
            if (unwrapped.isNotBlank()) {
                when (key) {
                    "android.title" -> currentTitle = unwrapped
                    "android.text" -> currentText = unwrapped
                    "android.bigText" -> currentBigText = unwrapped
                    "android.tickerText" -> currentTicker = unwrapped
                }
            }
            pendingKey = null
            pendingBuf.setLength(0)
            pendingLineCount = 0
            pendingParenDepth = 0
        }

        fun flushCurrent() {
            commitPendingExtra()
            readingTextLinesBlock = false
            if (!inTargetRecord) return
            if (currentUser in allowedUserIds) {
                val effectiveText = currentText.ifBlank { currentTicker }
                if (currentTitle.isNotBlank() || effectiveText.isNotBlank() ||
                    currentBigText.isNotBlank() || currentTextLines.isNotEmpty()
                ) {
                    val stableFallbackKey =
                        "$currentUser|$currentPkg|id=${currentNotifId ?: "slot$activeBlockCount"}|tag=${currentTag.ifBlank { "null" }}"
                    results.add(
                        ActiveNotificationRecord(
                            key = currentKey.ifBlank { stableFallbackKey },
                            packageName = currentPkg,
                            userId = currentUser,
                            postTimeMs = currentPostTime,
                            title = currentTitle,
                            text = effectiveText,
                            bigText = currentBigText,
                            textLines = currentTextLines.toList(),
                            notificationId = currentNotifId,
                            creationTimeMs = currentCreationTime,
                            earliestTimeMs = currentEarliestTime,
                        ),
                    )
                }
            }
            inTargetRecord = false
            currentPkg = ""
            currentUser = 0
            currentKey = ""
            currentNotifId = null
            currentTag = ""
            currentPostTime = 0L
            currentEarliestTime = 0L
            currentCreationTime = 0L
            currentTitle = ""
            currentText = ""
            currentBigText = ""
            currentTicker = ""
            currentTextLines.clear()
        }

        for (rawLine in dumpOutput.lineSequence()) {
            val trimmed = rawLine.trim()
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
                    currentKey = KEY_IN_HEADER_REGEX.find(rawLine)?.groupValues?.get(1)?.trimEnd(':').orEmpty()
                    currentNotifId = ID_IN_HEADER_REGEX.find(rawLine)?.groupValues?.get(1)?.toIntOrNull()
                    currentTag = TAG_IN_HEADER_REGEX.find(rawLine)?.groupValues?.get(1)?.trimEnd(':').orEmpty()
                }
                continue
            }

            if (!inTargetRecord) continue

            if (pendingKey != null) {
                if (trimmed == "}" || ANY_EXTRA_KEY_REGEX.containsMatchIn(rawLine) ||
                    pendingLineCount >= MAX_MULTILINE_CONTINUATION
                ) {
                    commitPendingExtra()
                } else {
                    if (pendingBuf.length < MAX_MULTILINE_CHARS) {
                        pendingBuf.append('\n').append(trimmed)
                    }
                    pendingLineCount++
                    val lineWithoutLen = stripLengthSuffix(trimmed)
                    pendingParenDepth += parenDelta(lineWithoutLen)
                    if (pendingParenDepth <= 0 && (lineWithoutLen.endsWith(")") || lineWithoutLen.endsWith(")\""))) {
                        commitPendingExtra()
                    }
                    continue
                }
            }

            if (readingTextLinesBlock) {
                val itemMatch = TEXT_LINES_INDEX_ITEM.matchEntire(rawLine)
                if (itemMatch != null) {
                    val v = unwrapExtraValue(itemMatch.groupValues[1])
                    if (v.isNotBlank()) currentTextLines.add(v)
                    continue
                }
                if (trimmed == "]" || trimmed == "}" || ANY_EXTRA_KEY_REGEX.containsMatchIn(rawLine)) {
                    readingTextLinesBlock = false
                }
            }

            CREATION_TIME_REGEX.find(rawLine)?.let { cm ->
                val v = cm.groupValues[1].toLongOrNull() ?: 0L
                if (v >= 1_000_000_000_000L && (currentCreationTime == 0L || v < currentCreationTime)) {
                    currentCreationTime = v
                }
                if (v >= 1_000_000_000_000L && (currentEarliestTime == 0L || v < currentEarliestTime)) {
                    currentEarliestTime = v
                }
            }

            POST_TIME_REGEX.findAll(rawLine).forEach { pm ->
                val v = pm.groupValues[1].toLongOrNull() ?: 0L
                if (v >= 1_000_000_000_000L) {
                    if (v > currentPostTime) currentPostTime = v
                    if (currentEarliestTime == 0L || v < currentEarliestTime) currentEarliestTime = v
                }
            }

            val extraMatch = EXTRA_KEY_VALUE_REGEX.matchEntire(rawLine)
            if (extraMatch != null) {
                val key = extraMatch.groupValues[1]
                val rawVal = extraMatch.groupValues[2].trim()
                if (key == "android.textLines") {
                    val inlineItems = parseInlineTextLines(rawVal)
                    if (inlineItems.isNotEmpty()) {
                        currentTextLines.addAll(inlineItems)
                    } else {
                        readingTextLinesBlock = true
                    }
                    continue
                }
                val openDepth = unclosedTypedValueDepth(rawVal)
                if (openDepth > 0) {
                    pendingKey = key
                    pendingBuf.setLength(0)
                    pendingBuf.append(rawVal)
                    pendingLineCount = 1
                    pendingParenDepth = openDepth
                    continue
                }
                val value = unwrapExtraValue(rawVal)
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

    private val LENGTH_SUFFIX_REGEX = Regex("""\s*\(length=\d+\)\s*$""")
    private val TYPED_NEXT_ITEM_REGEX =
        Regex("""^\s*(?:String|SpannableString|SpannedString|CharSequence)\s*\(""")

    private fun stripLengthSuffix(raw: String): String =
        raw.replace(LENGTH_SUFFIX_REGEX, "").trimEnd()

    private fun parenDelta(text: String): Int {
        var delta = 0
        for (ch in text) {
            if (ch == '(') delta++ else if (ch == ')') delta--
        }
        return delta
    }

    /**
     * Returns the remaining unclosed parenthesis depth of a typed dumpsys value (`String (...)`,
     * `SpannableString (...)`), so inner balanced parens like `瑞幸咖啡(中关村店)` never falsely
     * terminate a multi-line `android.bigText` block.
     */
    private fun unclosedTypedValueDepth(raw: String): Int {
        val cleaned = stripLengthSuffix(raw)
        if (!TYPED_OPEN_PREFIX_REGEX.matches(cleaned)) return 0
        val openIdx = cleaned.indexOf('(')
        if (openIdx < 0) return 0
        return parenDelta(cleaned.substring(openIdx)).coerceAtLeast(0)
    }

    /**
     * Splits inline `android.textLines=CharSequence[] ([...])` cleanly without breaking commas
     * inside message bodies (e.g. `String (商户: KFC, 消费28.50元)`).
     */
    internal fun parseInlineTextLines(raw: String): List<String> {
        val m = TEXT_LINES_ARRAY_REGEX.matchEntire(raw) ?: return emptyList()
        val inner = m.groupValues[1].trim()
        if (inner.isEmpty()) return emptyList()

        val typedMode = TYPED_NEXT_ITEM_REGEX.containsMatchIn(inner)
        val items = ArrayList<String>()
        var start = 0
        var parenDepth = 0
        var bracketDepth = 0
        var inQuotes = false
        var escaped = false

        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (inQuotes) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inQuotes = false
                }
                i++
                continue
            }
            when (ch) {
                '"' -> inQuotes = true
                '(' -> parenDepth++
                ')' -> if (parenDepth > 0) parenDepth--
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
                ',' -> {
                    if (parenDepth == 0 && bracketDepth == 0) {
                        val rest = inner.substring(i + 1)
                        val shouldSplit = if (typedMode) {
                            TYPED_NEXT_ITEM_REGEX.containsMatchIn(rest)
                        } else {
                            rest.firstOrNull()?.isWhitespace() == true
                        }
                        if (shouldSplit) {
                            val token = unwrapExtraValue(inner.substring(start, i))
                            if (token.isNotBlank()) items.add(token)
                            start = i + 1
                        }
                    }
                }
            }
            i++
        }
        val tail = unwrapExtraValue(inner.substring(start))
        if (tail.isNotBlank()) items.add(tail)
        return items
    }

    internal fun unwrapExtraValue(raw: String): String {
        val trimmed = stripLengthSuffix(raw.trim())
        if (trimmed.equals("null", ignoreCase = true)) return ""
        val typed = TYPED_EXTRA_VALUE_REGEX.matchEntire(trimmed)
        val inner = if (typed != null) {
            typed.groupValues[1]
        } else {
            val opened = TYPED_OPEN_PREFIX_REGEX.matchEntire(trimmed)
            opened?.groupValues?.get(1)?.removeSuffix(")") ?: trimmed
        }
        return stripLengthSuffix(inner)
            .trim()
            .removeSurrounding("\"")
            .trim()
    }
}
