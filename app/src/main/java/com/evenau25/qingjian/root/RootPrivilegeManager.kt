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

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Internal platform host abstraction so full orchestration runs cleanly in pure JVM unit tests. */
internal interface RootHost {
    val packageName: String
    val sdkInt: Int
    var rootEverAuthorized: Boolean
    var autoRestoreOnResume: Boolean
    var autoRestoreOnBoot: Boolean
    var lastActionSummary: String
    var lastActionAt: Long
    fun nowMs(): Long
    fun elapsedRealtimeMs(): Long
    fun isOverlayAllowed(): Boolean
    fun isRootServiceRunning(): Boolean
    fun isStreamConnected(): Boolean
    fun isBatteryExempt(): Boolean
    fun areNotificationsEnabled(): Boolean
    fun isPromotedNotificationsAllowed(): Boolean
    fun isCaptureEnabled(): Boolean
    fun syncRootCaptureService(): Boolean
    fun onPermissionsChanged()
    fun logEvent(stage: String, outcome: String, ok: Boolean, summary: String)
}

private class AndroidRootHost(private val appContext: Context) : RootHost {
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val runtimeHost: CaptureRuntimeHost? get() = CaptureRuntimeHost.from(appContext)

    override val packageName: String get() = appContext.packageName
    override val sdkInt: Int get() = Build.VERSION.SDK_INT

    override var rootEverAuthorized: Boolean
        get() = prefs.getBoolean(KEY_ROOT_EVER_AUTHORIZED, false)
        set(value) {
            prefs.edit { putBoolean(KEY_ROOT_EVER_AUTHORIZED, value) }
        }

    override var autoRestoreOnResume: Boolean
        get() = if (prefs.contains(KEY_AUTO_RESTORE_ON_RESUME)) {
            prefs.getBoolean(KEY_AUTO_RESTORE_ON_RESUME, true)
        } else {
            rootEverAuthorized
        }
        set(value) {
            prefs.edit { putBoolean(KEY_AUTO_RESTORE_ON_RESUME, value) }
        }

    override var autoRestoreOnBoot: Boolean
        get() = runtimeHost?.settingsSnapshot()?.bootAutoRestoreEnabled
            ?: prefs.getBoolean(KEY_AUTO_RESTORE_ON_BOOT, true)
        set(value) {
            val host = runtimeHost
            if (host != null) {
                host.setBootAutoRestoreEnabled(value)
            } else {
                prefs.edit { putBoolean(KEY_AUTO_RESTORE_ON_BOOT, value) }
            }
        }

    override var lastActionSummary: String
        get() = prefs.getString(KEY_LAST_ACTION_SUMMARY, "").orEmpty()
        set(value) {
            prefs.edit { putString(KEY_LAST_ACTION_SUMMARY, value.take(300)) }
        }

    override var lastActionAt: Long
        get() = prefs.getLong(KEY_LAST_ACTION_AT, 0L)
        set(value) {
            prefs.edit { putLong(KEY_LAST_ACTION_AT, value) }
        }

    override fun nowMs(): Long = System.currentTimeMillis()
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()

    override fun isOverlayAllowed(): Boolean = runCatching {
        Settings.canDrawOverlays(appContext)
    }.getOrDefault(false)

    override fun isRootServiceRunning(): Boolean =
        RootCaptureService.running && RootCaptureService.current != null

    override fun isStreamConnected(): Boolean = RootCaptureService.isStreamConnected()

    override fun isBatteryExempt(): Boolean = runCatching {
        appContext.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(packageName) == true
    }.getOrDefault(false)

    override fun areNotificationsEnabled(): Boolean = runCatching {
        appContext.getSystemService(NotificationManager::class.java)
            ?.areNotificationsEnabled() == true
    }.getOrDefault(false)

    override fun isPromotedNotificationsAllowed(): Boolean = runCatching {
        Build.VERSION.SDK_INT >= 36 &&
            appContext.getSystemService(NotificationManager::class.java)
                ?.canPostPromotedNotifications() == true
    }.getOrDefault(false)

    override fun isCaptureEnabled(): Boolean =
        runtimeHost?.bootPreferencesSnapshot()?.anyCaptureEnabled == true

    override fun syncRootCaptureService(): Boolean = RootCaptureService.sync(appContext)

    override fun onPermissionsChanged() {
        runCatching { runtimeHost?.onCaptureStateChanged() }
    }

    override fun logEvent(stage: String, outcome: String, ok: Boolean, summary: String) {
        runCatching {
            runtimeHost?.diagnostics?.recordEvent(
                category = "system",
                stage = stage,
                outcome = outcome,
                detailJson = JSONObject().put("ok", ok).put("summary", summary.take(200)).toString(),
            )
        }
    }

