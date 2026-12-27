/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.PendingActions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/**
 * Edit-mode banner shown when inspecting a `REVIEW` transaction so the user can explicitly opt in
 * to posting on save without violating `BUG-023b` (no silent state change when only editing text).
 */
@Composable
internal fun EditReviewStateBanner(
    effectiveState: TransactionReviewState,
    onToggleTarget: (TransactionReviewState) -> Unit,
) {
    val jade = LocalJadeColors.current
    val willPost = effectiveState == TransactionReviewState.POSTED
    val containerColor = if (willPost) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.tertiaryContainer
    }
    val accentColor = if (willPost) MaterialTheme.colorScheme.primary else jade.statusWarn
    val contentColor = if (willPost) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = JadeSpacing.lg, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (willPost) Icons.Rounded.CheckCircle else Icons.Rounded.PendingActions,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = if (willPost) "保存后将正式入账并更新余额" else "当前待核对（未计入余额与统计）",
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Surface(
                onClick = {
                    val next = if (willPost) TransactionReviewState.REVIEW else TransactionReviewState.POSTED
                    onToggleTarget(next)
                },
                shape = CircleShape,
                color = if (willPost) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.primary,
            ) {
                Text(
                    text = if (willPost) "保持待核对" else "保存并入账",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (willPost) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
    }
}

/** Compact edit-mode metadata chip toggling between `POSTED` and `REVIEW`. */
@Composable
internal fun EditReviewStateChip(
    effectiveState: TransactionReviewState,
    onToggleTarget: (TransactionReviewState) -> Unit,
) {
    val jade = LocalJadeColors.current
    val isReview = effectiveState == TransactionReviewState.REVIEW
    val containerColor = if (isReview) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val tint = if (isReview) jade.statusWarn else MaterialTheme.colorScheme.primary
    val borderColor = if (isReview) jade.statusWarn.copy(alpha = 0.40f) else jade.hairline
    Surface(
        onClick = {
            val next = if (isReview) TransactionReviewState.POSTED else TransactionReviewState.REVIEW
            onToggleTarget(next)
        },
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(0.5.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (isReview) Icons.Rounded.PendingActions else Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(15.dp),
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = if (isReview) "状态: 待核对" else "状态: 已入账",
                style = MaterialTheme.typography.bodyMedium,
                color = if (isReview) jade.statusWarn else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}
