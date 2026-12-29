/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.core.bookkeeping.CalcKey
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/**
 * Built-in 4×4 exact-arithmetic bookkeeping keypad.
 * The primary action key morphs into `=` whenever an un-evaluated operator is active.
 */
@Composable
fun CalculatorKeypad(
    hasPendingOperator: Boolean,
    isEditMode: Boolean,
    onKey: (CalcKey) -> Unit,
    onSaveAndContinue: () -> Unit,
    onPrimaryDone: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val jade = LocalJadeColors.current
    val keyHeight = if (compact) 40.dp else 50.dp
    val keySpacing = if (compact) 6.dp else 8.dp
    val keyShape = RoundedCornerShape(if (compact) 12.dp else 14.dp)
    val digitFontSize = if (compact) 17.sp else 20.sp
    val doneFontSize = when {
        hasPendingOperator && compact -> 19.sp
        hasPendingOperator -> 22.sp
        compact -> 14.sp
        else -> 15.sp
    }
    val iconSize = if (compact) 18.dp else 20.dp
    val verticalPadding = if (compact) JadeSpacing.xs else JadeSpacing.sm
    val primaryGradient = Brush.linearGradient(
        colors = listOf(jade.heroGradientStart, jade.heroGradientEnd),
        start = Offset(0f, 0f),
        end = Offset(180f, 140f),
    )

    fun tap(key: CalcKey) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onKey(key)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = JadeSpacing.md, vertical = verticalPadding),
        verticalArrangement = Arrangement.spacedBy(keySpacing),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(keySpacing)) {
            CalcDigitKey("7", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D7) }
            CalcDigitKey("8", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D8) }
            CalcDigitKey("9", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D9) }
            CalcOperatorKey("+", Modifier.weight(1f), keyHeight, keyShape, digitFontSize) { tap(CalcKey.ADD) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(keySpacing)) {
            CalcDigitKey("4", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D4) }
            CalcDigitKey("5", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D5) }
            CalcDigitKey("6", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D6) }
            CalcOperatorKey("−", Modifier.weight(1f), keyHeight, keyShape, digitFontSize) { tap(CalcKey.SUB) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(keySpacing)) {
            CalcDigitKey("1", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D1) }
            CalcDigitKey("2", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D2) }
            CalcDigitKey("3", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D3) }
            if (isEditMode) {
                CalcOperatorKey("C", Modifier.weight(1f), keyHeight, keyShape, digitFontSize) { tap(CalcKey.CLEAR) }
            } else {
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .height(keyHeight)
                        .clip(keyShape)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onSaveAndContinue()
                        },
                    shape = keyShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = "再记",
                            style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(keySpacing)) {
            CalcDigitKey(".", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.DOT) }
            CalcDigitKey("0", Modifier.weight(1f), jade.hairline, keyHeight, keyShape, digitFontSize) { tap(CalcKey.D0) }
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(keyHeight)
                    .clip(keyShape)
                    .clickable { tap(CalcKey.BACKSPACE) },
                shape = keyShape,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.5.dp, jade.hairline),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Backspace,
                        contentDescription = "退格",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(iconSize),
                    )
                }
            }
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(keyHeight)
                    .clip(keyShape)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onPrimaryDone()
                    },
                shape = keyShape,
                color = jade.heroCard,
                border = if (jade.isDark) BorderStroke(0.75.dp, jade.heroBorder) else null,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(primaryGradient),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (hasPendingOperator) "=" else "完成",
                        fontSize = doneFontSize,
                        fontWeight = FontWeight.SemiBold,
                        color = jade.onHeroCard,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun CalcDigitKey(
    label: String,
    modifier: Modifier,
    hairline: Color,
    keyHeight: Dp,
    shape: Shape,
    fontSize: TextUnit,
    onClick: () -> Unit,
) {
    Surface(
        modifier = modifier
            .height(keyHeight)
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, hairline),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                fontSize = fontSize,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CalcOperatorKey(
    label: String,
    modifier: Modifier,
    keyHeight: Dp,
    shape: Shape,
    fontSize: TextUnit,
    onClick: () -> Unit,
) {
    Surface(
        modifier = modifier
            .height(keyHeight)
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                fontSize = fontSize,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
            )
        }
    }
}