    companion object {
        const val PREFS_NAME = RootPrivilegeManager.PREFS_NAME
        const val KEY_ROOT_EVER_AUTHORIZED = RootPrivilegeManager.KEY_ROOT_EVER_AUTHORIZED
        private const val KEY_AUTO_RESTORE_ON_RESUME = "auto_restore_on_resume"
        private const val KEY_AUTO_RESTORE_ON_BOOT = "auto_restore_on_boot"
        private const val KEY_LAST_ACTION_SUMMARY = "last_action_summary"
        private const val KEY_LAST_ACTION_AT = "last_action_at"
    }
}

/**
 * Pure-Root privilege manager (strictly self-scoped, zero system-wide service injection).
 *
 * - Gates all setup commands behind `su -c id` verifying `uid=0(`.
 * - Applies only strictly self-scoped `appops`, Doze whitelist, standby bucket, and notification grants.
 * - Falls back to UID-0 `am start-foreground-service --user 0 -n <pkg>/<service> -a sync`
 *   when background FGS start restrictions block cold-start sync.
 * - Debounces [tryAutoHealOnResume] via `AUTO_HEAL_COOLDOWN_MS` (15s) and [operationMutex].
 */
class RootPrivilegeManager internal constructor(
    private val host: RootHost,
    private val shell: ShellRunner = SuShellRunner,
    private val lastAutoHealElapsedMs: AtomicLong = sharedLastAutoHealElapsedMs,
    private val mutex: Mutex = sharedOperationMutex,
) {
    constructor(context: Context, shell: ShellRunner = SuShellRunner) :
        this(AndroidRootHost(context.applicationContext), shell)

    var rootEverAuthorized: Boolean
        get() = host.rootEverAuthorized
        set(value) {
            host.rootEverAuthorized = value
        }

    var autoRestoreOnResume: Boolean
        get() = host.autoRestoreOnResume
        set(value) {
            host.autoRestoreOnResume = value
        }

    var autoRestoreOnBoot: Boolean
        get() = host.autoRestoreOnBoot
        set(value) {
            host.autoRestoreOnBoot = value
        }

    val lastActionSummary: String get() = host.lastActionSummary
    val lastActionAt: Long get() = host.lastActionAt

    /**
     * Probes `su -c id` and verifies `uid=0(` before recording Root authorization.
     * Clears [rootEverAuthorized] ONLY on explicit Root revocation/denial (never on single timeouts
     * or transient process/IO failures).
     */
    suspend fun probeRoot(): RootCommandResult {
        val raw = shell.run("id", timeoutMs = 5_000L)
        if (raw.ok && RootPrivilegeCommands.isRootIdentity(raw.stdout)) {
            host.rootEverAuthorized = true
            return raw
        }
        if (isExplicitRootRevocation(raw)) {
            val wasAuthorized = host.rootEverAuthorized
            if (wasAuthorized) {
                host.rootEverAuthorized = false
                if (host.isRootServiceRunning()) {
                    host.syncRootCaptureService()
                }
                host.onPermissionsChanged()
                host.logEvent(
                    stage = "root_probe",
                    outcome = "revoked",
                    ok = false,
                    summary = formatFailureDetail(raw),
                )
            }
        }
        return if (raw.ok) {
            RootCommandResult(
                exitCode = 1,
                stdout = raw.stdout,
                stderr = raw.stderr.ifBlank { "non-root identity: ${raw.stdout}" },
            )
        } else {
            raw
        }
    }

    /** Reads live readiness state, optionally executing a live `su -c id` check. */
    suspend fun readStatus(checkRootLive: Boolean = true): RootStatusSnapshot {
        val rootGranted: Boolean
        val rootIdentity: String
        if (checkRootLive) {
            val probe = probeRoot()
            rootGranted = probe.ok
            rootIdentity = if (probe.ok) probe.stdout.lineSequence().firstOrNull().orEmpty() else ""
        } else {
            rootGranted = host.rootEverAuthorized
            rootIdentity = if (host.rootEverAuthorized) "cached" else ""
        }
        return RootStatusSnapshot(
            rootGranted = rootGranted,
            rootIdentity = rootIdentity,
            overlayAllowed = host.isOverlayAllowed(),
            rootServiceRunning = host.isRootServiceRunning(),
            streamConnected = host.isStreamConnected(),
            batteryExempt = host.isBatteryExempt(),
            notificationsEnabled = host.areNotificationsEnabled(),
            promotedNotificationsAllowed = host.isPromotedNotificationsAllowed(),
            autoRestoreOnResume = host.autoRestoreOnResume,
            autoRestoreOnBoot = host.autoRestoreOnBoot,
            lastActionSummary = host.lastActionSummary,
            lastActionAt = host.lastActionAt,
        )
    }

    /**
     * Runs the strictly self-scoped Pure-Root setup flow.
     * If `id` fails or omits `uid=0(`, stops immediately without running any further command.
     */
    suspend fun applyPureRootSetup(stage: String = "root_pure_setup"): RootActionReport =
        mutex.withLock {
            val pkg = RootPrivilegeCommands.validatePackageName(host.packageName)
            val steps = ArrayList<RootStepResult>(8)
            val probe = probeRoot()
            if (!probe.ok) {
                steps.add(
                    RootStepResult(
                        key = "root_probe",
                        label = "检测 Root 授权",
                        ok = false,
                        detail = probe.stderr.ifBlank { ROOT_DENIED_MESSAGE },
                    ),
                )
                return@withLock finishAction(stage, ok = false, summary = ROOT_DENIED_MESSAGE, steps = steps)
            }
            steps.add(
                RootStepResult(
                    key = "root_probe",
                    label = "检测 Root 授权",
                    ok = true,
                    detail = probe.stdout.lineSequence().firstOrNull().orEmpty().ifBlank { "uid=0(root)" },
                ),
            )

            val specs = RootPrivilegeCommands.buildPureRootSetupCommands(pkg, host.sdkInt)
            val failedRequired = ArrayList<RootStepResult>()
            var optionalSkipped = false
            for (spec in specs) {
                val res = shell.run(spec.command)
                val detail = when {
                    res.ok -> res.stdout.lineSequence().firstOrNull().orEmpty().ifBlank { "已完成" }
                    spec.optional -> {
                        optionalSkipped = true
                        "可选增强未开放（不影响核心功能）：${formatFailureDetail(res)}"
                    }
                    else -> formatFailureDetail(res)
                }
                val step = RootStepResult(spec.key, spec.label, res.ok, detail)
                steps.add(step)
                if (!res.ok && !spec.optional) failedRequired.add(step)
            }

            if (failedRequired.isEmpty()) {
                val captureEnabled = host.isCaptureEnabled()
                var started = host.syncRootCaptureService()
                var usedFallback = false
                if (!started && captureEnabled) {
                    val fallback = shell.run(RootPrivilegeCommands.buildSyncServiceCommand(pkg))
                    if (fallback.ok) {
                        started = true
                        usedFallback = true
                    }
                }
                val serviceOk = started || !captureEnabled
                val serviceDetail = when {
                    usedFallback -> "已通过 Root 兜底拉起纯 Root 守卫服务"
                    started -> "纯 Root 守卫服务已启动"
                    !captureEnabled -> "已就绪（开启自动识别或银行通知后自动拉起）"
                    else -> "纯 Root 守卫服务启动失败，请检查后台自启动设置"
                }
                val serviceStep = RootStepResult("start_root_service", "同步纯 Root 守卫服务", serviceOk, serviceDetail)
                steps.add(serviceStep)
                if (!serviceOk) failedRequired.add(serviceStep)
            }

            host.onPermissionsChanged()
            val allOk = failedRequired.isEmpty()
            val summary = when {
                allOk && !optionalSkipped -> "纯 Root 守卫配置已完成（全部 ${steps.size} 项生效）"
                allOk -> "纯 Root 核心配置已完成（实况通知可选增强未开放，不影响识别）"
                else -> "部分步骤未成功：${failedRequired.joinToString("、") { it.label }}"
            }
            finishAction(stage, ok = allOk, summary = summary, steps = steps)
        }

    /**
     * Debounced resume-time self-heal guarded by `AUTO_HEAL_COOLDOWN_MS` (15s) and [mutex].
     * Returns `null` when preconditions are unmet, cooldown is active, or another operation holds the lock.
     */
    suspend fun tryAutoHealOnResume(): RootActionReport? {
        if (!host.autoRestoreOnResume || !host.rootEverAuthorized || !host.isCaptureEnabled()) return null
        if (host.isRootServiceRunning() && host.isStreamConnected()) return null

        val now = host.elapsedRealtimeMs()
        if (isWithinCooldown(lastAutoHealElapsedMs.get(), now)) return null
        if (!mutex.tryLock()) return null
        return try {
            val lockedNow = host.elapsedRealtimeMs()
            if (isWithinCooldown(lastAutoHealElapsedMs.get(), lockedNow)) return null
            if (!host.autoRestoreOnResume || !host.rootEverAuthorized || !host.isCaptureEnabled()) return null
            if (host.isRootServiceRunning() && host.isStreamConnected()) return null
            lastAutoHealElapsedMs.set(lockedNow)
            val synced = host.syncRootCaptureService()
            host.onPermissionsChanged()
            val summary = if (synced) {
                "已自动恢复纯 Root 识别守卫"
            } else {
                "纯 Root 识别守卫未能拉起，请检查后台自启动设置"
            }
            finishAction(
                stage = "root_auto_heal_pure",
                ok = synced,
                summary = summary,
                steps = listOf(RootStepResult("sync_root_service", "恢复纯 Root 识别守卫", synced, summary)),
            )
        } finally {
            mutex.unlock()
        }
    }

    private fun isWithinCooldown(previous: Long, now: Long): Boolean =
        previous != Long.MIN_VALUE && now >= previous && (now - previous) < AUTO_HEAL_COOLDOWN_MS

    private fun finishAction(
        stage: String,
        ok: Boolean,
        summary: String,
        steps: List<RootStepResult>,
    ): RootActionReport {
        host.lastActionSummary = summary
        host.lastActionAt = host.nowMs()
        host.logEvent(stage, if (ok) "ok" else "failed", ok, summary)
        return RootActionReport(ok = ok, summary = summary, steps = steps)
    }

    private fun formatFailureDetail(result: RootCommandResult): String =
        result.stderr.ifBlank { if (result.timedOut) "命令执行超时" else "退出码 ${result.exitCode}" }

    companion object {
        const val ROOT_DENIED_MESSAGE = "未获得 Root 授权，请在 Root 管理器（Magisk / KernelSU / SukiSU 等）中允许「青笺记」"
        const val AUTO_HEAL_COOLDOWN_MS = 15_000L
        const val PREFS_NAME = "qingjian_root_state"
        const val KEY_ROOT_EVER_AUTHORIZED = "root_ever_authorized"

        private val NON_ROOT_UID_REGEX = Regex("""(^|\s)uid=[1-9]\d*\(""")
        private val DENIED_WORD_REGEX = Regex("""\bdenied\b""")
        private val REVOCATION_STDERR_MARKERS = listOf(
            "permission denied",
            "access denied",
            "operation not permitted",
            "not allowed",
            "not permitted",
            "unauthorized",
            "revoked",
            "rejected",
            "no root",
        )

        /**
         * Returns `true` ONLY when [result] explicitly indicates Root permission was revoked/denied
         * (clean non-root UID, `EACCES`/`126` exit code, or explicit denial stderr).
         * Returns `false` for `su unavailable` (boot not-ready / binary missing), timeouts,
         * transient IO/interrupt errors, or generic signal kills.
         */
        internal fun isExplicitRootRevocation(result: RootCommandResult): Boolean {
            if (result.timedOut) return false
            if (result.ok && RootPrivilegeCommands.isRootIdentity(result.stdout)) return false
            if (result.exitCode == 0 && NON_ROOT_UID_REGEX.containsMatchIn(result.stdout)) return true
            if (result.exitCode == 13 || result.exitCode == 126) return true
            val stderrLower = result.stderr.trim().lowercase()
            if (stderrLower.isEmpty()) return false
            return REVOCATION_STDERR_MARKERS.any { stderrLower.contains(it) } ||
                DENIED_WORD_REGEX.containsMatchIn(stderrLower)
        }

        /**
         * Returns `true` when `su` could not be spawned (e.g. early boot before SukiSU-Ultra mounts
         * `su`, or SukiSU-Ultra hiding `su`). Distinct from explicit denial so boot-time probes never
         * clear [KEY_ROOT_EVER_AUTHORIZED].
         */
        internal fun isSuUnavailable(result: RootCommandResult): Boolean =
            !result.timedOut && !result.ok && result.stderr.trim().lowercase().contains("su unavailable")

        internal fun clearAuthorizationOnRevocation(context: Context) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit { putBoolean(KEY_ROOT_EVER_AUTHORIZED, false) }
        }

        private val sharedOperationMutex = Mutex()
        private val sharedLastAutoHealElapsedMs = AtomicLong(Long.MIN_VALUE)

        fun isRootEverAuthorized(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_ROOT_EVER_AUTHORIZED, false)

        internal fun resetAutoHealCooldownForTest() {
            sharedLastAutoHealElapsedMs.set(Long.MIN_VALUE)
        }
    }
}
