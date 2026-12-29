/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.stats

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.domain.model.CategoryStatItem
import com.evenau25.qingjian.domain.model.PeriodStatsSummary
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.formatPercent
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import com.evenau25.qingjian.ui.theme.MoneyRow
import java.math.BigDecimal
import java.math.RoundingMode

private val STATS_HERO_MINT = Color(0xFF7CF0D6)
private val STATS_HERO_POSITIVE = Color(0xFF86F5C4)
private val STATS_HERO_NEGATIVE = Color(0xFFFFB0AA)
private val STATS_HERO_CORAL = Color(0xFFFF9B95)

internal fun resolveStatsHeroRefundPillText(
    isIncome: Boolean,
    refundedCents: Long,
    netRefundExcessCents: Long,
    privacyMask: Boolean,
): String? {
    if (isIncome) return null
    return when {
        netRefundExcessCents > 0L -> if (privacyMask) {
            "本期净退"
        } else {
            "本期净退 ${formatDisplayMoney(netRefundExcessCents, privacyMask = false)}"
        }
        refundedCents > 0L -> if (privacyMask) {
            "已扣退款"
        } else {
            "已扣退款 ${formatDisplayMoney(refundedCents, privacyMask = false)}"
        }
        else -> null
    }
}

/**
 * Jade-gradient analytics hero card matching [com.evenau25.qingjian.ui.home.HomeSummaryCard]
 * and [com.evenau25.qingjian.ui.assets.NetWorthHeroCard] with `art_hero_stats_wave` ink accent.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StatsHeroCard(
    periodType: StatsPeriodType,
    isIncome: Boolean,
    summary: PeriodStatsSummary,
    dailyAvgCents: Long,
    changePct: Double?,
    privacyMask: Boolean,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    val onHero = jade.onHeroCard
    val shape = RoundedCornerShape(JadeRadii.hero)
    val gradient = Brush.linearGradient(
        colors = listOf(jade.heroGradientStart, jade.heroGradientEnd),
        start = Offset(0f, 0f),
        end = Offset(900f, 600f),
    )
    val primaryTotalCents = if (isIncome) summary.totalIncomeCents else summary.netExpenseCents
    val counterpartLabel = if (isIncome) "本期支出" else "本期收入"
    val counterpartCents = if (isIncome) summary.netExpenseCents else summary.totalIncomeCents
    val prevWord = when (periodType) {
        StatsPeriodType.WEEK -> "上周"
        StatsPeriodType.MONTH -> "上月"
        StatsPeriodType.YEAR -> "上年"
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = jade.heroCard,
        contentColor = onHero,
        border = if (jade.isDark) BorderStroke(1.dp, jade.heroBorder) else null,
        tonalElevation = 0.dp,
        shadowElevation = if (jade.isDark) 0.dp else 4.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(gradient),
        ) {
            Image(
                painter = painterResource(id = R.drawable.art_hero_stats_wave),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(width = 166.dp, height = 126.dp)
                    .padding(top = 2.dp, end = 2.dp)
                    .alpha(if (jade.isDark) 0.16f else 0.14f),
            )
            Column(modifier = Modifier.padding(JadeSpacing.lg)) {
                val refundPillText = resolveStatsHeroRefundPillText(
                    isIncome = isIncome,
                    refundedCents = summary.refundedCents,
                    netRefundExcessCents = summary.netRefundExcessCents,
                    privacyMask = privacyMask,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (isIncome) "本期总收入" else "本期支出",
                        style = MaterialTheme.typography.bodyMedium,
                        color = onHero.copy(alpha = 0.84f),
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    if (changePct != null && changePct.isFinite()) {
                        val sign = if (changePct > 0.0) "+" else ""
                        val formatted = BigDecimal.valueOf(changePct)
                            .setScale(1, RoundingMode.HALF_UP)
                            .toPlainString()
                        val isUp = changePct > 0.0
                        val favorable = (isIncome && isUp) || (!isIncome && !isUp)
                        StatsHeroFrostedPill(
                            text = "较$prevWord $sign$formatted%",
                            textColor = if (favorable) STATS_HERO_POSITIVE else STATS_HERO_CORAL,
                        )
                    }
                    if (!isIncome && summary.totalDiscountCents > 0L) {
                        val savedText = if (privacyMask) {
                            "本期已省"
                        } else {
                            "本期已省 ${formatDisplayMoney(summary.totalDiscountCents, privacyMask = false)}"
                        }
                        StatsHeroFrostedPill(text = savedText, textColor = STATS_HERO_MINT)
                    }
                    if (refundPillText != null) {
                        StatsHeroFrostedPill(
                            text = refundPillText,
                            textColor = if (summary.netRefundExcessCents > 0L) {
                                STATS_HERO_MINT
                            } else {
                                onHero.copy(alpha = 0.92f)
                            },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                ClampedFontScale(1.15f) {
                    StatsHeroSplitMoneyText(
                        formatted = formatDisplayMoney(primaryTotalCents, privacyMask),
                        privacyMask = privacyMask,
                        onHero = onHero,
                    )
                }
                Spacer(modifier = Modifier.height(JadeSpacing.lg))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White.copy(alpha = if (jade.isDark) 0.08f else 0.11f))
                        .padding(horizontal = JadeSpacing.md, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatsHeroMetricColumn(
                        label = "日均",
                        value = formatDisplayMoney(dailyAvgCents, privacyMask),
                        labelColor = onHero.copy(alpha = 0.76f),
                        valueColor = onHero,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .padding(horizontal = JadeSpacing.sm)
                            .width(0.5.dp)
                            .height(28.dp)
                            .background(Color.White.copy(alpha = 0.20f)),
                    )
                    StatsHeroMetricColumn(
                        label = counterpartLabel,
                        value = formatDisplayMoney(counterpartCents, privacyMask),
                        labelColor = onHero.copy(alpha = 0.76f),
                        valueColor = when {
                            !isIncome && counterpartCents > 0L -> STATS_HERO_POSITIVE
                            isIncome && counterpartCents > 0L -> STATS_HERO_NEGATIVE
                            else -> onHero.copy(alpha = 0.88f)
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .padding(horizontal = JadeSpacing.sm)
                            .width(0.5.dp)
                            .height(28.dp)
                            .background(Color.White.copy(alpha = 0.20f)),
                    )
                    StatsHeroMetricColumn(
                        label = "本期结余",
                        value = formatDisplayMoney(summary.netBalanceCents, privacyMask),
                        labelColor = onHero.copy(alpha = 0.76f),
                        valueColor = when {
                            summary.netBalanceCents > 0L -> STATS_HERO_POSITIVE
                            summary.netBalanceCents < 0L -> STATS_HERO_NEGATIVE
                            else -> onHero.copy(alpha = 0.88f)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun StatsHeroSplitMoneyText(
    formatted: String,
    privacyMask: Boolean,
    onHero: Color,
) {
    Text(
        text = buildAnnotatedString {
            if (!privacyMask && formatted.startsWith("¥")) {
                withStyle(
                    SpanStyle(
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Medium,
                        color = onHero.copy(alpha = 0.88f),
                    ),
                ) {
                    append("¥")
                }
                withStyle(
                    SpanStyle(
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                        color = onHero,
                    ),
                ) {
                    append(formatted.removePrefix("¥"))
                }
            } else {
                withStyle(
                    SpanStyle(
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                        color = onHero,
                    ),
                ) {
                    append(formatted)
                }
            }
        },
        style = MoneyHero.copy(fontSize = 34.sp, lineHeight = 40.sp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun StatsHeroFrostedPill(
    text: String,
    textColor: Color,
) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.16f))
            .padding(horizontal = 8.dp, vertical = 2.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StatsHeroMetricColumn(
    label: String,
    value: String,
    labelColor: Color,
    valueColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = labelColor,
            maxLines = 1,
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MoneyRow.copy(fontSize = 14.sp),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Compact tappable Top-5 color legend flow row paired with [com.evenau25.qingjian.ui.components.CategoryDonutChart]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CategoryDonutLegendRow(
    items: List<CategoryStatItem>,
    isIncome: Boolean,
    selectedIndex: Int?,
    onSelectIndex: (Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val jade = LocalJadeColors.current
    val primaryFallback = MaterialTheme.colorScheme.primary
    val topItems = items.take(5)

    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.xs),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        topItems.forEachIndexed { idx, item ->
            val dotColor = resolveBadgeColors(
                rawHex = item.colorHex,
                iconKey = item.iconKey,
                isIncome = isIncome,
                isDark = jade.isDark,
                fallback = primaryFallback,
            ).foreground
            val isSelected = selectedIndex == idx
            val chipBg = if (isSelected) {
                dotColor.copy(alpha = if (jade.isDark) 0.22f else 0.14f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
            val borderColor = if (isSelected) dotColor.copy(alpha = 0.55f) else jade.hairline
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(chipBg)
                    .border(JadeRadii.hairline, borderColor, CircleShape)
                    .clickable { onSelectIndex(if (isSelected) null else idx) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = item.categoryName,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (isSelected) dotColor else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = formatPercent(item.ratio),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isSelected) dotColor.copy(alpha = 0.90f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}
