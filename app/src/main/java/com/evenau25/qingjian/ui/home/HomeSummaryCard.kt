/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.PieChartOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import com.evenau25.qingjian.domain.model.BudgetAlertLevel
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.BudgetStatusItem
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.state.HomeSummary
import com.evenau25.qingjian.ui.state.formatBudgetCycleRange
import com.evenau25.qingjian.ui.state.formatBudgetRemainingAndDaily
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.formatSignedDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import com.evenau25.qingjian.ui.theme.MoneyRow
import kotlin.math.roundToInt

private val HERO_MINT = Color(0xFF7CF0D6)
private val HERO_AMBER = Color(0xFFFFD17A)
private val HERO_CORAL = Color(0xFFFF9B95)
private val HERO_POSITIVE = Color(0xFF86F5C4)
private val HERO_NEGATIVE = Color(0xFFFFB0AA)

internal enum class HomeBudgetDisplayMode {
    MONTHLY,
    WEEKLY,
}

internal data class ResolvedHomeBudgetDisplay(
    val activeBudget: BudgetStatusItem,
    val canToggle: Boolean,
    val activeMode: HomeBudgetDisplayMode,
)

internal fun resolveHomeBudgetDisplay(
    monthlyBudget: BudgetStatusItem?,
    weeklyBudget: BudgetStatusItem?,
    preferredMode: HomeBudgetDisplayMode,
): ResolvedHomeBudgetDisplay? {
    val validMonthly = monthlyBudget?.takeIf { it.limitCents > 0L }
    val validWeekly = weeklyBudget?.takeIf { it.limitCents > 0L }
    return when {
        validMonthly != null && validWeekly != null -> ResolvedHomeBudgetDisplay(
            activeBudget = if (preferredMode == HomeBudgetDisplayMode.WEEKLY) validWeekly else validMonthly,
            canToggle = true,
            activeMode = preferredMode,
        )
        validMonthly != null -> ResolvedHomeBudgetDisplay(validMonthly, false, HomeBudgetDisplayMode.MONTHLY)
        validWeekly != null -> ResolvedHomeBudgetDisplay(validWeekly, false, HomeBudgetDisplayMode.WEEKLY)
        else -> null
    }
}

internal fun formatHomeBudgetTitle(budget: BudgetStatusItem): String {
    val base = if (budget.budget.periodType == BudgetPeriodType.WEEKLY) "每周总预算" else "月度总预算"
    val startDate = budget.cycleStartDate
    val showRange = budget.budget.periodType == BudgetPeriodType.WEEKLY ||
        (startDate != null && startDate.dayOfMonth != 1)
    val range = if (showRange) formatBudgetCycleRange(startDate, budget.cycleEndDate) else null
    return if (range != null) "$base $range" else base
}

internal fun formatHomeBudgetDetailLine(budget: BudgetStatusItem, privacyMask: Boolean): String =
    formatBudgetRemainingAndDaily(budget, privacyMask)

