/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.ConfirmDeleteDialog
import com.evenau25.qingjian.ui.components.DeleteConfirmSpec
import com.evenau25.qingjian.ui.components.LedgerCoverBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.SelectableLedgerCoverChoices
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch
import java.util.UUID

/** Multi-ledger creation, renaming, active-ledger switching, and deletion screen. */
@Composable
fun LedgerManageScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var editing by remember { mutableStateOf<Ledger?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Ledger?>(null) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CleanTopBar(
                title = "多账本管理",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { creating = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新建账本")
                    }
                },
            )
        },
        snackbarHost = { QingJianSnackbarHost(snackbar) },
    ) { innerPadding ->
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
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
            items(state.ledgers, key = { it.id }) { ledger ->
                val isCurrent = ledger.id == state.activeLedger?.id
                PaperCard(onClick = { viewModel.selectLedger(ledger.id) }) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        LedgerCoverBadge(
                            iconKey = ledger.iconKey,
                            name = ledger.name,
                            size = 42.dp,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(ledger.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                if (isCurrent) {
                                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                                        Text(
                                            text = "当前",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                if (ledger.isDefault) {
                                    Text("默认", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Text(
                                text = if (isCurrent) "点击可切换或编辑名称" else "点击切换到此账本",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = { editing = ledger }) {
                            Icon(Icons.Rounded.Edit, contentDescription = "重命名账本")
                        }
                        if (!ledger.isDefault && state.ledgers.size > 1) {
                            IconButton(onClick = { deleting = ledger }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除账本", tint = LocalJadeColors.current.statusError)
                            }
                        }
                    }
                }
            }
        }
        }
    }

    if (!LocalAppLocked.current && (creating || editing != null)) {
        val jade = LocalJadeColors.current
        var name by remember(editing, creating) { mutableStateOf(editing?.name.orEmpty()) }
        var selectedIconKey by remember(editing, creating) {
            mutableStateOf(editing?.iconKey?.ifBlank { "ledger_default" } ?: "ledger_default")
        }
        var error by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { creating = false; editing = null },
            title = { Text(if (editing == null) "新建账本" else "编辑账本") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it; error = null },
                        label = { Text("账本名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("账本封面", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SelectableLedgerCoverChoices.forEach { (key, label) ->
                            val selected = selectedIconKey == key
                            val tileShape = RoundedCornerShape(14.dp)
                            Column(
                                modifier = Modifier
                                    .clip(tileShape)
                                    .background(
                                        if (selected) {
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerLow
                                        },
                                    )
                                    .border(
                                        width = if (selected) 1.5.dp else 0.5.dp,
                                        color = if (selected) MaterialTheme.colorScheme.primary else jade.hairline,
                                        shape = tileShape,
                                    )
                                    .clickable { selectedIconKey = key }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                LedgerCoverBadge(iconKey = key, name = label, size = 38.dp)
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = jade.statusError) }
                }
            },
            dismissButton = { TextButton(onClick = { creating = false; editing = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    val clean = name.trim()
                    if (clean.isEmpty()) {
                        error = "请输入账本名称"
                    } else {
                        val target = editing?.copy(name = clean, iconKey = selectedIconKey) ?: Ledger(
                            id = 0L,
                            uid = UUID.randomUUID().toString(),
                            name = clean,
                            iconKey = selectedIconKey,
                            sortOrder = state.ledgers.size,
                            createdAtMs = System.currentTimeMillis(),
                        )
                        creating = false
                        editing = null
                        viewModel.saveLedger(target) { res ->
                            scope.launch {
                                snackbar.showSnackbar(res.fold(onSuccess = { "账本已保存" }, onFailure = { it.message ?: "保存失败" }))
                            }
                        }
                    }
                }) { Text("保存") }
            },
        )
    }

    deleting?.let { target ->
        ConfirmDeleteDialog(
            spec = ledgerDeleteConfirmSpec(target.name),
            onDismiss = { deleting = null },
            onConfirm = {
                val targetLedger = target
                deleting = null
                viewModel.deleteLedger(targetLedger.id) { res ->
                    scope.launch {
                        snackbar.showSnackbar(
                            res.fold(
                                onSuccess = { "已删除账本「${targetLedger.name}」" },
                                onFailure = { it.message ?: "删除失败" },
                            ),
                        )
                    }
                }
            },
        )
    }
}

internal fun ledgerDeleteConfirmSpec(ledgerName: String): DeleteConfirmSpec = DeleteConfirmSpec(
    title = "删除账本",
    message = "确定删除账本「$ledgerName」吗？删除后无法恢复；若账本下仍有账单或规则需先清空后再删除。",
)
