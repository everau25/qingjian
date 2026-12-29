/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DataObject
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.ImportPreview
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.SectionHeaderRow
import com.evenau25.qingjian.ui.components.launchSafPickerSafely
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val BATCH_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

/**
 * Manual plaintext JSON backup/restore (preview-before-restore), UTF-8 BOM CSV export,
 * 4-format CSV & QingJian JSON bill import (auto-detecting QingJian / 微信 / 支付宝 / 钱迹),
 * and atomic single-tap batch undo history.
 */
@Composable
fun DataBackupImportScreen(
    app: QingJianApp,
    state: MainUiState,
    viewModel: LedgerViewModel,
    zoneId: ZoneId,
    onBack: () -> Unit,
) {
    val appContext = app.applicationContext
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val jade = LocalJadeColors.current
    val data = app.dataLayer

    val busy by DataBackupImportActions.gate.busy.collectAsState()
    var pendingRestore by remember { mutableStateOf<DecodedBackup?>(null) }
    var pendingImport by remember { mutableStateOf<ImportPreview?>(null) }
    var pendingCsvWarning by remember { mutableStateOf<PendingCsvExportWarning?>(null) }
    var confirmedCsvRisks by remember { mutableStateOf(ConfirmedCsvExportRisks.NONE) }
    var confirmUndoBatch by remember { mutableStateOf<ImportBatch?>(null) }

    fun showMessage(msg: String) {
        scope.launch { snackbar.showSnackbar(msg) }
    }

    val jsonExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null || data == null) return@rememberLauncherForActivityResult
        DataBackupImportActions.gate.runExclusive(
            appScope = app.applicationScope,
            uiScope = scope,
            work = { DataBackupImportActions.exportJsonBackup(appContext, data, uri) },
            onUiResult = { res ->
                snackbar.showSnackbar(res.getOrElse { "导出失败：${it.message}" })
            },
        )
    }

    val jsonRestoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        DataBackupImportActions.gate.runExclusive(
            appScope = app.applicationScope,
            uiScope = scope,
            work = { DataBackupImportActions.decodeJsonBackup(appContext, uri) },
            onUiResult = { res ->
                res.onSuccess { pendingRestore = it }
                    .onFailure { snackbar.showSnackbar("备份校验失败：${it.message}") }
            },
        )
    }

    val csvExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        val priorConfirmed = confirmedCsvRisks
        confirmedCsvRisks = ConfirmedCsvExportRisks.NONE
        if (uri == null || data == null) return@rememberLauncherForActivityResult
        DataBackupImportActions.gate.runExclusive(
            appScope = app.applicationScope,
            uiScope = scope,
            work = {
                DataBackupImportActions.prepareOrExportCsvBills(
                    appContext = appContext,
                    data = data,
                    uri = uri,
                    zoneId = zoneId,
                    confirmedRisks = priorConfirmed,
                )
            },
            onUiResult = { res ->
                res.onSuccess { outcome ->
                    when (outcome) {
                        is CsvExportAttemptResult.Exported -> snackbar.showSnackbar(outcome.message)
                        is CsvExportAttemptResult.NeedsConfirmation -> pendingCsvWarning = outcome.pending
                    }
                }.onFailure { err ->
                    snackbar.showSnackbar("导出失败：${err.message}")
                }
            },
        )
    }

    val csvImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || data == null) return@rememberLauncherForActivityResult
        DataBackupImportActions.gate.runExclusive(
            appScope = app.applicationScope,
            uiScope = scope,
            work = { DataBackupImportActions.previewImportFile(appContext, data, uri) },
            onUiResult = { res ->
                res.onSuccess { pendingImport = it }
                    .onFailure { snackbar.showSnackbar("解析失败：${it.message}") }
            },
        )
    }

    fun launchCsvExportPicker(confirmed: ConfirmedCsvExportRisks = ConfirmedCsvExportRisks.NONE) {
        confirmedCsvRisks = confirmed
        val launched = launchSafPickerSafely(::showMessage) {
            csvExportLauncher.launch("qingjian-bills-${LocalDate.now()}.csv")
        }
        if (!launched) {
            confirmedCsvRisks = ConfirmedCsvExportRisks.NONE
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { CleanTopBar(title = "备份与导入导出", onBack = onBack) },
        snackbarHost = { QingJianSnackbarHost(snackbar) },
    ) { innerPadding ->
        val jsonBadgeColors = resolveBadgeColors("#0F8A6C", isDark = jade.isDark)
        val csvBadgeColors = resolveBadgeColors("#2C8CE0", isDark = jade.isDark)
        ResponsiveContentBox(
            maxWidth = 640.dp,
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
                item(key = "json_backup") {
                    PaperCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                GlyphBadge(
                                    icon = Icons.Rounded.DataObject,
                                    tint = jsonBadgeColors.foreground,
                                    containerColor = jsonBadgeColors.container,
                                    containerBottomColor = jsonBadgeColors.containerBottom,
                                    borderColor = jsonBadgeColors.border,
                                    size = 36.dp,
                                )
                                Text("本地明文全量 JSON 备份", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "包含全部账本、账户、分类、渠道映射、预算、周期规则与交易记录；明文 JSON 零加密绑定，支持青笺记跨设备备份恢复。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = {
                                        launchSafPickerSafely(::showMessage) {
                                            jsonExportLauncher.launch("qingjian-backup-${LocalDate.now()}.json")
                                        }
                                    },
                                    enabled = !busy,
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) { Text("导出 JSON") }
                                OutlinedButton(
                                    onClick = {
                                        launchSafPickerSafely(::showMessage) {
                                            jsonRestoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                                        }
                                    },
                                    enabled = !busy,
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) { Text("预览并恢复") }
                            }
                        }
                    }
                }

                item(key = "csv_io") {
                    PaperCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                GlyphBadge(
                                    icon = Icons.Rounded.TableChart,
                                    tint = csvBadgeColors.foreground,
                                    containerColor = csvBadgeColors.container,
                                    containerBottomColor = csvBadgeColors.containerBottom,
                                    borderColor = csvBadgeColors.border,
                                    size = 36.dp,
                                )
                                Text("账单 CSV 导入 / 导出", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "自动识别青笺记、微信官方（XLSX / CSV）、支付宝官方、钱迹 V10 CSV 及青笺记 JSON；导入前预览条数与重复项，支持按批次一键原子撤销。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = {
                                        launchSafPickerSafely(::showMessage) {
                                            csvImportLauncher.launch(
                                                arrayOf(
                                                    "text/*",
                                                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                                    "application/json",
                                                    "*/*",
                                                ),
                                            )
                                        }
                                    },
                                    enabled = !busy,
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) { Text("导入账单") }
                                OutlinedButton(
                                    onClick = {
                                        val layer = data
                                        if (layer == null) {
                                            showMessage("数据库未就绪")
                                            return@OutlinedButton
                                        }
                                        DataBackupImportActions.gate.runExclusive(
                                            appScope = app.applicationScope,
                                            uiScope = scope,
                                            work = { DataBackupImportActions.assessCsvExport(layer, zoneId) },
                                            onUiResult = { res ->
                                                res.onSuccess { assessment ->
                                                    if (assessment.isRoundTripSafe) {
                                                        launchCsvExportPicker()
                                                    } else {
                                                        pendingCsvWarning = PendingCsvExportWarning.BeforePicker(assessment)
                                                    }
                                                }.onFailure { err ->
                                                    snackbar.showSnackbar("导出检查失败：${err.message}")
                                                }
                                            },
                                        )
                                    },
                                    enabled = !busy,
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) { Text("导出 CSV") }
                            }
                        }
                    }
                }

                item(key = "batches_header") {
                    SectionHeaderRow(
                        title = "导入批次记录",
                        trailingText = "${state.importBatches.size} 批",
                    )
                }

                if (state.importBatches.isEmpty()) {
                    item(key = "batches_empty") {
                        EmptyStateCard(
                            icon = Icons.Rounded.History,
                            illustrationRes = R.drawable.art_empty_ledger,
                            title = "暂无导入记录",
                            subtitle = "导入微信、支付宝、钱迹或青笺记账单后，会在此生成可原子撤销的批次记录。",
                        )
                    }
                } else {
                    items(state.importBatches, key = { it.id }) { batch ->
                        PaperCard {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(batch.fileName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                    val ts = LocalDateTime.ofInstant(Instant.ofEpochMilli(batch.createdAtMs), zoneId).format(BATCH_TIME_FMT)
                                    Text(
                                        text = "${DataBackupImportActions.formatBatchLabel(batch.format)} · $ts",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "导入 ${batch.importedCount} 笔 · 重复 ${batch.duplicateCount} · 跳过 ${batch.skippedCount} · 异常 ${batch.errorCount}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(onClick = { if (!busy) confirmUndoBatch = batch }, enabled = !busy) {
                                    Text("撤销", color = jade.statusError)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    DataBackupImportDialogs(
        busy = busy,
        pendingRestore = pendingRestore,
        pendingImport = pendingImport,
        pendingCsvOversized = pendingCsvWarning?.assessment,
        targetLedger = state.activeLedger ?: state.ledgers.firstOrNull(),
        onDismissRestore = { pendingRestore = null },
        onConfirmRestore = { decoded ->
            pendingRestore = null
            DataBackupImportActions.gate.runExclusive(
                appScope = app.applicationScope,
                uiScope = scope,
                work = {
                    DataBackupImportActions.restoreBackup(
                        data = data,
                        decoded = decoded,
                        restoreCoordinator = app.restoreCaptureCoordinator,
                        onClearFilters = viewModel::clearFilters,
                        onRefreshUi = viewModel::refresh,
                    )
                },
                onUiResult = { res ->
                    if (res.isFailure) {
                        viewModel.refresh()
                    }
                    snackbar.showSnackbar(res.getOrElse { "恢复失败：${it.message}" })
                },
            )
        },
        onDismissImport = { pendingImport = null },
        onConfirmImport = { preview, ledgerId ->
            pendingImport = null
            DataBackupImportActions.gate.runExclusive(
                appScope = app.applicationScope,
                uiScope = scope,
                work = { DataBackupImportActions.commitImport(data, preview, ledgerId) },
                onUiResult = { res ->
                    viewModel.refresh()
                    snackbar.showSnackbar(res.getOrElse { "导入失败：${it.message}" })
                },
            )
        },
        onDismissCsvOversized = {
            pendingCsvWarning = null
            confirmedCsvRisks = ConfirmedCsvExportRisks.NONE
        },
        onConfirmCsvOversized = {
            when (val pending = pendingCsvWarning) {
                is PendingCsvExportWarning.BeforePicker -> {
                    pendingCsvWarning = null
                    launchCsvExportPicker(ConfirmedCsvExportRisks.from(pending.assessment))
                }
                is PendingCsvExportWarning.BeforeWrite -> {
                    pendingCsvWarning = null
                    confirmedCsvRisks = ConfirmedCsvExportRisks.NONE
                    DataBackupImportActions.gate.runExclusive(
                        appScope = app.applicationScope,
                        uiScope = scope,
                        work = {
                            DataBackupImportActions.writeCsvSnapshot(
                                appContext = appContext,
                                uri = pending.uri,
                                rows = pending.rows,
                                zoneId = zoneId,
                            )
                        },
                        onUiResult = { res ->
                            snackbar.showSnackbar(res.getOrElse { "导出失败：${it.message}" })
                        },
                    )
                }
                null -> Unit
            }
        },
    )

    val appLocked = LocalAppLocked.current
    if (!appLocked) {
        confirmUndoBatch?.let { batch ->
            AlertDialog(
                onDismissRequest = { confirmUndoBatch = null },
                title = { Text("撤销导入批次？") },
                text = { Text("将原子删除「${batch.fileName}」导入的 ${batch.importedCount} 笔账单并精确回滚受影响账户余额。") },
                dismissButton = { TextButton(onClick = { confirmUndoBatch = null }) { Text("取消") } },
                confirmButton = {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            if (busy) return@TextButton
                            val id = batch.id
                            confirmUndoBatch = null
                            DataBackupImportActions.gate.runExclusive(
                                appScope = app.applicationScope,
                                uiScope = scope,
                                work = { DataBackupImportActions.undoBatch(data, id) },
                                onUiResult = { res ->
                                    viewModel.refresh()
                                    snackbar.showSnackbar(res.getOrElse { "撤销失败：${it.message}" })
                                },
                            )
                        },
                    ) { Text("确认撤销", color = jade.statusError) }
                },
            )
        }
    }
}