/** Elevated diagonal Jade-Gradient monthly summary hero card with translucent bamboo ink corner art. */
@Composable
fun HomeSummaryCard(
    summary: HomeSummary,
    privacyMask: Boolean,
    modifier: Modifier = Modifier,
    onOpenBudgets: (() -> Unit)? = null,
) {
    val jade = LocalJadeColors.current
    val onHero = jade.onHeroCard
    val shape = RoundedCornerShape(JadeRadii.hero)
    val gradient = Brush.linearGradient(
        colors = listOf(jade.heroGradientStart, jade.heroGradientEnd),
        start = Offset(0f, 0f),
        end = Offset(900f, 600f),
    )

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
                painter = painterResource(id = R.drawable.art_hero_bamboo_ink),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(width = 164.dp, height = 128.dp)
                    .padding(top = 2.dp, end = 2.dp)
                    .alpha(if (jade.isDark) 0.16f else 0.14f),
            )
            Column(modifier = Modifier.padding(JadeSpacing.lg)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
                ) {
                    Text(
                        text = "本月支出",
                        style = MaterialTheme.typography.bodyMedium,
                        color = onHero.copy(alpha = 0.82f),
                    )
                    if (summary.totalDiscountCents > 0L) {
                        val discountLabel = if (privacyMask) {
                            "本月已省"
                        } else {
                            "本月已省 ${formatDisplayMoney(summary.totalDiscountCents, privacyMask = false)}"
                        }
                        HeroFrostedPill(text = discountLabel, textColor = HERO_MINT)
                    }
                    if (summary.refundedCents > 0L) {
                        val refundLabel = if (privacyMask) {
                            "已扣退款"
                        } else {
                            "已扣退款 ${formatDisplayMoney(summary.refundedCents, privacyMask = false)}"
                        }
                        HeroFrostedPill(text = refundLabel, textColor = onHero.copy(alpha = 0.92f))
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                ClampedFontScale(1.15f) {
                    val formatted = formatDisplayMoney(summary.netExpenseCents, privacyMask)
                    val boldHero = SpanStyle(fontSize = 34.sp, fontWeight = FontWeight.Bold, color = onHero)
                    Text(
                        text = buildAnnotatedString {
                            if (!privacyMask && formatted.startsWith("¥")) {
                                withStyle(SpanStyle(fontSize = 22.sp, fontWeight = FontWeight.Medium, color = onHero.copy(alpha = 0.88f))) {
                                    append("¥")
                                }
                                withStyle(boldHero) { append(formatted.removePrefix("¥")) }
                            } else {
                                withStyle(boldHero) { append(formatted) }
                            }
                        },
                        style = MoneyHero.copy(fontSize = 34.sp, lineHeight = 40.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                var preferredBudgetMode by rememberSaveable { mutableStateOf(HomeBudgetDisplayMode.MONTHLY) }
                val budgetDisplay = resolveHomeBudgetDisplay(
                    monthlyBudget = summary.overallBudget,
                    weeklyBudget = summary.weeklyOverallBudget,
                    preferredMode = preferredBudgetMode,
                )
                if (budgetDisplay != null) {
                    Spacer(modifier = Modifier.height(JadeSpacing.md))
                    HeroInlineBudgetBar(
                        display = budgetDisplay,
                        privacyMask = privacyMask,
                        onHero = onHero,
                        onToggleMode = {
                            preferredBudgetMode = if (budgetDisplay.activeMode == HomeBudgetDisplayMode.MONTHLY) {
                                HomeBudgetDisplayMode.WEEKLY
                            } else {
                                HomeBudgetDisplayMode.MONTHLY
                            }
                        },
                        onOpenBudgets = onOpenBudgets,
                    )
                } else if (onOpenBudgets != null) {
                    Spacer(modifier = Modifier.height(JadeSpacing.md))
                    HeroBudgetSetupRow(
                        onHero = onHero,
                        isDark = jade.isDark,
                        onOpenBudgets = onOpenBudgets,
                    )
                }
                Spacer(modifier = Modifier.height(JadeSpacing.lg))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White.copy(alpha = if (jade.isDark) 0.08f else 0.11f))
                        .padding(horizontal = JadeSpacing.md, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SummaryMetricColumn(
                        label = "本月收入",
                        value = formatSignedDisplayMoney(summary.totalIncomeCents, privacyMask),
                        labelColor = onHero.copy(alpha = 0.76f),
                        valueColor = if (summary.totalIncomeCents > 0L) HERO_POSITIVE else onHero.copy(alpha = 0.88f),
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .padding(horizontal = JadeSpacing.md)
                            .width(0.5.dp)
                            .height(28.dp)
                            .background(Color.White.copy(alpha = 0.20f)),
                    )
                    SummaryMetricColumn(
                        label = "本月结余",
                        value = formatDisplayMoney(summary.netBalanceCents, privacyMask),
                        labelColor = onHero.copy(alpha = 0.76f),
                        valueColor = when {
                            summary.netBalanceCents > 0L -> HERO_POSITIVE
                            summary.netBalanceCents < 0L -> HERO_NEGATIVE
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
private fun HeroFrostedPill(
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
private fun HeroBudgetSetupRow(
    onHero: Color,
    isDark: Boolean,
    onOpenBudgets: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = if (isDark) 0.07f else 0.10f))
            .clickable(onClick = onOpenBudgets)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.PieChartOutline,
            contentDescription = null,
            tint = HERO_MINT.copy(alpha = 0.92f),
            modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = "预算管理",
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            color = onHero.copy(alpha = 0.86f),
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "去设置",
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            color = HERO_MINT,
        )
        Spacer(modifier = Modifier.width(2.dp))
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = "设置预算",
            tint = HERO_MINT,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun HeroInlineBudgetBar(
    display: ResolvedHomeBudgetDisplay,
    privacyMask: Boolean,
    onHero: Color,
    onToggleMode: () -> Unit,
    onOpenBudgets: (() -> Unit)? = null,
) {
    val budget = display.activeBudget
    val safeRatio = if (budget.ratio.isFinite()) budget.ratio.coerceAtLeast(0.0) else 0.0
    val pct = (safeRatio * 100.0).roundToInt()
    val fillFraction = safeRatio.toFloat().coerceIn(0f, 1f)
    val barColor = when (budget.alertLevel) {
        BudgetAlertLevel.NORMAL -> HERO_MINT
        BudgetAlertLevel.WARNING -> HERO_AMBER
        BudgetAlertLevel.EXCEEDED -> HERO_CORAL
    }
    val pctText = if (budget.remainingCents >= 0L) "已用 $pct%" else "超支 $pct%"
    val barModifier = if (onOpenBudgets != null) {
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onOpenBudgets)
            .padding(vertical = 2.dp)
    } else {
        Modifier.fillMaxWidth()
    }
    Column(modifier = barModifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = formatHomeBudgetTitle(budget),
                    style = MaterialTheme.typography.labelMedium,
                    color = onHero.copy(alpha = 0.84f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (display.canToggle) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.18f))
                            .clickable(onClick = onToggleMode)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (display.activeMode == HomeBudgetDisplayMode.MONTHLY) "月 ⇄ 周" else "周 ⇄ 月",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = HERO_MINT,
                            maxLines = 1,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.width(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = pctText,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (budget.alertLevel == BudgetAlertLevel.NORMAL) {
                        onHero.copy(alpha = 0.90f)
                    } else {
                        barColor
                    },
                    maxLines = 1,
                )
                if (onOpenBudgets != null) {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = onHero.copy(alpha = 0.70f),
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(7.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.18f)),
        ) {
            if (budget.spentCents > 0L) {
                val targetWidth = (maxWidth * fillFraction).coerceAtLeast(8.dp).coerceAtMost(maxWidth)
                Box(
                    modifier = Modifier
                        .width(targetWidth)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(barColor),
                )
            }
        }
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = formatHomeBudgetDetailLine(budget, privacyMask),
            style = MaterialTheme.typography.labelSmall,
            color = if (budget.alertLevel == BudgetAlertLevel.NORMAL) {
                onHero.copy(alpha = 0.84f)
            } else {
                barColor
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SummaryMetricColumn(
    label: String,
    value: String,
    labelColor: Color,
    valueColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Text(text = label, style = MaterialTheme.typography.labelMedium, color = labelColor)
        Spacer(modifier = Modifier.height(2.dp))
        Text(text = value, style = MoneyRow, color = valueColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
