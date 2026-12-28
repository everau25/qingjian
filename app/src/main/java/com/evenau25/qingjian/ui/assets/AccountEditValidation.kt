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
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.ui.state.parseSignedCentsInput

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
        note != origNote
}

/** Post-delete navigation target after [AccountEditScreen] completes a delete/archive mutation. */
enum class AccountDeleteNavTarget {
    POP_TO_ASSETS,
    POP_BACK_ONE,
}

/** User-visible navigation and Snackbar outcome for deleting or archiving an account. */
data class AccountDeleteOutcomeUi(
    val navTarget: AccountDeleteNavTarget,
    val snackbarMessage: String,
)

internal fun formatAccountDeleteDialogMessage(activeBoundRecurringCount: Int): String =
    if (activeBoundRecurringCount > 0) {
        "若该账户无关联流水将直接删除；若已有历史流水或周期规则则自动归档，历史账单不受影响。当前关联的 $activeBoundRecurringCount 条启用中周期记账将同步自动暂停。"
    } else {
        "若该账户无关联流水将直接删除；若已有历史流水则自动归档，历史账单不受影响。"
    }

internal fun resolveAccountDeleteOutcomeUi(
    accountName: String,
    wasArchived: Boolean,
    deleted: Boolean,
    pausedRecurringCount: Int = 0,
    hasTransactions: Boolean = true,
): AccountDeleteOutcomeUi = when {
    deleted -> AccountDeleteOutcomeUi(
        navTarget = AccountDeleteNavTarget.POP_TO_ASSETS,
        snackbarMessage = "已删除账户「$accountName」",
    )
    wasArchived -> AccountDeleteOutcomeUi(
        navTarget = AccountDeleteNavTarget.POP_BACK_ONE,
        snackbarMessage = buildString {
            append(
                if (hasTransactions) {
                    "「$accountName」存在历史流水，已保留为归档状态，不可永久删除"
                } else {
                    "「$accountName」存在关联周期规则，已保留为归档状态，不可永久删除"
                },
            )
            if (pausedRecurringCount > 0) {
                append("，并已自动暂停 $pausedRecurringCount 条周期记账")
            }
        },
    )
    else -> AccountDeleteOutcomeUi(
        navTarget = AccountDeleteNavTarget.POP_BACK_ONE,
        snackbarMessage = buildString {
            append(
                if (hasTransactions) {
                    "「$accountName」存在历史流水，已自动归档"
                } else {
                    "「$accountName」存在关联周期规则，已自动归档"
                },
            )
            if (pausedRecurringCount > 0) {
                append("，并已自动暂停 $pausedRecurringCount 条周期记账")
            }
        },
    )
}
