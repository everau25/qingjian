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

import android.os.Build

/** Declarative specification for a single strictly self-scoped Root setup command. */
data class RootStepSpec(
    val key: String,
    val label: String,
    val command: String,
    val optional: Boolean = false,
)

/** Point-in-time snapshot of Pure-Root authorization and Android/ColorOS readiness. */
data class RootStatusSnapshot(
    val rootGranted: Boolean,
    val rootIdentity: String,
    val overlayAllowed: Boolean,
    val rootServiceRunning: Boolean,
    val streamConnected: Boolean,
    val batteryExempt: Boolean,
    val notificationsEnabled: Boolean,
    val promotedNotificationsAllowed: Boolean,
    val autoRestoreOnResume: Boolean,
    val autoRestoreOnBoot: Boolean,
    val lastActionSummary: String,
    val lastActionAt: Long,
)

/** Execution outcome for one step within a Root action report. */
data class RootStepResult(
    val key: String,
    val label: String,
    val ok: Boolean,
    val detail: String,
)

/** Aggregated result returned by Root setup or resume-time auto-heal actions. */
data class RootActionReport(
    val ok: Boolean,
    val summary: String,
    val steps: List<RootStepResult>,
)

/**
 * Pure, Android-free validation and strictly self-scoped Pure-Root command builder.
 * Every generated command targets ONLY `ownPkg` (zero third-party packages, zero system-partition
 * or root-manager directory writes, and zero system-wide settings mutations).
 */
object RootPrivilegeCommands {
    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_.]+$")
    private val CLASS_NAME_REGEX = Regex("^[a-zA-Z0-9_.$]+$")
    private val COMPONENT_FLATTENED_REGEX = Regex("^[a-zA-Z0-9_./$]+$")
    private val ROOT_UID_REGEX = Regex("""(^|\s)uid=0\(""")

    /**
     * Strictly validates an Android package name before interpolating into a Root shell command.
     * Rejects empty strings, leading/trailing or inner whitespace, shell metacharacters,
     * dotless package names, leading/trailing dots, and consecutive dots (`..`).
     */
    fun validatePackageName(packageName: String): String {
        val trimmed = packageName.trim()
        require(
            trimmed.isNotEmpty() &&
                trimmed == packageName &&
                PACKAGE_NAME_REGEX.matches(trimmed) &&
                '.' in trimmed &&
                !trimmed.startsWith('.') &&
                !trimmed.endsWith('.') &&
                ".." !in trimmed,
        ) { "Invalid package name for Root command" }
        return trimmed
    }

    /**
     * Canonicalizes `pkg/.ShortClass` and `pkg/pkg.ShortClass` to `pkg/full.Class` without
     * depending on `android.content.ComponentName` so JVM unit tests stay self-contained.
     */
    fun normalizeComponent(entry: String?): String? {
        val trimmed = entry?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return null
        if (!COMPONENT_FLATTENED_REGEX.matches(trimmed)) return null
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash >= trimmed.lastIndex) return null
        if (trimmed.indexOf('/', slash + 1) != -1) return null
        val pkg = trimmed.substring(0, slash)
        val cls = trimmed.substring(slash + 1)
        if (runCatching { validatePackageName(pkg) }.isFailure) return null
        if (!CLASS_NAME_REGEX.matches(cls) || cls == ".") return null
        val fullCls = if (cls.startsWith(".")) pkg + cls else cls
        return "$pkg/$fullCls"
    }

    /** Verifies `id` output reports effective UID 0 (`uid=0(`). */
    fun isRootIdentity(stdout: String?): Boolean =
        !stdout.isNullOrBlank() && ROOT_UID_REGEX.containsMatchIn(stdout)

    /**
     * Builds the strictly self-scoped Pure-Root setup commands for [ownPkg].
     * Grants only overlay, unrestricted background, Doze exemption, active standby bucket,
     * post notifications (API 33+), and optional promoted notifications (API 36+).
     */
    fun buildPureRootSetupCommands(
        ownPkg: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<RootStepSpec> {
        val pkg = validatePackageName(ownPkg)
        val steps = ArrayList<RootStepSpec>(6)
        steps.add(
            RootStepSpec(
                key = "overlay_permission",
                label = "授予悬浮窗权限 (SYSTEM_ALERT_WINDOW)",
                command = "appops set $pkg SYSTEM_ALERT_WINDOW allow",
            ),
        )
        steps.add(
            RootStepSpec(
                key = "run_any_in_background",
                label = "允许无限制后台 (RUN_ANY_IN_BACKGROUND)",
                command = "appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            ),
        )
        steps.add(
            RootStepSpec(
                key = "run_in_background",
                label = "允许后台运行 (RUN_IN_BACKGROUND，可选)",
                command = "appops set $pkg RUN_IN_BACKGROUND allow",
                optional = true,
            ),
        )
        steps.add(
            RootStepSpec(
                key = "start_foreground",
                label = "允许拉起前台守卫 (START_FOREGROUND，可选)",
                command = "appops set $pkg START_FOREGROUND allow",
                optional = true,
            ),
        )
        steps.add(
            RootStepSpec(
                key = "doze_whitelist",
                label = "加入 Doze 电池优化白名单",
                command = "dumpsys deviceidle whitelist +$pkg",
            ),
        )
        steps.add(
            RootStepSpec(
                key = "standby_bucket",
                label = "设置应用待机桶为活跃 (active)",
                command = "am set-standby-bucket $pkg active",
            ),
        )
        if (sdkInt >= 33) {
            steps.add(
                RootStepSpec(
                    key = "post_notifications",
                    label = "授予通知权限",
                    command = "pm grant $pkg android.permission.POST_NOTIFICATIONS",
                ),
            )
        }
        if (sdkInt >= 36) {
            steps.add(
                RootStepSpec(
                    key = "promoted_notifications",
                    label = "开启 Android 16 实况通知资格（可选）",
                    command = "appops set $pkg POST_PROMOTED_NOTIFICATIONS allow",
                    optional = true,
                ),
            )
        }
        return steps
    }

    /**
     * Strictly self-scoped UID-0 cold-start fallback for [RootCaptureService].
     * Always passes `-a sync` (NEVER `-a ROOT_WAKE`) so full runtime initialization runs.
     */
    fun buildSyncServiceCommand(ownPkg: String): String =
        RootEventCommandBuilder.buildSyncServiceCommand(ownPkg)
}
