/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.CsvExportAssessment
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.domain.model.ImportPreview
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/**
 * Confirmation modals for [DataBackupImportScreen] (JSON full restore preview, bill import preview,
 * and oversized single-file CSV external-only export warning), strictly gated on [LocalAppLocked].
 */
@Composable
internal fun DataBackupImportDialogs(
    busy: Boolean,
    pendingRestore: DecodedBackup?,
    pendingImport: ImportPreview?,
    pendingCsvOversized: CsvExportAssessment?,
    targetLedger: Ledger?,
    onDismissRestore: () -> Unit,
    onConfirmRestore: (DecodedBackup) -> Unit,
    onDismissImport: () -> Unit,
    onConfirmImport: (ImportPreview, Long) -> Unit,
    onDismissCsvOversized: () -> Unit,
    onConfirmCsvOversized: () -> Unit,
) {
    val appLocked = LocalAppLocked.current
    if (appLocked) return
    val jade = LocalJadeColors.current

    pendingRestore?.let { decoded ->
        val snap = decoded.snapshot
        AlertDialog(
            onDismissRequest = onDismissRestore,
            title = { Text("确认恢复青笺记全量备份") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("将原子替换当前本地数据，校验已通过：", style = MaterialTheme.typography.bodyMedium)
                    Text("账本 ${snap.ledgers.size} · 账户 ${snap.accounts.size} · 分类 ${snap.categories.size}", style = MaterialTheme.typography.bodySmall)
                    Text("交易 ${snap.transactions.size} 笔 · 预算 ${snap.budgets.size} · 周期 ${snap.recurringRules.size}", style = MaterialTheme.typography.bodySmall)
                    PaperHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text("建议先导出一份当前 JSON 备份再覆盖。", style = MaterialTheme.typography.bodySmall, color = jade.statusWarn)
                }
            },
            dismissButton = { TextButton(onClick = onDismissRestore) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (!busy) onConfirmRestore(decoded)
                    },
                ) { Text("确认恢复") }
            },
        )
    }

    pendingImport?.let { preview ->
        AlertDialog(
            onDismissRequest = onDismissImport,
            title = { Text("确认导入 · ${DataBackupImportActions.formatBatchLabel(preview.format)}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("文件：${preview.fileName}", style = MaterialTheme.typography.bodyMedium)
                    Text("目标账本：${targetLedger?.name ?: "日常账本"}", style = MaterialTheme.typography.bodySmall)
                    Text("总行数 ${preview.totalRows} · 可导入新账单 ${preview.newRowCount} 笔 · 重复跳过 ${preview.duplicateCount} 笔", style = MaterialTheme.typography.bodySmall)
                    if (preview.errorCount > 0) {
                        Text(
                            text = "异常行 ${preview.errorCount} 条：${preview.errorMessages.take(3).joinToString("；")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = jade.statusWarn,
                        )
                    }
                }
            },
            dismissButton = { TextButton(onClick = onDismissImport) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !busy && preview.newRowCount > 0 && targetLedger != null,
                    onClick = {
                        val ledgerId = targetLedger?.id ?: return@TextButton
                        if (!busy) onConfirmImport(preview, ledgerId)
                    },
                ) { Text("导入 ${preview.newRowCount} 笔") }
            },
        )
    }

    pendingCsvOversized?.let { assessment ->
        AlertDialog(
            onDismissRequest = onDismissCsvOversized,
            title = { Text(DataBackupImportActions.formatCsvWarningTitle(assessment)) },
            text = {
                Text(
                    text = DataBackupImportActions.formatOversizedCsvWarningText(assessment),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            dismissButton = { TextButton(onClick = onDismissCsvOversized) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (!busy) onConfirmCsvOversized()
                    },
                ) { Text(DataBackupImportActions.formatCsvWarningConfirmLabel(assessment), color = jade.statusWarn) }
            },
        )
    }
}
