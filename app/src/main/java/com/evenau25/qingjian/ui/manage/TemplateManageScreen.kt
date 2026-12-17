/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.TransactionTemplate
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch
import java.util.UUID

/** Quick-entry transaction templates CRUD screen. */
@Composable
fun TemplateManageScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var editing by remember { mutableStateOf<TransactionTemplate?>(null) }
    var creating by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CleanTopBar(
                title = "常用模板",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { creating = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新建模板")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.templates.isEmpty()) {
                item(key = "empty") {
                    PaperCard {
                        Text(
                            text = "暂无常用模板。点击右上角 + 创建模板，长按底部 + 按钮即可一键记账。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(JadeSpacing.lg),
                        )
                    }
                }
            } else {
                items(state.templates, key = { it.id }) { tpl ->
                    val catName = tpl.categoryId?.let { state.categoriesById[it]?.name }
                    val accName = tpl.accountId?.let { state.accountsById[it]?.name }
                    PaperCard {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            GlyphBadge(
                                icon = Icons.Rounded.BookmarkBorder,
                                tint = MaterialTheme.colorScheme.primary,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                size = 40.dp,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(tpl.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                Text(
                                    text = listOfNotNull(
                                        if (tpl.type == TransactionKind.INCOME) "收入" else "支出",
                                        catName,
                                        accName,
                                        tpl.amountCents?.let { BookkeepingMath.formatCents(it, true) },
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { editing = tpl }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "编辑模板")
                            }
                            IconButton(onClick = {
                                viewModel.deleteTemplate(tpl.id) { res ->
                                    scope.launch {
                                        snackbar.showSnackbar(res.fold(onSuccess = { "已删除模板" }, onFailure = { it.message ?: "删除失败" }))
                                    }
                                }
                            }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除模板", tint = LocalJadeColors.current.statusError)
                            }
                        }
                    }
                }
            }
        }
    }

    if (creating || editing != null) {
        TemplateEditDialog(
            initial = editing,
            ledgerId = state.activeLedger?.id ?: state.ledgers.firstOrNull()?.id ?: 0L,
            categories = state.categories,
            accounts = state.accounts,
            onConfirm = { saved ->
                creating = false
                editing = null
                viewModel.saveTemplate(saved) { res ->
                    scope.launch {
                        snackbar.showSnackbar(res.fold(onSuccess = { "模板已保存" }, onFailure = { it.message ?: "保存失败" }))
                    }
                }
            },
            onDismiss = { creating = false; editing = null },
        )
    }
}

@Composable
private fun TemplateEditDialog(
    initial: TransactionTemplate?,
    ledgerId: Long,
    categories: List<Category>,
    accounts: List<Account>,
    onConfirm: (TransactionTemplate) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var type by remember { mutableStateOf(initial?.type ?: TransactionKind.EXPENSE) }
    var amountText by remember { mutableStateOf(initial?.amountCents?.let { Money.display(it) }.orEmpty()) }
    var merchant by remember { mutableStateOf(initial?.merchant.orEmpty()) }
    var note by remember { mutableStateOf(initial?.note.orEmpty()) }
    var categoryId by remember { mutableStateOf(initial?.categoryId ?: categories.firstOrNull { it.direction == Direction.EXPENSE }?.id) }
    var accountId by remember { mutableStateOf(initial?.accountId ?: accounts.firstOrNull()?.id) }
    var error by remember { mutableStateOf<String?>(null) }

    val dir = if (type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
    val visibleCats = remember(categories, dir) { categories.filter { !it.isArchived && it.direction == dir }.take(6) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建常用模板" else "编辑模板") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it; error = null }, label = { Text("模板名称（如：早高峰地铁）") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = type == TransactionKind.EXPENSE, onClick = { type = TransactionKind.EXPENSE; categoryId = categories.firstOrNull { it.direction == Direction.EXPENSE }?.id }, label = { Text("支出") })
                    FilterChip(selected = type == TransactionKind.INCOME, onClick = { type = TransactionKind.INCOME; categoryId = categories.firstOrNull { it.direction == Direction.INCOME }?.id }, label = { Text("收入") })
                }
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it; error = null },
                    label = { Text("默认金额（可留空）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                OutlinedTextField(value = merchant, onValueChange = { merchant = it }, label = { Text("商户 / 标题（可选）") }, singleLine = true)
                OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("备注（可选）") }, singleLine = true)
                if (visibleCats.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        visibleCats.take(3).forEach { cat ->
                            FilterChip(selected = categoryId == cat.id, onClick = { categoryId = cat.id }, label = { Text(cat.name) })
                        }
                    }
                }
                if (accounts.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        accounts.take(3).forEach { acc ->
                            FilterChip(selected = accountId == acc.id, onClick = { accountId = acc.id }, label = { Text(acc.name) })
                        }
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = LocalJadeColors.current.statusError) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = {
                val clean = name.trim()
                val cents = if (amountText.isBlank()) null else Money.parseCents(amountText)
                when {
                    clean.isEmpty() -> error = "请输入模板名称"
                    amountText.isNotBlank() && (cents == null || cents <= 0L) -> error = "金额格式无效"
                    else -> onConfirm(
                        (initial ?: TransactionTemplate(id = 0L, uid = UUID.randomUUID().toString(), name = clean, ledgerId = ledgerId, type = type))
                            .copy(
                                name = clean,
                                ledgerId = ledgerId,
                                type = type,
                                amountCents = cents,
                                categoryId = categoryId,
                                accountId = accountId,
                                merchant = merchant.trim(),
                                note = note.trim(),
                            ),
                    )
                }
            }) { Text("保存") }
        },
    )
}
