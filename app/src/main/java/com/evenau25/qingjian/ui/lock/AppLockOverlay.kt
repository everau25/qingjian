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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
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
    val subtitleIsError = lockedOut || !errorText.isNullOrBlank()
    val onDigitPress: (Char) -> Unit = { digit ->
        if (keypadEnabled && pin.length < PIN_LENGTH) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            val next = pin + digit
            pin = next
            if (next.length == PIN_LENGTH) {
                onSubmitPin(next)
            }
        }
    }
    val onBackspacePress: () -> Unit = {
        if (keypadEnabled && pin.isNotEmpty()) pin = pin.dropLast(1)
    }
    val onBiometricPress: () -> Unit = {
        if (keypadEnabled) onRequestBiometric()
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
        ) {
            val isShortHeight = maxHeight < 520.dp
            val isTwoPaneLandscape = isShortHeight && maxWidth >= 480.dp && maxHeight < 440.dp

            if (isTwoPaneLandscape) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(JadeSpacing.lg),
                ) {
                    Column(
                        modifier = Modifier
                            .weight(0.9f)
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        LockOverlayHeader(
                            subtitle = subtitle,
                            subtitleIsError = subtitleIsError,
                            hasPin = hasPin,
                            pinLength = pin.length,
                            compact = true,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1.1f)
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        LockOverlayActionPane(
                            overlayMode = overlayMode,
                            keypadEnabled = keypadEnabled,
                            canUseBiometric = canUseBiometric,
                            compact = true,
                            onDigit = onDigitPress,
                            onBackspace = onBackspacePress,
                            onBiometric = onBiometricPress,
                            onExitApp = onExitApp,
                            onRecoverNoCredential = onRecoverNoCredential,
                        )
                    }
                }
            } else {
                val verticalPad = if (isShortHeight) JadeSpacing.md else JadeSpacing.xxl
                val horizontalPad = if (isShortHeight) JadeSpacing.lg else JadeSpacing.xxl
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight)
                        .padding(horizontal = horizontalPad, vertical = verticalPad),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = if (isShortHeight) {
                        Arrangement.spacedBy(JadeSpacing.md, Alignment.CenterVertically)
                    } else {
                        Arrangement.SpaceBetween
                    },
                ) {
                    LockOverlayHeader(
                        subtitle = subtitle,
                        subtitleIsError = subtitleIsError,
                        hasPin = hasPin,
                        pinLength = pin.length,
                        compact = isShortHeight,
                    )
                    LockOverlayActionPane(
                        overlayMode = overlayMode,
                        keypadEnabled = keypadEnabled,
                        canUseBiometric = canUseBiometric,
                        compact = isShortHeight,
                        onDigit = onDigitPress,
                        onBackspace = onBackspacePress,
                        onBiometric = onBiometricPress,
                        onExitApp = onExitApp,
                        onRecoverNoCredential = onRecoverNoCredential,
                    )
                }
            }
        }
    }
}

@Composable
private fun LockOverlayHeader(
    subtitle: String,
    subtitleIsError: Boolean,
    hasPin: Boolean,
    pinLength: Int,
    compact: Boolean,
) {
    val jade = LocalJadeColors.current
    val badgeSize = if (compact) 44.dp else 68.dp
    val badgeRadius = if (compact) 14.dp else 22.dp
    val iconSize = if (compact) 22.dp else 30.dp
    val spacing = if (compact) JadeSpacing.xs else JadeSpacing.md
    Column(
        modifier = Modifier.padding(top = if (compact) 0.dp else 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        Surface(
            modifier = Modifier.size(badgeSize),
            shape = RoundedCornerShape(badgeRadius),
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
                    modifier = Modifier.size(iconSize),
                )
            }
        }
        Text(
            text = "青笺记已锁定",
            style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = subtitle,
            style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = if (subtitleIsError) {
                jade.statusError
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (hasPin) {
            if (!compact) Spacer(modifier = Modifier.height(JadeSpacing.sm))
            Row(horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp)) {
                repeat(PIN_LENGTH) { idx ->
                    val filled = idx < pinLength
                    Box(
                        modifier = Modifier
                            .size(if (compact) 12.dp else 14.dp)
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
}

@Composable
private fun LockOverlayActionPane(
    overlayMode: AppLockOverlayMode,
    keypadEnabled: Boolean,
    canUseBiometric: Boolean,
    compact: Boolean,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onBiometric: () -> Unit,
    onExitApp: () -> Unit,
    onRecoverNoCredential: () -> Unit,
) {
    val jade = LocalJadeColors.current
    when (overlayMode) {
        AppLockOverlayMode.PIN_AND_BIOMETRIC,
        AppLockOverlayMode.PIN_ONLY,
        -> {
            PinKeypad(
                enabled = keypadEnabled,
                showBiometric = canUseBiometric,
                compact = compact,
                onDigit = onDigit,
                onBackspace = onBackspace,
                onBiometric = onBiometric,
            )
        }

        AppLockOverlayMode.BIOMETRIC_ONLY -> {
            Column(
                modifier = Modifier.padding(bottom = if (compact) JadeSpacing.xs else 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) JadeSpacing.sm else JadeSpacing.md),
            ) {
                Surface(
                    onClick = onBiometric,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    shadowElevation = if (jade.isDark) 0.dp else 4.dp,
                    modifier = Modifier.size(if (compact) 58.dp else 72.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Fingerprint,
                            contentDescription = "生物识别解锁",
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(if (compact) 30.dp else 36.dp),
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
                    .padding(bottom = if (compact) JadeSpacing.xs else 36.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) JadeSpacing.sm else JadeSpacing.md),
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
