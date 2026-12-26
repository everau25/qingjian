/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.rootcenter

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.usecase.LedgerManagementUseCase
import com.evenau25.qingjian.ui.components.AccountBadge
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.SettingsRow
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.runDurableForUi
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.CoroutineScope
import java.util.Locale

internal fun resolveChannelDefaultAccount(
    channel: String,
    accounts: List<Account>,
    channelDefaults: List<ChannelDefaultAccount>,
): Account? {
    val boundId = channelDefaults
        .firstOrNull { it.channel.trim().equals(channel, ignoreCase = true) }
        ?.accountId
        ?: return null
    return accounts.firstOrNull { it.id == boundId && !it.isArchived }
}

internal fun channelDefaultRowTitle(channel: String): String = when (channel.lowercase(Locale.ROOT)) {
    LedgerManagementUseCase.CHANNEL_WECHAT -> "微信支付默认账户"
    LedgerManagementUseCase.CHANNEL_ALIPAY -> "支付宝默认账户"
    LedgerManagementUseCase.CHANNEL_ABC -> "农行默认账户"
    else -> "${channel}默认账户"
}

internal fun formatChannelDefaultUpdatedMessage(
    channel: String,
    accountName: String?,
): String {
    val label = when (channel.lowercase(Locale.ROOT)) {
        LedgerManagementUseCase.CHANNEL_WECHAT -> "微信支付"
        LedgerManagementUseCase.CHANNEL_ALIPAY -> "支付宝"
        LedgerManagementUseCase.CHANNEL_ABC -> "农行"
        else -> channel
    }
    return if (accountName.isNullOrBlank()) {
        "已取消${label}自动默认账户（将回退通用默认）"
    } else {
        "已将${label}默认账户设为「$accountName」"
    }
}

internal fun applyRootCenterChannelDefault(
    app: QingJianApp,
    uiScope: CoroutineScope,
    snackbar: SnackbarHostState,
    accounts: List<Account>,
    channel: String,
    accountId: Long?,
) {
    val pickedName = accountId?.let { id -> accounts.firstOrNull { it.id == id && !it.isArchived }?.name }
    runDurableForUi(
        appScope = app.applicationScope,
        uiScope = uiScope,
        work = {
            val useCase = app.dataLayer?.ledgerManagementUseCase ?: error("数据层未就绪")
            useCase.setChannelDefault(channel, accountId)
        },
        onUiResult = { res ->
            res.onSuccess {
                snackbar.showSnackbar(formatChannelDefaultUpdatedMessage(channel, pickedName))
            }.onFailure { err ->
                snackbar.showSnackbar(err.message?.ifBlank { null } ?: "更新默认账户失败")
            }
        },
    )
}

