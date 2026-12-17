/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Circular vector icon badge keyed by immutable category/account `iconKey`. */
@Composable
fun GlyphBadge(
    icon: ImageVector,
    tint: Color,
    containerColor: Color,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    val iconSize = (size.value * 0.5f).coerceIn(12f, 28f).dp
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(iconSize),
        )
    }
}

/**
 * Circular monogram badge with `includeFontPadding = false` and trimmed centered line height
 * so single glyphs stay visually centered within 0.5px at any diameter (16dp–48dp).
 */
@Composable
fun MonogramBadge(
    letter: String,
    tint: Color,
    containerColor: Color,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    val glyph = letter.trim().take(1).ifEmpty { "•" }
    val fontSizeSp = (size.value * 0.42f).coerceIn(9f, 22f).sp
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = glyph,
            color = tint,
            maxLines = 1,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontSize = fontSizeSp,
                lineHeight = fontSizeSp,
                fontWeight = FontWeight.SemiBold,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
                lineHeightStyle = LineHeightStyle(
                    alignment = LineHeightStyle.Alignment.Center,
                    trim = LineHeightStyle.Trim.Both,
                ),
            ),
        )
    }
}
