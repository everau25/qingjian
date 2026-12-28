/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.rootcenter

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.domain.model.CrashRecord
import com.evenau25.qingjian.root.RootActionReport
import com.evenau25.qingjian.root.RootPrivilegeManager
import com.evenau25.qingjian.root.RootStatusSnapshot
import com.evenau25.qingjian.ui.add.LedgerPickerDialog
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.LedgerCoverBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.SettingsRow
import com.evenau25.qingjian.ui.components.launchDurableIo
import com.evenau25.qingjian.ui.components.launchSafPickerSafely
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.runDurableForUi
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure-Root Automatic Bookkeeping Dashboard: live telemetry, 1-tap repair, 11-app toggle matrix,
 * trigger/countdown/feedback controls, dry-run preview, recent 5 tasks,
 * Crash Blackbox viewer, and Zero-PII diagnostic JSON export/share.
 */
@Composable
fun RootCenterScreen(
    app: QingJianApp,
    state: MainUiState,
    zoneId: ZoneId,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = app.applicationContext
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val prefs = state.prefs
    val prefsRepo = app.preferencesRepository
    val rootManager = remember(appContext) { RootPrivilegeManager(appContext) }

    var statusSnapshot by remember { mutableStateOf<RootStatusSnapshot?>(null) }
    var actionReport by remember { mutableStateOf<RootActionReport?>(null) }
    val runningSetup by RootCenterDiagActions.setupGate.busy.collectAsState()
    var crashes by remember { mutableStateOf<List<CrashRecord>>(emptyList()) }
    var showCrashDialog by remember { mutableStateOf(false) }
    var showDebugPreviewDialog by remember { mutableStateOf(false) }
    var showLedgerPicker by remember { mutableStateOf(false) }

    fun showMessage(msg: String) {
        scope.launch { snackbar.showSnackbar(msg) }
    }

    fun launchRootIo(stage: String, block: suspend () -> Unit) {
        launchDurableIo(app.applicationScope, diagnostics = app.diagnostics, stage = stage, block = block)
    }

    val debugState by app.manualDebugRecorder.uiState.collectAsState()
    val captureRev by app.captureRevision.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeRefreshTick by remember { mutableIntStateOf(0) }
    var initialLiveChecked by remember { mutableStateOf(false) }
    var lastLiveProbeResumeTick by remember { mutableIntStateOf(-1) }
    val recentTasks by remember(app.dataLayer) {
        app.dataLayer?.recognitionTaskPort?.observeRecent(5)
    }?.collectAsState(initial = emptyList()) ?: remember { mutableStateOf(emptyList()) }
    val targetLedger = remember(state.ledgers, prefs.autoCaptureLedgerId) {
        resolveAutoCaptureTargetLedger(state.ledgers, prefs.autoCaptureLedgerId)
    }

    suspend fun reloadStatus(checkLive: Boolean) {
        statusSnapshot = withContext(Dispatchers.IO) { rootManager.readStatus(checkRootLive = checkLive) }
        crashes = withContext(Dispatchers.IO) { app.crashLogStore.readRecords() }
        app.refreshRootHealth()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (shouldRefreshPermissionsOnLifecycleEvent(event)) {
                resumeRefreshTick += 1
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(captureRev, resumeRefreshTick) {
        app.manualDebugRecorder.checkAutoStop()
        val checkLive = shouldProbeRootLiveOnRefresh(
            initialLiveChecked = initialLiveChecked,
            resumeRefreshTick = resumeRefreshTick,
            lastLiveProbeResumeTick = lastLiveProbeResumeTick,
            lastSnapshotRootGranted = statusSnapshot?.rootGranted,
        )
        reloadStatus(checkLive = checkLive)
        if (checkLive) {
            initialLiveChecked = true
            lastLiveProbeResumeTick = resumeRefreshTick
        }
    }

    val debugSaveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val snap = statusSnapshot
        runDurableForUi(
            appScope = app.applicationScope,
            uiScope = scope,
            work = { RootCenterDiagActions.saveDebugSessionToUri(appContext, app, prefs, rootManager, snap, uri) },
            onUiResult = { res -> snackbar.showSnackbar(res.getOrElse { "导出失败：${it.message}" }) },
        )
    }

    val diagSaveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val snap = statusSnapshot
        runDurableForUi(
            appScope = app.applicationScope,
            uiScope = scope,
            work = { RootCenterDiagActions.saveDiagnosticBundleToUri(appContext, app, prefs, rootManager, snap, uri) },
            onUiResult = { res -> snackbar.showSnackbar(res.getOrElse { "导出失败：${it.message}" }) },
        )
    }

    val deviceStrip = remember {
        val model = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.distinct().joinToString(" ")
        "$model · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · 纯 Root 零无障碍"
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { CleanTopBar(title = "纯 Root 自动记账中心", onBack = onBack) },
        snackbarHost = { QingJianSnackbarHost(snackbar) },
    ) { innerPadding ->
        val triggerBadge = resolveBadgeColors("#5C7CFA", isDark = LocalJadeColors.current.isDark)
        ResponsiveContentBox(
            maxWidth = 680.dp,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
            ) {
            item(key = "telemetry") {
                TelemetryStatusCard(
                    deviceStrip = deviceStrip,
                    snapshot = statusSnapshot,
                    actionReport = actionReport,
                    runningSetup = runningSetup,
                    onRunSetup = {
                        RootCenterDiagActions.setupGate.runExclusive(
                            appScope = app.applicationScope,
                            uiScope = scope,
                            work = { rootManager.applyPureRootSetup() },
                            onUiResult = { res ->
                                res.onSuccess { report ->
                                    actionReport = report
                                    reloadStatus(checkLive = true)
                                    snackbar.showSnackbar(report.summary)
                                }.onFailure { err ->
                                    snackbar.showSnackbar("配置失败：${err.message}")
                                }
                            },
                        )
                    },
                    onOpenOverlaySettings = { openOverlayPermissionSettings(context) },
                    onOpenNotificationSettings = { openNotificationPermissionSettings(context) },
                )
            }

            item(key = "apps_matrix") {
                PaymentAppsMatrixCard(
                    enabledPackages = prefs.enabledPaymentApps,
                    onToggleApp = { pkg, enabled ->
                        launchRootIo("toggle_payment_app") {
                            if (!enabled) {
                                app.bumpAutoGeneration(pkg)
                                app.captureQueue.cancelAutomatic(pkg)
                            }
                            prefsRepo.setPaymentAppEnabled(pkg, enabled)
                            app.stopOrSyncRootService()
                        }
                    },
                    onToggleAll = { enableAll ->
                        launchRootIo("toggle_all_payment_apps") {
                            if (!enableAll) {
                                app.bumpAutoGeneration()
                                app.captureQueue.cancelAutomatic()
                            }
                            prefsRepo.setEnabledPaymentApps(if (enableAll) PaymentApps.allPackageNames else emptySet())
                            app.stopOrSyncRootService()
                        }
                    },
                )
            }

            item(key = "bank_notify_matrix") {
                BankNotifyMatrixCard(
                    enabled = prefs.bankNotifyEnabled,
                    enabledBankIds = prefs.enabledBankNotifyIds,
                    onToggleMaster = { on ->
                        launchRootIo("toggle_bank_notify") {
                            prefsRepo.setBankNotifyEnabled(on)
                            app.stopOrSyncRootService()
                        }
                    },
                    onToggleBank = { bankId, enabled ->
                        launchRootIo("toggle_bank_app") {
                            prefsRepo.setBankNotifyAppEnabled(bankId, enabled)
                            app.stopOrSyncRootService()
                        }
                    },
                    onToggleAll = { enableAll ->
                        launchRootIo("toggle_all_bank_apps") {
                            prefsRepo.updateEnabledBankNotifyIds { current ->
                                computeBankNotifyToggleAllIds(current, enableAllDefaults = enableAll)
                            }
                            app.stopOrSyncRootService()
                        }
                    },
                )
            }

            item(key = "manual_debug_recorder") {
                ManualDebugRecorderCard(
                    debugState = debugState,
                    includeSanitizedText = prefs.debugIncludeSanitizedText,
                    showFloatingPill = prefs.debugShowFloatingPill,
                    onToggleIncludeText = { on -> app.setDebugIncludeSanitizedText(on) },
                    onToggleShowPill = { on -> launchRootIo("toggle_debug_pill") { prefsRepo.setDebugShowFloatingPill(on) } },
                    onStartRecording = {
                        val pillShown = app.startManualDebugSession()
                        showMessage(
                            if (pillShown) "已开始调试录制并显示迷你浮标，去支付页复现吧"
                            else "已开始调试录制，复现后回此页点停止导出",
                        )
                    },
                    onStopRecording = {
                        val stopped = app.stopManualDebugSession()
                        showMessage("调试已停止，共捕获 ${stopped?.eventsCount ?: 0} 条事件")
                    },
                    onPreviewSession = { showDebugPreviewDialog = true },
                    onShareSession = {
                        val snap = statusSnapshot
                        runDurableForUi(
                            appScope = app.applicationScope,
                            uiScope = scope,
                            work = {
                                val bundle = RootCenterDiagActions.buildEnrichedDebugSession(appContext, app, prefs, rootManager, snap)
                                    ?: error("暂无可导出的调试会话")
                                RootCenterDiagActions.exportDebugSessionUri(appContext, app, bundle)
                            },
                            onUiResult = { result ->
                                result.onSuccess { uri ->
                                    if (!RootCenterDiagActions.shareJsonFile(context, "分享本次调试会话 JSON", uri)) {
                                        snackbar.showSnackbar("调试文件已生成，但未找到分享应用")
                                    }
                                }.onFailure { snackbar.showSnackbar("导出失败：${it.message}") }
                            },
                        )
                    },
                    onSaveSession = {
                        launchSafPickerSafely(::showMessage) {
                            debugSaveLauncher.launch("qingjian-debug-${LocalDate.now()}.json")
                        }
                    },
                )
            }

            item(key = "triggers_and_feedback") {
                PaperCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            GlyphBadge(Icons.Rounded.Tune, triggerBadge.foreground, triggerBadge.container, size = 34.dp, containerBottomColor = triggerBadge.containerBottom, borderColor = triggerBadge.border)
                            Text("触发方式与确认偏好", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.height(8.dp))
                        ToggleLine("自动前台监听总闸", "仅监听已选支付应用的结算/支付结果页", prefs.autoBookkeepingEnabled) { on ->
                            app.setAutoBookkeepingEnabled(on)
                        }
                        PaperHairlineDivider()
                        ToggleLine("开机自恢复守卫", "重启设备或升级应用后自动恢复纯 Root 守卫", prefs.bootAutoRestoreEnabled) { on ->
                            launchRootIo("toggle_boot_restore") { prefsRepo.setBootAutoRestoreEnabled(on) }
                        }
                        PaperHairlineDivider(modifier = Modifier.padding(vertical = 8.dp))
                        Text("悬浮卡片自动保存倒计时", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp, bottom = 8.dp)) {
                            listOf(3 to "3秒", 5 to "5秒", 8 to "8秒", 0 to "手动").forEach { (sec, label) ->
                                FilterChip(
                                    selected = prefs.overlayCountdownSec == sec,
                                    onClick = { launchRootIo("set_overlay_countdown") { prefsRepo.setOverlayCountdownSec(sec) } },
                                    label = { Text(label) },
                                )
                            }
                        }
                        Text("结果反馈样式", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                            listOf(
                                FeedbackStyle.OVERLAY_AND_LIVE to "卡片+实况",
                                FeedbackStyle.OVERLAY_ONLY to "仅卡片",
                                FeedbackStyle.LIVE_ONLY to "仅实况",
                            ).forEach { (style, label) ->
                                FilterChip(
                                    selected = prefs.feedbackStyle == style,
                                    onClick = { launchRootIo("set_feedback_style") { prefsRepo.setFeedbackStyle(style) } },
                                    label = { Text(label) },
                                )
                            }
                        }
                    }
                    PaperHairlineDivider(startIndent = 64.dp, endIndent = JadeSpacing.lg)
                    SettingsRow(
                        title = "自动记账默认账本",
                        trailingPillText = targetLedger?.name ?: "默认账本",
                        leadingContent = {
                            LedgerCoverBadge(
                                iconKey = targetLedger?.iconKey,
                                name = targetLedger?.name,
                                size = 34.dp,
                            )
                        },
                        onClick = { showLedgerPicker = true },
                    )
                }
            }

            item(key = "diag_and_blackbox") {
                DiagnosticsAndBlackboxCard(
                    recentTasks = recentTasks,
                    crashes = crashes,
                    zoneId = zoneId,
                    privacyMask = prefs.privacyMaskEnabled,
                    onDryRunPreview = {
                        val shown = app.overlayController.showDryRunPreview(prefs.overlayCountdownSec.coerceAtLeast(0))
                        val overlayAllowed = statusSnapshot?.overlayAllowed ?: readOverlayPermissionAllowed(context)
                        val notifyEnabled = statusSnapshot?.notificationsEnabled ?: readNotificationPermissionEnabled(context)
                        showMessage(
                            dryRunPreviewFeedbackMessage(
                                overlayShown = shown,
                                overlayAllowed = overlayAllowed,
                                notificationsEnabled = notifyEnabled,
                                feedbackStyle = prefs.feedbackStyle,
                            ),
                        )
                    },
                    onExportDiagShare = {
                        val snap = statusSnapshot
                        runDurableForUi(
                            appScope = app.applicationScope,
                            uiScope = scope,
                            work = {
                                val bundle = RootCenterDiagActions.buildZeroPiiDiagnosticBundle(appContext, app, prefs, rootManager, snap)
                                    ?: error("数据层未就绪")
                                val file = app.dataLayer?.diagnosticExporter?.exportToFile(bundle) ?: error("导出器未就绪")
                                DiagnosticBundleExporter.shareUri(appContext, file)
                            },
                            onUiResult = { result ->
                                result.onSuccess { uri ->
                                    if (!RootCenterDiagActions.shareJsonFile(context, "分享脱敏诊断 JSON", uri)) {
                                        snackbar.showSnackbar("诊断文件已生成，但未找到分享应用")
                                    }
                                }.onFailure { snackbar.showSnackbar("导出失败：${it.message}") }
                            },
                        )
                    },
                    onExportDiagSave = {
                        launchSafPickerSafely(::showMessage) {
                            diagSaveLauncher.launch("qingjian-diag-${LocalDate.now()}.json")
                        }
                    },
                    onOpenCrashViewer = { showCrashDialog = true },
                )
            }
        }
        }
    }

    if (showLedgerPicker) {
        LedgerPickerDialog(
            ledgers = state.ledgers,
            selectedId = targetLedger?.id,
            onSelect = { ledger ->
                showLedgerPicker = false
                launchRootIo("set_capture_ledger") { prefsRepo.setAutoCaptureLedgerId(ledger.id) }
            },
            onDismiss = { showLedgerPicker = false },
        )
    }

    if (showCrashDialog) {
        CrashBlackboxDialog(
            crashes = crashes,
            zoneId = zoneId,
            onCopy = {
                val payload = buildCrashLogText(crashes, zoneId)
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("qingjian_crash_log", payload))
                scope.launch { snackbar.showSnackbar("已复制脱敏崩溃日志") }
            },
            onClear = {
                scope.launch {
                    withContext(Dispatchers.IO) { app.crashLogStore.clear() }
                    crashes = emptyList()
                    showCrashDialog = false
                    snackbar.showSnackbar("已清空崩溃黑匣子")
                }
            },
            onDismiss = { showCrashDialog = false },
        )
    }

    val previewBundle = debugState.lastCompletedSession
    if (showDebugPreviewDialog && previewBundle != null) {
        DebugSessionPreviewDialog(
            bundle = previewBundle,
            onCopy = {
                val text = ManualDebugRecorder.buildReadablePreview(previewBundle)
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("qingjian_debug_session", text))
                scope.launch { snackbar.showSnackbar("已复制本次调试日志") }
            },
            onDismiss = { showDebugPreviewDialog = false },
        )
    }
}
