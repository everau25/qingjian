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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Replay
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.ui.components.AccountMiniIcon
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.StatusPill
import com.evenau25.qingjian.ui.components.resolveTransactionBadgeSpec
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.formatFullTimestamp
import com.evenau25.qingjian.ui.state.transactionKindLabel
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import java.time.ZoneId

/** Only root `POSTED` expenses with remaining refundable balance can initiate a new refund (aligned with BUG-003). */
internal fun canRefundTransaction(transaction: Transaction, refundedCents: Long): Boolean =
    transaction.type == TransactionKind.EXPENSE &&
        transaction.refundOfId == null &&
        transaction.reviewState == TransactionReviewState.POSTED &&
        (transaction.amountCents - refundedCents) > 0L

/** Confirmation eligibility for a `REVIEW` transaction shown in [TransactionDetailSheet]. */
internal enum class ReviewConfirmEligibility {
    NOT_REVIEW,
    BLOCKED_BY_REVIEW_ORIGINAL,
    READY,
}

/**
 * Resolves whether [transaction] can be directly confirmed as `POSTED` from [TransactionDetailSheet]:
 * mirrors domain refund invariant #4 (`待核对的原支出不可关联已入账退款`).
 */
internal fun canConfirmReviewTransaction(
    transaction: Transaction,
    originalTransaction: Transaction?,
): ReviewConfirmEligibility = when {
    transaction.reviewState != TransactionReviewState.REVIEW -> ReviewConfirmEligibility.NOT_REVIEW
    transaction.type == TransactionKind.REFUND &&
        originalTransaction?.reviewState == TransactionReviewState.REVIEW ->
        ReviewConfirmEligibility.BLOCKED_BY_REVIEW_ORIGINAL
    else -> ReviewConfirmEligibility.READY
}

private data class DetailRowItem(
    val label: String,
    val value: String,
    val valueColor: Color? = null,
    val boldValue: Boolean = false,
    val leadingAccount: Account? = null,
)

