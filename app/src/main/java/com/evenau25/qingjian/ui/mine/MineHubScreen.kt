/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.evenau25.qingjian.BuildConfig
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.data.prefs.ThemeMode
import com.evenau25.qingjian.domain.model.RecognitionTask
import com.evenau25.qingjian.root.RootPrivilegeManager
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.LedgerCoverBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.SectionHeaderRow
import com.evenau25.qingjian.ui.components.SettingsRow
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.maskMoneyInMessage
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.ZoneId

/**
 * Clean Mine Hub: Pure-Root Hero card, 2x2 colorful bento management grid + rules row,
 * and multi-hue grouped settings cards for Backup, Appearance/Security, and About/GPL-3.0.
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
    onOpenBudgets: () -> Unit,
    onOpenRecurring: () -> Unit,
    onOpenMerchantRules: () -> Unit,
    onOpenTrashBin: () -> Unit = {},
    onOpenBackupImport: () -> Unit,
    onOpenSecurityPrefs: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val jade = LocalJadeColors.current
    val captureRev by app.captureRevision.collectAsState()
    var overlayAllowed by remember { mutableStateOf(true) }
    var rootAuthorized by remember { mutableStateOf(false) }
    val recentTasks by remember(app.dataLayer) {
        app.dataLayer?.recognitionTaskPort?.observeRecent(1)
    }?.collectAsState(initial = emptyList()) ?: remember { mutableStateOf(emptyList()) }
    val merchantRules by remember(app.dataLayer) {
        app.dataLayer?.merchantRuleRepository?.observeAll()
    }?.collectAsState(initial = emptyList()) ?: remember { mutableStateOf(emptyList()) }
    val trashedItems by remember(app.dataLayer) {
        app.dataLayer?.trashedTransactionRepository?.observeAll()
    }?.collectAsState(initial = emptyList()) ?: remember { mutableStateOf(emptyList()) }

    fun refreshPermissionStates() {
        overlayAllowed = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        rootAuthorized = RootPrivilegeManager.isRootEverAuthorized(context)
    }

    LaunchedEffect(captureRev, state.prefs.autoBookkeepingEnabled) {
        refreshPermissionStates()
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissionStates()
                app.refreshRootHealth()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val prefs = state.prefs
    val totalApps = PaymentApps.entries.size
    val enabledAppsCount = prefs.enabledPaymentApps.count { it in PaymentApps.allPackageNames }
    val lastTask: RecognitionTask? = recentTasks.firstOrNull()
    val maskedLastHint = lastTask?.let { maskMoneyInMessage(it.message, prefs.privacyMaskEnabled) }

    val violetColors = resolveBadgeColors("#7C5CE6", isDark = jade.isDark)
    val tealColors = resolveBadgeColors("#0F8A6C", isDark = jade.isDark)
    val terracottaColors = resolveBadgeColors("#E06B3E", isDark = jade.isDark)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { CleanTopBar(title = "我的", onBack = onBack) },
    ) { innerPadding ->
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
                item(key = "hero_root") {
                    MineRootHeroCard(
                        rootHealthy = rootHealthy,
                        rootAuthorized = rootAuthorized,
                        overlayAllowed = overlayAllowed,
                        autoBookkeepingEnabled = prefs.autoBookkeepingEnabled,
                        enabledAppsCount = enabledAppsCount,
                        totalApps = totalApps,
                        lastTask = lastTask,
                        lastTaskMaskedMessage = maskedLastHint,
                        zoneId = zoneId,
                        onOpenRootCenter = onOpenRootCenter,
                        onToggleAuto = { enabled ->
                            if (enabled && !rootAuthorized) {
                                onOpenRootCenter()
                            } else {
                                app.setAutoBookkeepingEnabled(enabled)
                            }
                        },
                        onActionClick = {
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
                    )
                }

                item(key = "card_manage_bento") {
                    SectionHeaderRow(title = "账本与记录")
                    MineManagementBentoGrid(
                        categoryCount = state.categories.size,
                        ledgerCount = state.ledgers.size,
                        activeLedger = state.activeLedger,
                        budgetCount = state.budgets.size,
                        enabledRecurringCount = state.recurringRules.count { it.isEnabled },
                        onOpenCategories = onOpenCategories,
                        onOpenLedgers = onOpenLedgers,
                        onOpenBudgets = onOpenBudgets,
                        onOpenRecurring = onOpenRecurring,
                    )
                    Spacer(Modifier.height(10.dp))
                    PaperCard {
                        SettingsRow(
                            title = "商户分类规则",
                            subtitle = "本地离线自学习与关键词匹配",
                            trailingPillText = "${merchantRules.size} 条",
                            leadingIcon = Icons.AutoMirrored.Rounded.Rule,
                            leadingArtworkRes = R.drawable.ic_art_mine_rules,
                            leadingTint = violetColors.foreground,
                            leadingContainerColor = violetColors.container,
                            onClick = onOpenMerchantRules,
                        )
                        PaperHairlineDivider(startIndent = 64.dp, endIndent = JadeSpacing.lg)
                        SettingsRow(
                            title = "账单回收站",
                            subtitle = "已删账单保留 30 天，支持一键恢复并回算余额",
                            trailingPillText = if (trashedItems.isNotEmpty()) "${trashedItems.size} 笔" else null,
                            leadingIcon = Icons.Rounded.DeleteSweep,
                            leadingTint = jade.expense,
                            leadingContainerColor = jade.expenseContainer,
                            onClick = onOpenTrashBin,
                        )
                    }
                }

                item(key = "card_data_and_security") {
                    SectionHeaderRow(title = "数据、外观与关于")
                    val themeLabel = when (prefs.themeMode) {
                        ThemeMode.SYSTEM -> "跟随系统"
                        ThemeMode.LIGHT -> "温润纸感"
                        ThemeMode.DARK -> "墨玉深炭"
                    }
                    val lockLabel = if (prefs.biometricLockEnabled) "应用锁已开启" else "应用锁未开启"
                    PaperCard {
                        SettingsRow(
                            title = "备份与账单导入导出",
                            subtitle = "明文 JSON 全量备份 · 微信 / 支付宝 / 钱迹 CSV 批次可撤销",
                            trailingPillText = if (state.importBatches.isNotEmpty()) "${state.importBatches.size} 批" else null,
                            leadingIcon = Icons.Rounded.SaveAlt,
                            leadingArtworkRes = R.drawable.ic_art_acc_wallet,
                            leadingTint = tealColors.foreground,
                            leadingContainerColor = tealColors.container,
                            onClick = onOpenBackupImport,
                        )
                        PaperHairlineDivider(startIndent = 64.dp, endIndent = JadeSpacing.lg)
                        SettingsRow(
                            title = "外观、应用锁与记账偏好",
                            subtitle = "$themeLabel · $lockLabel",
                            leadingIcon = Icons.Rounded.Palette,
                            leadingArtworkRes = R.drawable.ic_art_mine_appearance,
                            leadingTint = terracottaColors.foreground,
                            leadingContainerColor = terracottaColors.container,
                            onClick = onOpenSecurityPrefs,
                        )
                        PaperHairlineDivider(startIndent = 64.dp, endIndent = JadeSpacing.lg)
                        SettingsRow(
                            title = "关于青笺记与 GPL-3.0 开源许可",
                            subtitle = "LICENSE / NOTICE.md / 第三方开源清单",
                            trailingPillText = "v${BuildConfig.VERSION_NAME}",
                            leadingContent = {
                                LedgerCoverBadge(iconKey = "ledger_default", size = 38.dp)
                            },
                            onClick = onOpenAbout,
                        )
                    }
                }

                item(key = "offline_pledge_footer") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = jade.incomeContainer.copy(alpha = if (jade.isDark) 0.55f else 0.72f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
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
                                    text = "100% 本地离线 · 零网权 · 无广告 · 无遥测",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = jade.statusHealthy,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
