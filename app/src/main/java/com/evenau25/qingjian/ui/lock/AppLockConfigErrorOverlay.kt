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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.model.AppLockStorageFailureKind
import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import com.evenau25.qingjian.domain.usecase.CorruptionRecoveryResult
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class AppLockConfigErrorMode {
    IO_RETRY_ONLY,
    CORRUPTION_BIOMETRIC_RESET,
    CORRUPTION_NO_CREDENTIAL_RESET,
}

internal fun resolveAppLockConfigErrorMode(
    failure: AppLockStorageFailureKind,
    canUseBiometric: Boolean,
): AppLockConfigErrorMode = when (failure) {
    AppLockStorageFailureKind.IO_ERROR -> AppLockConfigErrorMode.IO_RETRY_ONLY
    AppLockStorageFailureKind.CORRUPTED -> if (canUseBiometric) {
        AppLockConfigErrorMode.CORRUPTION_BIOMETRIC_RESET
    } else {
        AppLockConfigErrorMode.CORRUPTION_NO_CREDENTIAL_RESET
    }
}

internal const val MSG_CORRUPTION_RECOVERED_SNACKBAR: String =
    "已重置损坏的配置文件，应用锁已暂时关闭（账本数据完好），请前往「外观与安全」重设 4 位 PIN"

internal fun formatCorruptionRecoveryError(result: CorruptionRecoveryResult): String? = when (result) {
    is CorruptionRecoveryResult.Recovered -> null
    CorruptionRecoveryResult.RequiresSystemAuth -> "检测到系统生物识别或锁屏凭证，请先完成系统身份验证再重置"
    is CorruptionRecoveryResult.LockedOut -> {
        val sec = ((result.state.remainingLockoutMs + 999L) / 1_000L).coerceAtLeast(1L)
        "输错次数过多，请 ${sec}s 后再试"
    }
    is CorruptionRecoveryResult.NotCorrupted -> "配置文件当前可读，已按原有应用锁设置重新校验"
    CorruptionRecoveryResult.StaleGeneration -> "验证已失效，请重新验证"
    is CorruptionRecoveryResult.Failed -> when (result.failure) {
        AppLockStorageFailureKind.IO_ERROR -> "存储 I/O 异常，重置未完成，请稍后重试读取"
        AppLockStorageFailureKind.CORRUPTED -> "配置文件重置失败，请重试"
    }
}

internal suspend fun executeLockConfigRetry(
    lockUseCase: AppLockUseCase,
    prefsRepo: AppPreferencesRepository,
    onStateUpdated: (AppLockState, String?) -> Unit,
) {
    val st = withContext(Dispatchers.IO) { lockUseCase.currentState() }
    val err = if (!st.hasStorageFailure) {
        withContext(Dispatchers.IO) { prefsRepo.refreshFromStorage() }
        null
    } else if (st.storageFailure == AppLockStorageFailureKind.CORRUPTED) {
        "配置文件仍损坏，无法读取"
    } else {
        "读取仍失败，请稍后重试"
    }
    onStateUpdated(st, err)
}

internal suspend fun executeLockCorruptionRecovery(
    lockUseCase: AppLockUseCase,
    prefsRepo: AppPreferencesRepository,
    snackbar: SnackbarHostState,
    systemAuthVerified: Boolean,
    canUseBiometric: Boolean,
    expectedLockGeneration: Long,
    onStateUpdated: (AppLockState, String?) -> Unit,
) {
    val res = withContext(Dispatchers.IO) {
        lockUseCase.recoverFromCorruptedStorage(
            systemAuthVerified = systemAuthVerified,
            canUseBiometric = canUseBiometric,
            expectedLockGeneration = expectedLockGeneration,
        )
    }
    if (res is CorruptionRecoveryResult.Recovered) {
        withContext(Dispatchers.IO) { prefsRepo.refreshFromStorage() }
        onStateUpdated(res.state, null)
        snackbar.showSnackbar(MSG_CORRUPTION_RECOVERED_SNACKBAR, duration = SnackbarDuration.Long)
        return
    }
    val nextState = when (res) {
        is CorruptionRecoveryResult.NotCorrupted -> res.state
        is CorruptionRecoveryResult.Failed -> res.state
        is CorruptionRecoveryResult.LockedOut -> res.state
        else -> withContext(Dispatchers.IO) { lockUseCase.currentState() }
    }
    onStateUpdated(nextState, formatCorruptionRecoveryError(res))
}

/**
 * Full-screen fail-closed veil shown inside [AppLockDialogHost] when persisted AppLock settings
 * fail to read (`IOException` or `CorruptionException`).
 * - Transient `IO_ERROR`: allows retry or exit ONLY (zero reset bypass).
 * - Genuine `CORRUPTED` with system lock/biometrics: requires platform BiometricPrompt verification
 *   before atomic corruption reset.
 * - Genuine `CORRUPTED` without any system lock screen: requires explicit inline 2-step
 *   confirmation (zero separate `AlertDialog`, avoids `LocalAppLocked` suppression).
 */
