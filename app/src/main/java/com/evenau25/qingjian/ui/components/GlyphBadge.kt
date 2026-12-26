/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Soft squircle category/account icon badge.
 * Renders full-color illustrated WebP [artworkRes] (centered cleanly with no color tint) when
 * provided, falling back seamlessly to a crisp tinted Material vector [icon].
 */
@Composable
fun GlyphBadge(
    icon: ImageVector,
    tint: Color,
    containerColor: Color,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
    @DrawableRes artworkRes: Int? = null,
    containerBottomColor: Color? = null,
    borderColor: Color? = null,
) {
    val cornerRadius = (size.value * 0.34f).coerceIn(8f, 20f).dp
    val shape = RoundedCornerShape(cornerRadius)
    val effectiveBottom = containerBottomColor ?: containerColor.copy(alpha = (containerColor.alpha * 0.72f).coerceAtLeast(0.05f))
    val effectiveBorder = borderColor ?: tint.copy(alpha = if (containerColor.alpha > 0.85f) 0f else 0.16f)

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(Brush.verticalGradient(listOf(containerColor, effectiveBottom)))
            .then(
                if (effectiveBorder.alpha > 0.01f) {
                    Modifier.border(width = 0.5.dp, color = effectiveBorder, shape = shape)
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (artworkRes != null) {
            val artSize = (size.value * 0.74f).coerceIn(18f, 44f).dp
            Image(
                painter = painterResource(id = artworkRes),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(artSize),
            )
        } else {
            val iconSize = (size.value * 0.50f).coerceIn(12f, 28f).dp
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(iconSize),
            )
        }
    }
}
