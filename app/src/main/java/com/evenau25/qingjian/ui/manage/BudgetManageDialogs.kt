/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PieChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.data.prefs.WeekStartDay
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetAlertLevel
import com.evenau25.qingjian.domain.model.BudgetStatusItem
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.usecase.BudgetCycleCalculator
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.formatBudgetCycleRange
import com.evenau25.qingjian.ui.state.formatBudgetRemainingAndDaily
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.LocalDate

/** Compact top settings card configuring monthly budget start day (1–31) and week start day. */
@Composable
internal fun BudgetCycleSettingsCard(
    today: LocalDate,
    monthStartDay: Int,
    weekStartDay: WeekStartDay,
    onClickMonthStartDay: () -> Unit,
    onSelectWeekStartDay: (WeekStartDay) -> Unit,
) {
    val jade = LocalJadeColors.current
    val safeStartDay = BudgetCycleCalculator.normalizeMonthStartDay(monthStartDay)
    val monthWindow = remember(today, safeStartDay) {
        BudgetCycleCalculator.resolveMonthlyCycle(today, safeStartDay)
    }
    val weekWindow = remember(today, weekStartDay) {
        BudgetCycleCalculator.resolveWeeklyCycle(today, weekStartDay.toDayOfWeek())
    }
    val monthRange = formatBudgetCycleRange(monthWindow.startDate, monthWindow.endInclusiveDate).orEmpty()
    val weekRange = formatBudgetCycleRange(weekWindow.startDate, weekWindow.endInclusiveDate).orEmpty()

    PaperCard {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onClickMonthStartDay)
                    .padding(horizontal = JadeSpacing.lg, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "每月起始日",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "当前周期 $monthRange · 仅作用于预算",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "每月 ${safeStartDay} 日",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = "选择每月预算起始日",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            PaperHairlineDivider(startIndent = JadeSpacing.lg, endIndent = JadeSpacing.lg)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = JadeSpacing.lg, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "每周起始日",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "本周区间 $weekRange",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(JadeRadii.hairline, jade.hairline),
                ) {
                    Row(modifier = Modifier.padding(2.dp)) {
                        listOf(
                            WeekStartDay.MONDAY to "周一",
                            WeekStartDay.SUNDAY to "周日",
                        ).forEach { (option, label) ->
                            val selected = weekStartDay == option
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                                    .clickable { if (!selected) onSelectWeekStartDay(option) }
                                    .padding(horizontal = 12.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onPrimary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Single budget item card displaying cadence tag, cycle window, spend/limit, remaining daily, and bar. */
@Composable
internal fun BudgetStatusCard(
    budget: Budget,
    category: Category?,
    status: BudgetStatusItem?,
    privacyMask: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val label = budgetDisplayTitle(budget, category?.name)
    val cycleRange = formatBudgetCycleRange(status?.cycleStartDate, status?.cycleEndDate)
    val periodTag = if (cycleRange != null) {
        "${budgetPeriodDisplayLabel(budget.periodType)} · $cycleRange"
    } else {
        budgetPeriodDisplayLabel(budget.periodType)
    }
    val rawRatio = status?.ratio ?: 0.0
    val ratio = if (rawRatio.isFinite()) rawRatio.toFloat().coerceIn(0f, 1f) else 0f
    val barColor = when {
        status?.overBudget == true -> jade.statusError
        status?.alertLevel == BudgetAlertLevel.WARNING || rawRatio >= 0.8 -> jade.statusWarn
        else -> MaterialTheme.colorScheme.primary
    }

    PaperCard {
        Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (category != null) {
                    val badgeColors = resolveBadgeColors(
                        rawHex = category.colorHex,
                        iconKey = category.iconKey,
                        isIncome = false,
                        isDark = jade.isDark,
                        fallback = MaterialTheme.colorScheme.primary,
                    )
                    GlyphBadge(
                        icon = iconForKey(category.iconKey),
                        tint = badgeColors.foreground,
                        containerColor = badgeColors.container,
                        containerBottomColor = badgeColors.containerBottom,
                        borderColor = badgeColors.border,
                        artworkRes = resolveCategoryArtworkRes(category.iconKey, isIncome = false),
                        size = 42.dp,
                    )
                } else {
                    GlyphBadge(
                        icon = Icons.Rounded.PieChart,
                        tint = MaterialTheme.colorScheme.primary,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        size = 42.dp,
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Text(
                                text = periodTag,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                    }
                    Text(
                        text = if (status != null) {
                            "已用 ${formatDisplayMoney(status.spentCents, privacyMask)} / 限额 ${formatDisplayMoney(budget.limitCents, privacyMask)}"
                        } else {
                            "限额 ${formatDisplayMoney(budget.limitCents, privacyMask)}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (status != null) {
                        Text(
                            text = formatBudgetRemainingAndDaily(status, privacyMask),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = when {
                                status.overBudget -> jade.statusError
                                status.alertLevel == BudgetAlertLevel.WARNING -> jade.statusWarn
                                else -> MaterialTheme.colorScheme.primary
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Rounded.Edit, contentDescription = "编辑预算")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除预算", tint = jade.statusError)
                }
            }
            if (status != null) {
                Spacer(Modifier.height(10.dp))
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                ) {
                    if (status.spentCents > 0L) {
                        val fillWidth = (maxWidth * ratio).coerceAtLeast(6.dp).coerceAtMost(maxWidth)
                        Box(
                            modifier = Modifier
                                .width(fillWidth)
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .background(barColor),
                        )
                    }
                }
            }
        }
    }
}

/** 1–31 day grid picker for the global monthly budget start day, gated on [LocalAppLocked]. */
@Composable
internal fun MonthStartDayPickerDialog(
    initialDay: Int,
    today: LocalDate,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    var draftDay by remember(initialDay) {
        mutableIntStateOf(BudgetCycleCalculator.normalizeMonthStartDay(initialDay))
    }
    val previewWindow = remember(today, draftDay) {
        BudgetCycleCalculator.resolveMonthlyCycle(today, draftDay)
    }
    val previewRange = formatBudgetCycleRange(previewWindow.startDate, previewWindow.endInclusiveDate).orEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.CalendarToday, contentDescription = null) },
        title = { Text("每月预算起始日") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "遇小月自动按月底计算，仅作用于预算周期（首页与统计页账单仍按自然月汇总）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "当前周期：$previewRange（每月 ${draftDay} 日起）",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (rowStart in 1..31 step 7) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (offset in 0 until 7) {
                                val day = rowStart + offset
                                if (day <= 31) {
                                    val selected = day == draftDay
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(34.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(
                                                if (selected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.surfaceContainerLow
                                                },
                                            )
                                            .clickable { draftDay = day },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "$day",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (selected) {
                                                MaterialTheme.colorScheme.onPrimary
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                        )
                                    }
                                } else {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = { TextButton(onClick = { onConfirm(draftDay) }) { Text("确定") } },
    )
}

@Composable
internal fun BudgetSectionHeader(title: String, subtitle: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp, start = 2.dp, end = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