@Composable
internal fun RootCenterChannelDefaultCard(
    accounts: List<Account>,
    channelDefaults: List<ChannelDefaultAccount>,
    onSetChannelDefault: (channel: String, accountId: Long?) -> Unit,
) {
    val jade = LocalJadeColors.current
    val boltBadge = resolveBadgeColors("#147A6E", isDark = jade.isDark)
    val activeAccounts = remember(accounts) { accounts.filterNot { it.isArchived } }
    val wechatAccount = remember(activeAccounts, channelDefaults) {
        resolveChannelDefaultAccount(LedgerManagementUseCase.CHANNEL_WECHAT, activeAccounts, channelDefaults)
    }
    val alipayAccount = remember(activeAccounts, channelDefaults) {
        resolveChannelDefaultAccount(LedgerManagementUseCase.CHANNEL_ALIPAY, activeAccounts, channelDefaults)
    }
    val abcAccount = remember(activeAccounts, channelDefaults) {
        resolveChannelDefaultAccount(LedgerManagementUseCase.CHANNEL_ABC, activeAccounts, channelDefaults)
    }
    var pickingChannel by remember { mutableStateOf<String?>(null) }

    PaperCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = JadeSpacing.lg, end = JadeSpacing.lg, top = JadeSpacing.md, bottom = JadeSpacing.xs),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GlyphBadge(
                    icon = Icons.Rounded.Bolt,
                    tint = boltBadge.foreground,
                    containerColor = boltBadge.container,
                    size = 34.dp,
                    containerBottomColor = boltBadge.containerBottom,
                    borderColor = boltBadge.border,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "自动记账默认落账账户",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "仅在未识别到具体银行卡尾号或花呗/零钱通等子渠道时生效",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        PaperHairlineDivider(startIndent = JadeSpacing.lg, endIndent = JadeSpacing.lg)
        SettingsRow(
            title = channelDefaultRowTitle(LedgerManagementUseCase.CHANNEL_WECHAT),
            trailingPillText = wechatAccount?.name ?: "未指定",
            leadingContent = {
                AccountBadge(iconKey = "account_wechat", name = "微信", size = 34.dp)
            },
            onClick = { pickingChannel = LedgerManagementUseCase.CHANNEL_WECHAT },
        )
        PaperHairlineDivider(startIndent = 64.dp, endIndent = JadeSpacing.lg)
        SettingsRow(
            title = channelDefaultRowTitle(LedgerManagementUseCase.CHANNEL_ALIPAY),
            trailingPillText = alipayAccount?.name ?: "未指定",
            leadingContent = {
                AccountBadge(iconKey = "account_alipay", name = "支付宝", size = 34.dp)
            },
            onClick = { pickingChannel = LedgerManagementUseCase.CHANNEL_ALIPAY },
        )
        if (abcAccount != null) {
            PaperHairlineDivider(startIndent = 64.dp, endIndent = JadeSpacing.lg)
            SettingsRow(
                title = channelDefaultRowTitle(LedgerManagementUseCase.CHANNEL_ABC),
                trailingPillText = abcAccount.name,
                leadingContent = {
                    AccountBadge(iconKey = "account_bank_abc", name = "农业银行", size = 34.dp)
                },
                onClick = { pickingChannel = LedgerManagementUseCase.CHANNEL_ABC },
            )
        }
    }

    val activeChannel = pickingChannel
    if (activeChannel != null) {
        val currentBoundId = when (activeChannel) {
            LedgerManagementUseCase.CHANNEL_WECHAT -> wechatAccount?.id
            LedgerManagementUseCase.CHANNEL_ALIPAY -> alipayAccount?.id
            LedgerManagementUseCase.CHANNEL_ABC -> abcAccount?.id
            else -> null
        }
        ChannelDefaultAccountPickerDialog(
            title = "选择${channelDefaultRowTitle(activeChannel)}",
            accounts = activeAccounts,
            selectedAccountId = currentBoundId,
            onSelect = { chosenId ->
                pickingChannel = null
                onSetChannelDefault(activeChannel, chosenId)
            },
            onDismiss = { pickingChannel = null },
        )
    }
}

@Composable
private fun ChannelDefaultAccountPickerDialog(
    title: String,
    accounts: List<Account>,
    selectedAccountId: Long?,
    onSelect: (Long?) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    val hairline = LocalJadeColors.current.hairline
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 340.dp)) {
                item(key = "clear_channel_default") {
                    val isSelected = selectedAccountId == null
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(null) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GlyphBadge(
                            icon = Icons.Rounded.Close,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            size = 38.dp,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "不指定（回退通用默认）",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "取消该渠道专属绑定，按系统默认账户落账",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = hairline)
                }
                if (accounts.isEmpty()) {
                    item(key = "no_active_accounts") {
                        Text(
                            text = "暂无可用的未归档账户，请先在资产页添加账户。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                } else {
                    items(accounts, key = { it.id }) { acc ->
                        val isSelected = acc.id == selectedAccountId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(acc.id) }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AccountBadge(account = acc, size = 38.dp)
                            Text(
                                text = acc.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = hairline)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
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