/** In-place modal sheet inspecting a single transaction with discount breakdown and Edit/Refund/Delete actions. */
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
    onConfirmPosted: (() -> Unit)? = null,
) {
    if (LocalAppLocked.current) return
    val jade = LocalJadeColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val canRefund = canRefundTransaction(transaction, refundedCents)
    val reviewEligibility = canConfirmReviewTransaction(transaction, originalTransaction)
    val hasDiscount = transaction.type == TransactionKind.EXPENSE && transaction.discountCents > 0L

    val badge = resolveTransactionBadgeSpec(transaction, category, jade, MaterialTheme.colorScheme.primary)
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
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                GlyphBadge(
                    icon = badge.icon,
                    tint = badge.tint,
                    containerColor = badge.container,
                    containerBottomColor = badge.containerBottom,
                    borderColor = badge.border,
                    artworkRes = badge.artworkRes,
                    size = 56.dp,
                )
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
                if (hasDiscount) {
                    Spacer(modifier = Modifier.height(6.dp))
                    val discountPillText = if (privacyMask) {
                        "已含优惠"
                    } else {
                        val disc = formatDisplayMoney(transaction.discountCents, privacyMask = false)
                        val orig = formatDisplayMoney(transaction.originalAmountCents, privacyMask = false)
                        "已优惠 $disc · 原价 $orig"
                    }
                    StatusPill(
                        text = discountPillText,
                        tint = jade.discount,
                        containerColor = jade.discountContainer,
                    )
                }
                Spacer(modifier = Modifier.height(JadeSpacing.lg))

                val rows = buildList {
                    if (hasDiscount) {
                        val origStr = formatDisplayMoney(transaction.originalAmountCents, privacyMask)
                        val discStr = if (privacyMask) {
                            formatDisplayMoney(transaction.discountCents, privacyMask = true)
                        } else {
                            "-${formatDisplayMoney(transaction.discountCents, privacyMask = false)}"
                        }
                        add(DetailRowItem("原价", origStr))
                        add(DetailRowItem("优惠立减", discStr, valueColor = jade.discount, boldValue = true))
                        add(DetailRowItem("实付金额", rawMoney, boldValue = true))
                    }
                    add(DetailRowItem("类型", transactionKindLabel(transaction.type)))
                    if (transaction.type != TransactionKind.TRANSFER) {
                        add(DetailRowItem("分类", category?.name ?: "未分类"))
                        add(DetailRowItem("账户", account?.name ?: "未指定", leadingAccount = account))
                    } else {
                        add(DetailRowItem("转出账户", account?.name ?: "未指定", leadingAccount = account))
                        add(DetailRowItem("转入账户", toAccount?.name ?: "未指定", leadingAccount = toAccount))
                    }
                    add(DetailRowItem("时间", formatFullTimestamp(transaction, zoneId)))
                    add(DetailRowItem("来源", sourceDetailLabel(transaction.source)))
                    if (transaction.reviewState == TransactionReviewState.REVIEW) {
                        val statusText = when {
                            reviewEligibility == ReviewConfirmEligibility.BLOCKED_BY_REVIEW_ORIGINAL ->
                                "待核对（请先核对原支出）"
                            transaction.type == TransactionKind.EXPENSE ->
                                "待核对（未入账 · 暂不可退款）"
                            else ->
                                "待核对（未计入余额与统计）"
                        }
                        add(DetailRowItem("状态", statusText, valueColor = jade.statusWarn, boldValue = true))
                    }
                    if (transaction.type == TransactionKind.EXPENSE && refundedCents > 0L) {
                        val remaining = (transaction.amountCents - refundedCents).coerceAtLeast(0L)
                        add(
                            DetailRowItem(
                                "退款进度",
                                "已退 ${formatDisplayMoney(refundedCents, privacyMask)} · 净 ${formatDisplayMoney(remaining, privacyMask)}",
                            ),
                        )
                    }
                    if (transaction.type == TransactionKind.REFUND && transaction.refundOfId != null) {
                        val origText = if (originalTransaction != null) {
                            val name = originalTransaction.merchant.ifBlank { "原消费" }
                            "$name (${formatDisplayMoney(originalTransaction.amountCents, privacyMask)})"
                        } else {
                            "原账单已删除"
                        }
                        add(DetailRowItem("关联原单", origText))
                    }
                    if (transaction.note.isNotBlank()) {
                        add(DetailRowItem("备注", transaction.note))
                    }
                }

                PaperCard(cornerRadius = JadeRadii.card) {
                    rows.forEachIndexed { index, item ->
                        DetailMetaRow(item = item)
                        if (index < rows.lastIndex) {
                            PaperHairlineDivider(startIndent = JadeSpacing.lg, endIndent = JadeSpacing.lg)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(JadeSpacing.lg))
            if (reviewEligibility != ReviewConfirmEligibility.NOT_REVIEW && onConfirmPosted != null) {
                Button(
                    onClick = onConfirmPosted,
                    enabled = reviewEligibility == ReviewConfirmEligibility.READY,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("确认入账")
                }
                if (reviewEligibility == ReviewConfirmEligibility.BLOCKED_BY_REVIEW_ORIGINAL) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "请先核对关联原支出，再确认本笔退款入账",
                        style = MaterialTheme.typography.bodySmall,
                        color = jade.statusWarn,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(modifier = Modifier.height(JadeSpacing.sm))
            }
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
private fun DetailMetaRow(item: DetailRowItem) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = JadeSpacing.lg, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = if (item.leadingAccount != null) Alignment.CenterVertically else Alignment.Top,
    ) {
        Text(
            text = item.label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(JadeSpacing.lg))
        Row(
            modifier = Modifier.weight(1f, fill = false),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (item.leadingAccount != null) {
                AccountMiniIcon(account = item.leadingAccount, size = 16.dp)
            }
            Text(
                text = item.value,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = if (item.boldValue) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = item.valueColor ?: MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
            )
        }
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
