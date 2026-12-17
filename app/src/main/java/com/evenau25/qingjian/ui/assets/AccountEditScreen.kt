/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.assets

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.SelectableAccentColors
import com.evenau25.qingjian.ui.components.SelectableAccountIconKeys
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.parseColorHex
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.accountKindOptions
import com.evenau25.qingjian.ui.state.parseSignedCentsInput
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/** Create/edit account form with real-time duplicate/decimal validation and unsaved-change guard. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccountEditScreen(
    accountId: Long?,
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
) {
    val existing = remember(accountId, state.allAccounts) {
        accountId?.let { id -> state.allAccounts.firstOrNull { it.id == id } }
    }
    val isEdit = existing != null
    val jade = LocalJadeColors.current

    val origName = existing?.name.orEmpty()
    val origType = existing?.accountType ?: AccountType.ASSET
    val origKind = existing?.kind ?: "custom"
    val origIcon = existing?.iconKey ?: "wallet"
    val origColor = existing?.colorHex ?: "#1A7F72"
    val origInitialStr = existing?.let { BookkeepingMath.formatCents(it.initialBalanceCents) } ?: "0.00"
    val origLimitStr = existing?.creditLimitCents?.let { BookkeepingMath.formatCents(it) }.orEmpty()
    val origBillStr = existing?.billDay?.toString().orEmpty()
    val origRepayStr = existing?.repayDay?.toString().orEmpty()
    val origInclude = existing?.includeInNetWorth ?: true
    val origNote = existing?.note.orEmpty()

    var name by remember(existing?.id) { mutableStateOf(origName) }
    var accountType by remember(existing?.id) { mutableStateOf(origType) }
    var kind by remember(existing?.id) { mutableStateOf(origKind) }
    var iconKey by remember(existing?.id) { mutableStateOf(origIcon) }
    var colorHex by remember(existing?.id) { mutableStateOf(origColor) }
    var initialText by remember(existing?.id) { mutableStateOf(origInitialStr) }
    var limitText by remember(existing?.id) { mutableStateOf(origLimitStr) }
    var billDayText by remember(existing?.id) { mutableStateOf(origBillStr) }
    var repayDayText by remember(existing?.id) { mutableStateOf(origRepayStr) }
    var includeInNetWorth by remember(existing?.id) { mutableStateOf(origInclude) }
    var note by remember(existing?.id) { mutableStateOf(origNote) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    val normalized = normalizeAccountName(name)
    val isDuplicate = normalized.isNotEmpty() && state.allAccounts.any {
        it.id != existing?.id && it.nameNormalized == normalized
    }
    val nameError = when {
        name.trim().isEmpty() -> null
        isDuplicate -> "已存在同名账户"
        else -> null
    }
    val parsedInitial = parseSignedCentsInput(initialText.ifBlank { "0" })
    val initialError = if (initialText.isNotBlank() && parsedInitial == null) "请输入有效金额（最多两位小数）" else null
    val parsedLimit = if (limitText.isBlank()) null else BookkeepingMath.parseCents(limitText)
    val limitError = if (limitText.isNotBlank() && parsedLimit == null) "信用额度格式无效" else null
    val parsedBillDay = billDayText.trim().toIntOrNull()?.takeIf { it in 1..31 }
    val billError = if (billDayText.isNotBlank() && parsedBillDay == null) "请输入 1–31" else null
    val parsedRepayDay = repayDayText.trim().toIntOrNull()?.takeIf { it in 1..31 }
    val repayError = if (repayDayText.isNotBlank() && parsedRepayDay == null) "请输入 1–31" else null

    val hasUnsavedChanges = name != origName ||
        accountType != origType ||
        kind != origKind ||
        iconKey != origIcon ||
        colorHex != origColor ||
        initialText != origInitialStr ||
        limitText != origLimitStr ||
        billDayText != origBillStr ||
        repayDayText != origRepayStr ||
        includeInNetWorth != origInclude ||
        note != origNote

    val canSave = !saving &&
        name.trim().isNotEmpty() &&
        nameError == null &&
        parsedInitial != null &&
        initialError == null &&
        limitError == null &&
        billError == null &&
        repayError == null

    fun requestBack() {
        if (hasUnsavedChanges) showDiscardDialog = true else onBack()
    }

    BackHandler(enabled = hasUnsavedChanges, onBack = ::requestBack)

    fun submit() {
        val initialCents = parsedInitial ?: return
        if (!canSave) return
        saving = true
        val model = (existing ?: Account(
            id = 0L,
            uid = "",
            name = name.trim(),
            nameNormalized = normalized,
            accountType = accountType,
            sortOrder = state.allAccounts.size,
        )).copy(
            name = name.trim(),
            nameNormalized = normalized,
            accountType = accountType,
            kind = kind,
            iconKey = iconKey,
            colorHex = colorHex,
            initialBalanceCents = initialCents,
            creditLimitCents = if (accountType == AccountType.LIABILITY) parsedLimit else null,
            billDay = if (accountType == AccountType.LIABILITY) parsedBillDay else null,
            repayDay = if (accountType == AccountType.LIABILITY) parsedRepayDay else null,
            includeInNetWorth = includeInNetWorth,
            note = note.trim(),
        )
        viewModel.saveAccount(model) { result ->
            saving = false
            if (result.isSuccess) onBack()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        CleanTopBar(
            title = if (isEdit) "编辑账户" else "新建账户",
            onBack = ::requestBack,
            actions = {
                TextButton(enabled = canSave, onClick = ::submit) {
                    Text("保存")
                }
            },
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(JadeSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            if (state.errorMessage != null) {
                ErrorRetryCard(
                    message = state.errorMessage,
                    onRetry = viewModel::clearError,
                )
            }

            PaperCard {
                Column(
                    modifier = Modifier.padding(JadeSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                ) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("账户名称") },
                        singleLine = true,
                        isError = nameError != null,
                        supportingText = nameError?.let { msg -> { Text(msg) } },
                        shape = RoundedCornerShape(JadeRadii.input),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("账户属性", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm)) {
                        FilterChip(
                            selected = accountType == AccountType.ASSET,
                            onClick = {
                                accountType = AccountType.ASSET
                                if (kind.startsWith("credit")) kind = "custom"
                            },
                            label = { Text("资产账户") },
                        )
                        FilterChip(
                            selected = accountType == AccountType.LIABILITY,
                            onClick = {
                                accountType = AccountType.LIABILITY
                                if (!kind.startsWith("credit") && kind != "custom") kind = "credit_card"
                            },
                            label = { Text("信用负债") },
                        )
                    }
                    Text("账户分组", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(JadeSpacing.xs),
                    ) {
                        for ((optKey, optLabel) in accountKindOptions(accountType)) {
                            FilterChip(
                                selected = kind == optKey,
                                onClick = { kind = optKey },
                                label = { Text(optLabel) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = initialText,
                        onValueChange = { initialText = it },
                        label = { Text(if (accountType == AccountType.LIABILITY) "期初待还（元）" else "期初余额（元）") },
                        singleLine = true,
                        isError = initialError != null,
                        supportingText = {
                            Text(
                                initialError ?: if (isEdit) "修改期初余额将同步按差额更新当前余额" else "可填写 0 或正负金额",
                            )
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        shape = RoundedCornerShape(JadeRadii.input),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (accountType == AccountType.LIABILITY) {
                        OutlinedTextField(
                            value = limitText,
                            onValueChange = { limitText = it },
                            label = { Text("信用额度（选填）") },
                            singleLine = true,
                            isError = limitError != null,
                            supportingText = limitError?.let { msg -> { Text(msg) } },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            shape = RoundedCornerShape(JadeRadii.input),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(JadeSpacing.md)) {
                            OutlinedTextField(
                                value = billDayText,
                                onValueChange = { billDayText = it },
                                label = { Text("账单日") },
                                singleLine = true,
                                isError = billError != null,
                                supportingText = billError?.let { msg -> { Text(msg) } },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                shape = RoundedCornerShape(JadeRadii.input),
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = repayDayText,
                                onValueChange = { repayDayText = it },
                                label = { Text("还款日") },
                                singleLine = true,
                                isError = repayError != null,
                                supportingText = repayError?.let { msg -> { Text(msg) } },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                shape = RoundedCornerShape(JadeRadii.input),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("计入净资产", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "关闭后不计入资产页顶部汇总",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = includeInNetWorth, onCheckedChange = { includeInNetWorth = it })
                    }
                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it },
                        label = { Text("备注（选填）") },
                        maxLines = 3,
                        shape = RoundedCornerShape(JadeRadii.input),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            PaperCard {
                Column(
                    modifier = Modifier.padding(JadeSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                ) {
                    Text("图标（改名后保持不变）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val accent = parseColorHex(colorHex, MaterialTheme.colorScheme.primary)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                    ) {
                        for ((key, _) in SelectableAccountIconKeys) {
                            val selected = iconKey == key
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .border(
                                        width = if (selected) 2.dp else 0.dp,
                                        color = if (selected) accent else Color.Transparent,
                                        shape = CircleShape,
                                    )
                                    .clickable { iconKey = key }
                                    .padding(3.dp),
                            ) {
                                GlyphBadge(
                                    icon = iconForKey(key),
                                    tint = if (selected) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                    containerColor = if (selected) accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerLow,
                                    size = 40.dp,
                                )
                            }
                        }
                    }
                    Text("主题色", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                    ) {
                        for (hex in SelectableAccentColors) {
                            val swatch = parseColorHex(hex)
                            val selected = colorHex.equals(hex, ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(swatch)
                                    .clickable { colorHex = hex },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (selected) {
                                    Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }

            if (existing != null) {
                OutlinedButton(
                    onClick = { showDeleteDialog = true },
                    shape = CircleShape,
                    border = BorderStroke(JadeRadii.hairline, jade.expense.copy(alpha = 0.55f)),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Text(if (existing.isArchived) "尝试永久删除账户" else "删除或归档账户", color = jade.expense)
                }
            }
            Spacer(modifier = Modifier.height(JadeSpacing.md))
        }
    }

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = { Text("放弃未保存的修改？") },
            text = { Text("当前账户编辑尚未保存，返回后更改将丢失。") },
            dismissButton = { TextButton(onClick = { showDiscardDialog = false }) { Text("继续编辑") } },
            confirmButton = {
                TextButton(onClick = { showDiscardDialog = false; onBack() }) {
                    Text("放弃", color = jade.expense)
                }
            },
        )
    }

    if (showDeleteDialog && existing != null) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("删除或归档「${existing.name}」") },
            text = { Text("若该账户无关联流水将直接删除；若已有历史流水则自动归档，历史账单不受影响。") },
            dismissButton = { TextButton(onClick = { showDeleteDialog = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        viewModel.deleteOrArchiveAccount(existing.id) { res ->
                            if (res.isSuccess) onBack()
                        }
                    },
                ) { Text("确定", color = jade.expense) }
            },
        )
    }
}
