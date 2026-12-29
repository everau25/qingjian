/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.data.prefs.ThemeMode
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.domain.util.runSuspendCatching
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.JadePalette
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class PendingSecurityReauth(
    val action: SecuritySensitiveAction,
    val allowBiometric: Boolean,
)

internal enum class SecuritySensitiveAction { DISABLE_LOCK, SET_PIN, CHANGE_PIN, CLEAR_PIN }

internal enum class SecurityReauthMode { NONE, PIN_OR_BIOMETRIC, PIN_ONLY, BIOMETRIC_ONLY, NO_CREDENTIAL }

internal enum class SecurityReauthActionPlan {
    EXECUTE_DIRECTLY,
    DISABLE_LOCK_NO_CREDENTIAL,
    BLOCK_NO_CREDENTIAL,
    PROMPT_BIOMETRIC_ONLY,
    PROMPT_PIN_ONLY,
    PROMPT_PIN_OR_BIOMETRIC,
}

internal fun resolvePinRowAction(hasPin: Boolean): SecuritySensitiveAction =
    if (hasPin) SecuritySensitiveAction.CHANGE_PIN else SecuritySensitiveAction.SET_PIN

internal fun resolveEffectiveSecurityAction(
    requested: SecuritySensitiveAction,
    liveHasPin: Boolean,
): SecuritySensitiveAction =
    if (requested == SecuritySensitiveAction.SET_PIN && liveHasPin) {
        SecuritySensitiveAction.CHANGE_PIN
    } else {
        requested
    }

internal fun resolveSecurityReauthMode(
    action: SecuritySensitiveAction,
    lockEnabled: Boolean,
    hasPin: Boolean,
    canUseBiometric: Boolean,
): SecurityReauthMode {
    val requiresReauth = when (action) {
        SecuritySensitiveAction.DISABLE_LOCK -> lockEnabled
        SecuritySensitiveAction.SET_PIN,
        SecuritySensitiveAction.CHANGE_PIN,
        SecuritySensitiveAction.CLEAR_PIN,
        -> lockEnabled || hasPin
    }
    if (!requiresReauth) return SecurityReauthMode.NONE
    return when {
        hasPin && canUseBiometric -> SecurityReauthMode.PIN_OR_BIOMETRIC
        hasPin -> SecurityReauthMode.PIN_ONLY
        canUseBiometric -> SecurityReauthMode.BIOMETRIC_ONLY
        else -> SecurityReauthMode.NO_CREDENTIAL
    }
}

internal fun planSecuritySensitiveAction(
    action: SecuritySensitiveAction,
    lockEnabled: Boolean,
    hasPin: Boolean,
    canUseBiometric: Boolean,
): SecurityReauthActionPlan = when (
    resolveSecurityReauthMode(action, lockEnabled, hasPin, canUseBiometric)
) {
    SecurityReauthMode.NONE -> SecurityReauthActionPlan.EXECUTE_DIRECTLY
    SecurityReauthMode.NO_CREDENTIAL ->
        if (action == SecuritySensitiveAction.DISABLE_LOCK) {
            SecurityReauthActionPlan.DISABLE_LOCK_NO_CREDENTIAL
        } else {
            SecurityReauthActionPlan.BLOCK_NO_CREDENTIAL
        }
    SecurityReauthMode.BIOMETRIC_ONLY -> SecurityReauthActionPlan.PROMPT_BIOMETRIC_ONLY
    SecurityReauthMode.PIN_ONLY -> SecurityReauthActionPlan.PROMPT_PIN_ONLY
    SecurityReauthMode.PIN_OR_BIOMETRIC -> SecurityReauthActionPlan.PROMPT_PIN_OR_BIOMETRIC
}

/** Clearing backup PIN while app lock is active always disables lock to prevent PIN-less deadlocks. */
@Suppress("UNUSED_PARAMETER")
internal fun shouldDisableLockOnClearPin(lockEnabled: Boolean, liveCanUseBiometric: Boolean): Boolean =
    lockEnabled

/** Enabling app lock always requires a backup 4-digit PIN even when biometrics are enrolled. */
@Suppress("UNUSED_PARAMETER")
internal fun canEnableLockDirectly(hasPin: Boolean, liveCanUseBiometric: Boolean): Boolean =
    hasPin

internal const val MSG_LOCK_STORAGE_ERROR: String = "应用锁配置读写失败，请稍后重试"

internal fun persistSecurityChangeInScope(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    block: suspend () -> Unit,
): Job = scope.launch(dispatcher) { block() }

internal suspend fun readLiveLockFlagsSafely(
    lockRepo: DataStoreAppLockRepository?,
    fallbackEnabled: Boolean,
    fallbackHasPin: Boolean,
): Result<Pair<Boolean, Boolean>> = if (lockRepo == null) {
    Result.success(fallbackEnabled to fallbackHasPin)
} else {
    runSuspendCatching {
        withContext(Dispatchers.IO) { lockRepo.readSnapshot() }.let { it.isEnabled to it.hasPin }
    }
}

