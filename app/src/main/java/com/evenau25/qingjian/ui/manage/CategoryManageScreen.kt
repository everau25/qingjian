/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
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
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.parseColorHex
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch
import java.util.UUID

private val CATEGORY_ICON_CHOICES = listOf(
    "category_dining" to "餐饮",
    "category_transport" to "交通",
    "category_shopping" to "购物",
    "category_household" to "日用",
    "category_medical" to "医疗",
    "category_housing" to "居住",
    "category_telecom" to "通讯",
    "category_leisure" to "娱乐",
    "category_education" to "学习",
    "category_salary" to "薪资",
    "category_invest" to "理财",
    "category_other" to "其他",
)

private val COLOR_CHOICES = listOf("#1A7F72", "#D97742", "#2F7FA3", "#C95B6B", "#168557", "#8E63B5", "#4C6EF5", "#C28B37")

/** Expense/Income category CRUD screen backed by [LedgerViewModel]. */
@Composable
fun CategoryManageScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var direction by remember { mutableStateOf(Direction.EXPENSE) }
    var editing by remember { mutableStateOf<Category?>(null) }
    var creating by remember { mutableStateOf(false) }

    val items = remember(state.categories, direction) {
        state.categories.filter { !it.isArchived && it.direction == direction }.sortedBy { it.sortOrder }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CleanTopBar(
                title = "分类管理",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { creating = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新增分类")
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
            item(key = "dir_tabs") {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        selected = direction == Direction.EXPENSE,
                        onClick = { direction = Direction.EXPENSE },
                        label = { Text("支出分类") },
                    )
                    FilterChip(
                        selected = direction == Direction.INCOME,
                        onClick = { direction = Direction.INCOME },
                        label = { Text("收入分类") },
                    )
                }
            }

            items(items, key = { it.id }) { cat ->
                val tint = parseColorHex(cat.colorHex)
                PaperCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GlyphBadge(
                            icon = iconForKey(cat.iconKey),
                            tint = tint,
                            containerColor = tint.copy(alpha = 0.14f),
                            size = 40.dp,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(cat.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            if (cat.isSystem) {
                                Text("系统兜底分类", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (!cat.isSystem) {
                            IconButton(onClick = { editing = cat }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "编辑分类")
                            }
                            IconButton(onClick = {
                                viewModel.deleteCategory(cat.id) { res ->
                                    scope.launch {
                                        snackbar.showSnackbar(
                                            res.fold(
                                                onSuccess = { "已删除分类「${cat.name}」" },
                                                onFailure = { it.message ?: "删除失败" },
                                            ),
                                        )
                                    }
                                }
                            }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除分类", tint = LocalJadeColors.current.statusError)
                            }
                        }
                    }
                }
            }
        }
    }

    if (creating || editing != null) {
        CategoryEditDialog(
            initial = editing,
            direction = direction,
            onConfirm = { name, iconKey, colorHex ->
                val target = editing?.copy(name = name, iconKey = iconKey, colorHex = colorHex) ?: Category(
                    id = 0L,
                    uid = UUID.randomUUID().toString(),
                    name = name,
                    direction = direction,
                    iconKey = iconKey,
                    colorHex = colorHex,
                    sortOrder = items.size,
                )
                creating = false
                editing = null
                viewModel.saveCategory(target) { res ->
                    scope.launch {
                        snackbar.showSnackbar(res.fold(onSuccess = { "分类已保存" }, onFailure = { it.message ?: "保存失败" }))
                    }
                }
            },
            onDismiss = { creating = false; editing = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryEditDialog(
    initial: Category?,
    direction: Direction,
    onConfirm: (name: String, iconKey: String, colorHex: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var iconKey by remember { mutableStateOf(initial?.iconKey ?: "category_other") }
    var colorHex by remember { mutableStateOf(initial?.colorHex ?: COLOR_CHOICES.first()) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建${if (direction == Direction.INCOME) "收入" else "支出"}分类" else "编辑分类") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    label = { Text("分类名称") },
                    singleLine = true,
                )
                Text("图标", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CATEGORY_ICON_CHOICES.forEach { (key, label) ->
                        FilterChip(selected = iconKey == key, onClick = { iconKey = key }, label = { Text(label) })
                    }
                }
                Text("主题色", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    COLOR_CHOICES.forEach { hex ->
                        FilterChip(
                            selected = colorHex.equals(hex, ignoreCase = true),
                            onClick = { colorHex = hex },
                            label = { Text("●", color = parseColorHex(hex)) },
                        )
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = LocalJadeColors.current.statusError) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = {
                val clean = name.trim()
                if (clean.isEmpty()) error = "请输入分类名称" else onConfirm(clean, iconKey, colorHex)
            }) { Text("保存") }
        },
    )
}
