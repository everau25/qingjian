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

import com.evenau25.qingjian.core.PaymentApps

enum class RootActivityEventKind {
    RESUMED,
    PAUSED,
}

/** Normalized foreground Activity transition parsed from `logcat -b events`. */
data class RootActivityEvent(
    val kind: RootActivityEventKind,
    val userId: Int,
    val packageName: String,
    val activity: String,
    val reason: String,
    val userLeaving: Boolean = false,
    val eventEpochMs: Long? = null,
    val packageInferred: Boolean = false,
    val fromOnResumeCalled: Boolean = false,
)

/**
 * Pure, exception-safe parser for Android 14–16 `logcat -b events` activity lifecycle lines.
 * Supports 4-field `wm_on_resume_called` (`[tokenHash,cls,reason,ms]` -> `userId=0`),
 * 3-field `wm_on_resume_called` / `wm_set_resumed_activity` / `wm_pause_activity` filtered
 * to `allowedUserIds` (`{0, 999}` by default, dropping `u10`), `pkg/.Short` normalization,
 * and `dumpsys activity activities` top-resumed fallback for `u0`/`u999`.
 */
object RootEventParser {
    val DEFAULT_ALLOWED_USER_IDS: Set<Int> = setOf(0, 999)
    const val LOGCAT_EVENTS_COMMAND: String = RootEventCommandBuilder.LOGCAT_EVENTS_COMMAND
    const val WAKE_ACTION_SUFFIX: String = RootEventCommandBuilder.WAKE_ACTION_SUFFIX

    private val LEADING_EPOCH_REGEX = Regex("""^\s*(\d{9,12})\.(\d{1,6})\s+""")
    private val RESUMED_LINE_REGEX =
        Regex("""wm_set_resumed_activity(?:\(\s*\d+\))?\s*:\s*\[([^\]]+)]""")
    private val ON_RESUME_CALLED_REGEX =
        Regex("""wm_on_resume_called(?:\(\s*\d+\))?\s*:\s*\[([^\]]+)]""")
    private val PAUSED_LINE_REGEX =
        Regex("""wm_pause_activity(?:\(\s*\d+\))?\s*:\s*\[([^\]]+)]""")
    private val DUMPSYS_RESUMED_REGEX =
        Regex("""(?:topResumedActivity|mResumedActivity)\s*[=:]\s*ActivityRecord\{[^\n]*?\su(0|999)\s+([a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+)""")
    private val CLASS_ONLY_REGEX = Regex("^[a-zA-Z0-9_.$]+$")

    fun shouldRestartEventStream(activeTargets: Set<String>, desiredTargets: Set<String>): Boolean =
        activeTargets != desiredTargets

    fun isCandidateLine(line: String): Boolean = line.contains("wm_")

    fun wakeAction(ownPackage: String): String =
        RootEventCommandBuilder.wakeAction(ownPackage)

    fun buildSyncWakeCommand(ownPackage: String): String =
        RootEventCommandBuilder.buildSyncWakeCommand(ownPackage)

    fun buildWakeCommand(ownPackage: String): String =
        RootEventCommandBuilder.buildWakeCommand(ownPackage)

    fun buildSyncServiceCommand(ownPackage: String): String =
        RootEventCommandBuilder.buildSyncServiceCommand(ownPackage)

    fun buildEventStreamCommand(
        ownPackage: String,
        targetPackages: Collection<String> = PaymentApps.allPackageNames,
    ): String = RootEventCommandBuilder.buildEventStreamCommand(ownPackage, targetPackages)

    /** Extracts leading Unix epoch timestamp in milliseconds when `-v epoch` is present. */
    fun parseLeadingEpochMs(line: String): Long? = runCatching {
        val match = LEADING_EPOCH_REGEX.find(line) ?: return null
        val seconds = match.groupValues[1].toLongOrNull() ?: return null
        val frac = match.groupValues[2].padEnd(3, '0').take(3).toLongOrNull() ?: return null
        seconds * 1_000L + frac
    }.getOrNull()

