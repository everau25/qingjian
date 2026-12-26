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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.flow.flowOf

/** Streamlined create/edit account screen with preset step, modal icon picker, and auto-default channel binding. */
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
    val defaultPreset = AccountTypePresets.first()

    var pickedPresetInCreate by remember(accountId) { mutableStateOf(false) }
    var createBaselinePreset by remember(accountId) { mutableStateOf<AccountTypePreset?>(null) }

    val origName = existing?.name.orEmpty()
    val origType = existing?.accountType ?: createBaselinePreset?.accountType ?: defaultPreset.accountType
    val origKind = existing?.kind ?: createBaselinePreset?.kind ?: defaultPreset.kind
    val origIcon = existing?.iconKey ?: createBaselinePreset?.iconKey ?: defaultPreset.iconKey
    val origColor = existing?.colorHex ?: createBaselinePreset?.defaultColorHex ?: defaultPreset.defaultColorHex
    val origInitialStr = existing?.let { BookkeepingMath.formatCents(it.initialBalanceCents) } ?: "0.00"
    val origLimitStr = existing?.creditLimitCents?.let { BookkeepingMath.formatCents(it) }.orEmpty()
    val origBillStr = existing?.billDay?.toString().orEmpty()
    val origRepayStr = existing?.repayDay?.toString().orEmpty()
    val origInclude = existing?.includeInNetWorth ?: true
    val origNote = existing?.note.orEmpty()
    val origBoundChannels = remember(existing?.id, state.channelDefaults) {
        boundConfigurableChannelsForAccount(existing?.id, state.channelDefaults)
    }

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
    var selectedChannels by remember(existing?.id) { mutableStateOf(origBoundChannels) }
    var channelEditsDirty by remember(existing?.id) { mutableStateOf(false) }

    var showIconPicker by remember { mutableStateOf(false) }
    var showTypePicker by remember { mutableStateOf(false) }
    var showChannelDialog by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(origBoundChannels) {
        if (!channelEditsDirty) selectedChannels = origBoundChannels
    }

    if (accountId == null && !pickedPresetInCreate) {
        AccountTypePresetStep(
            onSelectPreset = { preset ->
                createBaselinePreset = preset
                accountType = preset.accountType
                kind = preset.kind
                iconKey = preset.iconKey
                colorHex = preset.defaultColorHex
                limitText = ""
                billDayText = ""
                repayDayText = ""
                pickedPresetInCreate = true
            },
            onBack = onBack,
        )
        return
    }

    val accountTxsFlow = remember(existing?.id) {
        existing?.let { viewModel.observeAccountTransactions(it.id) } ?: flowOf(emptyList())
    }
    val accountTxs by accountTxsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val hasTransactions = existing != null && accountTxs.isNotEmpty()

    val validation = validateAccountEdit(
        AccountEditFormInput(
            name = name, existingAccountId = existing?.id, originalType = origType, accountType = accountType,
            initialText = initialText, limitText = limitText, billDayText = billDayText, repayDayText = repayDayText,
            hasTransactions = hasTransactions, allAccounts = state.allAccounts, saving = saving,
        ),
    )

    val hasUnsavedChanges = hasEffectiveAccountEditChanges(
        name = name, origName = origName, accountType = accountType, origType = origType,
        kind = kind, origKind = origKind, iconKey = iconKey, origIcon = origIcon,
        colorHex = colorHex, origColor = origColor, initialText = initialText, origInitialStr = origInitialStr,
        limitText = limitText, origLimitStr = origLimitStr, billDayText = billDayText, origBillStr = origBillStr,
        repayDayText = repayDayText, origRepayStr = origRepayStr, includeInNetWorth = includeInNetWorth,
        origInclude = origInclude, note = note, origNote = origNote,
        selectedChannels = selectedChannels, origBoundChannels = origBoundChannels,
    )
    val canSave = validation.canSave
    val canConfigureAutoDefault = existing?.isArchived != true

    fun requestBack() {
        when {
            hasUnsavedChanges -> showDiscardDialog = true
            accountId == null && pickedPresetInCreate -> pickedPresetInCreate = false
            else -> onBack()
        }
    }

    BackHandler(enabled = hasUnsavedChanges || (accountId == null && pickedPresetInCreate), onBack = ::requestBack)

    fun submit() {
        val initialCents = validation.parsedInitial ?: return
        if (!canSave) return
        saving = true
        val model = (existing ?: Account(
            id = 0L, uid = "", name = name.trim(), nameNormalized = validation.normalizedName,
            accountType = accountType, sortOrder = state.allAccounts.size,
        )).copy(
            name = name.trim(), nameNormalized = validation.normalizedName, accountType = accountType,
            kind = kind, iconKey = iconKey, colorHex = colorHex, initialBalanceCents = initialCents,
            creditLimitCents = if (accountType == AccountType.LIABILITY) validation.parsedLimit else null,
            billDay = if (accountType == AccountType.LIABILITY) validation.parsedBillDay else null,
            repayDay = if (accountType == AccountType.LIABILITY) validation.parsedRepayDay else null,
            includeInNetWorth = includeInNetWorth, note = note.trim(),
        )
        viewModel.saveAccount(model) { saveResult ->
            val savedId = saveResult.getOrNull() ?: existing?.id ?: 0L
            if (saveResult.isFailure || savedId <= 0L) {
                saving = false
                return@saveAccount
            }
            val updates = if (canConfigureAutoDefault) {
                computeChannelDefaultUpdates(origBoundChannels, selectedChannels, savedId)
            } else {
                emptyList()
            }
            if (updates.isEmpty()) {
                saving = false
                onBack()
                return@saveAccount
            }
            fun applyNext(index: Int) {
                if (index >= updates.size) {
                    saving = false
                    onBack()
                    return
                }
                val (ch, targetId) = updates[index]
                viewModel.setChannelDefault(ch, targetId) { chResult ->
                    if (chResult.isSuccess) applyNext(index + 1) else saving = false
                }
            }
            applyNext(0)
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        CleanTopBar(
            title = if (isEdit) "编辑账户" else "新建账户",
            onBack = ::requestBack,
            actions = { TextButton(enabled = canSave, onClick = ::submit) { Text("保存") } },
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
                ErrorRetryCard(message = state.errorMessage, onRetry = viewModel::clearError)
            }

            PaperCard {
                Column(modifier = Modifier.padding(JadeSpacing.lg), verticalArrangement = Arrangement.spacedBy(JadeSpacing.md)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                    ) {
                        AccountEditableAvatar(
                            iconKey = iconKey,
                            kind = kind,
                            name = name,
                            colorHex = colorHex,
                            onClick = { showIconPicker = true },
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text("账户名称") },
                            singleLine = true,
                            isError = validation.nameError != null,
                            supportingText = validation.nameError?.let { msg -> { Text(msg) } },
                            shape = RoundedCornerShape(JadeRadii.input),
                            modifier = Modifier.weight(1f),
                        )
                    }

                    PaperHairlineDivider()

                    CompactFormPickerRow(
                        title = "账户类型",
                        subtitle = validation.typeChangeError
                            ?: if (hasTransactions) "已有历史流水，不能在资产和信用负债之间切换" else null,
                        subtitleIsError = validation.typeChangeError != null,
                        valueText = formatAccountTypeSummary(accountType, kind),
                        emphasizeValue = false,
                        onClick = { showTypePicker = true },
                    )

                    OutlinedTextField(
                        value = initialText,
                        onValueChange = { initialText = it },
                        label = { Text(if (accountType == AccountType.LIABILITY) "期初待还（元）" else "期初余额（元）") },
                        singleLine = true,
                        isError = validation.initialError != null,
                        supportingText = {
                            Text(
                                validation.initialError ?: if (isEdit) "修改期初余额将同步按差额更新当前余额" else "可填写 0 或正负金额",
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
                            isError = validation.limitError != null,
                            supportingText = validation.limitError?.let { msg -> { Text(msg) } },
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
                                isError = validation.billError != null,
                                supportingText = validation.billError?.let { msg -> { Text(msg) } },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                shape = RoundedCornerShape(JadeRadii.input),
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = repayDayText,
                                onValueChange = { repayDayText = it },
                                label = { Text("还款日") },
                                singleLine = true,
                                isError = validation.repayError != null,
                                supportingText = validation.repayError?.let { msg -> { Text(msg) } },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                shape = RoundedCornerShape(JadeRadii.input),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            PaperCard {
                Column(modifier = Modifier.padding(JadeSpacing.lg), verticalArrangement = Arrangement.spacedBy(JadeSpacing.md)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("计入净资产", style = MaterialTheme.typography.bodyLarge)
                            Text("关闭后不计入资产页顶部汇总", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = includeInNetWorth, onCheckedChange = { includeInNetWorth = it })
                    }

                    if (canConfigureAutoDefault) {
                        PaperHairlineDivider()
                        CompactFormPickerRow(
                            title = "自动记账默认渠道",
                            subtitle = "未识别到卡尾号或子渠道时默认落账",
                            subtitleIsError = false,
                            valueText = formatAccountEditAutoDefaultValue(selectedChannels),
                            emphasizeValue = selectedChannels.isNotEmpty(),
                            onClick = { showChannelDialog = true },
                        )
                    }

                    PaperHairlineDivider()

                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it },
                        label = { Text("备注（选填）") },
                        supportingText = { Text("可填 4 位卡尾号辅助自动记账识别") },
                        maxLines = 3,
                        shape = RoundedCornerShape(JadeRadii.input),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (existing != null) {
                if (existing.isArchived) {
                    OutlinedButton(
                        enabled = !saving,
                        onClick = {
                            saving = true
                            viewModel.restoreAccount(existing.id) { res ->
                                saving = false
                                if (res.isSuccess) onBack()
                            }
                        },
                        shape = CircleShape,
                        border = BorderStroke(JadeRadii.hairline, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) { Text("取消归档（恢复启用）", color = MaterialTheme.colorScheme.primary) }
                }
                OutlinedButton(
                    onClick = { showDeleteDialog = true },
                    shape = CircleShape,
                    border = BorderStroke(JadeRadii.hairline, jade.expense.copy(alpha = 0.55f)),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) { Text(if (existing.isArchived) "尝试永久删除账户" else "删除或归档账户", color = jade.expense) }
            }
            Spacer(modifier = Modifier.height(JadeSpacing.md))
        }
    }

    if (showIconPicker) {
        AccountIconPickerSheet(
            name = name, kind = kind, iconKey = iconKey,
            onSelectIcon = { nextKey, defaultHex -> iconKey = nextKey; colorHex = defaultHex },
            onDismiss = { showIconPicker = false },
        )
    }

    if (showTypePicker) {
        AccountTypePresetSheet(
            currentType = accountType, originalType = origType, currentKind = kind,
            hasTransactions = hasTransactions,
            onSelectPreset = { preset ->
                val updated = applyAccountTypePresetReselection(
                    preset = preset, currentType = accountType, originalType = origType,
                    currentKind = kind, currentIconKey = iconKey, currentColorHex = colorHex,
                    hasTransactions = hasTransactions,
                ) ?: return@AccountTypePresetSheet
                accountType = updated.accountType
                kind = updated.kind
                iconKey = updated.iconKey
                colorHex = updated.colorHex
            },
            onDismiss = { showTypePicker = false },
        )
    }

    val appLocked = LocalAppLocked.current
    if (!appLocked && showChannelDialog && canConfigureAutoDefault) {
        AccountChannelDefaultDialog(
            currentAccountId = existing?.id, initialChannels = selectedChannels,
            origBoundChannels = origBoundChannels, allAccounts = state.allAccounts,
            channelDefaults = state.channelDefaults,
            onConfirm = { next -> selectedChannels = next; channelEditsDirty = true; showChannelDialog = false },
            onDismiss = { showChannelDialog = false },
        )
    }

    if (!appLocked && showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = { Text("放弃未保存的修改？") },
            text = { Text("当前账户编辑尚未保存，返回后更改将丢失。") },
            dismissButton = { TextButton(onClick = { showDiscardDialog = false }) { Text("继续编辑") } },
            confirmButton = {
                TextButton(onClick = { showDiscardDialog = false; onBack() }) { Text("放弃", color = jade.expense) }
            },
        )
    }

    if (!appLocked && showDeleteDialog && existing != null) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("删除或归档「${existing.name}」") },
            text = { Text("若该账户无关联流水将直接删除；若已有历史流水则自动归档，历史账单不受影响。") },
            dismissButton = { TextButton(onClick = { showDeleteDialog = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        viewModel.deleteOrArchiveAccount(existing.id) { res -> if (res.isSuccess) onBack() }
                    },
                ) { Text("确定", color = jade.expense) }
            },
        )
    }
}
