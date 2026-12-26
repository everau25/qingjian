/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import com.evenau25.qingjian.core.bookkeeping.TransactionKind

private val CURRENCY_PREFIX_AMOUNT_REGEX = Regex(
    """(?:(?<![0-9A-Za-z])[+-])?(?:[¥￥]|(?<![A-Za-z])(?:CNY|RMB)(?![A-Za-z]))[ \t\u00A0\u3000]*(?:[+-])?\d+(?:,\d+)*(?:\.\d+)?(?:[ \t\u00A0\u3000]*元)?""",
    RegexOption.IGNORE_CASE,
)

private val CURRENCY_SUFFIX_AMOUNT_REGEX = Regex(
    """(?:(?<![0-9A-Za-z])[+-])?(?<![0-9.])\d+(?:,\d+)*(?:\.\d+)?[ \t\u00A0\u3000]*元""",
)

/**
 * Redacts embedded monetary amounts (`¥12.34`, `￥1,234.56`, `12.34元`, `CNY 88.00`, etc.)
 * inside freeform status messages (such as `RecognitionTask.message`) when [privacyMask] is enabled.
 * Returns [message] untouched when [privacyMask] is `false`.
 */
fun maskMoneyInMessage(message: String, privacyMask: Boolean): String {
    if (!privacyMask || message.isEmpty()) return message
    val afterPrefix = CURRENCY_PREFIX_AMOUNT_REGEX.replace(message, PRIVACY_MASK_TEXT)
    return CURRENCY_SUFFIX_AMOUNT_REGEX.replace(afterPrefix, PRIVACY_MASK_TEXT)
}

/**
 * Formats a transaction amount with its semantic sign (`-¥xx.xx` / `+¥xx.xx` / `¥xx.xx`) when
 * visible, or [PRIVACY_MASK_TEXT] (`"****"`) when [privacyMask] is enabled.
 */
fun formatKindDisplayMoney(
    cents: Long,
    kind: TransactionKind,
    privacyMask: Boolean,
): String {
    val formatted = formatDisplayMoney(cents, privacyMask, includeSymbol = true)
    if (privacyMask) return formatted
    return when (kind) {
        TransactionKind.EXPENSE -> "-$formatted"
        TransactionKind.INCOME, TransactionKind.REFUND -> "+$formatted"
        TransactionKind.TRANSFER -> formatted
    }
}
