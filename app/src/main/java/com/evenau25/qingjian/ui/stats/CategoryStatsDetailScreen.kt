/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.TransactionRow
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.formatPeriodLabel
import com.evenau25.qingjian.ui.state.resolveStatsWindow
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import java.math.BigInteger
import java.time.LocalDate

/** Category drill-down subpage listing all matching transactions inside the selected stats period. */
@Composable
fun CategoryStatsDetailScreen(
    categoryId: Long?,
    categoryName: String,
    periodType: StatsPeriodType,
    anchorEpochDay: Long,
    isIncome: Boolean,
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
    onEditTx: (Long) -> Unit,
) {
    val jade = LocalJadeColors.current
    val privacyMask = state.prefs.privacyMaskEnabled
    val anchorDate = remember(anchorEpochDay) { LocalDate.ofEpochDay(anchorEpochDay) }
    val weekStart = state.prefs.weekStartDay.toDayOfWeek()
    val periodLabel = remember(periodType, anchorDate, weekStart) {
        formatPeriodLabel(periodType, anchorDate, weekStart)
    }

    val matchingTxs = remember(state.allLedgerTransactions, categoryId, periodType, anchorDate, isIncome, weekStart) {
        val (startMs, endMs) = resolveStatsWindow(periodType, anchorDate, viewModel.zoneId, weekStart)
        state.allLedgerTransactions.filter { tx ->
            if (tx.reviewState != TransactionReviewState.POSTED) return@filter false
            if (tx.occurredAtMs !in startMs until endMs) return@filter false
            val matchesKind = if (isIncome) {
                tx.type == TransactionKind.INCOME
            } else {
                tx.type == TransactionKind.EXPENSE || tx.type == TransactionKind.REFUND
            }
            matchesKind && tx.categoryId == categoryId
        }
    }

    val totalCents = remember(matchingTxs, isIncome) {
        var total = BigInteger.ZERO
        for (tx in matchingTxs) {
            val amt = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
            total = if (!isIncome && tx.type == TransactionKind.REFUND) {
                total.subtract(amt)
            } else {
                total.add(amt)
            }
        }
        total.max(BigInteger.ZERO).min(BigInteger.valueOf(Long.MAX_VALUE)).toLong()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        CleanTopBar(title = categoryName, onBack = onBack)

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(JadeSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            item(key = "cat_detail_summary") {
                PaperCard(cornerRadius = JadeRadii.hero) {
                    Column(modifier = Modifier.padding(JadeSpacing.lg)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "$periodLabel · ${if (isIncome) "收入" else "净支出"}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "共 ${matchingTxs.size} 笔",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.height(JadeSpacing.xs))
                        ClampedFontScale(1.15f) {
                            Text(
                                text = formatDisplayMoney(totalCents, privacyMask),
                                style = MoneyHero,
                                color = if (isIncome) jade.income else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (matchingTxs.isEmpty()) {
                item(key = "cat_detail_empty") {
                    EmptyStateCard(
                        icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                        title = "该分类本期暂无账单",
                    )
                }
            } else {
                item(key = "cat_detail_list") {
                    PaperCard {
                        matchingTxs.forEachIndexed { idx, tx ->
                            val isOrphan = tx.refundOfId != null && tx.refundOfId !in state.existingTxIds
                            TransactionRow(
                                transaction = tx,
                                category = tx.categoryId?.let { state.categoriesById[it] },
                                account = tx.accountId?.let { state.accountsById[it] },
                                toAccount = tx.toAccountId?.let { state.accountsById[it] },
                                zoneId = viewModel.zoneId,
                                privacyMask = privacyMask,
                                refundedCents = state.refundedByOriginalId[tx.id] ?: 0L,
                                isOrphanedRefund = isOrphan,
                                showFullDate = true,
                                onClick = { onEditTx(tx.id) },
                            )
                            if (idx < matchingTxs.lastIndex) {
                                PaperHairlineDivider(startIndent = 68.dp, endIndent = JadeSpacing.lg)
                            }
                        }
                    }
                }
            }
        }
    }
}
