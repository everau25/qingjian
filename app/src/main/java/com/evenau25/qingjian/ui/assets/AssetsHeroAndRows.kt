/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.assets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.vector.ImageVector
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
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.ui.components.AccountBadge
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.SectionHeaderRow
import com.evenau25.qingjian.ui.components.StatusPill
import com.evenau25.qingjian.ui.state.AccountGroup
import com.evenau25.qingjian.ui.state.NetWorthSummary
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import com.evenau25.qingjian.ui.theme.MoneyRow
import kotlin.math.roundToInt

private val HERO_MINT = Color(0xFF7CF0D6)
private val HERO_CORAL = Color(0xFFFF9B95)
private val HERO_LIABILITY_TEXT = Color(0xFFFFB0AA)

/** Jade-gradient Net Worth hero card with vault artwork, asset/liability ratio bar, and quick actions. */
@Composable
internal fun NetWorthHeroCard(
    summary: NetWorthSummary,
    privacyMask: Boolean,
    onOpenTransfer: () -> Unit,
    onAddAccount: () -> Unit,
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

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = jade.heroCard,
        contentColor = onHero,
        border = if (jade.isDark) BorderStroke(1.dp, jade.heroBorder) else null,
        tonalElevation = 0.dp,
        shadowElevation = if (jade.isDark) 0.dp else 4.dp,
    ) {
        Box(modifier = Modifier.fillMaxWidth().clip(shape).background(gradient)) {
            Image(
                painter = painterResource(id = R.drawable.art_hero_assets_vault),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(width = 164.dp, height = 126.dp)
                    .padding(top = 2.dp, end = 2.dp)
                    .alpha(if (jade.isDark) 0.16f else 0.14f),
            )
            Column(modifier = Modifier.padding(JadeSpacing.lg)) {
                Text("净资产", style = MaterialTheme.typography.bodyMedium, color = onHero.copy(alpha = 0.82f))
                Spacer(modifier = Modifier.height(6.dp))
                ClampedFontScale(1.15f) {
                    HeroSplitMoneyText(formatDisplayMoney(summary.netWorthCents, privacyMask), privacyMask, onHero)
                }
                Spacer(modifier = Modifier.height(JadeSpacing.md))
                AssetLiabilityRatioBar(summary.totalAssetsCents, summary.totalLiabilitiesCents, privacyMask, onHero)
                Spacer(modifier = Modifier.height(JadeSpacing.md))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White.copy(alpha = if (jade.isDark) 0.08f else 0.11f))
                        .padding(horizontal = JadeSpacing.md, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("总资产", style = MaterialTheme.typography.labelMedium, color = onHero.copy(alpha = 0.78f))
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = formatDisplayMoney(summary.totalAssetsCents, privacyMask),
                            style = MoneyRow,
                            color = onHero,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .padding(horizontal = JadeSpacing.md)
                            .width(0.5.dp)
                            .height(28.dp)
                            .background(Color.White.copy(alpha = 0.20f)),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text("总负债", style = MaterialTheme.typography.labelMedium, color = onHero.copy(alpha = 0.78f))
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = formatDisplayMoney(summary.totalLiabilitiesCents, privacyMask),
                            style = MoneyRow,
                            color = if (summary.totalLiabilitiesCents > 0L) HERO_LIABILITY_TEXT else onHero,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(JadeSpacing.md))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm)) {
                    HeroQuickActionChip(Icons.Rounded.SwapHoriz, "账户间转账", jade.isDark, onHero, onOpenTransfer, Modifier.weight(1f))
                    HeroQuickActionChip(Icons.Rounded.Add, "添加账户", jade.isDark, onHero, onAddAccount, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun HeroSplitMoneyText(formatted: String, privacyMask: Boolean, onHero: Color) {
    val prefix = when {
        !privacyMask && formatted.startsWith("-¥") -> "-¥"
        !privacyMask && formatted.startsWith("¥") -> "¥"
        else -> null
    }
    Text(
        text = buildAnnotatedString {
            if (prefix != null) {
                withStyle(SpanStyle(fontSize = 22.sp, fontWeight = FontWeight.Medium, color = onHero.copy(alpha = 0.88f))) {
                    append(prefix)
                }
                withStyle(SpanStyle(fontSize = 34.sp, fontWeight = FontWeight.Bold, color = onHero)) {
                    append(formatted.removePrefix(prefix))
                }
            } else {
                withStyle(SpanStyle(fontSize = 34.sp, fontWeight = FontWeight.Bold, color = onHero)) {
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
private fun AssetLiabilityRatioBar(
    totalAssetsCents: Long,
    totalLiabilitiesCents: Long,
    privacyMask: Boolean,
    onHero: Color,
) {
    val safeAssets = totalAssetsCents.coerceAtLeast(0L).toDouble()
    val safeLiab = totalLiabilitiesCents.coerceAtLeast(0L).toDouble()
    val sum = safeAssets + safeLiab
    val assetRatio = when {
        sum <= 0.0 || safeLiab <= 0.0 -> 1f
        safeAssets <= 0.0 -> 0f
        else -> (safeAssets / sum).toFloat().coerceIn(0.06f, 0.94f)
    }
    val statusLabel = when {
        privacyMask -> "资产负债结构"
        safeLiab <= 0.0 && safeAssets > 0.0 -> "零负债 · 资产结构健康"
        sum <= 0.0 -> "添加账户后自动统计资产占比"
        else -> {
            val liabPct = ((safeLiab / sum) * 100.0).roundToInt().coerceIn(1, 99)
            "资产占比 ${100 - liabPct}% · 负债 $liabPct%"
        }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(statusLabel, style = MaterialTheme.typography.labelSmall, color = onHero.copy(alpha = 0.78f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(modifier = Modifier.height(5.dp))
        Row(
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.16f)),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (sum <= 0.0) {
                Box(modifier = Modifier.fillMaxWidth().fillMaxHeight().clip(CircleShape).background(HERO_MINT.copy(alpha = 0.45f)))
            } else {
                if (assetRatio > 0f) {
                    Box(modifier = Modifier.weight(assetRatio).fillMaxHeight().clip(CircleShape).background(HERO_MINT))
                }
                val liabRatio = (1f - assetRatio).coerceAtLeast(0f)
                if (safeLiab > 0.0 && liabRatio > 0f) {
                    Box(modifier = Modifier.weight(liabRatio).fillMaxHeight().clip(CircleShape).background(HERO_CORAL))
                }
            }
        }
    }
}

@Composable
private fun HeroQuickActionChip(
    icon: ImageVector,
    label: String,
    isDark: Boolean,
    onHero: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(Color.White.copy(alpha = if (isDark) 0.10f else 0.15f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = HERO_MINT, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium), color = onHero, maxLines = 1)
    }
}

/** Grouped accounts card using authentic brand badges and credit-limit indicators. */
@Composable
internal fun AccountGroupCard(
    group: AccountGroup,
    privacyMask: Boolean,
    channelsByAccountId: Map<Long, String>,
    onOpenAccount: (Long) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        SectionHeaderRow(title = group.label, trailingText = formatDisplayMoney(group.subtotalCents, privacyMask))
        PaperCard {
            group.accounts.forEachIndexed { index, account ->
                AccountListRow(
                    account = account,
                    channelText = channelsByAccountId[account.id],
                    privacyMask = privacyMask,
                    onClick = { onOpenAccount(account.id) },
                )
                if (index < group.accounts.lastIndex) {
                    PaperHairlineDivider(startIndent = 70.dp, endIndent = JadeSpacing.lg)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AccountListRow(
    account: Account,
    channelText: String?,
    privacyMask: Boolean,
    onClick: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val isLiability = account.accountType == AccountType.LIABILITY
    val creditLimit = account.creditLimitCents?.takeIf { isLiability && it > 0L }
    val cycleSubtitle = buildCreditCycleText(account.billDay, account.repayDay)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AccountBadge(account = account, size = 42.dp)
        Spacer(modifier = Modifier.width(JadeSpacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = account.name,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!channelText.isNullOrBlank() || !account.includeInNetWorth || cycleSubtitle != null) {
                Spacer(modifier = Modifier.height(3.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (!channelText.isNullOrBlank()) {
                        ChannelMicroBadge(channelText)
                    }
                    if (cycleSubtitle != null) {
                        Text(
                            text = cycleSubtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }
                    if (!account.includeInNetWorth) {
                        StatusPill(
                            text = "不计入净资产",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        )
                    }
                }
            }
            if (creditLimit != null) {
                Spacer(modifier = Modifier.height(6.dp))
                CreditUsageMiniBar(account.balanceCents.coerceAtLeast(0L), creditLimit, privacyMask)
            }
        }
        Spacer(modifier = Modifier.width(JadeSpacing.sm))
        Text(
            text = formatDisplayMoney(account.balanceCents, privacyMask),
            style = MoneyRow,
            color = if (isLiability && account.balanceCents > 0L) jade.expense else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        Spacer(modifier = Modifier.width(4.dp))
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun ChannelMicroBadge(channelText: String) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.78f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.Bolt,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(11.dp),
        )
        Spacer(modifier = Modifier.width(2.dp))
        Text(
            text = channelText,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CreditUsageMiniBar(usedCents: Long, limitCents: Long, privacyMask: Boolean) {
    val jade = LocalJadeColors.current
    val ratio = if (limitCents > 0L) (usedCents.toDouble() / limitCents.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
    val barColor = when {
        ratio >= 0.85f -> jade.expense
        ratio >= 0.60f -> jade.statusWarn
        else -> MaterialTheme.colorScheme.primary
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainer),
        ) {
            if (usedCents > 0L) {
                val targetWidth = (maxWidth * ratio).coerceAtLeast(4.dp).coerceAtMost(maxWidth)
                Box(modifier = Modifier.width(targetWidth).fillMaxHeight().clip(CircleShape).background(barColor))
            }
        }
        Spacer(modifier = Modifier.height(2.dp))
        val available = (limitCents - usedCents).coerceAtLeast(0L)
        Text(
            text = if (privacyMask) "额度 ****" else "可用 ${formatDisplayMoney(available, false)} / 额 ${formatDisplayMoney(limitCents, false)}",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun buildCreditCycleText(billDay: Int?, repayDay: Int?): String? {
    val parts = buildList {
        if (billDay != null && billDay in 1..31) add("账单${billDay}日")
        if (repayDay != null && repayDay in 1..31) add("还款${repayDay}日")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}