    /** Parses one logcat line safely; returns `null` for `HB ...`, unsupported users, or fuzzed input. */
    fun parseLine(
        line: String,
        allowedUserIds: Set<Int> = DEFAULT_ALLOWED_USER_IDS,
    ): RootActivityEvent? = runCatching {
        if (line.isBlank() || line == "HB" || line.startsWith("HB ") || !isCandidateLine(line)) {
            return null
        }
        val epochMs = parseLeadingEpochMs(line)

        RESUMED_LINE_REGEX.find(line)?.let { match ->
            val parts = match.groupValues[1].split(',', limit = 3)
            if (parts.size < 2) return null
            val userId = parts[0].trim().toIntOrNull() ?: return null
            if (userId !in allowedUserIds) return null
            val (pkg, activity) = splitNormalizedComponent(parts[1]) ?: return null
            val reason = parts.getOrNull(2)?.trim().orEmpty()
            return RootActivityEvent(
                kind = RootActivityEventKind.RESUMED,
                userId = userId,
                packageName = pkg,
                activity = activity,
                reason = reason,
                eventEpochMs = epochMs,
            )
        }

        ON_RESUME_CALLED_REGEX.find(line)?.let { match ->
            val parts = match.groupValues[1].split(',', limit = 4)
            if (parts.size < 2) return null
            val userId = if (parts.size >= 4) {
                // Android 14–16 4-field format: [tokenHash, className, reason, timeMs]
                parts[0].trim().toLongOrNull() ?: return null
                0
            } else {
                // 3-field format: [userId, className, reason]
                val parsedUser = parts[0].trim().toIntOrNull() ?: return null
                if (parsedUser !in allowedUserIds) return null
                parsedUser
            }
            val rawTarget = parts[1].trim()
            val inferred = '/' !in rawTarget
            val pair = if (!inferred) {
                splitNormalizedComponent(rawTarget)
            } else {
                inferSupportedPackageForClass(rawTarget)
            } ?: return null
            val reason = parts.getOrNull(2)?.trim().orEmpty()
            return RootActivityEvent(
                kind = RootActivityEventKind.RESUMED,
                userId = userId,
                packageName = pair.first,
                activity = pair.second,
                reason = reason,
                eventEpochMs = epochMs,
                packageInferred = inferred,
                fromOnResumeCalled = true,
            )
        }

        PAUSED_LINE_REGEX.find(line)?.let { match ->
            val parts = match.groupValues[1].split(',', limit = 5)
            if (parts.size < 3) return null
            val userId = parts[0].trim().toIntOrNull() ?: return null
            if (userId !in allowedUserIds) return null
            val (pkg, activity) = splitNormalizedComponent(parts[2]) ?: return null
            val tail = parts.drop(3).joinToString(",").trim()
            val userLeaving = tail.contains("userLeaving=true", ignoreCase = true) ||
                tail.contains("sleep", ignoreCase = true)
            return RootActivityEvent(
                kind = RootActivityEventKind.PAUSED,
                userId = userId,
                packageName = pkg,
                activity = activity,
                reason = tail,
                userLeaving = userLeaving,
                eventEpochMs = epochMs,
            )
        }

        null
    }.getOrNull()

    /** Fallback parser for one-shot `dumpsys activity activities` supporting `u0` and `u999`. */
    fun parseTopResumedFromDumpsys(dumpsysOutput: String): Pair<String, String>? = runCatching {
        val match = DUMPSYS_RESUMED_REGEX.find(dumpsysOutput) ?: return null
        splitNormalizedComponent(match.groupValues[2])
    }.getOrNull()

    fun splitNormalizedComponent(raw: String?): Pair<String, String>? {
        val canonical = RootPrivilegeCommands.normalizeComponent(raw) ?: return null
        val slash = canonical.indexOf('/')
        if (slash <= 0 || slash >= canonical.lastIndex) return null
        return canonical.substring(0, slash) to canonical.substring(slash + 1)
    }

    private fun inferSupportedPackageForClass(className: String): Pair<String, String>? {
        if (className.isBlank() || !CLASS_ONLY_REGEX.matches(className)) return null
        return when {
            className.startsWith("com.tencent.mm.") -> PaymentApps.WECHAT to className
            className.startsWith("com.alipay.") ||
                className.startsWith("${PaymentApps.ALIPAY}.") ||
                className.startsWith("com.flybird.") -> PaymentApps.ALIPAY to className
            className.startsWith("com.taobao.") ||
                className.startsWith("com.alibaba.android.ultron.") ||
                className.startsWith("com.alibaba.triver.") -> PaymentApps.TAOBAO to className
            className.startsWith("com.sankuai.meituan.takeoutnew.") -> PaymentApps.MEITUAN_WAIMAI to className
            className.startsWith("com.sankuai.meituan.") ||
                className.startsWith("com.meituan.") -> PaymentApps.MEITUAN to className
            className.startsWith("com.dianping.") -> PaymentApps.DIANPING to className
            className.startsWith("com.xunmeng.pinduoduo.") -> PaymentApps.PINDUODUO to className
            className.startsWith("com.jingdong.") ||
                className.startsWith("com.jd.") ||
                className.startsWith("com.jdt.dcep.") ||
                className.startsWith("com.wangyin.payment.jdpaysdk.") -> PaymentApps.JD to className
            className.startsWith("com.ss.android.ugc.livelite.") ||
                className.startsWith("com.ss.android.commerce.chatbuy.") -> PaymentApps.DOUYIN_MALL to className
            className.startsWith("com.ss.android.ugc.aweme.") ||
                className.startsWith("com.android.ttcjpaysdk.") ||
                className.startsWith("com.bytedance.ttcjpaysdk.") ||
                className.startsWith("com.bytedance.android.shopping.") ||
                className.startsWith("com.bytedance.android.anniex.") ||
                className.startsWith("com.bytedance.ies.bullet.") -> PaymentApps.DOUYIN to className
            className.startsWith("com.android.bankabc.") ||
                className.startsWith("com.abchina.") ||
                className.startsWith("com.umap.allinone.") ||
                className.startsWith("abc.feinno.") ||
                className.startsWith("com.unionpay.") -> PaymentApps.ABC_BANK to className
            else -> null
        }
    }
}
