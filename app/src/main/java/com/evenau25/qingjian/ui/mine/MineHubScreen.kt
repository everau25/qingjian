/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import android.content.Intent
import android.provider.Settings
import androidx.core.net.toUri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Book
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PieChart
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.BuildConfig
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.data.prefs.ThemeMode
import com.evenau25.qingjian.domain.model.RecognitionTask
import com.evenau25.qingjian.root.RootPrivilegeManager
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.SettingsRow
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val LAST_TASK_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

/**
 * Clean 5-card hub: Pure-Root Hero, Bookkeeping Management, Data Backup/Import,
 * Appearance & Security, and About & GPL-3.0 Compliance. Zero remote-config clutter.
 */
@Composable
fun MineHubScreen(
    app: QingJianApp,
    state: MainUiState,
    rootHealthy: Boolean?,
    zoneId: ZoneId,
    onBack: () -> Unit,
    onOpenRootCenter: () -> Unit,
    onOpenCategories: () -> Unit,
    onOpenLedgers: () -> Unit,
    onOpenTemplates: () -> Unit,
    onOpenBudgets: () -> Unit,
    onOpenRecurring: () -> Unit,
    onOpenBackupImport: () -> Unit,
    onOpenSecurityPrefs: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    val context = LocalContext.current
    val jade = LocalJadeColors.current
    val captureRev by app.captureRevision.collectAsState()
    var overlayAllowed by remember { mutableStateOf(true) }
    var rootAuthorized by remember { mutableStateOf(false) }
    val recentTasks by remember(app.dataLayer) {
        app.dataLayer?.recognitionTaskPort?.observeRecent(1)
    }?.collectAsState(initial = emptyList()) ?: remember { mutableStateOf(emptyList()) }

    LaunchedEffect(captureRev, state.prefs.autoBookkeepingEnabled) {
        overlayAllowed = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        rootAuthorized = RootPrivilegeManager.isRootEverAuthorized(context)
    }

    val prefs = state.prefs
    val totalApps = PaymentApps.entries.size
    val enabledAppsCount = prefs.enabledPaymentApps.count { it in PaymentApps.allPackageNames }
    val lastTask: RecognitionTask? = recentTasks.firstOrNull()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { CleanTopBar(title = "我的", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            // Card 1: Pure-Root Auto-Bookkeeping Hero
            item(key = "hero_root") {
                val (dotColor, statusLabel) = when (rootHealthy) {
                    true -> jade.statusHealthy to "运行中 · 纯 Root 守卫"
                    false -> jade.statusWarn to if (!rootAuthorized) "待授权 Root" else "守卫需检测/恢复"
                    null -> MaterialTheme.colorScheme.onSurfaceVariant to "已暂停"
                }
                PaperCard(onClick = onOpenRootCenter) {
                    Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "纯 Root 自动记账",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(dotColor),
                                )
                                Text(
                                    text = statusLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = dotColor,
                                )
                            }
                        }
                        Switch(
                            checked = prefs.autoBookkeepingEnabled,
                            onCheckedChange = { enabled ->
                                if (enabled && !rootAuthorized) {
                                    onOpenRootCenter()
                                } else {
                                    app.setAutoBookkeepingEnabled(enabled)
                                }
                            },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "已监听 $enabledAppsCount/$totalApps 个支付应用 · 零无障碍",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            lastTask?.let { task ->
                                val pkg = task.origin.substringAfter(':', task.origin)
                                val label = PaymentApps.byPackage(pkg)?.label ?: "手动"
                                val ts = LocalDateTime.ofInstant(Instant.ofEpochMilli(task.updatedAtMs), zoneId)
                                    .format(LAST_TASK_FMT)
                                Text(
                                    text = "上次：$label · ${task.message} · $ts",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = "进入纯 Root 中心",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!rootAuthorized || !overlayAllowed) {
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = {
                                if (!rootAuthorized) {
                                    onOpenRootCenter()
                                } else {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        "package:${context.packageName}".toUri(),
                                    )
                                    runCatching { context.startActivity(intent) }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (!rootAuthorized) "一键检测并启用 Root 守卫" else "授予悬浮窗权限")
                        }
                    }
                    }
                }
            }

            // Card 2: Bookkeeping Management
            item(key = "card_manage") {
                SectionCardTitle("账本与记录")
                PaperCard {
                    SettingsRow("分类管理", leadingIcon = Icons.Rounded.Category, onClick = onOpenCategories)
                    RowHairline()
                    SettingsRow(
                        title = "多账本管理",
                        trailingText = "${state.ledgers.size} 个",
                        leadingIcon = Icons.Rounded.Book,
                        onClick = onOpenLedgers,
                    )
                    RowHairline()
                    SettingsRow(
                        title = "常用模板",
                        trailingText = "${state.templates.size} 个",
                        leadingIcon = Icons.Rounded.BookmarkBorder,
                        onClick = onOpenTemplates,
                    )
                    RowHairline()
                    SettingsRow(
                        title = "月度预算",
                        trailingText = "${state.budgets.size} 项",
                        leadingIcon = Icons.Rounded.PieChart,
                        onClick = onOpenBudgets,
                    )
                    RowHairline()
                    SettingsRow(
                        title = "周期记账",
                        trailingText = "${state.recurringRules.count { it.isEnabled }} 条启用",
                        leadingIcon = Icons.Rounded.Repeat,
                        onClick = onOpenRecurring,
                    )
                }
            }

            // Card 3: Data & Migration
            item(key = "card_data") {
                SectionCardTitle("数据与迁移")
                PaperCard {
                    SettingsRow(
                        title = "本地明文 JSON 备份与恢复",
                        subtitle = "跨设备通用 · 恢复前预览确认",
                        leadingIcon = Icons.Rounded.SaveAlt,
                        onClick = onOpenBackupImport,
                    )
                    RowHairline()
                    SettingsRow(
                        title = "账单 CSV 导入 / 导出",
                        subtitle = "支持旧逸谱 / 微信 / 支付宝 / 钱迹 · 批次可撤销",
                        trailingText = if (state.importBatches.isNotEmpty()) "${state.importBatches.size} 批" else null,
                        leadingIcon = Icons.Rounded.UploadFile,
                        onClick = onOpenBackupImport,
                    )
                }
            }

            // Card 4: Appearance & Security
            item(key = "card_security") {
                SectionCardTitle("外观与安全")
                val themeLabel = when (prefs.themeMode) {
                    ThemeMode.SYSTEM -> "跟随系统"
                    ThemeMode.LIGHT -> "温润纸感浅色"
                    ThemeMode.DARK -> "墨玉深炭深色"
                }
                PaperCard {
                    SettingsRow(
                        title = "外观主题",
                        trailingText = themeLabel,
                        leadingIcon = Icons.Rounded.Palette,
                        onClick = onOpenSecurityPrefs,
                    )
                    RowHairline()
                    SettingsRow(
                        title = "生物识别 / PIN 应用锁",
                        trailingText = if (prefs.biometricLockEnabled) "已开启" else "未开启",
                        leadingIcon = Icons.Rounded.Lock,
                        onClick = onOpenSecurityPrefs,
                    )
                    RowHairline()
                    SettingsRow(
                        title = "记账偏好与每日提醒",
                        subtitle = "周起始日、隐私遮罩、每日提醒",
                        leadingIcon = Icons.Rounded.Tune,
                        onClick = onOpenSecurityPrefs,
                    )
                }
            }

            // Card 5: About & Open Source Compliance
            item(key = "card_about") {
                SectionCardTitle("关于与开源合规")
                PaperCard {
                    SettingsRow(
                        title = "关于青笺记",
                        subtitle = "100% 本地离线 · 零网络权限",
                        trailingText = "v${BuildConfig.VERSION_NAME}",
                        leadingIcon = Icons.Rounded.Info,
                        onClick = onOpenAbout,
                    )
                    RowHairline()
                    SettingsRow(
                        title = "GPL-3.0 许可与第三方声明",
                        subtitle = "LICENSE / NOTICE.md / 开源清单",
                        leadingIcon = Icons.Rounded.Security,
                        onClick = onOpenAbout,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudOff,
                            contentDescription = null,
                            tint = jade.statusHealthy,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "本地存储 · 无云同步 · 无广告 · 无遥测",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCardTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 6.dp, bottom = 6.dp),
    )
}

@Composable
private fun RowHairline() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 40.dp),
        thickness = 0.5.dp,
        color = LocalJadeColors.current.hairline,
    )
}
