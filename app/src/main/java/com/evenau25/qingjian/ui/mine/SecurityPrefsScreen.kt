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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.data.prefs.ThemeMode
import com.evenau25.qingjian.data.prefs.WeekStartDay
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.SettingsRow
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Appearance, cold-start Biometric/PIN lock, calendar week start, privacy mask, and daily reminder settings. */
@Composable
fun SecurityPrefsScreen(
    app: QingJianApp,
    state: MainUiState,
    canUseBiometric: () -> Boolean,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val jade = LocalJadeColors.current
    val prefs = state.prefs
    val lockRepo = app.dataLayer?.appLockRepository
    val prefsRepo = app.preferencesRepository

    var hasPin by remember { mutableStateOf(false) }
    var showPinDialog by remember { mutableStateOf(false) }
    var enableLockAfterPin by remember { mutableStateOf(false) }
    var showReminderTimeDialog by remember { mutableStateOf(false) }

    LaunchedEffect(lockRepo) {
        hasPin = lockRepo?.let { withContext(Dispatchers.IO) { it.hasPin() } } ?: false
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { CleanTopBar(title = "外观与安全", onBack = onBack) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            item(key = "theme") {
                PaperCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                        Text("外观主题", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                ThemeMode.SYSTEM to "跟随系统",
                                ThemeMode.LIGHT to "温润纸感",
                                ThemeMode.DARK to "墨玉深炭",
                            ).forEach { (mode, label) ->
                                FilterChip(
                                    selected = prefs.themeMode == mode,
                                    onClick = { scope.launch { prefsRepo.setThemeMode(mode) } },
                                    label = { Text(label) },
                                )
                            }
                        }
                        Text(
                            text = "状态栏与导航栏图标亮度会随应用内主题自动反转，避免浅色系统下深色应用图标不可见。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }

            item(key = "lock") {
                val bioReady = remember { canUseBiometric() }
                PaperCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md)) {
                        Text("应用锁（冷启动保护）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("开启生物识别 / PIN 锁", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    text = when {
                                        bioReady && hasPin -> "支持系统指纹/面容及 4 位 PIN 兜底"
                                        bioReady -> "已就绪系统生物识别/锁屏验证"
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
                                    if (enable && !bioReady && !hasPin) {
                                        enableLockAfterPin = true
                                        showPinDialog = true
                                    } else {
                                        scope.launch {
                                            withContext(Dispatchers.IO) { lockRepo?.setLockEnabled(enable) }
                                            prefsRepo.setBiometricLockEnabled(enable)
                                            if (!enable) app.dataLayer?.appLockUseCase?.unlockWithBiometric()
                                            snackbar.showSnackbar(if (enable) "已开启应用锁" else "已关闭应用锁")
                                        }
                                    }
                                },
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = jade.hairline)
                    SettingsRow(
                        title = if (hasPin) "修改 4 位 PIN 码" else "设置 4 位备用 PIN 码",
                        subtitle = "连续输错 5 次将锁定 30 秒，不保存明文",
                        trailingText = if (hasPin) "已设置" else "未设置",
                        onClick = {
                            enableLockAfterPin = false
                            showPinDialog = true
                        },
                    )
                    if (hasPin) {
                        HorizontalDivider(thickness = 0.5.dp, color = jade.hairline)
                        SettingsRow(
                            title = "清除备用 PIN 码",
                            onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { lockRepo?.clearPin() }
                                    hasPin = false
                                    if (!bioReady && prefs.biometricLockEnabled) {
                                        withContext(Dispatchers.IO) { lockRepo?.setLockEnabled(false) }
                                        prefsRepo.setBiometricLockEnabled(false)
                                    }
                                    snackbar.showSnackbar("已清除 PIN 码")
                                }
                            },
                        )
                    }
                }
            }

            item(key = "prefs") {
                PaperCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                        Text("记账偏好", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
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
                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), thickness = 0.5.dp, color = jade.hairline)
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("隐私金额遮罩", style = MaterialTheme.typography.bodyLarge)
                                Text("开启后首页与资产金额以 **** 显示", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = prefs.privacyMaskEnabled,
                                onCheckedChange = { enabled ->
                                    scope.launch { prefsRepo.setPrivacyMaskEnabled(enabled) }
                                },
                            )
                        }
                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), thickness = 0.5.dp, color = jade.hairline)
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("每日记账提醒", style = MaterialTheme.typography.bodyLarge)
                                Text("基于本地 AlarmManager，若当日未记账则温和提醒", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = prefs.dailyReminderEnabled,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        prefsRepo.setDailyReminderEnabled(enabled)
                                        withContext(Dispatchers.IO) { app.dataLayer?.rescheduleAllAlarms() }
                                    }
                                },
                            )
                        }
                    }
                    if (prefs.dailyReminderEnabled) {
                        HorizontalDivider(thickness = 0.5.dp, color = jade.hairline)
                        val timeText = String.format(Locale.ROOT, "%02d:%02d", prefs.dailyReminderHour, prefs.dailyReminderMinute)
                        SettingsRow(
                            title = "提醒时间",
                            trailingText = timeText,
                            onClick = { showReminderTimeDialog = true },
                        )
                    }
                }
            }
        }
    }

    if (showPinDialog) {
        SetPinDialog(
            onConfirm = { newPin ->
                showPinDialog = false
                scope.launch {
                    val enable = enableLockAfterPin || prefs.biometricLockEnabled
                    withContext(Dispatchers.IO) { lockRepo?.setPin(newPin, enableLock = enable) }
                    if (enable) prefsRepo.setBiometricLockEnabled(true)
                    hasPin = true
                    snackbar.showSnackbar("PIN 码已安全保存")
                }
            },
            onDismiss = { showPinDialog = false },
        )
    }

    if (showReminderTimeDialog) {
        ReminderTimeDialog(
            initialHour = prefs.dailyReminderHour,
            initialMinute = prefs.dailyReminderMinute,
            onConfirm = { h, m ->
                showReminderTimeDialog = false
                scope.launch {
                    prefsRepo.setDailyReminderTime(h, m)
                    withContext(Dispatchers.IO) { app.dataLayer?.rescheduleAllAlarms() }
                    snackbar.showSnackbar(String.format(Locale.ROOT, "提醒时间已更新为 %02d:%02d", h, m))
                }
            },
            onDismiss = { showReminderTimeDialog = false },
        )
    }
}

@Composable
private fun SetPinDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置 4 位 PIN 码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = first,
                    onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) first = it; error = null },
                    label = { Text("输入 4 位数字") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
                OutlinedTextField(
                    value = second,
                    onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) second = it; error = null },
                    label = { Text("再次确认") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderTimeDialog(
    initialHour: Int,
    initialMinute: Int,
    onConfirm: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val state = rememberTimePickerState(initialHour = initialHour, initialMinute = initialMinute, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择每日提醒时间") },
        text = {
            Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                TimePicker(state = state)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = { TextButton(onClick = { onConfirm(state.hour, state.minute) }) { Text("确定") } },
    )
}
