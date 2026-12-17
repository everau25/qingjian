/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.lock

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.delay

private const val PIN_LENGTH = 4

/**
 * Full-screen cold-start lock gate supporting platform `android.hardware.biometrics.BiometricPrompt`
 * and an offline 4-digit PBKDF2-verified PIN keypad with 5-attempt / 30s lockout countdown.
 */
@Composable
fun AppLockOverlay(
    lockState: AppLockState,
    hasPin: Boolean,
    canUseBiometric: Boolean,
    errorText: String?,
    onRequestBiometric: () -> Unit,
    onSubmitPin: (String) -> Unit,
    onRefreshLockState: () -> Unit,
    onExitApp: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val haptic = LocalHapticFeedback.current
    var pin by remember { mutableStateOf("") }
    var remainSec by remember(lockState.lockoutUntilMs, lockState.remainingLockoutMs) {
        mutableLongStateOf(((lockState.remainingLockoutMs + 999L) / 1_000L).coerceAtLeast(0L))
    }

    BackHandler(enabled = true) { onExitApp() }

    LaunchedEffect(lockState.lockoutUntilMs, lockState.isLockedOut) {
        while (lockState.lockoutUntilMs > 0L) {
            val left = lockState.lockoutUntilMs - System.currentTimeMillis()
            if (left <= 0L) {
                remainSec = 0L
                onRefreshLockState()
                break
            }
            remainSec = (left + 999L) / 1_000L
            delay(500L)
        }
    }

    LaunchedEffect(canUseBiometric, lockState.isLockedOut) {
        if (canUseBiometric && !lockState.isLockedOut) {
            onRequestBiometric()
        }
    }

    LaunchedEffect(errorText) {
        if (errorText != null) {
            pin = ""
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    val lockedOut = remainSec > 0L

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = JadeSpacing.xxl, vertical = JadeSpacing.xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.padding(top = 36.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(30.dp),
                    )
                }
                Text(
                    text = "青笺记已锁定",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                val subtitle = when {
                    lockedOut -> "输错次数过多，请 ${remainSec}s 后重试"
                    !errorText.isNullOrBlank() -> errorText
                    hasPin && canUseBiometric -> "请验证生物识别或输入 4 位 PIN"
                    canUseBiometric -> "请验证指纹、面容或设备锁屏"
                    else -> "请输入 4 位 PIN 码解锁"
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (lockedOut || !errorText.isNullOrBlank()) {
                        jade.statusError
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (hasPin) {
                    Spacer(modifier = Modifier.height(JadeSpacing.sm))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        repeat(PIN_LENGTH) { idx ->
                            val filled = idx < pin.length
                            Box(
                                modifier = Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (filled) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        },
                                    ),
                            )
                        }
                    }
                }
            }

            if (hasPin) {
                PinKeypad(
                    enabled = !lockedOut,
                    showBiometric = canUseBiometric,
                    onDigit = { digit ->
                        if (pin.length < PIN_LENGTH) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            val next = pin + digit
                            pin = next
                            if (next.length == PIN_LENGTH) {
                                onSubmitPin(next)
                            }
                        }
                    },
                    onBackspace = {
                        if (pin.isNotEmpty()) pin = pin.dropLast(1)
                    },
                    onBiometric = onRequestBiometric,
                )
            } else {
                Column(
                    modifier = Modifier.padding(bottom = 48.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                ) {
                    Surface(
                        onClick = { if (!lockedOut) onRequestBiometric() },
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(72.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Fingerprint,
                                contentDescription = "生物识别解锁",
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(36.dp),
                            )
                        }
                    }
                    TextButton(onClick = onExitApp) {
                        Text("退出应用")
                    }
                }
            }
        }
    }
}

@Composable
private fun PinKeypad(
    enabled: Boolean,
    showBiometric: Boolean,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onBiometric: () -> Unit,
) {
    val rows = listOf(
        listOf('1', '2', '3'),
        listOf('4', '5', '6'),
        listOf('7', '8', '9'),
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            ) {
                row.forEach { digit ->
                    PinKeyCell(
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                        onClick = { onDigit(digit) },
                    ) {
                        Text(
                            text = digit.toString(),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                if (showBiometric) {
                    PinKeyCell(enabled = enabled, modifier = Modifier.fillMaxWidth(), onClick = onBiometric) {
                        Icon(
                            imageVector = Icons.Rounded.Fingerprint,
                            contentDescription = "生物识别解锁",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                }
            }
            PinKeyCell(enabled = enabled, modifier = Modifier.weight(1f), onClick = { onDigit('0') }) {
                Text(
                    text = "0",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Medium,
                )
            }
            PinKeyCell(enabled = enabled, modifier = Modifier.weight(1f), onClick = onBackspace) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Backspace,
                    contentDescription = "删除",
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun PinKeyCell(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier
            .height(60.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}
