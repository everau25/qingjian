/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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

/** Tri-state semantic visual state for Pure-Root automatic bookkeeping health. */
enum class RootShieldVisualState {
    HEALTHY,
    PAUSED,
    ATTENTION,
}

/** Maps nullable [rootHealthy] (`true` = healthy, `null` = paused/off, `false` = attention) cleanly. */
fun resolveRootShieldVisualState(rootHealthy: Boolean?): RootShieldVisualState = when (rootHealthy) {
    true -> RootShieldVisualState.HEALTHY
    null -> RootShieldVisualState.PAUSED
    false -> RootShieldVisualState.ATTENTION
}

/**
 * Whether HomeScreen should display the gentle one-tap Pure-Root recovery banner at the top.
 * Mirrors `CaptureSettingsSnapshot.anyCaptureEnabled`: shows when either foreground auto-capture
 * OR bank/wallet notification listening (with >= 1 enabled source) is active and [rootHealthy] is `false`.
 */
fun shouldShowHomeRootRecoveryBanner(
    autoBookkeepingEnabled: Boolean,
    rootHealthy: Boolean?,
    bankNotifyEnabled: Boolean = false,
    hasEnabledBankNotifySources: Boolean = false,
): Boolean = (autoBookkeepingEnabled || (bankNotifyEnabled && hasEnabledBankNotifySources)) &&
    rootHealthy == false

/**
 * Calm dedicated Pure-Root status shield button placed beside the clean Settings gear:
 * - HEALTHY: jade-green VerifiedUser shield on soft primaryContainer squircle.
 * - PAUSED: muted gray Shield outline on quiet surface squircle.
 * - ATTENTION: warm amber GppMaybe shield on soft tertiaryContainer squircle.
 * Never renders unread-style notification dots.
 */
@Composable
fun RootStatusShieldButton(
    rootHealthy: Boolean?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    val visualState = resolveRootShieldVisualState(rootHealthy)
    val (icon, tint, container, border, desc) = when (visualState) {
        RootShieldVisualState.HEALTHY -> ShieldStyle(
            icon = Icons.Rounded.VerifiedUser,
            tint = jade.statusHealthy,
            container = MaterialTheme.colorScheme.primaryContainer.copy(alpha = if (jade.isDark) 0.85f else 0.92f),
            border = jade.statusHealthy.copy(alpha = 0.24f),
            contentDescription = "纯 Root 自动记账运行中，点击进入纯 Root 中心",
        )
        RootShieldVisualState.ATTENTION -> ShieldStyle(
            icon = Icons.Rounded.GppMaybe,
            tint = jade.statusWarn,
            container = MaterialTheme.colorScheme.tertiaryContainer,
            border = jade.statusWarn.copy(alpha = 0.36f),
            contentDescription = "纯 Root 自动记账未就绪，点击检测恢复",
        )
        RootShieldVisualState.PAUSED -> ShieldStyle(
            icon = Icons.Outlined.Shield,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            container = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.88f),
            border = jade.hairline,
            contentDescription = "纯 Root 自动记账已暂停，点击进入纯 Root 中心",
        )
    }

    Box(
        modifier = modifier
            .size(width = 42.dp, height = 44.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.size(34.dp),
            shape = RoundedCornerShape(11.dp),
            color = container,
            border = BorderStroke(JadeRadii.hairline, border),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = desc,
                    tint = tint,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** Shared top-right trailing action cluster for all 4 primary tabs: Root shield + clean Settings gear. */
@Composable
fun PrimaryTabTrailingActions(
    rootHealthy: Boolean?,
    onOpenRootCenter: () -> Unit,
    onOpenMine: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        RootStatusShieldButton(
            rootHealthy = rootHealthy,
            onClick = onOpenRootCenter,
        )
        MineEntryButton(
            rootHealthy = rootHealthy,
            onClick = onOpenMine,
        )
    }
}

/** Gentle warm amber one-tap recovery banner shown at the top of HomeScreen when Root needs attention. */
@Composable
fun RootRecoveryBanner(
    onOpenRootCenter: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    Surface(
        onClick = onOpenRootCenter,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(JadeRadii.input),
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = if (jade.isDark) 0.90f else 0.95f),
        border = BorderStroke(JadeRadii.hairline, jade.statusWarn.copy(alpha = 0.34f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = JadeSpacing.md, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(jade.statusWarn.copy(alpha = if (jade.isDark) 0.22f else 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.GppMaybe,
                    contentDescription = null,
                    tint = jade.statusWarn,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(modifier = Modifier.width(JadeSpacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "纯 Root 自动记账未就绪",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "点击一键检测权限与守卫恢复",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.80f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.width(JadeSpacing.sm))
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(jade.statusWarn.copy(alpha = if (jade.isDark) 0.24f else 0.14f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "去检测",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = jade.statusWarn,
                )
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = jade.statusWarn,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

private data class ShieldStyle(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tint: androidx.compose.ui.graphics.Color,
    val container: androidx.compose.ui.graphics.Color,
    val border: androidx.compose.ui.graphics.Color,
    val contentDescription: String,
)
