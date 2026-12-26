/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.TransactionRow
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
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
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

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

    val detail = remember(
        state.allLedgerTransactions,
        state.categoriesById,
        categoryId,
        periodType,
        anchorDate,
        isIncome,
        weekStart,
    ) {
        computeCategoryStatsDetailSummary(
            allLedgerTransactions = state.allLedgerTransactions,
            categoriesById = state.categoriesById,
            categoryId = categoryId,
            periodType = periodType,
            anchorDate = anchorDate,
            isIncome = isIncome,
            zoneId = viewModel.zoneId,
            weekStartsOn = weekStart,
        )
    }
    val matchingTxs = detail.transactions
    val countLabel = formatCategoryDetailCountLabel(detail.primaryCount, detail.refundCount)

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
                val catObj = categoryId?.let { state.categoriesById[it] }
                val iconKey = catObj?.iconKey ?: "category_other"
                val badgeColors = resolveBadgeColors(
                    rawHex = catObj?.colorHex,
                    iconKey = iconKey,
                    isIncome = isIncome,
                    isDark = jade.isDark,
                    fallback = MaterialTheme.colorScheme.primary,
                )
                PaperCard(cornerRadius = JadeRadii.hero) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(
                                        badgeColors.foreground.copy(alpha = if (jade.isDark) 0.16f else 0.10f),
                                        badgeColors.foreground.copy(alpha = if (jade.isDark) 0.05f else 0.02f),
                                        Color.Transparent,
                                    ),
                                ),
                            ),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GlyphBadge(
                                icon = iconForKey(iconKey),
                                tint = badgeColors.foreground,
                                containerColor = badgeColors.container,
                                containerBottomColor = badgeColors.containerBottom,
                                borderColor = badgeColors.border,
                                artworkRes = resolveCategoryArtworkRes(iconKey, isIncome = isIncome),
                                size = 48.dp,
                            )
                            Spacer(modifier = Modifier.width(JadeSpacing.md))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "$periodLabel · ${if (isIncome) "收入" else "支出"}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = countLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(modifier = Modifier.height(JadeSpacing.xs))
                                ClampedFontScale(1.15f) {
                                    Text(
                                        text = formatDisplayMoney(detail.totalCents, privacyMask),
                                        style = MoneyHero,
                                        color = if (isIncome) jade.income else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (matchingTxs.isEmpty()) {
                item(key = "cat_detail_empty") {
                    EmptyStateCard(
                        icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                        illustrationRes = R.drawable.art_empty_stats,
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

internal data class CategoryStatsDetailSummary(
    val transactions: List<Transaction>,
    val primaryCount: Int,
    val refundCount: Int,
    val totalCents: Long,
)

/**
 * Pure category drill-down aggregator aligned 1:1 with `ComputeStatsUseCase` / `StatsBreakdownBuilder`:
 * - Matches `POSTED` transactions within [resolveStatsWindow].
 * - Maps unknown/deleted `categoryId !in categoriesById` to `null` (`"未分类"`).
 * - Counts ONLY primary `EXPENSE` / `INCOME` rows in [CategoryStatsDetailSummary.primaryCount]
 *   so the header matches the Stats category card, while tracking `REFUND` rows separately in
 *   [CategoryStatsDetailSummary.refundCount] and keeping them visible in the drill-down list.
 */
internal fun computeCategoryStatsDetailSummary(
    allLedgerTransactions: List<Transaction>,
    categoriesById: Map<Long, Category>,
    categoryId: Long?,
    periodType: StatsPeriodType,
    anchorDate: LocalDate,
    isIncome: Boolean,
    zoneId: ZoneId,
    weekStartsOn: DayOfWeek,
): CategoryStatsDetailSummary {
    val (startMs, endMs) = resolveStatsWindow(periodType, anchorDate, zoneId, weekStartsOn)
    val matching = allLedgerTransactions.filter { tx ->
        if (tx.reviewState != TransactionReviewState.POSTED) return@filter false
        if (tx.occurredAtMs !in startMs until endMs) return@filter false
        val matchesKind = if (isIncome) {
            tx.type == TransactionKind.INCOME
        } else {
            tx.type == TransactionKind.EXPENSE || tx.type == TransactionKind.REFUND
        }
        if (!matchesKind) return@filter false
        val effectiveCategoryId = tx.categoryId?.takeIf { it in categoriesById }
        effectiveCategoryId == categoryId
    }

    var primaryCount = 0
    var refundCount = 0
    var total = BigInteger.ZERO
    for (tx in matching) {
        val amt = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
        if (!isIncome && tx.type == TransactionKind.REFUND) {
            refundCount += 1
            total = total.subtract(amt)
        } else {
            primaryCount += 1
            total = total.add(amt)
        }
    }
    val clampedTotal = total.max(BigInteger.ZERO).min(BigInteger.valueOf(Long.MAX_VALUE)).toLong()
    return CategoryStatsDetailSummary(
        transactions = matching,
        primaryCount = primaryCount,
        refundCount = refundCount,
        totalCents = clampedTotal,
    )
}

internal fun formatCategoryDetailCountLabel(
    primaryCount: Int,
    refundCount: Int,
): String = if (refundCount > 0) {
    "共 $primaryCount 笔 · 退款 $refundCount 笔"
} else {
    "共 $primaryCount 笔"
}
