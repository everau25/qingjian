/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.PieChart
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecognitionTask
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.LedgerCoverBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.RootShieldVisualState
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveRootShieldVisualState
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val HERO_MINT_ACCENT = Color(0xFF7CF0D6)
private val HERO_AMBER_ACCENT = Color(0xFFFFD580)
private val MINE_LAST_TASK_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

/** Pure status copy resolver preventing switch-vs-status contradiction in [MineRootHeroCard]. */
internal fun resolveMineRootStatusLabel(
    rootHealthy: Boolean?,
    autoBookkeepingEnabled: Boolean,
    rootAuthorized: Boolean,
): String = when {
    rootHealthy == true && autoBookkeepingEnabled -> "运行中 · 纯 Root 自动记账"
    rootHealthy == true && !autoBookkeepingEnabled -> "银行通知守卫运行中 · 前台总闸已关"
    rootHealthy == false && !rootAuthorized -> "待授权 Root 权限"
    rootHealthy == false -> "守卫需检测或恢复"
    else -> "已暂停 · 点击配置纯 Root 守卫"
}

@Composable
internal fun MineRootHeroCard(
    rootHealthy: Boolean?,
    rootAuthorized: Boolean,
    overlayAllowed: Boolean,
    autoBookkeepingEnabled: Boolean,
    enabledAppsCount: Int,
    totalApps: Int,
    lastTask: RecognitionTask?,
    lastTaskMaskedMessage: String?,
    zoneId: ZoneId,
    onOpenRootCenter: () -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onActionClick: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val shieldState = resolveRootShieldVisualState(rootHealthy)
    val isHeroJade = shieldState == RootShieldVisualState.HEALTHY
    val isAttention = shieldState == RootShieldVisualState.ATTENTION
    val shape = RoundedCornerShape(JadeRadii.hero)

    val shieldIcon = when (shieldState) {
        RootShieldVisualState.HEALTHY -> Icons.Rounded.VerifiedUser
        RootShieldVisualState.ATTENTION -> Icons.Rounded.GppMaybe
        RootShieldVisualState.PAUSED -> Icons.Outlined.Shield
    }
    val statusLabel = resolveMineRootStatusLabel(
        rootHealthy = rootHealthy,
        autoBookkeepingEnabled = autoBookkeepingEnabled,
        rootAuthorized = rootAuthorized,
    )
    val surfaceColor = when (shieldState) {
        RootShieldVisualState.HEALTHY -> jade.heroCard
        RootShieldVisualState.ATTENTION -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = if (jade.isDark) 0.52f else 0.78f)
        RootShieldVisualState.PAUSED -> MaterialTheme.colorScheme.surface
    }
    val borderStroke = when (shieldState) {
        RootShieldVisualState.HEALTHY -> if (jade.isDark) BorderStroke(1.dp, jade.heroBorder) else null
        RootShieldVisualState.ATTENTION -> BorderStroke(JadeRadii.hairline, jade.statusWarn.copy(alpha = 0.42f))
        RootShieldVisualState.PAUSED -> BorderStroke(JadeRadii.hairline, jade.hairline)
    }
    val titleColor = if (isHeroJade) jade.onHeroCard else MaterialTheme.colorScheme.onSurface
    val subColor = if (isHeroJade) jade.onHeroCard.copy(alpha = 0.82f) else MaterialTheme.colorScheme.onSurfaceVariant
    val (statusColor, badgeBg) = when (shieldState) {
        RootShieldVisualState.HEALTHY -> {
            val accent = if (autoBookkeepingEnabled) HERO_MINT_ACCENT else HERO_AMBER_ACCENT
            accent to Color.White.copy(alpha = 0.16f)
        }
        RootShieldVisualState.ATTENTION -> jade.statusWarn to jade.statusWarn.copy(alpha = 0.16f)
        RootShieldVisualState.PAUSED -> MaterialTheme.colorScheme.onSurfaceVariant to MaterialTheme.colorScheme.surfaceContainerLow
    }

    Surface(
        onClick = onOpenRootCenter,
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = surfaceColor,
        contentColor = titleColor,
        border = borderStroke,
        tonalElevation = 0.dp,
        shadowElevation = if (jade.isDark) 0.dp else if (isHeroJade) 4.dp else 1.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .then(
                    if (isHeroJade) {
                        Modifier.background(
                            Brush.linearGradient(
                                colors = listOf(jade.heroGradientStart, jade.heroGradientEnd),
                                start = Offset(0f, 0f),
                                end = Offset(900f, 600f),
                            ),
                        )
                    } else {
                        Modifier
                    },
                ),
        ) {
            if (isHeroJade) {
                Image(
                    painter = painterResource(id = R.drawable.art_hero_bamboo_ink),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(width = 148.dp, height = 112.dp)
                        .padding(top = 2.dp, end = 2.dp)
                        .alpha(if (jade.isDark) 0.15f else 0.13f),
                )
            }
            Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(shape = RoundedCornerShape(14.dp), color = badgeBg, modifier = Modifier.size(44.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(shieldIcon, contentDescription = null, tint = statusColor, modifier = Modifier.size(22.dp))
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "纯 Root 自动记账",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = titleColor,
                        )
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = autoBookkeepingEnabled,
                        onCheckedChange = onToggleAuto,
                        colors = if (isHeroJade) {
                            SwitchDefaults.colors(
                                checkedThumbColor = jade.heroGradientEnd,
                                checkedTrackColor = HERO_MINT_ACCENT,
                                checkedBorderColor = Color.Transparent,
                                uncheckedThumbColor = Color.White.copy(alpha = 0.85f),
                                uncheckedTrackColor = Color.Black.copy(alpha = 0.24f),
                                uncheckedBorderColor = Color.White.copy(alpha = 0.48f),
                            )
                        } else {
                            SwitchDefaults.colors()
                        },
                    )
                }
                Spacer(Modifier.height(12.dp))
                val detailBg = when {
                    isHeroJade -> Color.White.copy(alpha = if (jade.isDark) 0.09f else 0.13f)
                    isAttention -> MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                    else -> MaterialTheme.colorScheme.surfaceContainerLow
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(detailBg)
                        .padding(horizontal = JadeSpacing.md, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "已监听 $enabledAppsCount/$totalApps 个支付应用 · 零无障碍",
                            style = MaterialTheme.typography.bodySmall,
                            color = subColor,
                        )
                        lastTask?.let { task ->
                            val pkg = task.origin.substringAfter(':', task.origin)
                            val label = PaymentApps.byPackage(pkg)?.label ?: "手动"
                            val ts = LocalDateTime.ofInstant(Instant.ofEpochMilli(task.updatedAtMs), zoneId)
                                .format(MINE_LAST_TASK_FMT)
                            Text(
                                text = "上次：$label · ${lastTaskMaskedMessage ?: task.message} · $ts",
                                style = MaterialTheme.typography.bodySmall,
                                color = subColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = "进入纯 Root 中心",
                        tint = subColor,
                    )
                }
                if (!rootAuthorized || !overlayAllowed) {
                    Spacer(Modifier.height(10.dp))
                    MineHeroInlineAlertStrip(
                        isHeroJade = isHeroJade,
                        needsRoot = !rootAuthorized,
                        onActionClick = onActionClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun MineHeroInlineAlertStrip(
    isHeroJade: Boolean,
    needsRoot: Boolean,
    onActionClick: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val stripBg = if (isHeroJade) {
        Color(0xFFFFC966).copy(alpha = if (jade.isDark) 0.16f else 0.20f)
    } else {
        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.82f)
    }
    val stripBorder = if (isHeroJade) {
        HERO_AMBER_ACCENT.copy(alpha = 0.36f)
    } else {
        jade.statusWarn.copy(alpha = 0.30f)
    }
    val iconTint = if (isHeroJade) HERO_AMBER_ACCENT else jade.statusWarn
    val textColor = if (isHeroJade) jade.onHeroCard else MaterialTheme.colorScheme.onTertiaryContainer
    val pillBg = if (isHeroJade) HERO_AMBER_ACCENT else jade.statusWarn
    val pillText = if (isHeroJade) Color(0xFF2B1D05) else Color.White

    Surface(
        onClick = onActionClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = stripBg,
        border = BorderStroke(JadeRadii.hairline, stripBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = if (needsRoot) "需完成 Root 授权检测" else "悬浮窗未授权，无法弹出确认卡",
                style = MaterialTheme.typography.bodySmall,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Surface(shape = CircleShape, color = pillBg) {
                Text(
                    text = if (needsRoot) "一键检测" else "去授权",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = pillText,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}

/** Boutique 2x2 colorful bento grid for Categories, Ledgers, Budgets, and Recurring rules. */
@Composable
internal fun MineManagementBentoGrid(
    categoryCount: Int,
    ledgerCount: Int,
    activeLedger: Ledger?,
    budgetCount: Int,
    enabledRecurringCount: Int,
    onOpenCategories: () -> Unit,
    onOpenLedgers: () -> Unit,
    onOpenBudgets: () -> Unit,
    onOpenRecurring: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val coral = resolveBadgeColors("#E85D75", isDark = jade.isDark)
    val gold = resolveBadgeColors("#E69524", isDark = jade.isDark)
    val sky = resolveBadgeColors("#3B82F6", isDark = jade.isDark)

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MineBentoTile(
                title = "分类管理",
                subtitle = "自定义收支分类与插画",
                countPill = "$categoryCount 类",
                pillTint = coral.foreground,
                pillBg = coral.container,
                onClick = onOpenCategories,
                modifier = Modifier.weight(1f),
            ) {
                GlyphBadge(Icons.Rounded.Category, coral.foreground, coral.container, size = 40.dp, artworkRes = R.drawable.ic_art_cat_shopping, containerBottomColor = coral.containerBottom, borderColor = coral.border)
            }
            MineBentoTile(
                title = "多账本管理",
                subtitle = "当前：${activeLedger?.name ?: "日常账本"}",
                countPill = "$ledgerCount 本",
                pillTint = MaterialTheme.colorScheme.primary,
                pillBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                onClick = onOpenLedgers,
                modifier = Modifier.weight(1f),
            ) {
                LedgerCoverBadge(iconKey = activeLedger?.iconKey, name = activeLedger?.name, size = 40.dp)
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MineBentoTile(
                title = "预算管理",
                subtitle = "按月或按周设置限额与起始日",
                countPill = "$budgetCount 项",
                pillTint = gold.foreground,
                pillBg = gold.container,
                onClick = onOpenBudgets,
                modifier = Modifier.weight(1f),
            ) {
                GlyphBadge(Icons.Rounded.PieChart, gold.foreground, gold.container, size = 40.dp, artworkRes = R.drawable.ic_art_acc_savings, containerBottomColor = gold.containerBottom, borderColor = gold.border)
            }
            MineBentoTile(
                title = "周期记账",
                subtitle = "房租工资到期自动入账",
                countPill = "$enabledRecurringCount 条",
                pillTint = sky.foreground,
                pillBg = sky.container,
                onClick = onOpenRecurring,
                modifier = Modifier.weight(1f),
            ) {
                GlyphBadge(Icons.Rounded.Repeat, sky.foreground, sky.container, size = 40.dp, artworkRes = R.drawable.ic_art_mine_recurring, containerBottomColor = sky.containerBottom, borderColor = sky.border)
            }
        }
    }
}

@Composable
private fun MineBentoTile(
    title: String,
    subtitle: String,
    countPill: String,
    pillTint: Color,
    pillBg: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badge: @Composable () -> Unit,
) {
    PaperCard(modifier = modifier, onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                badge()
                Surface(shape = CircleShape, color = pillBg) {
                    Text(
                        text = countPill,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = pillTint,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
