/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.ui.components.AccountBadge
import com.evenau25.qingjian.ui.components.AccountMiniIcon
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.transactionKindLabel
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

private enum class FilterDialogKind { TYPE, REVIEW_STATE, ACCOUNT, CATEGORY, AMOUNT }

/** Expandable inline search well and multi-facet filter chips for the Home ledger feed. */
@Composable
fun HomeFilterBar(
    state: MainUiState,
    onQueryChange: (String) -> Unit,
    onKindChange: (TransactionKind?) -> Unit,
    onAccountChange: (Long?) -> Unit,
    onCategoryChange: (Long?) -> Unit,
    onAmountRangeChange: (Long?, Long?) -> Unit,
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier,
    onReviewStateChange: (TransactionReviewState?) -> Unit = {},
) {
    var activeDialog by remember { mutableStateOf<FilterDialogKind?>(null) }
    val jade = LocalJadeColors.current
    val chipColors = FilterChipDefaults.filterChipColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
    )
    val selectedAccount = state.filterAccountId?.let { id ->
        state.accountsById[id] ?: state.allAccounts.firstOrNull { it.id == id }
    }
    val selectedCategory = state.filterCategoryId?.let { id ->
        state.categoriesById[id] ?: state.allCategories.firstOrNull { it.id == id }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onQueryChange,
            placeholder = { Text("搜索商户、备注、分类或金额", style = MaterialTheme.typography.bodyMedium) },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(20.dp)) },
            trailingIcon = {
                if (state.searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(Icons.Rounded.Close, contentDescription = "清空搜索", modifier = Modifier.size(18.dp))
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(JadeRadii.input),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                unfocusedBorderColor = jade.hairline,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(JadeSpacing.sm))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val typeLabel = state.filterKind?.let { "类型: ${transactionKindLabel(it)}" } ?: "类型"
            FilterChip(
                selected = state.filterKind != null,
                onClick = { activeDialog = FilterDialogKind.TYPE },
                label = { Text(typeLabel, style = MaterialTheme.typography.labelMedium) },
                colors = chipColors,
                border = BorderStroke(JadeRadii.hairline, jade.hairline),
            )
            val reviewLabel = when (state.filterReviewState) {
                TransactionReviewState.REVIEW -> "状态: 待核对"
                TransactionReviewState.POSTED -> "状态: 已入账"
                null -> "状态"
            }
            FilterChip(
                selected = state.filterReviewState != null,
                onClick = { activeDialog = FilterDialogKind.REVIEW_STATE },
                label = { Text(reviewLabel, style = MaterialTheme.typography.labelMedium) },
                colors = chipColors,
                border = BorderStroke(JadeRadii.hairline, jade.hairline),
            )
            val accLabel = formatHomeFilterAccountChipLabel(selectedAccount)
            FilterChip(
                selected = selectedAccount != null,
                onClick = { activeDialog = FilterDialogKind.ACCOUNT },
                leadingIcon = if (selectedAccount != null) {
                    { AccountMiniIcon(account = selectedAccount, size = 15.dp) }
                } else {
                    null
                },
                label = { Text(accLabel, style = MaterialTheme.typography.labelMedium) },
                colors = chipColors,
                border = BorderStroke(JadeRadii.hairline, jade.hairline),
            )
            val catLabel = formatHomeFilterCategoryChipLabel(selectedCategory, state.allCategories)
            FilterChip(
                selected = selectedCategory != null,
                onClick = { activeDialog = FilterDialogKind.CATEGORY },
                label = { Text(catLabel, style = MaterialTheme.typography.labelMedium) },
                colors = chipColors,
                border = BorderStroke(JadeRadii.hairline, jade.hairline),
            )
            val hasRange = state.filterMinCents != null || state.filterMaxCents != null
            val rangeLabel = if (hasRange) {
                val min = state.filterMinCents?.let { BookkeepingMath.formatCents(it) } ?: "0"
                val max = state.filterMaxCents?.let { BookkeepingMath.formatCents(it) } ?: "∞"
                "¥$min–$max"
            } else {
                "金额区间"
            }
            FilterChip(
                selected = hasRange,
                onClick = { activeDialog = FilterDialogKind.AMOUNT },
                label = { Text(rangeLabel, style = MaterialTheme.typography.labelMedium) },
                colors = chipColors,
                border = BorderStroke(JadeRadii.hairline, jade.hairline),
            )
            if (state.activeFilter.isActive) {
                TextButton(onClick = onClearAll) {
                    Text("清空", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }

    when (activeDialog) {
        FilterDialogKind.TYPE -> SingleChoiceFilterDialog(
            title = "筛选交易类型",
            options = listOf(null to "全部类型") + TransactionKind.entries.map { it to transactionKindLabel(it) },
            selected = state.filterKind,
            onSelect = { onKindChange(it); activeDialog = null },
            onDismiss = { activeDialog = null },
        )
        FilterDialogKind.REVIEW_STATE -> SingleChoiceFilterDialog(
            title = "筛选核对状态",
            options = listOf(
                null to "全部状态",
                TransactionReviewState.REVIEW to "待核对",
                TransactionReviewState.POSTED to "已入账",
            ),
            selected = state.filterReviewState,
            onSelect = { onReviewStateChange(it); activeDialog = null },
            onDismiss = { activeDialog = null },
        )
        FilterDialogKind.ACCOUNT -> {
            val accountsById = remember(state.allAccounts) { state.allAccounts.associateBy { it.id } }
            SingleChoiceFilterDialog(
                title = "筛选账户",
                options = listOf(null to "全部账户") + state.allAccounts.map { it.id to formatHomeFilterAccountOptionLabel(it) },
                selected = selectedAccount?.id,
                onSelect = { onAccountChange(it); activeDialog = null },
                onDismiss = { activeDialog = null },
                leadingContent = { accountId ->
                    val acc = accountId?.let { accountsById[it] }
                    if (acc != null) {
                        AccountBadge(account = acc, size = 34.dp)
                    } else {
                        GlyphBadge(
                            icon = Icons.Rounded.AccountBalanceWallet,
                            tint = MaterialTheme.colorScheme.primary,
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                            size = 34.dp,
                        )
                    }
                },
            )
        }
        FilterDialogKind.CATEGORY -> {
            val categoriesById = remember(state.allCategories) { state.allCategories.associateBy { it.id } }
            SingleChoiceFilterDialog(
                title = "筛选分类",
                options = listOf(null to "全部分类") + state.allCategories.map { it.id to formatHomeFilterCategoryOptionLabel(it) },
                selected = selectedCategory?.id,
                onSelect = { onCategoryChange(it); activeDialog = null },
                onDismiss = { activeDialog = null },
                leadingContent = { categoryId ->
                    val cat = categoryId?.let { categoriesById[it] }
                    if (cat != null) {
                        val isIncome = cat.direction == Direction.INCOME
                        val colors = resolveBadgeColors(
                            rawHex = cat.colorHex,
                            iconKey = cat.iconKey,
                            isIncome = isIncome,
                            isDark = jade.isDark,
                            fallback = MaterialTheme.colorScheme.primary,
                        )
                        GlyphBadge(
                            icon = iconForKey(cat.iconKey),
                            tint = colors.foreground,
                            containerColor = colors.container,
                            containerBottomColor = colors.containerBottom,
                            borderColor = colors.border,
                            artworkRes = resolveCategoryArtworkRes(cat.iconKey, isIncome = isIncome),
                            size = 34.dp,
                        )
                    } else {
                        GlyphBadge(
                            icon = Icons.Rounded.Category,
                            tint = MaterialTheme.colorScheme.primary,
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                            size = 34.dp,
                        )
                    }
                },
            )
        }
        FilterDialogKind.AMOUNT -> AmountRangeFilterDialog(
            initialMinCents = state.filterMinCents,
            initialMaxCents = state.filterMaxCents,
            onConfirm = { min, max -> onAmountRangeChange(min, max); activeDialog = null },
            onDismiss = { activeDialog = null },
        )
        null -> Unit
    }
}

@Composable
private fun <T> SingleChoiceFilterDialog(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    leadingContent: (@Composable (T) -> Unit)? = null,
) {
    if (LocalAppLocked.current) return
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(JadeRadii.hero),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 340.dp)) {
                itemsIndexed(options) { index, (value, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clickable { onSelect(value) }
                            .padding(horizontal = JadeSpacing.sm, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (leadingContent != null) {
                            leadingContent(value)
                            Spacer(modifier = Modifier.width(JadeSpacing.md))
                        }
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (value == selected) {
                            Spacer(modifier = Modifier.width(JadeSpacing.sm))
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    if (index < options.lastIndex) {
                        PaperHairlineDivider(
                            startIndent = if (leadingContent != null) 54.dp else JadeSpacing.sm,
                            endIndent = JadeSpacing.sm,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun AmountRangeFilterDialog(
    initialMinCents: Long?,
    initialMaxCents: Long?,
    onConfirm: (Long?, Long?) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    var minText by remember { mutableStateOf(initialMinCents?.let { BookkeepingMath.formatCents(it) } ?: "") }
    var maxText by remember { mutableStateOf(initialMaxCents?.let { BookkeepingMath.formatCents(it) } ?: "") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(JadeRadii.hero),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text("金额区间（元）", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(JadeSpacing.md)) {
                OutlinedTextField(
                    value = minText,
                    onValueChange = { minText = it; error = null },
                    label = { Text("最低金额") },
                    singleLine = true,
                    shape = RoundedCornerShape(JadeRadii.input),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                OutlinedTextField(
                    value = maxText,
                    onValueChange = { maxText = it; error = null },
                    label = { Text("最高金额") },
                    singleLine = true,
                    shape = RoundedCornerShape(JadeRadii.input),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                error?.let { errMsg ->
                    Text(errMsg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { onConfirm(null, null) }) { Text("清除") }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val min = if (minText.isBlank()) null else BookkeepingMath.parseCents(minText)
                    val max = if (maxText.isBlank()) null else BookkeepingMath.parseCents(maxText)
                    when {
                        minText.isNotBlank() && min == null -> error = "最低金额格式无效"
                        maxText.isNotBlank() && max == null -> error = "最高金额格式无效"
                        min != null && max != null && min > max -> error = "最低金额不能大于最高金额"
                        else -> onConfirm(min, max)
                    }
                },
            ) { Text("确定") }
        },
    )
}

internal fun formatHomeFilterAccountOptionLabel(account: Account): String =
    if (account.isArchived) "${account.name}（已归档）" else account.name

internal fun formatHomeFilterAccountChipLabel(account: Account?): String =
    account?.let { "账户: ${formatHomeFilterAccountOptionLabel(it)}" } ?: "账户"

internal fun formatHomeFilterCategoryOptionLabel(category: Category): String {
    val dirLabel = if (category.direction == Direction.INCOME) "收入" else "支出"
    val suffix = if (category.isArchived) "$dirLabel · 已归档" else dirLabel
    return "${category.name}（$suffix）"
}

internal fun formatHomeFilterCategoryChipLabel(
    category: Category?,
    allCategories: List<Category>,
): String {
    if (category == null) return "分类"
    val hasOppositeSameName = allCategories.any {
        it.id != category.id && it.direction != category.direction && it.name == category.name
    }
    val tags = buildList {
        if (hasOppositeSameName) add(if (category.direction == Direction.INCOME) "收入" else "支出")
        if (category.isArchived) add("已归档")
    }
    val display = if (tags.isEmpty()) category.name else "${category.name}（${tags.joinToString(" · ")}）"
    return "分类: $display"
}
