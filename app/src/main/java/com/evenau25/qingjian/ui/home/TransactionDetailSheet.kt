/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.parseColorHex
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.formatFullTimestamp
import com.evenau25.qingjian.ui.state.transactionKindLabel
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import java.time.ZoneId

/** In-place modal sheet inspecting a single transaction with Edit, Refund, and Delete actions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionDetailSheet(
    transaction: Transaction,
    category: Category?,
    account: Account?,
    toAccount: Account?,
    refundedCents: Long,
    originalTransaction: Transaction?,
    zoneId: ZoneId,
    privacyMask: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onRefund: () -> Unit,
    onDelete: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val canRefund = transaction.type == TransactionKind.EXPENSE &&
        transaction.refundOfId == null &&
        (transaction.amountCents - refundedCents) > 0L

    val (icon, tint, container) = when (transaction.type) {
        TransactionKind.TRANSFER -> Triple(Icons.Rounded.SwapHoriz, jade.transfer, jade.transferContainer)
        TransactionKind.REFUND -> Triple(Icons.Rounded.Replay, jade.refund, jade.refundContainer)
        else -> {
            val base = parseColorHex(category?.colorHex.orEmpty(), MaterialTheme.colorScheme.primary)
            Triple(iconForKey(category?.iconKey ?: "category_other"), base, base.copy(alpha = 0.14f))
        }
    }
    val rawMoney = formatDisplayMoney(transaction.amountCents, privacyMask)
    val (amountText, amountColor) = when (transaction.type) {
        TransactionKind.EXPENSE -> (if (privacyMask) rawMoney else "-$rawMoney") to jade.expense
        TransactionKind.INCOME -> (if (privacyMask) rawMoney else "+$rawMoney") to jade.income
        TransactionKind.TRANSFER -> rawMoney to jade.transfer
        TransactionKind.REFUND -> (if (privacyMask) rawMoney else "+$rawMoney") to jade.refund
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = JadeRadii.hero, topEnd = JadeRadii.hero),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = JadeSpacing.lg)
                .padding(bottom = JadeSpacing.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            GlyphBadge(icon = icon, tint = tint, containerColor = container, size = 52.dp)
            Spacer(modifier = Modifier.height(JadeSpacing.sm))
            Text(
                text = transaction.merchant.ifBlank { category?.name ?: transactionKindLabel(transaction.type) },
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(JadeSpacing.xs))
            ClampedFontScale(1.15f) {
                Text(text = amountText, style = MoneyHero, color = amountColor, maxLines = 1)
            }
            Spacer(modifier = Modifier.height(JadeSpacing.lg))

            val rows = buildList {
                add("类型" to transactionKindLabel(transaction.type))
                if (transaction.type != TransactionKind.TRANSFER) {
                    add("分类" to (category?.name ?: "未分类"))
                    add("账户" to (account?.name ?: "未指定"))
                } else {
                    add("转出账户" to (account?.name ?: "未指定"))
                    add("转入账户" to (toAccount?.name ?: "未指定"))
                }
                add("时间" to formatFullTimestamp(transaction, zoneId))
                add("来源" to sourceDetailLabel(transaction.source))
                if (transaction.type == TransactionKind.EXPENSE && refundedCents > 0L) {
                    val remaining = (transaction.amountCents - refundedCents).coerceAtLeast(0L)
                    add("退款进度" to "已退 ${formatDisplayMoney(refundedCents, privacyMask)} · 净 ${formatDisplayMoney(remaining, privacyMask)}")
                }
                if (transaction.type == TransactionKind.REFUND && transaction.refundOfId != null) {
                    val origText = if (originalTransaction != null) {
                        val name = originalTransaction.merchant.ifBlank { "原消费" }
                        "$name (${formatDisplayMoney(originalTransaction.amountCents, privacyMask)})"
                    } else {
                        "原账单已删除"
                    }
                    add("关联原单" to origText)
                }
                if (transaction.note.isNotBlank()) {
                    add("备注" to transaction.note)
                }
            }

            PaperCard(cornerRadius = JadeRadii.card) {
                rows.forEachIndexed { index, (label, value) ->
                    DetailMetaRow(label = label, value = value)
                    if (index < rows.lastIndex) {
                        PaperHairlineDivider(startIndent = JadeSpacing.lg, endIndent = JadeSpacing.lg)
                    }
                }
            }

            Spacer(modifier = Modifier.height(JadeSpacing.lg))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
            ) {
                OutlinedButton(
                    onClick = onDelete,
                    shape = CircleShape,
                    border = BorderStroke(JadeRadii.hairline, jade.expense.copy(alpha = 0.5f)),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = jade.expense, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("删除", color = jade.expense)
                }
                if (canRefund) {
                    OutlinedButton(
                        onClick = onRefund,
                        shape = CircleShape,
                        border = BorderStroke(JadeRadii.hairline, jade.refund.copy(alpha = 0.5f)),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.Replay, contentDescription = null, tint = jade.refund, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("退款", color = jade.refund)
                    }
                }
                Button(
                    onClick = onEdit,
                    shape = CircleShape,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("编辑")
                }
            }
        }
    }
}

@Composable
private fun DetailMetaRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = JadeSpacing.lg, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(JadeSpacing.lg))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun sourceDetailLabel(source: TransactionSource): String = when (source) {
    TransactionSource.MANUAL -> "手动记账"
    TransactionSource.OCR -> "纯 Root 自动识别"
    TransactionSource.IMAGE -> "截图识别"
    TransactionSource.RECURRING -> "周期自动入账"
    TransactionSource.IMPORT -> "账单导入"
    TransactionSource.SMS -> "消息识别"
    TransactionSource.NOTIFICATION -> "通知识别"
}
