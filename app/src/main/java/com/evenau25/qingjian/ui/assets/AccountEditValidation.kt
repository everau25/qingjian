/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.assets

import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.usecase.LedgerManagementUseCase
import com.evenau25.qingjian.ui.state.parseSignedCentsInput
import java.util.Locale

private val ORDERED_EDITABLE_CHANNELS: List<String> = listOf(
    LedgerManagementUseCase.CHANNEL_WECHAT,
    LedgerManagementUseCase.CHANNEL_ALIPAY,
    LedgerManagementUseCase.CHANNEL_ABC,
)

internal data class AccountEditFormInput(
    val name: String,
    val existingAccountId: Long?,
    val originalType: AccountType,
    val accountType: AccountType,
    val initialText: String,
    val limitText: String,
    val billDayText: String,
    val repayDayText: String,
    val hasTransactions: Boolean,
    val allAccounts: List<Account>,
    val saving: Boolean,
)

internal data class AccountEditValidationResult(
    val normalizedName: String,
    val nameError: String?,
    val typeChangeError: String?,
    val parsedInitial: Long?,
    val initialError: String?,
    val parsedLimit: Long?,
    val limitError: String?,
    val parsedBillDay: Int?,
    val billError: String?,
    val parsedRepayDay: Int?,
    val repayError: String?,
    val canSave: Boolean,
)

/**
 * Pure validation for [AccountEditScreen]:
 * - Liability-only fields (`limit`, `billDay`, `repayDay`) are ignored when `accountType != LIABILITY`
 *   so hidden validation errors never lock `canSave`.
 * - Rejects `ASSET <-> LIABILITY` conversion once an existing account has historical transactions.
 * - Flags archived duplicates with an explicit recovery hint.
 */
internal fun validateAccountEdit(input: AccountEditFormInput): AccountEditValidationResult {
    val normalized = normalizeAccountName(input.name)
    val duplicate = if (normalized.isNotEmpty()) {
        input.allAccounts.firstOrNull {
            it.id != input.existingAccountId && it.nameNormalized == normalized
        }
    } else {
        null
    }
    val nameError = when {
        input.name.trim().isEmpty() -> null
        duplicate?.isArchived == true -> "已存在同名已归档账户，可在资产页恢复"
        duplicate != null -> "已存在同名账户"
        else -> null
    }
    val typeChangeError = if (
        input.existingAccountId != null &&
        input.hasTransactions &&
        input.accountType != input.originalType
    ) {
        "已有历史流水的账户不可切换资产/负债属性，请新建对应账户"
    } else {
        null
    }

    val parsedInitial = parseSignedCentsInput(input.initialText.ifBlank { "0" })
    val initialError = if (input.initialText.isNotBlank() && parsedInitial == null) {
        "请输入有效金额（最多两位小数）"
    } else {
        null
    }

    val isLiability = input.accountType == AccountType.LIABILITY
    val parsedLimit = if (isLiability && input.limitText.isNotBlank()) {
        BookkeepingMath.parseCents(input.limitText)
    } else {
        null
    }
    val limitError = if (isLiability && input.limitText.isNotBlank() && parsedLimit == null) {
        "信用额度格式无效"
    } else {
        null
    }
    val parsedBillDay = if (isLiability) {
        input.billDayText.trim().toIntOrNull()?.takeIf { it in 1..31 }
    } else {
        null
    }
    val billError = if (isLiability && input.billDayText.isNotBlank() && parsedBillDay == null) {
        "请输入 1–31"
    } else {
        null
    }
    val parsedRepayDay = if (isLiability) {
        input.repayDayText.trim().toIntOrNull()?.takeIf { it in 1..31 }
    } else {
        null
    }
    val repayError = if (isLiability && input.repayDayText.isNotBlank() && parsedRepayDay == null) {
        "请输入 1–31"
    } else {
        null
    }

    val canSave = !input.saving &&
        input.name.trim().isNotEmpty() &&
        nameError == null &&
        typeChangeError == null &&
        parsedInitial != null &&
        initialError == null &&
        limitError == null &&
        billError == null &&
        repayError == null

    return AccountEditValidationResult(
        normalizedName = normalized,
        nameError = nameError,
        typeChangeError = typeChangeError,
        parsedInitial = parsedInitial,
        initialError = initialError,
        parsedLimit = parsedLimit,
        limitError = limitError,
        parsedBillDay = parsedBillDay,
        billError = billError,
        parsedRepayDay = parsedRepayDay,
        repayError = repayError,
        canSave = canSave,
    )
}

