/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.lock

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/**
 * Custom Compose-only 4x3 PIN keypad for [AppLockOverlay] (zero system text input fields).
 * Adapts key height, corner radius, and spacing when [compact] is enabled for short windows.
 */
@Composable
internal fun PinKeypad(
    enabled: Boolean,
    showBiometric: Boolean,
    compact: Boolean,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onBiometric: () -> Unit,
) {
    val rows = listOf(
        listOf('1', '2', '3'),
        listOf('4', '5', '6'),
        listOf('7', '8', '9'),
    )
    val cellHeight = if (compact) 46.dp else 60.dp
    val rowGap = if (compact) 8.dp else 12.dp
    val corner = if (compact) 14.dp else 18.dp
    val digitStyle = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = if (compact) 0.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(rowGap),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterHorizontally),
            ) {
                row.forEach { digit ->
                    PinKeyCell(
                        enabled = enabled,
                        height = cellHeight,
                        cornerRadius = corner,
                        modifier = Modifier.weight(1f),
                        onClick = { onDigit(digit) },
                    ) {
                        Text(
                            text = digit.toString(),
                            style = digitStyle,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterHorizontally),
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                if (showBiometric) {
                    PinKeyCell(
                        enabled = enabled,
                        height = cellHeight,
                        cornerRadius = corner,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onBiometric,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Fingerprint,
                            contentDescription = "生物识别解锁",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(if (compact) 22.dp else 26.dp),
                        )
                    }
                }
            }
            PinKeyCell(
                enabled = enabled,
                height = cellHeight,
                cornerRadius = corner,
                modifier = Modifier.weight(1f),
                onClick = { onDigit('0') },
            ) {
                Text(
                    text = "0",
                    style = digitStyle,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
            PinKeyCell(
                enabled = enabled,
                height = cellHeight,
                cornerRadius = corner,
                modifier = Modifier.weight(1f),
                onClick = onBackspace,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Backspace,
                    contentDescription = "删除",
                    modifier = Modifier.size(if (compact) 20.dp else 22.dp),
                )
            }
        }
    }
}

@Composable
private fun PinKeyCell(
    enabled: Boolean,
    height: Dp,
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val jade = LocalJadeColors.current
    val shape = RoundedCornerShape(cornerRadius)
    Surface(
        modifier = modifier
            .height(height)
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = if (jade.isDark) 0.dp else 1.dp,
        border = BorderStroke(JadeRadii.hairline, jade.hairline),
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}