@Composable
internal fun AppLockConfigErrorOverlay(
    failure: AppLockStorageFailureKind,
    canUseBiometric: Boolean,
    errorText: String?,
    isBusy: Boolean,
    resetConfirmKey: Long = 0L,
    onRetry: () -> Unit,
    onRecoverWithBiometric: () -> Unit,
    onRecoverNoCredential: () -> Unit,
    onExitApp: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val mode = resolveAppLockConfigErrorMode(failure = failure, canUseBiometric = canUseBiometric)
    var confirmingNoCredReset by remember(failure, canUseBiometric, resetConfirmKey) {
        mutableStateOf(false)
    }

    BackHandler(enabled = true) { onExitApp() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .padding(JadeSpacing.xl),
        contentAlignment = Alignment.Center,
    ) {
        PaperCard(
            modifier = Modifier.widthIn(max = 480.dp),
            cornerRadius = JadeRadii.hero,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(JadeSpacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(jade.expenseContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = jade.statusError,
                        modifier = Modifier.size(32.dp),
                    )
                }
                Text(
                    text = if (mode == AppLockConfigErrorMode.IO_RETRY_ONLY) {
                        "无法读取应用锁配置"
                    } else {
                        "应用锁配置文件已损坏"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = when (mode) {
                        AppLockConfigErrorMode.IO_RETRY_ONLY ->
                            "读取应用锁设置时发生临时存储异常。为保护隐私，账本已保持锁定且未暴露任何内容；您的本地账本数据完好无损。"
                        AppLockConfigErrorMode.CORRUPTION_BIOMETRIC_RESET ->
                            "应用锁与偏好配置文件已损坏，无法读取原有锁设置。为保护隐私，账本已保持锁定；您的本地账本数据完好无损。"
                        AppLockConfigErrorMode.CORRUPTION_NO_CREDENTIAL_RESET ->
                            "应用锁与偏好配置文件已损坏，且当前设备未启用系统生物识别或锁屏凭证。为保护隐私，账本已保持锁定；您的本地账本数据完好无损。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                if (mode != AppLockConfigErrorMode.IO_RETRY_ONLY) {
                    Text(
                        text = if (mode == AppLockConfigErrorMode.CORRUPTION_BIOMETRIC_RESET) {
                            "若重试仍失败，可通过系统生物识别或设备锁屏验证身份后重置损坏的配置文件（仅将应用锁与通用偏好恢复默认，不会删除任何账单）。"
                        } else {
                            "为避免永久无法访问本地离线账本，可在下方二次确认后重置损坏的配置文件（仅将应用锁与通用偏好恢复默认，不会删除任何账单），进入后请立即重设 4 位 PIN。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = jade.statusError,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(modifier = Modifier.height(JadeSpacing.xs))

                if (mode == AppLockConfigErrorMode.CORRUPTION_NO_CREDENTIAL_RESET && confirmingNoCredReset) {
                    Surface(
                        shape = RoundedCornerShape(JadeRadii.input),
                        color = jade.expenseContainer.copy(alpha = if (jade.isDark) 0.45f else 0.7f),
                        border = BorderStroke(JadeRadii.hairline, jade.statusError.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(JadeSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
                        ) {
                            Text(
                                text = "确认重置损坏的配置文件？",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = jade.statusError,
                            )
                            Text(
                                text = "仅在配置文件确认损坏时执行重置。应用锁与通用偏好将恢复默认（本地账本流水完整保留），进入后请立即前往「外观与安全」重设 4 位 PIN。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
                            ) {
                                OutlinedButton(
                                    enabled = !isBusy,
                                    onClick = { confirmingNoCredReset = false },
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("取消")
                                }
                                Button(
                                    enabled = !isBusy,
                                    onClick = {
                                        confirmingNoCredReset = false
                                        onRecoverNoCredential()
                                    },
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(if (isBusy) "重置中…" else "确认重置并进入")
                                }
                            }
                        }
                    }
                } else {
                    Button(
                        enabled = !isBusy,
                        onClick = onRetry,
                        shape = CircleShape,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (isBusy) "正在读取…" else "重试读取")
                    }
                    when (mode) {
                        AppLockConfigErrorMode.IO_RETRY_ONLY -> Unit
                        AppLockConfigErrorMode.CORRUPTION_BIOMETRIC_RESET -> {
                            OutlinedButton(
                                enabled = !isBusy,
                                onClick = onRecoverWithBiometric,
                                shape = CircleShape,
                                border = BorderStroke(JadeRadii.hairline, MaterialTheme.colorScheme.outline),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("验证系统身份并重置配置")
                            }
                        }
                        AppLockConfigErrorMode.CORRUPTION_NO_CREDENTIAL_RESET -> {
                            OutlinedButton(
                                enabled = !isBusy,
                                onClick = { confirmingNoCredReset = true },
                                shape = CircleShape,
                                border = BorderStroke(JadeRadii.hairline, MaterialTheme.colorScheme.outline),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("重置损坏配置并进入")
                            }
                        }
                    }
                }
                TextButton(enabled = !isBusy, onClick = onExitApp) {
                    Text("退出应用")
                }
            }
        }
    }
}
