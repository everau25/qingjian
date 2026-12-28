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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.ui.components.AccountMiniIcon
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.ConfirmDeleteDialog
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch

/**
 * Minimal management screen for 100% offline merchant-to-category/account learning & keyword rules.
 */
@Composable
fun MerchantRuleManageScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
) {
    val rules by remember(viewModel) { viewModel.observeMerchantRules() }.collectAsState(initial = emptyList())
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var editingRule by remember { mutableStateOf<MerchantRule?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var deletingRule by remember { mutableStateOf<MerchantRule?>(null) }
    var dialogError by remember { mutableStateOf<String?>(null) }
    var dialogSaving by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { CleanTopBar(title = "商户分类规则", onBack = onBack) },
        snackbarHost = { QingJianSnackbarHost(snackbar) },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    dialogError = null
                    showCreateDialog = true
                },
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "新增商户规则")
            }
        },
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
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
            ) {
            item(key = "intro") {
                PaperCard {
                    Text(
                        text = "修改悬浮卡或账单的分类时会自动静默学习商户偏好（100% 本地离线）；也可手动新增「包含关键字」规则优先匹配。4 位银行卡尾号优先级始终高于商户账户。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(JadeSpacing.lg),
                    )
                }
            }

            if (rules.isEmpty()) {
                item(key = "empty") {
                    EmptyStateCard(
                        icon = Icons.AutoMirrored.Rounded.Rule,
                        illustrationRes = R.drawable.art_empty_ledger,
                        title = "暂无商户学习规则",
                        subtitle = "在自动记账悬浮卡或明细编辑页改过分类后会自动出现在这里，也可点击右下角 + 手动添加关键字规则。",
                        primaryActionLabel = "新增商户规则",
                        onPrimaryAction = {
                            dialogError = null
                            showCreateDialog = true
                        },
                    )
                }
            } else {
                items(rules, key = { it.id }) { rule ->
                    val jade = LocalJadeColors.current
                    val cat = rule.categoryId?.let { state.categoriesById[it] }
                    val account = rule.accountId?.let { state.accountsById[it] }
                    val isIncome = rule.direction == Direction.INCOME
                    val dirLabel = if (isIncome) "收入" else "支出"
                    val modeLabel = if (rule.matchMode == MerchantMatchMode.CONTAINS_KEYWORD) "含关键字" else "精确商户"
                    val sourceTag = if (rule.isAutoLearned) "自动学习 · 命中${rule.hitCount}次" else "手动规则"
                    val badgeColors = resolveBadgeColors(
                        rawHex = cat?.colorHex,
                        iconKey = cat?.iconKey ?: "category_other",
                        isIncome = isIncome,
                        isDark = jade.isDark,
                        fallback = MaterialTheme.colorScheme.primary,
                    )

                    PaperCard(
                        onClick = {
                            dialogError = null
                            editingRule = rule
                        },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            GlyphBadge(
                                icon = if (cat != null) iconForKey(cat.iconKey) else Icons.AutoMirrored.Rounded.Rule,
                                tint = badgeColors.foreground,
                                containerColor = badgeColors.container,
                                containerBottomColor = badgeColors.containerBottom,
                                borderColor = badgeColors.border,
                                artworkRes = cat?.let { resolveCategoryArtworkRes(it.iconKey, isIncome = isIncome) },
                                size = 40.dp,
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = rule.pattern,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Surface(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = CircleShape,
                                    ) {
                                        Text(
                                            text = "$dirLabel · $modeLabel",
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    if (cat != null) {
                                        Text(
                                            text = "分类：${formatMerchantRuleCategoryLabel(cat)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (cat.isArchived) jade.statusWarn else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (cat != null && account != null) {
                                        Text("·", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (account != null) {
                                        AccountMiniIcon(account = account, size = 14.dp)
                                        Text(
                                            text = formatMerchantRuleAccountLabel(account),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (account.isArchived) jade.statusWarn else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (cat == null && account == null) {
                                        Text("未绑定目标", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                formatMerchantRuleArchivedHint(cat, account)?.let { archivedHint ->
                                    Text(
                                        text = archivedHint,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = jade.statusWarn,
                                    )
                                }
                                Text(
                                    text = sourceTag,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { deletingRule = rule }) {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = "删除规则",
                                    tint = jade.statusError,
                                )
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(72.dp)) }
        }
        }
    }

    if (showCreateDialog || editingRule != null) {
        val current = editingRule
        MerchantRuleEditDialog(
            initial = current,
            allCategories = state.allCategories,
            allAccounts = state.allAccounts,
            errorMessage = dialogError,
            saving = dialogSaving,
            onClearError = { dialogError = null },
            onDismiss = {
                if (!dialogSaving) {
                    dialogError = null
                    showCreateDialog = false
                    editingRule = null
                }
            },
            onSave = { dir, mode, pattern, catId, accId ->
                if (dialogSaving) return@MerchantRuleEditDialog
                dialogSaving = true
                dialogError = null
                viewModel.saveMerchantRule(
                    id = current?.id ?: 0L,
                    direction = dir,
                    matchMode = mode,
                    pattern = pattern,
                    categoryId = catId,
                    accountId = accId,
                    surfaceGlobalError = false,
                ) { res ->
                    dialogSaving = false
                    res.onSuccess {
                        dialogError = null
                        showCreateDialog = false
                        editingRule = null
                        scope.launch { snackbar.showSnackbar("已保存商户规则") }
                    }.onFailure { err ->
                        dialogError = viewModel.friendlyErrorMessage(err)
                    }
                }
            },
        )
    }

    deletingRule?.let { target ->
        ConfirmDeleteDialog(
            spec = merchantRuleDeleteConfirmSpec(target.pattern),
            onDismiss = { deletingRule = null },
            onConfirm = {
                val targetRule = target
                deletingRule = null
                viewModel.deleteMerchantRule(targetRule.id) { res ->
                    scope.launch {
                        snackbar.showSnackbar(
                            res.fold(
                                onSuccess = { "已删除规则「${targetRule.pattern}」" },
                                onFailure = { it.message ?: "删除失败" },
                            ),
                        )
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MerchantRuleEditDialog(
    initial: MerchantRule?,
    allCategories: List<Category>,
    allAccounts: List<Account>,
    errorMessage: String?,
    saving: Boolean,
    onClearError: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (Direction, MerchantMatchMode, String, Long?, Long?) -> Unit,
) {
    if (LocalAppLocked.current) return
    val jade = LocalJadeColors.current
    var direction by remember(initial) { mutableStateOf(initial?.direction ?: Direction.EXPENSE) }
    var matchMode by remember(initial) {
        mutableStateOf(initial?.matchMode ?: MerchantMatchMode.CONTAINS_KEYWORD)
    }
    var pattern by remember(initial) { mutableStateOf(initial?.pattern.orEmpty()) }
    var selectedCatId by remember(initial, direction) {
        mutableStateOf(resolveInitialRuleCategoryId(initial, direction))
    }
    var selectedAccId by remember(initial) { mutableStateOf(initial?.accountId) }
    val dirCats = remember(allCategories, direction, selectedCatId) {
        selectableMerchantRuleCategories(allCategories, direction, selectedCatId)
    }
    val visibleAccounts = remember(allAccounts, selectedAccId) {
        selectableMerchantRuleAccounts(allAccounts, selectedAccId)
    }
    val archivedDialogHint = formatMerchantRuleDialogArchivedHint(
        selectedCategory = selectedCatId?.let { id -> allCategories.firstOrNull { it.id == id } },
        selectedAccount = selectedAccId?.let { id -> allAccounts.firstOrNull { it.id == id } },
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新增商户规则" else "编辑商户规则") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (!errorMessage.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = JadeSpacing.md, vertical = JadeSpacing.sm),
                        )
                    }
                }
                OutlinedTextField(
                    value = pattern,
                    onValueChange = {
                        pattern = it.take(40)
                        onClearError()
                    },
                    label = { Text("商户名或关键字（如 瑞幸 / 国家电网）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = direction == Direction.EXPENSE,
                        onClick = {
                            direction = Direction.EXPENSE
                            onClearError()
                        },
                        label = { Text("支出") },
                    )
                    FilterChip(
                        selected = direction == Direction.INCOME,
                        onClick = {
                            direction = Direction.INCOME
                            onClearError()
                        },
                        label = { Text("收入") },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = matchMode == MerchantMatchMode.CONTAINS_KEYWORD,
                        onClick = {
                            matchMode = MerchantMatchMode.CONTAINS_KEYWORD
                            onClearError()
                        },
                        label = { Text("包含关键字") },
                    )
                    FilterChip(
                        selected = matchMode == MerchantMatchMode.EXACT_MERCHANT,
                        onClick = {
                            matchMode = MerchantMatchMode.EXACT_MERCHANT
                            onClearError()
                        },
                        label = { Text("精确商户") },
                    )
                }
                Text("目标分类（可选）", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(
                        selected = selectedCatId == null,
                        onClick = {
                            selectedCatId = null
                            onClearError()
                        },
                        label = { Text("不指定") },
                    )
                    dirCats.forEach { cat ->
                        FilterChip(
                            selected = selectedCatId == cat.id,
                            onClick = {
                                selectedCatId = if (selectedCatId == cat.id) null else cat.id
                                onClearError()
                            },
                            label = { Text(formatMerchantRuleCategoryLabel(cat)) },
                        )
                    }
                }
                Text("目标账户（可选，银行卡尾号优先）", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(
                        selected = selectedAccId == null,
                        onClick = {
                            selectedAccId = null
                            onClearError()
                        },
                        label = { Text("不指定") },
                    )
                    visibleAccounts.forEach { acc ->
                        FilterChip(
                            selected = selectedAccId == acc.id,
                            onClick = {
                                selectedAccId = acc.id
                                onClearError()
                            },
                            label = { Text(formatMerchantRuleAccountLabel(acc)) },
                        )
                    }
                }
                if (archivedDialogHint != null) {
                    Text(
                        text = archivedDialogHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = jade.statusWarn,
                    )
                }
            }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = { onSave(direction, matchMode, pattern, selectedCatId, selectedAccId) },
            ) {
                Text(if (saving) "保存中..." else "保存")
            }
        },
    )
}