internal fun normalizeConfigurableChannels(channels: Collection<String>): Set<String> =
    channels
        .asSequence()
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it in LedgerManagementUseCase.CONFIGURABLE_CHANNELS }
        .toSet()

internal fun boundConfigurableChannelsForAccount(
    accountId: Long?,
    channelDefaults: List<ChannelDefaultAccount>,
): Set<String> {
    if (accountId == null || accountId <= 0L) return emptySet()
    return normalizeConfigurableChannels(
        channelDefaults
            .asSequence()
            .filter { it.accountId == accountId }
            .map { it.channel }
            .toList(),
    )
}

internal fun formatAccountEditAutoDefaultValue(selectedChannels: Collection<String>): String =
    formatAccountAutoDefaultBadge(normalizeConfigurableChannels(selectedChannels)) ?: "未设置"

internal fun computeChannelDefaultUpdates(
    originalChannels: Set<String>,
    targetChannels: Set<String>,
    savedAccountId: Long,
): List<Pair<String, Long?>> {
    if (savedAccountId <= 0L) return emptyList()
    val orig = normalizeConfigurableChannels(originalChannels)
    val target = normalizeConfigurableChannels(targetChannels)
    return buildList {
        for (channel in ORDERED_EDITABLE_CHANNELS) {
            val wasBound = channel in orig
            val nowBound = channel in target
            if (!wasBound && nowBound) {
                add(channel to savedAccountId)
            } else if (wasBound && !nowBound) {
                add(channel to null)
            }
        }
    }
}

internal fun currentOtherOwnerNameForChannel(
    channel: String,
    currentAccountId: Long?,
    accounts: List<Account>,
    channelDefaults: List<ChannelDefaultAccount>,
): String? {
    val boundId = channelDefaults
        .firstOrNull { it.channel.trim().equals(channel, ignoreCase = true) }
        ?.accountId
        ?: return null
    if (currentAccountId != null && boundId == currentAccountId) return null
    return accounts.firstOrNull { it.id == boundId && !it.isArchived }?.name
}

internal fun hasEffectiveAccountEditChanges(
    name: String,
    origName: String,
    accountType: AccountType,
    origType: AccountType,
    kind: String,
    origKind: String,
    iconKey: String,
    origIcon: String,
    colorHex: String,
    origColor: String,
    initialText: String,
    origInitialStr: String,
    limitText: String,
    origLimitStr: String,
    billDayText: String,
    origBillStr: String,
    repayDayText: String,
    origRepayStr: String,
    includeInNetWorth: Boolean,
    origInclude: Boolean,
    note: String,
    origNote: String,
    selectedChannels: Set<String> = emptySet(),
    origBoundChannels: Set<String> = emptySet(),
): Boolean {
    val effectiveLimit = if (accountType == AccountType.LIABILITY) limitText else ""
    val origEffectiveLimit = if (origType == AccountType.LIABILITY) origLimitStr else ""
    val effectiveBill = if (accountType == AccountType.LIABILITY) billDayText else ""
    val origEffectiveBill = if (origType == AccountType.LIABILITY) origBillStr else ""
    val effectiveRepay = if (accountType == AccountType.LIABILITY) repayDayText else ""
    val origEffectiveRepay = if (origType == AccountType.LIABILITY) origRepayStr else ""
    return name != origName ||
        accountType != origType ||
        kind != origKind ||
        iconKey != origIcon ||
        !colorHex.equals(origColor, ignoreCase = true) ||
        initialText != origInitialStr ||
        effectiveLimit != origEffectiveLimit ||
        effectiveBill != origEffectiveBill ||
        effectiveRepay != origEffectiveRepay ||
        includeInNetWorth != origInclude ||
        note != origNote ||
        normalizeConfigurableChannels(selectedChannels) != normalizeConfigurableChannels(origBoundChannels)
}
