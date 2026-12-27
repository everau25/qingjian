/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.rootcenter

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.diag.ManualDebugSessionBundle
import com.evenau25.qingjian.diag.ManualDebugUiState
import com.evenau25.qingjian.ui.components.AccountIconCategory
import com.evenau25.qingjian.ui.components.AccountMiniIcon
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.resolveAccountBrandSpec
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.LocalJadeColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BankNotifyMatrixCard(
    enabled: Boolean,
    enabledBankIds: Set<String>,
    onToggleMaster: (Boolean) -> Unit,
    onToggleBank: (String, Boolean) -> Unit,
    onToggleAll: (Boolean) -> Unit,
) {
    val standardSources = BankNotificationApp.standardEntries
    val enabledCount = standardSources.count { it.id in enabledBankIds }
    val allSelected = enabledCount == standardSources.size
    val wechatNotifyEnabled = BankNotificationApp.WECHAT_NOTIFY.id in enabledBankIds
    val jade = LocalJadeColors.current
    val bankBadge = resolveBadgeColors("#E69524", isDark = jade.isDark)

    PaperCard {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GlyphBadge(Icons.Rounded.AccountBalance, bankBadge.foreground, bankBadge.container, size = 34.dp, containerBottomColor = bankBadge.containerBottom, borderColor = bankBadge.border)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "银行与动账通知监听",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "纯 Root (UID-0) Shell 裁剪直读 · 零「通知使用权」权限",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = enabled, onCheckedChange = onToggleMaster)
            }

            if (enabled) {
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "已启用 $enabledCount/${standardSources.size} 个银行、钱包、电商与短信源",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onToggleAll(!allSelected) }) {
                        Text(if (allSelected) "全部关闭" else "全选默认")
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    standardSources.forEach { bank ->
                        val checked = bank.id in enabledBankIds
                        val brandSpec = if (bank.isSmsCarrier) {
                            null
                        } else {
                            resolveAccountBrandSpec(
                                iconKey = null,
                                kind = if (bank.isWalletNotify || bank.isEcommerceNotify) "wallet" else "bank",
                                accountName = bank.bankName,
                            ).takeIf { it.category != AccountIconCategory.GENERAL }
                        }
                        Surface(
                            onClick = { onToggleBank(bank.id, !checked) },
                            shape = CircleShape,
                            color = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLow,
                            border = if (checked) null else BorderStroke(0.5.dp, jade.hairline),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                if (brandSpec != null) {
                                    Box(
                                        modifier = Modifier
                                            .size(18.dp)
                                            .clip(CircleShape)
                                            .background(if (checked) Color.White.copy(alpha = 0.94f) else Color.Transparent),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        AccountMiniIcon(
                                            iconKey = brandSpec.iconKey,
                                            name = bank.bankName,
                                            size = if (checked) 13.dp else 15.dp,
                                        )
                                    }
                                }
                                Text(
                                    text = bank.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (checked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            }
                        }
                    }
                }
                PaperHairlineDivider(modifier = Modifier.padding(vertical = 10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "微信支付通知兜底（可选 · 默认关闭）",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            "补齐锁屏收款与乘车码/免密扣款。需在微信开启「通知显示消息详情」；已启用 Shell 侧白名单过滤（普通聊天不进 App）与 1.5s 群聊防抖，群聊频繁时可能略增耗电。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = wechatNotifyEnabled,
                        onCheckedChange = { on -> onToggleBank(BankNotificationApp.WECHAT_NOTIFY.id, on) },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "2 分钟内同金额自动与前台截屏合并（保留商户名 + 自动匹配尾号银行卡，静默不双记）；支持通用【XX银行】短信兜底，自动过滤验证码与广告。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun ManualDebugRecorderCard(
    debugState: ManualDebugUiState,
    includeSanitizedText: Boolean,
    showFloatingPill: Boolean,
    onToggleIncludeText: (Boolean) -> Unit,
    onToggleShowPill: (Boolean) -> Unit,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onPreviewSession: () -> Unit,
    onShareSession: () -> Unit,
    onSaveSession: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val recBadge = resolveBadgeColors("#E06B3E", isDark = jade.isDark)
    PaperCard {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GlyphBadge(Icons.Rounded.BugReport, recBadge.foreground, recBadge.container, size = 34.dp, containerBottomColor = recBadge.containerBottom, borderColor = recBadge.border)
                Text("手动调试录制（复现 BUG 专用）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "点击开始后去支付页复现一次，再点停止即可导出仅包含本次操作的干净日志；超时 10 分钟自动止停。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (debugState.recording) jade.incomeContainer else MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (debugState.recording) {
                            "● 正在录制 #${debugState.sessionId} · 已捕获 ${debugState.eventCount} 条事件"
                        } else {
                            debugState.liveStatus
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (debugState.recording) jade.statusHealthy else MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (debugState.recording) {
                        Text(
                            text = "实时状态：${debugState.liveStatus}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            if (debugState.recording) {
                Button(
                    onClick = onStopRecording,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = jade.statusError),
                ) {
                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("停止录制并生成本次调试包")
                }
            } else {
                Button(onClick = onStartRecording, shape = CircleShape, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.FiberManualRecord, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("开始手动调试录制")
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("附带去敏页面文本（仅本次录制生效）", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "保留页面状态词/按钮/金额骨架，仍自动隐藏密码页与手机号/身份证/完整卡号；平时保持 100% 零文本",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = includeSanitizedText,
                    enabled = !debugState.recording,
                    onCheckedChange = onToggleIncludeText,
                )
            }
            PaperHairlineDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("录制时显示迷你悬浮调试条", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "实时查看当前页面与拦截原因，截屏瞬间自动隐身不干扰识别",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = showFloatingPill,
                    enabled = !debugState.recording,
                    onCheckedChange = onToggleShowPill,
                )
            }

            val completed = debugState.lastCompletedSession
            if (!debugState.recording && completed != null) {
                PaperHairlineDivider(modifier = Modifier.padding(vertical = 10.dp))
                Text(
                    text = "最近一次录制 (#${completed.sessionId} · ${completed.eventsCount} 条 · ${if (completed.includeSanitizedText) "含去敏文本" else "零文本"})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onShareSession, shape = CircleShape, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("分享本次调试包")
                    }
                    OutlinedButton(onClick = onSaveSession, shape = CircleShape, modifier = Modifier.weight(1f)) {
                        Text("另存 JSON")
                    }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = onPreviewSession, shape = CircleShape, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("在 App 内预览本次录制日志")
                }
            }
        }
    }
}

@Composable
internal fun DebugSessionPreviewDialog(
    bundle: ManualDebugSessionBundle,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("调试会话 #${bundle.sessionId} (${bundle.eventsCount} 条)") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 400.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = ManualDebugRecorder.buildReadablePreview(bundle),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
            }
        },
        dismissButton = { TextButton(onClick = onCopy) { Text("复制全文") } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
internal fun ToggleLine(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
