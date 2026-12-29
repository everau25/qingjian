/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Pin
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.data.prefs.WeekStartDay
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.domain.util.runSuspendCatching
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.SettingsRow
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.lock.shouldClearSensitiveSecurityDialogs
import com.evenau25.qingjian.ui.lock.shouldShowInAppModal
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** Appearance, cold-start/background Biometric/PIN lock, calendar week start, and privacy mask settings. */
@Composable
fun SecurityPrefsScreen(
    app: QingJianApp,
    state: MainUiState,
    canUseBiometric: () -> Boolean,
    onLaunchBiometric: (title: String, subtitle: String, onSuccess: () -> Unit, onFailure: (String?) -> Unit) -> Unit = { _, _, _, onFailure ->
        onFailure("当前设备暂不可用生物识别")
    },
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val appLocked = LocalAppLocked.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val prefs = state.prefs
    val lockRepo = app.dataLayer?.appLockRepository
    val lockUseCase = app.dataLayer?.appLockUseCase
    val prefsRepo = app.preferencesRepository

    var hasPin by remember { mutableStateOf(false) }
    var bioReady by remember { mutableStateOf(canUseBiometric()) }
    var showPinDialog by remember { mutableStateOf(false) }
    var enableLockAfterPin by remember { mutableStateOf(false) }
    var pendingReauth by remember { mutableStateOf<PendingSecurityReauth?>(null) }
    var reauthRequestInFlight by remember { mutableStateOf(false) }
    val currentAppLocked by rememberUpdatedState(appLocked)

    fun refreshBioReady(): Boolean = canUseBiometric().also { bioReady = it }

    LaunchedEffect(lockRepo) {
        hasPin = lockRepo?.let { repo ->
            runSuspendCatching { withContext(Dispatchers.IO) { repo.hasPin() } }.getOrDefault(hasPin)
        } ?: false
        refreshBioReady()
    }

    LaunchedEffect(appLocked) {
        if (shouldClearSensitiveSecurityDialogs(appLocked)) {
            showPinDialog = false
            enableLockAfterPin = false
            pendingReauth = null
        }
    }

    DisposableEffect(lifecycleOwner, canUseBiometric) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                bioReady = canUseBiometric()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun executeVerifiedAction(action: SecuritySensitiveAction) {
        when (action) {
            SecuritySensitiveAction.DISABLE_LOCK -> {
                val op = persistSecurityChangeCheckedInScope(app.applicationScope) {
                    lockRepo?.setLockEnabled(false)
                    lockUseCase?.unlockWithBiometric()
                }
                scope.launch {
                    val msg = if (op.await().isSuccess) "已关闭应用锁" else MSG_LOCK_STORAGE_ERROR
                    snackbar.showSnackbar(msg)
                }
            }
            SecuritySensitiveAction.SET_PIN,
            SecuritySensitiveAction.CHANGE_PIN,
            -> {
                enableLockAfterPin = false
                showPinDialog = true
            }
            SecuritySensitiveAction.CLEAR_PIN -> {
                val liveBio = refreshBioReady()
                val disabledLock = AtomicBoolean(false)
                val op = persistSecurityChangeCheckedInScope(app.applicationScope) {
                    val liveLockEnabled = lockRepo?.isLockEnabled() ?: prefs.biometricLockEnabled
                    val disableLock = shouldDisableLockOnClearPin(liveLockEnabled, liveBio)
                    lockRepo?.clearPin()
                    if (disableLock) {
                        lockRepo?.setLockEnabled(false)
                        lockUseCase?.unlockWithBiometric()
                        disabledLock.set(true)
                    }
                }
                scope.launch {
                    if (op.await().isSuccess) {
                        hasPin = false
                        snackbar.showSnackbar(if (disabledLock.get()) "已清除 PIN 码，应用锁已同步关闭" else "已清除 PIN 码")
                    } else {
                        snackbar.showSnackbar(MSG_LOCK_STORAGE_ERROR)
                    }
                }
            }
        }
    }

    fun triggerBiometricReauth(action: SecuritySensitiveAction, onError: (String) -> Unit) {
        val subtitle = when (action) {
            SecuritySensitiveAction.DISABLE_LOCK -> "验证身份以关闭应用锁"
            SecuritySensitiveAction.SET_PIN -> "验证身份以设置备用 PIN 码"
            SecuritySensitiveAction.CHANGE_PIN -> "验证身份以修改备用 PIN 码"
            SecuritySensitiveAction.CLEAR_PIN -> "验证身份以清除备用 PIN 码"
        }
        val attemptGen = lockUseCase?.currentLockGeneration()
        onLaunchBiometric("验证当前凭证", subtitle, {
            scope.launch {
                if (currentAppLocked || (attemptGen != null && lockUseCase?.currentLockGeneration() != attemptGen)) return@launch
                val res = if (lockUseCase != null && attemptGen != null) {
                    val liveLockEnabled = lockRepo?.let { repo ->
                        runSuspendCatching { withContext(Dispatchers.IO) { repo.isLockEnabled() } }
                            .getOrElse { onError(MSG_LOCK_STORAGE_ERROR); return@launch }
                    } ?: prefs.biometricLockEnabled
                    if (liveLockEnabled) {
                        withContext(Dispatchers.IO) { lockUseCase.unlockWithBiometric(attemptGen) }
                    } else {
                        null
                    }
                } else {
                    null
                }
                if (currentAppLocked || (attemptGen != null && lockUseCase?.currentLockGeneration() != attemptGen)) return@launch
                when (res) {
                    is PinVerifyResult.LockedOut -> {
                        val sec = ((res.state.remainingLockoutMs + 999L) / 1_000L).coerceAtLeast(1L)
                        onError("输错次数过多，请 ${sec}s 后重试")
                    }
                    is PinVerifyResult.StorageError -> onError(MSG_LOCK_STORAGE_ERROR)
                    is PinVerifyResult.Stale -> return@launch
                    else -> {
                        pendingReauth = null
                        executeVerifiedAction(action)
                    }
                }
            }
        }, { err -> if (!err.isNullOrBlank()) onError(err) })
    }

    fun requestSensitiveAction(action: SecuritySensitiveAction) {
        if (reauthRequestInFlight || currentAppLocked) return
        reauthRequestInFlight = true
        scope.launch {
            try {
                val (liveLockEnabled, liveHasPin) = readLiveLockFlagsSafely(lockRepo, prefs.biometricLockEnabled, hasPin)
                    .getOrElse { snackbar.showSnackbar(MSG_LOCK_STORAGE_ERROR); return@launch }
                hasPin = liveHasPin
                if (currentAppLocked) return@launch
                val effectiveAction = resolveEffectiveSecurityAction(action, liveHasPin)
                val liveBio = refreshBioReady()
                when (planSecuritySensitiveAction(effectiveAction, liveLockEnabled, liveHasPin, liveBio)) {
                    SecurityReauthActionPlan.EXECUTE_DIRECTLY -> executeVerifiedAction(effectiveAction)
                    SecurityReauthActionPlan.DISABLE_LOCK_NO_CREDENTIAL -> {
                        val op = persistSecurityChangeCheckedInScope(app.applicationScope) {
                            lockRepo?.setLockEnabled(false)
                            lockUseCase?.unlockWithBiometric()
                        }
                        snackbar.showSnackbar(
                            if (op.await().isSuccess) "未检测到可用凭证，已安全关闭应用锁" else MSG_LOCK_STORAGE_ERROR,
                        )
                    }
                    SecurityReauthActionPlan.BLOCK_NO_CREDENTIAL -> {
                        snackbar.showSnackbar("未检测到可用生物识别凭证，请先恢复系统锁屏或关闭应用锁后再操作")
                    }
                    SecurityReauthActionPlan.PROMPT_BIOMETRIC_ONLY -> {
                        triggerBiometricReauth(effectiveAction) { err -> scope.launch { snackbar.showSnackbar(err) } }
                    }
                    SecurityReauthActionPlan.PROMPT_PIN_ONLY -> {
                        pendingReauth = PendingSecurityReauth(effectiveAction, allowBiometric = false)
                    }
                    SecurityReauthActionPlan.PROMPT_PIN_OR_BIOMETRIC -> {
                        pendingReauth = PendingSecurityReauth(effectiveAction, allowBiometric = true)
                    }
                }
            } finally {
                reauthRequestInFlight = false
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { CleanTopBar(title = "外观与安全", onBack = onBack) },
        snackbarHost = { QingJianSnackbarHost(snackbar) },
    ) { innerPadding ->
        val jade = LocalJadeColors.current
        val paletteBadge = resolveBadgeColors("#E06B3E", isDark = jade.isDark)
        val lockBadge = resolveBadgeColors("#D9822B", isDark = jade.isDark)
        val prefBadge = resolveBadgeColors("#5C7CFA", isDark = jade.isDark)
        val dangerBadge = resolveBadgeColors("#D64541", isDark = jade.isDark)

        ResponsiveContentBox(
            maxWidth = 640.dp,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
            ) {
                item(key = "theme") {
                    PaperCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                GlyphBadge(Icons.Rounded.Palette, paletteBadge.foreground, paletteBadge.container, size = 36.dp, containerBottomColor = paletteBadge.containerBottom, borderColor = paletteBadge.border)
                                Text("外观主题", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(12.dp))
                            ThemePaletteSelectorRow(
                                selectedMode = prefs.themeMode,
                                onSelectMode = { mode -> scope.launch { prefsRepo.setThemeMode(mode) } },
                            )
                            Text(
                                text = "状态栏与导航栏图标亮度会随应用内主题自动反转，避免浅色系统下深色应用图标不可见。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                    }
                }

                item(key = "lock") {
                    PaperCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                GlyphBadge(Icons.Rounded.Lock, lockBadge.foreground, lockBadge.container, size = 36.dp, containerBottomColor = lockBadge.containerBottom, borderColor = lockBadge.border)
                                Text("应用锁（冷启动与退后台保护）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("开启生物识别 / PIN 锁", style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        text = when {
                                            bioReady && hasPin -> "支持系统指纹/面容及 4 位 PIN 兜底"
                                            bioReady -> "已就绪生物识别，开启前须先设置 4 位备用 PIN"
                                            hasPin -> "当前使用 4 位 PIN 码（PBKDF2 本地加盐校验）"
                                            else -> "未检测到生物识别，开启前请先设置 4 位 PIN"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = prefs.biometricLockEnabled,
                                    onCheckedChange = { enable ->
                                        if (enable) {
                                            scope.launch {
                                                val (liveLockEnabled, liveHasPin) = readLiveLockFlagsSafely(lockRepo, prefs.biometricLockEnabled, hasPin)
                                                    .getOrElse { snackbar.showSnackbar(MSG_LOCK_STORAGE_ERROR); return@launch }
                                                hasPin = liveHasPin
                                                if (liveLockEnabled || currentAppLocked) return@launch
                                                val liveBio = refreshBioReady()
                                                if (!canEnableLockDirectly(liveHasPin, liveBio)) {
                                                    enableLockAfterPin = true
                                                    showPinDialog = true
                                                } else {
                                                    val lockGen = lockUseCase?.currentLockGeneration()
                                                    val op = persistSecurityChangeCheckedInScope(app.applicationScope) {
                                                        lockRepo?.setLockEnabled(true)
                                                        if (lockGen != null) lockUseCase.markSessionUnlockedOnEnable(lockGen)
                                                    }
                                                    snackbar.showSnackbar(if (op.await().isSuccess) "已开启应用锁" else MSG_LOCK_STORAGE_ERROR)
                                                }
                                            }
                                        } else {
                                            requestSensitiveAction(SecuritySensitiveAction.DISABLE_LOCK)
                                        }
                                    },
                                )
                            }
                        }
                        PaperHairlineDivider(startIndent = 64.dp, endIndent = JadeSpacing.lg)
                        SettingsRow(
                            title = if (hasPin) "修改 4 位 PIN 码" else "设置 4 位备用 PIN 码",
                            subtitle = "连续输错 5 次将锁定 30 秒，不保存明文",
                            trailingPillText = if (hasPin) "已设置" else "未设置",
                            leadingIcon = Icons.Rounded.Pin,
                            leadingTint = lockBadge.foreground,
                            leadingContainerColor = lockBadge.container,
                            onClick = { requestSensitiveAction(resolvePinRowAction(hasPin)) },
                        )
                        if (hasPin) {
                            PaperHairlineDivider(startIndent = 64.dp, endIndent = JadeSpacing.lg)
                            SettingsRow(
                                title = "清除备用 PIN 码",
                                leadingIcon = Icons.Rounded.DeleteOutline,
                                leadingTint = dangerBadge.foreground,
                                leadingContainerColor = dangerBadge.container,
                                onClick = { requestSensitiveAction(SecuritySensitiveAction.CLEAR_PIN) },
                            )
                        }
                    }
                }

                item(key = "prefs") {
                    PaperCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                GlyphBadge(Icons.Rounded.Tune, prefBadge.foreground, prefBadge.container, size = 36.dp, containerBottomColor = prefBadge.containerBottom, borderColor = prefBadge.border)
                                Text("记账偏好", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(10.dp))
                            Text("日历与周统计起始日", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                                FilterChip(
                                    selected = prefs.weekStartDay == WeekStartDay.MONDAY,
                                    onClick = { scope.launch { prefsRepo.setWeekStartDay(WeekStartDay.MONDAY) } },
                                    label = { Text("周一") },
                                )
                                FilterChip(
                                    selected = prefs.weekStartDay == WeekStartDay.SUNDAY,
                                    onClick = { scope.launch { prefsRepo.setWeekStartDay(WeekStartDay.SUNDAY) } },
                                    label = { Text("周日") },
                                )
                            }
                            PaperHairlineDivider(modifier = Modifier.padding(vertical = 10.dp))
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("隐私金额遮罩", style = MaterialTheme.typography.bodyLarge)
                                    Text("开启后首页与资产金额以 **** 显示", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(
                                    checked = prefs.privacyMaskEnabled,
                                    onCheckedChange = { enabled -> scope.launch { prefsRepo.setPrivacyMaskEnabled(enabled) } },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (shouldShowInAppModal(appLocked = appLocked, requested = pendingReauth != null)) {
        pendingReauth?.let { req ->
            VerifyCredentialDialog(
                action = req.action,
                allowBiometric = req.allowBiometric,
                onVerifyPin = { entered, onResult ->
                    val attemptGen = lockUseCase?.currentLockGeneration()
                    scope.launch {
                        var staleAttempt = false
                        val err = withContext(Dispatchers.IO) {
                            if (prefs.biometricLockEnabled && lockUseCase != null && attemptGen != null) {
                                when (val res = lockUseCase.verifyPin(entered, relockOnFailure = false, expectedLockGeneration = attemptGen)) {
                                    is PinVerifyResult.Unlocked -> null
                                    is PinVerifyResult.WrongPin -> "PIN 码错误，还可重试 ${res.remainingAttempts} 次"
                                    is PinVerifyResult.LockedOut -> {
                                        val sec = ((res.state.remainingLockoutMs + 999L) / 1_000L).coerceAtLeast(1L)
                                        "输错次数过多，请 ${sec}s 后重试"
                                    }
                                    is PinVerifyResult.StorageError -> MSG_LOCK_STORAGE_ERROR
                                    is PinVerifyResult.Stale -> { staleAttempt = true; null }
                                }
                            } else {
                                runSuspendCatching { lockRepo?.verifyPin(entered) == true }.fold(
                                    onSuccess = { ok -> if (ok) null else "当前 PIN 码错误，请重试" },
                                    onFailure = { MSG_LOCK_STORAGE_ERROR },
                                )
                            }
                        }
                        if (staleAttempt || currentAppLocked || (attemptGen != null && lockUseCase?.currentLockGeneration() != attemptGen)) {
                            return@launch
                        }
                        if (err == null) {
                            pendingReauth = null
                            executeVerifiedAction(req.action)
                        } else {
                            onResult(err)
                        }
                    }
                },
                onUseBiometric = { onError -> triggerBiometricReauth(req.action, onError) },
                onDismiss = { pendingReauth = null },
            )
        }
    }

    if (shouldShowInAppModal(appLocked = appLocked, requested = showPinDialog)) {
        SetPinDialog(
            isChange = hasPin,
            onConfirm = { newPin ->
                val shouldEnableAfterPin = enableLockAfterPin
                enableLockAfterPin = false
                showPinDialog = false
                val lockGen = lockUseCase?.currentLockGeneration()
                val op = persistSecurityChangeCheckedInScope(app.applicationScope) {
                    val liveLockEnabled = lockRepo?.isLockEnabled() ?: prefs.biometricLockEnabled
                    val enableLock = shouldEnableAfterPin || liveLockEnabled
                    lockRepo?.setPin(newPin, enableLock = enableLock)
                    if (enableLock && lockGen != null) {
                        lockUseCase.markSessionUnlockedOnEnable(lockGen)
                    }
                }
                scope.launch {
                    if (op.await().isSuccess) {
                        hasPin = true
                        snackbar.showSnackbar(if (shouldEnableAfterPin) "PIN 码已保存并开启应用锁" else "PIN 码已安全保存")
                    } else {
                        snackbar.showSnackbar(MSG_LOCK_STORAGE_ERROR)
                    }
                }
            },
            onDismiss = {
                enableLockAfterPin = false
                showPinDialog = false
            },
        )
    }
}
