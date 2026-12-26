/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/** Pure validation helper for the optional expense discount dialog (empty clears discount to `0L`). */
internal fun parseAndValidateDiscountInput(
    rawInput: String,
    actualAmountCents: Long,
): Pair<Long?, String?> {
    val trimmed = rawInput.trim().removePrefix("¥").removePrefix("￥").trim()
    if (trimmed.isEmpty()) return 0L to null
    val parsed = BookkeepingMath.parseCents(trimmed) ?: return null to "请输入有效金额（最多两位小数）"
    if (parsed < 0L) return null to "优惠金额不能为负数"
    val safeActual = actualAmountCents.coerceAtLeast(0L)
    val err = runCatching {
        BookkeepingMath.validateDiscountCents(TransactionKind.EXPENSE, safeActual, parsed)
    }.exceptionOrNull()?.message
    return if (err != null) null to err else parsed to null
}

/** Modal dialog for entering or clearing optional expense discount (`discountCents`). */
@Composable
internal fun AddSheetDiscountDialog(
    initialDiscountCents: Long,
    actualAmountCents: Long,
    onConfirm: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    val jade = LocalJadeColors.current
    var text by remember(initialDiscountCents) {
        mutableStateOf(if (initialDiscountCents > 0L) BookkeepingMath.formatCents(initialDiscountCents) else "")
    }
    var error by remember { mutableStateOf<String?>(null) }
    val (previewDiscount, previewErr) = parseAndValidateDiscountInput(text, actualAmountCents)

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(JadeRadii.hero),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text("优惠立减（元）", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
            ) {
                Text(
                    text = "实付金额保持为当前记账金额，优惠仅用于展示原价与省钱统计，不影响账户扣款。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; error = null },
                    label = { Text("优惠金额（留空即清除）") },
                    prefix = { Text("¥") },
                    singleLine = true,
                    isError = error != null,
                    shape = RoundedCornerShape(JadeRadii.input),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (previewDiscount != null && previewDiscount > 0L && actualAmountCents > 0L && previewErr == null) {
                    val orig = BookkeepingMath.originalAmountCents(actualAmountCents, previewDiscount)
                    Text(
                        text = "原价 ${BookkeepingMath.formatCents(orig, includeSymbol = true)} · 立减 ${BookkeepingMath.formatCents(previewDiscount, includeSymbol = true)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = jade.discount,
                    )
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = jade.statusError)
                }
            }
        },
        dismissButton = {
            if (initialDiscountCents > 0L) {
                TextButton(onClick = { onConfirm(0L) }) { Text("清除优惠") }
            } else {
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val (parsed, validationErr) = parseAndValidateDiscountInput(text, actualAmountCents)
                    if (validationErr != null || parsed == null) {
                        error = validationErr ?: "优惠金额无效"
                    } else {
                        onConfirm(parsed)
                    }
                },
            ) { Text("确定") }
        },
    )
}
