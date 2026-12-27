/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.rootcenter

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.evenau25.qingjian.QingJianApp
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
import com.evenau25.qingjian.root.RootStatusSnapshot
import com.evenau25.qingjian.ui.components.DurableOperationGate
import com.evenau25.qingjian.ui.components.openTruncatingOutputStream
import org.json.JSONArray

internal object RootCenterDiagActions {
    val setupGate = DurableOperationGate()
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
        val recentTasks = data.recognitionTaskPort.getRecent(DiagnosticBundleExporter.MAX_RECOGNITION_TASKS)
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
            recentRecognitionTasks = recentTasks,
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
    ): Uri {
        val exporter = app.dataLayer?.diagnosticExporter ?: error("导出器未就绪")
        val file = ManualDebugRecorder.exportToFile(exporter.outputDir, bundle)
        return DiagnosticBundleExporter.shareUri(context, file)
    }

    suspend fun saveDebugSessionToUri(
        appContext: Context,
        app: QingJianApp,
        prefs: AppPreferences,
        rootManager: RootPrivilegeManager,
        cachedSnapshot: RootStatusSnapshot?,
        uri: Uri,
    ): String {
        val bundle = buildEnrichedDebugSession(appContext, app, prefs, rootManager, cachedSnapshot)
            ?: error("暂无可导出的调试会话")
        appContext.contentResolver.openTruncatingOutputStream(uri)?.use { out ->
            out.write(ManualDebugRecorder.toJson(bundle).toByteArray(Charsets.UTF_8))
            out.flush()
        } ?: error("无法写入文件")
        return "已保存本次调试会话 JSON"
    }

    suspend fun saveDiagnosticBundleToUri(
        appContext: Context,
        app: QingJianApp,
        prefs: AppPreferences,
        rootManager: RootPrivilegeManager,
        cachedSnapshot: RootStatusSnapshot?,
        uri: Uri,
    ): String {
        val bundle = buildZeroPiiDiagnosticBundle(appContext, app, prefs, rootManager, cachedSnapshot)
            ?: error("数据层未就绪")
        appContext.contentResolver.openTruncatingOutputStream(uri)?.use { out ->
            app.dataLayer?.diagnosticExporter?.exportToStream(bundle, out)
        } ?: error("无法写入文件")
        return "已保存 Zero-PII 诊断 JSON"
    }
}
