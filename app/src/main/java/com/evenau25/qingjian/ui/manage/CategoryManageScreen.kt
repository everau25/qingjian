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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.ConfirmDeleteDialog
import com.evenau25.qingjian.ui.components.DeleteConfirmSpec
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.SelectableAccentColors
import com.evenau25.qingjian.ui.components.SelectableCategoryIconChoices
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.parseColorHex
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch
import java.util.UUID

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
    var deleting by remember { mutableStateOf<Category?>(null) }
    var showArchived by rememberSaveable { mutableStateOf(false) }

    val items = remember(state.categories, direction) {
        state.categories.filter { !it.isArchived && it.direction == direction }.sortedBy { it.sortOrder }
    }
    val archivedItems = remember(state.allCategories, direction) {
        state.allCategories.filter { it.isArchived && it.direction == direction }.sortedBy { it.sortOrder }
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
                val isIncome = cat.direction == Direction.INCOME
                val jade = LocalJadeColors.current
                val badgeColors = resolveBadgeColors(
                    rawHex = cat.colorHex,
                    iconKey = cat.iconKey,
                    isIncome = isIncome,
                    isDark = jade.isDark,
                    fallback = MaterialTheme.colorScheme.primary,
                )
                PaperCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GlyphBadge(
                            icon = iconForKey(cat.iconKey),
                            tint = badgeColors.foreground,
                            containerColor = badgeColors.container,
                            containerBottomColor = badgeColors.containerBottom,
                            borderColor = badgeColors.border,
                            artworkRes = resolveCategoryArtworkRes(cat.iconKey, isIncome = isIncome),
                            size = 42.dp,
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
                            IconButton(onClick = { deleting = cat }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除分类", tint = LocalJadeColors.current.statusError)
                            }
                        }
                    }
                }
            }

            if (archivedItems.isNotEmpty()) {
                item(key = "archived_cat_header_${direction.name}") {
                    PaperHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showArchived = !showArchived }
                            .padding(horizontal = JadeSpacing.xs, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "已归档分类（${archivedItems.size}）",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = if (showArchived) "点击右侧可恢复启用" else "点击展开查看或恢复（历史账单保留）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                            )
                        }
                        Icon(
                            imageVector = if (showArchived) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = if (showArchived) "收起已归档分类" else "展开已归档分类",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                if (showArchived) {
                    items(archivedItems, key = { "archived_${it.id}" }) { cat ->
                        val isIncome = cat.direction == Direction.INCOME
                        val jade = LocalJadeColors.current
                        val badgeColors = resolveBadgeColors(
                            rawHex = cat.colorHex,
                            iconKey = cat.iconKey,
                            isIncome = isIncome,
                            isDark = jade.isDark,
                            fallback = MaterialTheme.colorScheme.primary,
                        )
                        PaperCard {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = JadeSpacing.lg, end = JadeSpacing.sm, top = JadeSpacing.sm, bottom = JadeSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                GlyphBadge(
                                    icon = iconForKey(cat.iconKey),
                                    tint = badgeColors.foreground.copy(alpha = 0.65f),
                                    containerColor = badgeColors.container.copy(alpha = 0.65f),
                                    artworkRes = resolveCategoryArtworkRes(cat.iconKey, isIncome = isIncome),
                                    size = 38.dp,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = cat.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.82f),
                                    )
                                    Text(
                                        text = "已归档 · 历史账单保留",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(onClick = {
                                    viewModel.restoreCategory(cat.id) { res ->
                                        scope.launch {
                                            snackbar.showSnackbar(
                                                res.fold(
                                                    onSuccess = { "已恢复分类「${cat.name}」" },
                                                    onFailure = { it.message ?: "恢复失败" },
                                                ),
                                            )
                                        }
                                    }
                                }) {
                                    Text("恢复")
                                }
                            }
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

    deleting?.let { target ->
        ConfirmDeleteDialog(
            spec = categoryDeleteConfirmSpec(target.name),
            onDismiss = { deleting = null },
            onConfirm = {
                val targetCat = target
                deleting = null
                viewModel.deleteCategory(targetCat.id) { res ->
                    scope.launch {
                        snackbar.showSnackbar(
                            res.fold(
                                onSuccess = { deleted -> formatCategoryDeleteSnackbar(targetCat.name, deleted) },
                                onFailure = { it.message ?: "删除失败" },
                            ),
                        )
                    }
                }
            },
        )
    }
}

internal fun categoryDeleteConfirmSpec(categoryName: String): DeleteConfirmSpec = DeleteConfirmSpec(
    title = "删除或归档「$categoryName」",
    message = "若该分类无关联账单将直接删除；若已有历史流水将自动归档，历史账单不受影响且可在下方恢复。",
    confirmLabel = "确定",
)

internal fun formatCategoryDeleteSnackbar(categoryName: String, deleted: Boolean): String =
    if (deleted) {
        "已删除分类「$categoryName」"
    } else {
        "已有历史流水，已归档分类「$categoryName」（可在下方恢复）"
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryEditDialog(
    initial: Category?,
    direction: Direction,
    onConfirm: (name: String, iconKey: String, colorHex: String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    val jade = LocalJadeColors.current
    val isIncome = direction == Direction.INCOME
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var iconKey by remember { mutableStateOf(initial?.iconKey ?: "category_other") }
    var colorHex by remember { mutableStateOf(initial?.colorHex ?: SelectableAccentColors.first()) }
    var error by remember { mutableStateOf<String?>(null) }

    val previewColors = resolveBadgeColors(
        rawHex = colorHex,
        iconKey = iconKey,
        isIncome = isIncome,
        isDark = jade.isDark,
        fallback = MaterialTheme.colorScheme.primary,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建${if (isIncome) "收入" else "支出"}分类" else "编辑分类") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GlyphBadge(
                            icon = iconForKey(iconKey),
                            tint = previewColors.foreground,
                            containerColor = previewColors.container,
                            containerBottomColor = previewColors.containerBottom,
                            borderColor = previewColors.border,
                            artworkRes = resolveCategoryArtworkRes(iconKey, isIncome = isIncome),
                            size = 46.dp,
                        )
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it; error = null },
                            label = { Text("分类名称") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text("插画图标", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SelectableCategoryIconChoices.forEach { (key, label) ->
                            val selected = iconKey == key
                            val tileColors = resolveBadgeColors(
                                rawHex = colorHex,
                                iconKey = key,
                                isIncome = isIncome,
                                isDark = jade.isDark,
                                fallback = MaterialTheme.colorScheme.primary,
                            )
                            val tileShape = RoundedCornerShape(14.dp)
                            Column(
                                modifier = Modifier
                                    .clip(tileShape)
                                    .background(
                                        if (selected) tileColors.container else MaterialTheme.colorScheme.surfaceContainerLow,
                                    )
                                    .border(
                                        width = if (selected) 1.5.dp else 0.5.dp,
                                        color = if (selected) tileColors.foreground else jade.hairline,
                                        shape = tileShape,
                                    )
                                    .clickable { iconKey = key }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                GlyphBadge(
                                    icon = iconForKey(key),
                                    tint = tileColors.foreground,
                                    containerColor = tileColors.container,
                                    containerBottomColor = tileColors.containerBottom,
                                    borderColor = tileColors.border,
                                    artworkRes = resolveCategoryArtworkRes(key, isIncome = isIncome),
                                    size = 36.dp,
                                )
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) tileColors.foreground else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    PaperHairlineDivider()
                    Text("主题色", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SelectableAccentColors.forEach { hex ->
                            val swatch = parseColorHex(hex)
                            val selected = colorHex.equals(hex, ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(swatch)
                                    .clickable { colorHex = hex },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (selected) {
                                    Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = jade.statusError) }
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
