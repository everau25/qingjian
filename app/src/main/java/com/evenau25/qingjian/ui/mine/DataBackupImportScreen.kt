/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.BuildConfig
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.ImportPreview
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val BATCH_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

/**
 * Manual plaintext JSON backup/restore (preview-before-restore), UTF-8 BOM CSV export,
 * 5-format CSV/legacy-JSON bill import (auto-detecting QingJian / 旧逸谱 / 微信 / 支付宝 / 钱迹),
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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val jade = LocalJadeColors.current
    val data = app.dataLayer

    var busy by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<DecodedBackup?>(null) }
    var pendingImport by remember { mutableStateOf<ImportPreview?>(null) }
    var confirmUndoBatch by remember { mutableStateOf<ImportBatch?>(null) }

    val jsonExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null || data == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val msg = withContext(Dispatchers.IO) {
                runCatching {
                    val switches = PaymentApps.entries.associate { it.packageName to (it.packageName in state.prefs.enabledPaymentApps) }
                    val json = data.backupRestoreUseCase.exportJson(BuildConfig.VERSION_NAME, switches)
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("无法写入所选文件")
                    "已导出明文全量 JSON 备份"
                }.getOrElse { "导出失败：${it.message}" }
            }
            busy = false
            snackbar.showSnackbar(msg)
        }
    }

    val jsonRestoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { PlainBackupCodec.decodeStream(it) }
                        ?: error("无法读取备份文件")
                }
            }
            busy = false
            result.onSuccess { pendingRestore = it }
                .onFailure { snackbar.showSnackbar("备份校验失败：${it.message}") }
        }
    }

    val csvExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        if (uri == null || data == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val msg = withContext(Dispatchers.IO) {
                runCatching {
                    val ledgersById = data.ledgerRepository.getAll().associateBy { it.id }
                    val accountsById = data.accountRepository.getAll(includeArchived = true).associateBy { it.id }
                    val catsById = data.categoryRepository.getAll(includeArchived = true).associateBy { it.id }
                    val txs = data.transactionRepository.getAll()
                    val rows = txs.map { tx ->
                        CsvExportRow(
                            uid = tx.uid,
                            occurredAtMs = tx.occurredAtMs,
                            kind = tx.type,
                            amountCents = tx.amountCents,
                            category = tx.categoryId?.let { catsById[it]?.name } ?: "其他",
                            accountName = tx.accountId?.let { accountsById[it]?.name }.orEmpty(),
                            toAccountName = tx.toAccountId?.let { accountsById[it]?.name }.orEmpty(),
                            merchant = tx.merchant,
                            note = tx.note,
                            source = tx.source.toCoreSource(),
                            origin = tx.origin,
                            transactionId = tx.externalTxId,
                            recordedAtMs = tx.createdAtMs,
                            timeExplicit = tx.timeExplicit,
                            ledgerName = ledgersById[tx.ledgerId]?.name ?: "日常账本",
                        )
                    }
                    val count = context.contentResolver.openOutputStream(uri)?.use { out ->
                        CsvExporter.export(rows, out, zoneId)
                    } ?: error("无法写入 CSV 文件")
                    "已导出 $count 笔账单（UTF-8 BOM CSV）"
                }.getOrElse { "导出失败：${it.message}" }
            }
            busy = false
            snackbar.showSnackbar(msg)
        }
    }

    val csvImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || data == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = readUriBounded(context, uri, PlainBackupCodec.MAX_BYTES)
                    val fileName = queryDisplayName(context, uri) ?: "import.csv"
                    data.importBillsUseCase.preview(bytes, fileName)
                }
            }
            busy = false
            result.onSuccess { pendingImport = it }
                .onFailure { snackbar.showSnackbar("解析失败：${it.message}") }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { CleanTopBar(title = "备份与导入导出", onBack = onBack) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            item(key = "json_backup") {
                PaperCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                        Text("本地明文全量 JSON 备份", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "包含全部账本、账户、分类、渠道映射、模板、预算、周期规则与交易记录；明文 JSON 零加密绑定，支持青笺记与旧逸谱记账备份恢复。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { jsonExportLauncher.launch("qingjian-backup-${LocalDate.now()}.json") },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            ) { Text("导出 JSON") }
                            OutlinedButton(
                                onClick = { jsonRestoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            ) { Text("预览并恢复") }
                        }
                    }
                }
            }

            item(key = "csv_io") {
                PaperCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                        Text("账单 CSV 导入 / 导出", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "自动识别青笺记、旧逸谱记账、微信官方、支付宝官方、钱迹 V10 CSV 及旧逸谱 JSON；导入前预览条数与重复项，支持按批次一键原子撤销。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { csvImportLauncher.launch(arrayOf("text/*", "application/json", "*/*")) },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            ) { Text("导入账单") }
                            OutlinedButton(
                                onClick = { csvExportLauncher.launch("qingjian-bills-${LocalDate.now()}.csv") },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            ) { Text("导出 CSV") }
                        }
                    }
                }
            }

            item(key = "batches_header") {
                Text(
                    text = "导入批次记录（${state.importBatches.size}）",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }

            if (state.importBatches.isEmpty()) {
                item(key = "batches_empty") {
                    PaperCard {
                        Text(
                            text = "暂无导入记录。导入账单后会在此生成可原子撤销的批次记录。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(JadeSpacing.lg),
                        )
                    }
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
                                    text = "${formatBatchLabel(batch.format)} · $ts",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = "导入 ${batch.importedCount} 笔 · 重复 ${batch.duplicateCount} · 跳过 ${batch.skippedCount} · 异常 ${batch.errorCount}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { confirmUndoBatch = batch }, enabled = !busy) {
                                Text("撤销", color = jade.statusError)
                            }
                        }
                    }
                }
            }
        }
    }

    pendingRestore?.let { decoded ->
        val snap = decoded.snapshot
        val sourceName = if (decoded is DecodedBackup.LegacyYipu) "旧逸谱记账备份" else "青笺记全量备份"
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("确认恢复 $sourceName") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("将原子替换当前本地数据，校验已通过：", style = MaterialTheme.typography.bodyMedium)
                    Text("账本 ${snap.ledgers.size} · 账户 ${snap.accounts.size} · 分类 ${snap.categories.size}", style = MaterialTheme.typography.bodySmall)
                    Text("交易 ${snap.transactions.size} 笔 · 模板 ${snap.templates.size} · 预算 ${snap.budgets.size} · 周期 ${snap.recurringRules.size}", style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), thickness = 0.5.dp, color = jade.hairline)
                    Text("建议先导出一份当前 JSON 备份再覆盖。", style = MaterialTheme.typography.bodySmall, color = jade.statusWarn)
                }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    val target = decoded
                    pendingRestore = null
                    scope.launch {
                        busy = true
                        val msg = withContext(Dispatchers.IO) {
                            runCatching {
                                val summary = data?.backupRestoreUseCase?.restoreSnapshot(
                                    snapshot = target.snapshot,
                                    isLegacyYipu = target is DecodedBackup.LegacyYipu,
                                ) ?: error("数据库未就绪")
                                data.rescheduleAllAlarms()
                                "恢复完成：${summary.transactionCount} 笔账单、${summary.accountCount} 个账户"
                            }.getOrElse { "恢复失败：${it.message}" }
                        }
                        busy = false
                        viewModel.refresh()
                        snackbar.showSnackbar(msg)
                    }
                }) { Text("确认恢复") }
            },
        )
    }

    pendingImport?.let { preview ->
        val targetLedger = state.activeLedger ?: state.ledgers.firstOrNull()
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            title = { Text("确认导入 · ${formatBatchLabel(preview.format)}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("文件：${preview.fileName}", style = MaterialTheme.typography.bodyMedium)
                    Text("目标账本：${targetLedger?.name ?: "日常账本"}", style = MaterialTheme.typography.bodySmall)
                    Text("总行数 ${preview.totalRows} · 可导入新账单 ${preview.newRowCount} 笔 · 重复跳过 ${preview.duplicateCount} 笔", style = MaterialTheme.typography.bodySmall)
                    if (preview.errorCount > 0) {
                        Text("异常行 ${preview.errorCount} 条：${preview.errorMessages.take(3).joinToString("；")}", style = MaterialTheme.typography.bodySmall, color = jade.statusWarn)
                    }
                }
            },
            dismissButton = { TextButton(onClick = { pendingImport = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = preview.newRowCount > 0 && targetLedger != null,
                    onClick = {
                        val p = preview
                        val ledgerId = targetLedger?.id ?: return@TextButton
                        pendingImport = null
                        scope.launch {
                            busy = true
                            val msg = withContext(Dispatchers.IO) {
                                runCatching {
                                    val res = data?.importBillsUseCase?.commit(p, ledgerId, skipDuplicates = true)
                                        ?: error("数据库未就绪")
                                    "已导入 ${res.batch.importedCount} 笔账单（重复跳过 ${res.batch.duplicateCount}）"
                                }.getOrElse { "导入失败：${it.message}" }
                            }
                            busy = false
                            viewModel.refresh()
                            snackbar.showSnackbar(msg)
                        }
                    },
                ) { Text("导入 ${preview.newRowCount} 笔") }
            },
        )
    }

    confirmUndoBatch?.let { batch ->
        AlertDialog(
            onDismissRequest = { confirmUndoBatch = null },
            title = { Text("撤销导入批次？") },
            text = { Text("将原子删除「${batch.fileName}」导入的 ${batch.importedCount} 笔账单并精确回滚受影响账户余额。") },
            dismissButton = { TextButton(onClick = { confirmUndoBatch = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    val id = batch.id
                    confirmUndoBatch = null
                    viewModel.undoImportBatch(id) { result ->
                        scope.launch {
                            snackbar.showSnackbar(
                                result.fold(
                                    onSuccess = { "已撤销该批次，删除 ${it.deletedTransactionCount} 笔账单" },
                                    onFailure = { "撤销失败：${it.message}" },
                                ),
                            )
                        }
                    }
                }) { Text("确认撤销", color = jade.statusError) }
            },
        )
    }
}

private fun formatBatchLabel(format: ImportBatchFormat): String = when (format) {
    ImportBatchFormat.QINGJIAN_CSV -> "青笺记 CSV"
    ImportBatchFormat.YIPU_CSV -> "旧逸谱记账 CSV"
    ImportBatchFormat.YIPU_BACKUP_JSON -> "旧逸谱 JSON"
    ImportBatchFormat.WECHAT_CSV -> "微信账单 CSV"
    ImportBatchFormat.ALIPAY_CSV -> "支付宝账单 CSV"
    ImportBatchFormat.QIANJI_CSV -> "钱迹 CSV"
    ImportBatchFormat.QINGJIAN_BACKUP_JSON -> "青笺记 JSON"
}

private fun readUriBounded(context: Context, uri: Uri, maxBytes: Int): ByteArray {
    val input = context.contentResolver.openInputStream(uri) ?: error("无法打开所选文件")
    return input.use { stream ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            require(out.size() + n <= maxBytes) { "文件超过 32 MB 限制" }
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()
