/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.lock

import android.os.SystemClock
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
import androidx.compose.material3.Button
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.delay

private const val PIN_LENGTH = 4

internal fun isPinKeypadEnabled(lockedOut: Boolean, isVerifying: Boolean): Boolean =
    !lockedOut && !isVerifying

internal fun shouldResetPinDots(errorSeq: Long, lastHandledSeq: Long, isLockedOut: Boolean): Boolean =
    (errorSeq > 0L && errorSeq != lastHandledSeq) || isLockedOut

internal enum class AppLockOverlayMode {
    PIN_AND_BIOMETRIC,
    PIN_ONLY,
    BIOMETRIC_ONLY,
    NO_CREDENTIAL_RECOVERY,
}

internal fun resolveAppLockOverlayMode(
    hasPin: Boolean,
    canUseBiometric: Boolean,
): AppLockOverlayMode = when {
    hasPin && canUseBiometric -> AppLockOverlayMode.PIN_AND_BIOMETRIC
    hasPin -> AppLockOverlayMode.PIN_ONLY
    canUseBiometric -> AppLockOverlayMode.BIOMETRIC_ONLY
    else -> AppLockOverlayMode.NO_CREDENTIAL_RECOVERY
}

/**
 * Full-screen cold-start/background lock gate supporting platform `android.hardware.biometrics.BiometricPrompt`
 * and an offline 4-digit PBKDF2-verified PIN keypad with 5-attempt / 30s monotonic lockout countdown.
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
    onRecoverNoCredential: () -> Unit = {},
    errorSeq: Long = 0L,
    isVerifying: Boolean = false,
    autoBiometricKey: Long = 0L,
) {
    val jade = LocalJadeColors.current
    val haptic = LocalHapticFeedback.current
    var pin by remember { mutableStateOf("") }
    var lastHandledErrorSeq by remember { mutableLongStateOf(0L) }
    var remainSec by remember(lockState.remainingLockoutMs, lockState.isLockedOut) {
        mutableLongStateOf(((lockState.remainingLockoutMs + 999L) / 1_000L).coerceAtLeast(0L))
    }

    BackHandler(enabled = true) { onExitApp() }

    LaunchedEffect(lockState.remainingLockoutMs, lockState.isLockedOut) {
        if (lockState.remainingLockoutMs <= 0L) {
            remainSec = 0L
            return@LaunchedEffect
        }
        val deadlineElapsed = SystemClock.elapsedRealtime() + lockState.remainingLockoutMs
        while (true) {
            val left = deadlineElapsed - SystemClock.elapsedRealtime()
            if (left <= 0L) {
                remainSec = 0L
                onRefreshLockState()
                break
            }
            remainSec = (left + 999L) / 1_000L
            delay(250L)
        }
    }

    LaunchedEffect(canUseBiometric, lockState.isLockedOut, autoBiometricKey) {
        if (canUseBiometric && !lockState.isLockedOut) {
            onRequestBiometric()
        }
    }

    LaunchedEffect(errorSeq, lockState.isLockedOut) {
        if (shouldResetPinDots(errorSeq, lastHandledErrorSeq, lockState.isLockedOut)) {
            pin = ""
            if (errorSeq > 0L && errorSeq != lastHandledErrorSeq) {
                lastHandledErrorSeq = errorSeq
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            }
        }
    }

    val lockedOut = remainSec > 0L
    val keypadEnabled = isPinKeypadEnabled(lockedOut = lockedOut, isVerifying = isVerifying)
    val overlayMode = resolveAppLockOverlayMode(hasPin = hasPin, canUseBiometric = canUseBiometric)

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
                Surface(
                    modifier = Modifier.size(68.dp),
                    shape = RoundedCornerShape(22.dp),
                    color = jade.heroCard,
                    shadowElevation = if (jade.isDark) 0.dp else 4.dp,
                    border = if (jade.isDark) BorderStroke(1.dp, jade.heroBorder) else null,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(jade.heroGradientStart, jade.heroGradientEnd),
                                    start = Offset(0f, 0f),
                                    end = Offset(180f, 180f),
                                ),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = jade.onHeroCard,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }
                Text(
                    text = "青笺记已锁定",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                val subtitle = when {
                    lockedOut -> "输错次数过多，请 ${remainSec}s 后重试"
                    isVerifying -> "正在验证 PIN 码…"
                    !errorText.isNullOrBlank() -> errorText
                    overlayMode == AppLockOverlayMode.PIN_AND_BIOMETRIC -> "请验证生物识别或输入 4 位 PIN"
                    overlayMode == AppLockOverlayMode.BIOMETRIC_ONLY -> "请验证指纹、面容或设备锁屏"
                    overlayMode == AppLockOverlayMode.NO_CREDENTIAL_RECOVERY ->
                        "未设置备用 PIN，且当前系统无可用生物识别或锁屏凭证"
                    else -> "请输入 4 位 PIN 码解锁"
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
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

            when (overlayMode) {
                AppLockOverlayMode.PIN_AND_BIOMETRIC,
                AppLockOverlayMode.PIN_ONLY,
                -> {
                    PinKeypad(
                        enabled = keypadEnabled,
                        showBiometric = canUseBiometric,
                        onDigit = { digit ->
                            if (keypadEnabled && pin.length < PIN_LENGTH) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                val next = pin + digit
                                pin = next
                                if (next.length == PIN_LENGTH) {
                                    onSubmitPin(next)
                                }
                            }
                        },
                        onBackspace = {
                            if (keypadEnabled && pin.isNotEmpty()) pin = pin.dropLast(1)
                        },
                        onBiometric = { if (keypadEnabled) onRequestBiometric() },
                    )
                }

                AppLockOverlayMode.BIOMETRIC_ONLY -> {
                    Column(
                        modifier = Modifier.padding(bottom = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                    ) {
                        Surface(
                            onClick = { if (keypadEnabled) onRequestBiometric() },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            shadowElevation = if (jade.isDark) 0.dp else 4.dp,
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

                AppLockOverlayMode.NO_CREDENTIAL_RECOVERY -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                    ) {
                        Text(
                            text = "为避免永久无法访问本地账本，可安全关闭应用锁并进入，随后请在「外观与安全」重新设置 4 位 PIN。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Button(
                            onClick = onRecoverNoCredential,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("安全关闭应用锁并进入")
                        }
                        TextButton(onClick = onExitApp) {
                            Text("退出应用")
                        }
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
    val jade = LocalJadeColors.current
    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = modifier
            .height(60.dp)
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
