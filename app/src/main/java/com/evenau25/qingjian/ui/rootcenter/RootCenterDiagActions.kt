/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.rootcenter

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.diag.DiagnosticBundle
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.diag.DiagnosticDeviceInfo
import com.evenau25.qingjian.diag.DiagnosticRootStatus
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.diag.ManualDebugSessionBundle
import com.evenau25.qingjian.root.RootCaptureService
import com.evenau25.qingjian.root.RootPrivilegeManager
import com.evenau25.qingjian.root.RootQuickTileService
import com.evenau25.qingjian.root.RootStatusSnapshot
import org.json.JSONArray

internal object RootCenterDiagActions {
    suspend fun buildZeroPiiDiagnosticBundle(
        context: Context,
        app: QingJianApp,
        prefs: AppPreferences,
        rootManager: RootPrivilegeManager,
        cachedSnapshot: RootStatusSnapshot?,
    ): DiagnosticBundle? {
        val data = app.dataLayer ?: return null
        val snap = cachedSnapshot ?: rootManager.readStatus(checkRootLive = false)
        val diagJson = RootCaptureService.diagnostics()
        val traceArray = diagJson.optJSONArray("recentTrace") ?: JSONArray()
        val traceLines = buildList(traceArray.length()) {
            for (i in 0 until traceArray.length()) {
                add(traceArray.opt(i)?.toString().orEmpty())
            }
        }
        val events = data.diagnosticRepository.getRecent(300)
        val crashEntries = app.crashLogStore.readAll()
        val rootStatus = DiagnosticRootStatus(
            authorized = snap.rootGranted,
            serviceRunning = snap.rootServiceRunning,
            streamConnected = snap.streamConnected,
            healthStatus = app.rootHealthWatchdog.snapshot().status.name,
            enabledAppsCount = prefs.enabledPaymentApps.size,
            enabledAppIds = PaymentApps.entries.filter { it.packageName in prefs.enabledPaymentApps }.map { it.id },
            extra = mapOf(
                "overlayAllowed" to snap.overlayAllowed.toString(),
                "batteryExempt" to snap.batteryExempt.toString(),
                "promotedAllowed" to snap.promotedNotificationsAllowed.toString(),
                "shakeStatus" to RootCaptureService.sensorStatus(),
                "bankNotifyEnabled" to prefs.bankNotifyEnabled.toString(),
                "bankNotifyCount" to prefs.enabledBankNotifyIds.size.toString(),
            ),
        )
        return data.diagnosticExporter.buildBundle(
            appVersion = DiagnosticBundleExporter.currentAppVersion(context),
            device = DiagnosticDeviceInfo.current(),
            rootStatus = rootStatus,
            recentTrace = traceLines,
            diagnosticEvents = events,
            recentCrashes = crashEntries,
            fullRedaction = true,
        )
    }

    suspend fun buildEnrichedDebugSession(
        context: Context,
        app: QingJianApp,
        prefs: AppPreferences,
        rootManager: RootPrivilegeManager,
        cachedSnapshot: RootStatusSnapshot?,
    ): ManualDebugSessionBundle? {
        val snap = cachedSnapshot ?: rootManager.readStatus(checkRootLive = false)
        val rootStatus = DiagnosticRootStatus(
            authorized = snap.rootGranted,
            serviceRunning = snap.rootServiceRunning,
            streamConnected = snap.streamConnected,
            healthStatus = app.rootHealthWatchdog.snapshot().status.name,
            enabledAppsCount = prefs.enabledPaymentApps.size,
            enabledAppIds = PaymentApps.entries.filter { it.packageName in prefs.enabledPaymentApps }.map { it.id },
            extra = mapOf(
                "bankNotifyEnabled" to prefs.bankNotifyEnabled.toString(),
                "bankNotifyCount" to prefs.enabledBankNotifyIds.size.toString(),
                "overlayAllowed" to snap.overlayAllowed.toString(),
            ),
        )
        return app.manualDebugRecorder.attachMetadataToLastCompleted(
            appVersion = DiagnosticBundleExporter.currentAppVersion(context),
            device = DiagnosticDeviceInfo.current(),
            rootStatus = rootStatus,
        )
    }

    fun shareJsonFile(context: Context, title: String, uri: android.net.Uri): Boolean {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(Intent.createChooser(share, title))
            true
        }.getOrDefault(false)
    }

    fun exportDebugSessionUri(
        context: Context,
        app: QingJianApp,
        bundle: ManualDebugSessionBundle,
    ): android.net.Uri {
        val exporter = app.dataLayer?.diagnosticExporter ?: error("导出器未就绪")
        val file = ManualDebugRecorder.exportToFile(exporter.outputDir, bundle)
        return DiagnosticBundleExporter.shareUri(context, file)
    }

    fun requestAddQuickTile(context: Context, onResult: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            onResult("请下拉系统控制中心手动添加「青笺记 · 纯Root」磁贴")
            return
        }
        val sbm = context.getSystemService(StatusBarManager::class.java)
        if (sbm == null) {
            onResult("当前系统不支持自动添加快捷磁贴")
            return
        }
        runCatching {
            sbm.requestAddTileService(
                ComponentName(context, RootQuickTileService::class.java),
                context.getString(R.string.qs_tile_label),
                Icon.createWithResource(context, R.drawable.ic_stat_qingjian),
                context.mainExecutor,
            ) { result ->
                val msg = when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加快捷磁贴到控制中心"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "控制中心已存在该快捷磁贴"
                    else -> "未添加快捷磁贴，可稍后在控制中心手动添加"
                }
                onResult(msg)
            }
        }.onFailure { onResult("无法请求添加磁贴，请在控制中心手动添加") }
    }
}
