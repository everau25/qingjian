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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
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
) {
    val haptic = LocalHapticFeedback.current
    val jade = LocalJadeColors.current
    val keyShape = RoundedCornerShape(14.dp)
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
            .padding(horizontal = JadeSpacing.md, vertical = JadeSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CalcDigitKey("7", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D7) }
            CalcDigitKey("8", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D8) }
            CalcDigitKey("9", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D9) }
            CalcOperatorKey("+", Modifier.weight(1f)) { tap(CalcKey.ADD) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CalcDigitKey("4", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D4) }
            CalcDigitKey("5", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D5) }
            CalcDigitKey("6", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D6) }
            CalcOperatorKey("−", Modifier.weight(1f)) { tap(CalcKey.SUB) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CalcDigitKey("1", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D1) }
            CalcDigitKey("2", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D2) }
            CalcDigitKey("3", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D3) }
            if (isEditMode) {
                CalcOperatorKey("C", Modifier.weight(1f)) { tap(CalcKey.CLEAR) }
            } else {
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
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
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CalcDigitKey(".", Modifier.weight(1f), jade.hairline) { tap(CalcKey.DOT) }
            CalcDigitKey("0", Modifier.weight(1f), jade.hairline) { tap(CalcKey.D0) }
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(50.dp)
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
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(50.dp)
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
                        fontSize = if (hasPendingOperator) 22.sp else 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = jade.onHeroCard,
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
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = modifier
            .height(50.dp)
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, hairline),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun CalcOperatorKey(
    label: String,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = modifier
            .height(50.dp)
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
