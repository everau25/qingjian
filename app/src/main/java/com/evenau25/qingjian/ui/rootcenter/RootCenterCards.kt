/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.rootcenter

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.domain.model.CrashRecord
import com.evenau25.qingjian.domain.model.RecognitionTask
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.root.RootActionReport
import com.evenau25.qingjian.root.RootStatusSnapshot
import com.evenau25.qingjian.ui.components.AccountIconCategory
import com.evenau25.qingjian.ui.components.AccountMiniIcon
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.resolveAccountBrandSpec
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.maskMoneyInMessage
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT)

@Composable
internal fun TelemetryStatusCard(
    deviceStrip: String,
    snapshot: RootStatusSnapshot?,
    actionReport: RootActionReport?,
    runningSetup: Boolean,
    onRunSetup: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenNotificationSettings: () -> Unit = {},
) {
    val jade = LocalJadeColors.current
    val shieldBadge = resolveBadgeColors("#147A6E", isDark = jade.isDark)
    PaperCard {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlyphBadge(Icons.Rounded.VerifiedUser, shieldBadge.foreground, shieldBadge.container, size = 34.dp, containerBottomColor = shieldBadge.containerBottom, borderColor = shieldBadge.border)
            Text("守卫健康与权限遥测", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(10.dp))
        Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Text(
                text = deviceStrip,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        val rootOk = snapshot?.rootGranted == true
        val streamOk = snapshot?.rootServiceRunning == true && snapshot.streamConnected
        val dozeOk = snapshot?.batteryExempt == true
        val overlayOk = snapshot?.overlayAllowed == true
        val notifyOk = snapshot?.notificationsEnabled == true
        val liveOk = snapshot?.promotedNotificationsAllowed == true

        TelemetryRow("Root 权限 (UID-0)", if (rootOk) "已授权" else "未授权", rootOk)
        TelemetryRow(
            label = "前台事件流 (logcat -b events)",
            pill = when {
                streamOk -> "活跃 · 心跳正常"
                snapshot?.rootServiceRunning == true -> "重连中"
                else -> "已停止"
            },
            healthy = streamOk,
            warn = snapshot?.rootServiceRunning == true && !streamOk,
        )
        TelemetryRow("ColorOS 16 保活与 Doze 白名单", if (dozeOk) "白名单就绪" else "待配置", dozeOk, warn = !dozeOk)
        TelemetryRow(
            label = "悬浮确认窗 (SYSTEM_ALERT_WINDOW)",
            pill = if (overlayOk) "已授权" else "去授权",
            healthy = overlayOk,
            warn = !overlayOk,
            onClick = if (!overlayOk) onOpenOverlaySettings else null,
        )
        TelemetryRow(
            label = "基础通知权限 (POST_NOTIFICATIONS)",
            pill = if (notifyOk) "已授权" else "去开启",
            healthy = notifyOk,
            warn = !notifyOk,
            onClick = if (!notifyOk) onOpenNotificationSettings else null,
        )
        TelemetryRow(
            label = "Android 16 实况通知 (PROMOTED)",
            pill = when {
                liveOk -> "已启用"
                notifyOk -> "高优通知兜底"
                else -> "需先开通知"
            },
            healthy = liveOk,
            warn = !liveOk,
        )

        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onRunSetup,
            enabled = !runningSetup,
            shape = CircleShape,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (runningSetup) "正在检测与配置…" else "一键检测 / 恢复纯 Root 守卫")
        }

        actionReport?.let { report ->
            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (report.ok) jade.incomeContainer else jade.expenseContainer,
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = report.summary,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (report.ok) jade.statusHealthy else jade.statusError,
                    )
                    report.steps.forEach { step ->
                        Text(
                            text = "${if (step.ok) "✓" else "✕"} ${step.label}：${step.detail}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun TelemetryRow(
    label: String,
    pill: String,
    healthy: Boolean,
    warn: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val jade = LocalJadeColors.current
    val (tint, bg) = when {
        healthy -> jade.statusHealthy to jade.incomeContainer
        warn -> jade.statusWarn to MaterialTheme.colorScheme.tertiaryContainer
        else -> jade.statusError to jade.expenseContainer
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = if (healthy) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Surface(shape = CircleShape, color = bg) {
            Text(
                text = pill,
                style = MaterialTheme.typography.labelSmall,
                color = tint,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PaymentAppsMatrixCard(
    enabledPackages: Set<String>,
    onToggleApp: (String, Boolean) -> Unit,
    onToggleAll: (Boolean) -> Unit,
) {
    val allApps = PaymentApps.entries
    val enabledCount = allApps.count { it.packageName in enabledPackages }
    val allEnabled = enabledCount == allApps.size
    val appsBadge = resolveBadgeColors("#2C8CE0", isDark = LocalJadeColors.current.isDark)

    PaperCard {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlyphBadge(Icons.Rounded.Apps, appsBadge.foreground, appsBadge.container, size = 34.dp, containerBottomColor = appsBadge.containerBottom, borderColor = appsBadge.border)
            Column(modifier = Modifier.weight(1f)) {
                Text("11 大支付与电商应用监听矩阵", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("已启用 $enabledCount/${allApps.size}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { onToggleAll(!allEnabled) }) {
                Text(if (allEnabled) "全部关闭" else "全选")
            }
        }
        Spacer(Modifier.height(8.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            allApps.forEach { app ->
                val checked = app.packageName in enabledPackages
                val brandSpec = resolveAccountBrandSpec(iconKey = null, kind = null, accountName = app.label)
                val showBrandIcon = brandSpec.category != AccountIconCategory.GENERAL
                Surface(
                    onClick = { onToggleApp(app.packageName, !checked) },
                    shape = CircleShape,
                    color = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLow,
                    border = if (checked) null else BorderStroke(0.5.dp, LocalJadeColors.current.hairline),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (showBrandIcon) {
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(if (checked) Color.White.copy(alpha = 0.94f) else Color.Transparent),
                                contentAlignment = Alignment.Center,
                            ) {
                                AccountMiniIcon(iconKey = brandSpec.iconKey, name = app.label, size = if (checked) 13.dp else 15.dp)
                            }
                        }
                        Text(
                            text = app.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (checked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "淘宝采用 45s 收银台后置窗口；美团 / 美团外卖 / 大众点评与微信/支付宝跨应用去重自动补全商户，日常浏览零唤醒。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        }
    }
}

@Composable
internal fun DiagnosticsAndBlackboxCard(
    recentTasks: List<RecognitionTask>,
    crashes: List<CrashRecord>,
    zoneId: ZoneId,
    privacyMask: Boolean = false,
    onDryRunPreview: () -> Unit,
    onExportDiagShare: () -> Unit,
    onExportDiagSave: () -> Unit,
    onOpenCrashViewer: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val diagBadge = resolveBadgeColors("#7C5CE6", isDark = jade.isDark)
    PaperCard {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlyphBadge(Icons.Rounded.HealthAndSafety, diagBadge.foreground, diagBadge.container, size = 34.dp, containerBottomColor = diagBadge.containerBottom, borderColor = diagBadge.border)
            Text("实时测试、最近记录与离线诊断", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(onClick = onDryRunPreview, shape = CircleShape, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.NotificationsActive, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text("试发悬浮确认卡与实况通知（不写账本）")
        }

        if (recentTasks.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text("最近 5 次识别记录", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            recentTasks.forEachIndexed { idx, task ->
                if (idx > 0) PaperHairlineDivider()
                val pkg = task.origin.substringAfter(':', task.origin)
                val appLabel = PaymentApps.byPackage(pkg)?.label ?: "手动"
                val ts = LocalDateTime.ofInstant(Instant.ofEpochMilli(task.updatedAtMs), zoneId).format(TIME_FMT)
                val (statusLabel, statusTint) = taskStatusBadge(task.status, jade.statusHealthy, jade.statusWarn, jade.statusError)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("$appLabel · ${maskMoneyInMessage(task.message, privacyMask)}", style = MaterialTheme.typography.bodyMedium)
                        Text(ts, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Surface(shape = CircleShape, color = statusTint.copy(alpha = 0.14f)) {
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = statusTint,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }
        }

        PaperHairlineDivider(modifier = Modifier.padding(vertical = 12.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onOpenCrashViewer)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Rounded.BugReport, contentDescription = null, tint = if (crashes.isEmpty()) jade.statusHealthy else jade.statusWarn)
            Column(modifier = Modifier.weight(1f)) {
                Text("崩溃黑匣子 (crash.log)", style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = if (crashes.isEmpty()) "近期无未捕获崩溃记录" else "共 ${crashes.size} 条脱敏崩溃日志 · 点击查看/复制/清空",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onExportDiagShare, shape = CircleShape, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(4.dp))
                Text("分享脱敏诊断 JSON")
            }
            OutlinedButton(onClick = onExportDiagSave, shape = CircleShape, modifier = Modifier.weight(1f)) {
                Text("另存诊断 JSON")
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Rounded.VerifiedUser, contentDescription = null, tint = jade.statusHealthy, modifier = Modifier.size(14.dp))
            Text(
                text = "Zero-PII 脱敏：敏感页、金额、商户与原文 OCR 均不写入诊断包",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        }
    }
}

private fun taskStatusBadge(
    status: RecognitionTaskStatus,
    healthy: Color,
    warn: Color,
    error: Color,
): Pair<String, Color> = when (status) {
    RecognitionTaskStatus.SUCCEEDED -> "已入账" to healthy
    RecognitionTaskStatus.REVIEW -> "待核对" to warn
    RecognitionTaskStatus.DUPLICATE -> "去重跳过" to warn
    RecognitionTaskStatus.DISMISSED -> "已忽略" to warn
    RecognitionTaskStatus.SKIPPED, RecognitionTaskStatus.NO_BILL -> "非账单/隐私" to warn
    RecognitionTaskStatus.PENDING_OVERLAY -> "待确认" to healthy
    RecognitionTaskStatus.FAILED -> "识别失败" to error
    RecognitionTaskStatus.CANCELLED -> "已取消" to warn
    else -> "处理中" to healthy
}

@Composable
internal fun CrashBlackboxDialog(
    crashes: List<CrashRecord>,
    zoneId: ZoneId,
    onCopy: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("崩溃黑匣子 (${crashes.size})") },
        text = {
            if (crashes.isEmpty()) {
                Text("暂无崩溃记录。", style = MaterialTheme.typography.bodyMedium)
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = buildCrashLogText(crashes, zoneId),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                    )
                }
            }
        },
        dismissButton = {
            if (crashes.isNotEmpty()) {
                Row {
                    TextButton(onClick = onClear) { Text("清空", color = LocalJadeColors.current.statusError) }
                    TextButton(onClick = onCopy) { Text("复制") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

internal fun buildCrashLogText(crashes: List<CrashRecord>, zoneId: ZoneId): String =
    crashes.joinToString("\n\n---\n\n") { rec ->
        val ts = LocalDateTime.ofInstant(Instant.ofEpochMilli(rec.occurredAtMs), zoneId).format(TIME_FMT)
        "[$ts] v${rec.appVersion}(${rec.versionCode}) ${rec.deviceSummary} [${rec.threadName}]\n${rec.summary}\n${rec.stackTrace}"
    }
