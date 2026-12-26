/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/** Calm Warm Paper empty-state card supporting an optional transparent editorial illustration. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EmptyStateCard(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    @DrawableRes illustrationRes: Int? = null,
    subtitle: String? = null,
    primaryActionLabel: String? = null,
    onPrimaryAction: (() -> Unit)? = null,
    secondaryActions: List<Pair<String, () -> Unit>> = emptyList(),
) {
    val jade = LocalJadeColors.current
    PaperCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = JadeSpacing.xl, vertical = JadeSpacing.xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (illustrationRes != null) {
                Box(
                    modifier = Modifier
                        .size(width = 168.dp, height = 128.dp)
                        .then(
                            if (jade.isDark) {
                                Modifier.background(
                                    Brush.radialGradient(
                                        colors = listOf(
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                            Color.Transparent,
                                        ),
                                    ),
                                )
                            } else {
                                Modifier
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(id = illustrationRes),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(width = 152.dp, height = 116.dp),
                    )
                }
            } else {
                GlyphBadge(
                    icon = icon,
                    tint = MaterialTheme.colorScheme.primary,
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                    size = 52.dp,
                )
            }
            Spacer(modifier = Modifier.height(JadeSpacing.md))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(JadeSpacing.xs))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            if (!primaryActionLabel.isNullOrBlank() && onPrimaryAction != null) {
                Spacer(modifier = Modifier.height(JadeSpacing.lg))
                Button(
                    onClick = onPrimaryAction,
                    shape = CircleShape,
                ) {
                    Text(text = primaryActionLabel)
                }
            }
            if (secondaryActions.isNotEmpty()) {
                Spacer(modifier = Modifier.height(JadeSpacing.md))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
                ) {
                    for ((label, action) in secondaryActions) {
                        OutlinedButton(
                            onClick = action,
                            shape = CircleShape,
                            border = BorderStroke(JadeRadii.hairline, MaterialTheme.colorScheme.outline),
                        ) {
                            Text(text = label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

/** Non-blocking inline error banner with retry action. */
@Composable
fun ErrorRetryCard(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) {
    val jade = LocalJadeColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(JadeRadii.input),
        color = jade.expenseContainer,
        border = BorderStroke(JadeRadii.hairline, jade.expense.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = JadeSpacing.md, vertical = JadeSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = jade.expense,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(JadeSpacing.sm))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRetry) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(text = "重试")
            }
            if (onDismiss != null) {
                TextButton(onClick = onDismiss) {
                    Text(text = "关闭")
                }
            }
        }
    }
}

/** Shader-free warm tonal pulsing placeholder. */
@Composable
fun ShimmerBox(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 8.dp,
) {
    val transition = rememberInfiniteTransition(label = "paper_pulse")
    val alpha by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 0.85f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "paper_pulse_alpha",
    )
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = alpha)),
    )
}

@Composable
fun SummarySkeletonCard(modifier: Modifier = Modifier) {
    PaperCard(modifier = modifier, cornerRadius = JadeRadii.hero) {
        Column(modifier = Modifier.padding(JadeSpacing.lg)) {
            ShimmerBox(modifier = Modifier.width(72.dp).height(14.dp))
            Spacer(modifier = Modifier.height(JadeSpacing.sm))
            ShimmerBox(modifier = Modifier.width(168.dp).height(34.dp), cornerRadius = 10.dp)
            Spacer(modifier = Modifier.height(JadeSpacing.md))
            ShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp), cornerRadius = 3.dp)
            Spacer(modifier = Modifier.height(JadeSpacing.lg))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(JadeSpacing.lg)) {
                ShimmerBox(modifier = Modifier.weight(1f).height(28.dp))
                ShimmerBox(modifier = Modifier.weight(1f).height(28.dp))
            }
        }
    }
}

@Composable
fun DayGroupSkeletonCard(modifier: Modifier = Modifier, rowCount: Int = 3) {
    PaperCard(modifier = modifier) {
        Column(modifier = Modifier.padding(JadeSpacing.lg)) {
            repeat(rowCount) { index ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = JadeSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShimmerBox(modifier = Modifier.size(40.dp), cornerRadius = 20.dp)
                    Spacer(modifier = Modifier.width(JadeSpacing.md))
                    Column(modifier = Modifier.weight(1f)) {
                        ShimmerBox(modifier = Modifier.width(120.dp).height(15.dp))
                        Spacer(modifier = Modifier.height(6.dp))
                        ShimmerBox(modifier = Modifier.width(88.dp).height(12.dp))
                    }
                    ShimmerBox(modifier = Modifier.width(64.dp).height(16.dp))
                }
                if (index < rowCount - 1) {
                    Spacer(modifier = Modifier.height(JadeSpacing.sm))
                }
            }
        }
    }
}

@Composable
fun ChartSkeletonCard(modifier: Modifier = Modifier) {
    PaperCard(modifier = modifier) {
        Column(modifier = Modifier.padding(JadeSpacing.lg)) {
            ShimmerBox(modifier = Modifier.width(96.dp).height(16.dp))
            Spacer(modifier = Modifier.height(JadeSpacing.md))
            ShimmerBox(modifier = Modifier.fillMaxWidth().height(176.dp), cornerRadius = 14.dp)
        }
    }
}
