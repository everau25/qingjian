/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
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
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/**
 * Shared two-tier overflow-proof multi-select bar used by both Home and Account Detail screens:
 * - Row 1: Close, selection count, optional batch confirm-posted button, and delete icon button.
 * - Row 2: Horizontally scrollable quick-select pills ("全选今日" / "全选所有") and optional "清空".
 */
@Composable
internal fun TransactionMultiSelectBar(
    selectedCount: Int,
    todayCount: Int,
    totalCount: Int,
    todaySelected: Boolean,
    allSelected: Boolean,
    onClose: () -> Unit,
    onToggleSelectToday: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onDeleteSelected: () -> Unit,
    pendingReviewSelectedCount: Int = 0,
    onConfirmSelectedPosted: () -> Unit = {},
    busy: Boolean = false,
) {
    val jade = LocalJadeColors.current
    val deleteEnabled = selectedCount > 0 && !busy
    val pillShape = RoundedCornerShape(JadeRadii.chip)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .heightIn(min = 56.dp)
                .padding(horizontal = JadeSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onClose,
                enabled = !busy,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "退出多选",
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (busy) 0.38f else 1f),
                )
            }
            Text(
                text = "已选 $selectedCount 项",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (pendingReviewSelectedCount > 0) {
                TextButton(
                    onClick = onConfirmSelectedPosted,
                    enabled = !busy,
                ) {
                    Text(
                        text = "确认入账($pendingReviewSelectedCount)",
                        color = if (busy) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.38f)
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        maxLines = 1,
                    )
                }
            }
            IconButton(
                onClick = onDeleteSelected,
                enabled = deleteEnabled,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "删除选中",
                    tint = if (deleteEnabled) jade.expense else jade.expense.copy(alpha = 0.35f),
                )
            }
        }
        PaperHairlineDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
        ) {
            MultiSelectQuickPill(
                label = if (todaySelected) "取消今日 ($todayCount)" else "全选今日 ($todayCount)",
                selected = todaySelected,
                enabled = todayCount > 0 && !busy,
                shape = pillShape,
                onClick = onToggleSelectToday,
            )
            MultiSelectQuickPill(
                label = if (allSelected) "取消全选" else "全选所有 ($totalCount)",
                selected = allSelected,
                enabled = totalCount > 0 && !busy,
                shape = pillShape,
                onClick = onToggleSelectAll,
            )
            if (selectedCount > 0 && !todaySelected && !allSelected) {
                Box(
                    modifier = Modifier
                        .clip(pillShape)
                        .clickable(enabled = !busy, onClick = onClearSelection)
                        .heightIn(min = 34.dp)
                        .padding(horizontal = JadeSpacing.sm, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "清空",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (busy) 0.4f else 1f),
                        maxLines = 1,
                    )
                }
            }
        }
        PaperHairlineDivider()
    }
}

@Composable
private fun MultiSelectQuickPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val containerColor = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.65f)
        selected -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        selected -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val borderColor = when {
        !enabled -> jade.hairline.copy(alpha = 0.6f)
        selected -> MaterialTheme.colorScheme.primary.copy(alpha = if (jade.isDark) 0.55f else 0.35f)
        else -> jade.hairline
    }
    Surface(
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(JadeRadii.hairline, borderColor),
    ) {
        Row(
            modifier = Modifier
                .clickable(enabled = enabled, onClick = onClick)
                .heightIn(min = 34.dp)
                .padding(horizontal = JadeSpacing.md, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(JadeSpacing.xs),
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = contentColor,
                maxLines = 1,
            )
        }
    }
}
