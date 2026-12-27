/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.ui.components.LedgerCoverBadge
import com.evenau25.qingjian.ui.components.PrimaryTabTrailingActions
import com.evenau25.qingjian.ui.state.DayGroup
import com.evenau25.qingjian.ui.state.formatDayHeader
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.LocalDate
import java.time.YearMonth

@Composable
internal fun HomeTopBar(
    ledgerName: String,
    ledgerIconKey: String?,
    month: YearMonth,
    searchActive: Boolean,
    rootHealthy: Boolean?,
    onLedgerClick: () -> Unit,
    onPrevMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onMonthLabelClick: () -> Unit,
    onToggleSearch: () -> Unit,
    onOpenRootCenter: () -> Unit,
    onOpenMine: () -> Unit,
) {
    val jade = LocalJadeColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(start = JadeSpacing.lg, end = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = onLedgerClick,
            shape = CircleShape,
            color = if (jade.isDark) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface,
            border = BorderStroke(JadeRadii.hairline, jade.hairline),
            shadowElevation = if (jade.isDark) 0.dp else 1.dp,
        ) {
            Row(
                modifier = Modifier.padding(start = 7.dp, end = 9.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LedgerCoverBadge(
                    iconKey = ledgerIconKey,
                    name = ledgerName,
                    size = 20.dp,
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = ledgerName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "切换账本",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        IconButton(onClick = onPrevMonth, modifier = Modifier.size(30.dp)) {
            Icon(Icons.Rounded.ChevronLeft, contentDescription = "上个月", modifier = Modifier.size(18.dp))
        }
        Text(
            text = "${month.year}.${month.monthValue.toString().padStart(2, '0')}",
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onMonthLabelClick)
                .padding(horizontal = 3.dp, vertical = 6.dp),
        )
        IconButton(onClick = onNextMonth, modifier = Modifier.size(30.dp)) {
            Icon(Icons.Rounded.ChevronRight, contentDescription = "下个月", modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onToggleSearch, modifier = Modifier.size(38.dp)) {
            Icon(
                imageVector = if (searchActive) Icons.Rounded.Close else Icons.Rounded.Search,
                contentDescription = if (searchActive) "关闭搜索" else "搜索账单",
                tint = if (searchActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(21.dp),
            )
        }
        PrimaryTabTrailingActions(
            rootHealthy = rootHealthy,
            onOpenRootCenter = onOpenRootCenter,
            onOpenMine = onOpenMine,
        )
    }
}

@Composable
internal fun MultiSelectTopBar(
    selectedCount: Int,
    allSelected: Boolean,
    onClose: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onDeleteSelected: () -> Unit,
    pendingReviewSelectedCount: Int = 0,
    onConfirmSelectedPosted: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(horizontal = JadeSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = "退出多选")
        }
        Text("已选 $selectedCount 项", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        if (pendingReviewSelectedCount > 0) {
            TextButton(onClick = onConfirmSelectedPosted) {
                Text("确认入账($pendingReviewSelectedCount)", color = MaterialTheme.colorScheme.primary)
            }
        }
        TextButton(onClick = onToggleSelectAll) { Text(if (allSelected) "取消全选" else "全选") }
        IconButton(onClick = onDeleteSelected, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除选中", tint = LocalJadeColors.current.expense)
        }
    }
}

@Composable
internal fun DayStickyHeader(
    group: DayGroup,
    today: LocalDate,
    privacyMask: Boolean,
) {
    val jade = LocalJadeColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .height(34.dp)
            .padding(horizontal = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = formatDayHeader(group.date, today),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (group.netExpenseCents > 0L) {
                Text(
                    text = "支 ${formatDisplayMoney(group.netExpenseCents, privacyMask)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = jade.expense.copy(alpha = 0.88f),
                )
            }
            if (group.totalIncomeCents > 0L) {
                Text(
                    text = "收 ${formatDisplayMoney(group.totalIncomeCents, privacyMask)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = jade.income.copy(alpha = 0.88f),
                )
            }
        }
    }
}