internal fun persistSecurityChangeCheckedInScope(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    block: suspend () -> Unit,
): Deferred<Result<Unit>> = scope.async(dispatcher) {
    runSuspendCatching { block() }
}

@Composable
internal fun VerifyCredentialDialog(
    action: SecuritySensitiveAction,
    allowBiometric: Boolean,
    onVerifyPin: (pin: String, onError: (String) -> Unit) -> Unit,
    onUseBiometric: (onError: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var verifying by remember { mutableStateOf(false) }

    val title = when (action) {
        SecuritySensitiveAction.DISABLE_LOCK -> "验证身份以关闭应用锁"
        SecuritySensitiveAction.SET_PIN -> "验证当前凭证以设置 PIN"
        SecuritySensitiveAction.CHANGE_PIN -> "验证当前凭证以修改 PIN"
        SecuritySensitiveAction.CLEAR_PIN -> "验证当前凭证以清除 PIN"
    }

    AlertDialog(
        onDismissRequest = { if (!verifying) onDismiss() },
        shape = RoundedCornerShape(JadeRadii.hero),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { if (!verifying && it.length <= 4 && it.all(Char::isDigit)) { pin = it; error = null } },
                    label = { Text("输入当前 4 位 PIN 码") },
                    singleLine = true,
                    enabled = !verifying,
                    shape = RoundedCornerShape(JadeRadii.input),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = LocalJadeColors.current.statusError)
                }
                if (allowBiometric) {
                    TextButton(
                        enabled = !verifying,
                        onClick = { onUseBiometric { msg -> error = msg } },
                    ) { Text("改用生物识别验证") }
                }
            }
        },
        dismissButton = { TextButton(enabled = !verifying, onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(
                enabled = !verifying,
                onClick = {
                    if (pin.length != 4) {
                        error = "请输入完整的 4 位数字"
                        return@TextButton
                    }
                    verifying = true
                    onVerifyPin(pin) { msg ->
                        verifying = false
                        pin = ""
                        error = msg
                    }
                },
            ) { Text(if (verifying) "验证中…" else "验证") }
        },
    )
}

@Composable
internal fun SetPinDialog(
    isChange: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(JadeRadii.hero),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(if (isChange) "设置新的 4 位 PIN 码" else "设置 4 位 PIN 码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = first,
                    onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) first = it; error = null },
                    label = { Text("输入 4 位数字") },
                    singleLine = true,
                    shape = RoundedCornerShape(JadeRadii.input),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = second,
                    onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) second = it; error = null },
                    label = { Text("再次确认") },
                    singleLine = true,
                    shape = RoundedCornerShape(JadeRadii.input),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = LocalJadeColors.current.statusError)
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = {
                when {
                    first.length != 4 -> error = "请输入完整的 4 位数字"
                    first != second -> error = "两次输入的 PIN 码不一致"
                    else -> onConfirm(first)
                }
            }) { Text("保存") }
        },
    )
}

/** 3-option visual palette preview selector for Light / Dark / System theme modes. */
@Composable
internal fun ThemePaletteSelectorRow(
    selectedMode: ThemeMode,
    onSelectMode: (ThemeMode) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ThemePreviewOptionCard(
            label = "跟随系统",
            selected = selectedMode == ThemeMode.SYSTEM,
            swatchBrush = Brush.horizontalGradient(listOf(JadePalette.LightBackground, JadePalette.DarkSurface)),
            accentDot = JadePalette.LightPrimary,
            onClick = { onSelectMode(ThemeMode.SYSTEM) },
            modifier = Modifier.weight(1f),
        )
        ThemePreviewOptionCard(
            label = "温润纸感",
            selected = selectedMode == ThemeMode.LIGHT,
            swatchBrush = Brush.linearGradient(listOf(JadePalette.LightBackground, JadePalette.LightSurface)),
            accentDot = JadePalette.LightPrimary,
            onClick = { onSelectMode(ThemeMode.LIGHT) },
            modifier = Modifier.weight(1f),
        )
        ThemePreviewOptionCard(
            label = "墨玉深炭",
            selected = selectedMode == ThemeMode.DARK,
            swatchBrush = Brush.linearGradient(listOf(JadePalette.DarkBackground, JadePalette.DarkSurfaceHigh)),
            accentDot = JadePalette.DarkPrimary,
            onClick = { onSelectMode(ThemeMode.DARK) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ThemePreviewOptionCard(
    label: String,
    selected: Boolean,
    swatchBrush: Brush,
    accentDot: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(JadeRadii.input),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(if (selected) 1.5.dp else JadeRadii.hairline, if (selected) MaterialTheme.colorScheme.primary else jade.hairline),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(swatchBrush)
                    .border(1.dp, jade.hairline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(accentDot))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
