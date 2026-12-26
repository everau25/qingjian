/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.assets

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.usecase.AccountChannelResolver
import com.evenau25.qingjian.ui.components.DayGroupSkeletonCard
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.PrimaryTabTrailingActions
import com.evenau25.qingjian.ui.components.SummarySkeletonCard
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.channelDisplayLabel
import com.evenau25.qingjian.ui.theme.JadeSpacing
import java.util.Locale

/** Primary 资产 tab displaying the Deep Jade net-worth hero card and grouped account cards. */
@Composable
fun AssetsScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    rootHealthy: Boolean?,
    bottomContentPadding: Dp,
    onOpenMine: () -> Unit,
    onOpenRootCenter: () -> Unit = {},
    onOpenTransfer: () -> Unit = {},
    onAddAccount: () -> Unit,
    onOpenAccount: (Long) -> Unit,
) {
    val privacyMask = state.prefs.privacyMaskEnabled
    val channelsByAccountId = remember(state.channelDefaults, state.allAccounts) {
        buildAccountChannelBadges(state.channelDefaults, state.allAccounts)
    }
    val archivedAccounts = remember(state.allAccounts) {
        state.allAccounts
            .filter { it.isArchived }
            .sortedWith(compareBy<Account> { it.sortOrder }.thenBy { it.id })
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        AssetsTopBar(
            privacyMask = privacyMask,
            rootHealthy = rootHealthy,
            onTogglePrivacy = viewModel::togglePrivacyMask,
            onAddAccount = onAddAccount,
            onOpenRootCenter = onOpenRootCenter,
            onOpenMine = onOpenMine,
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = JadeSpacing.lg,
                end = JadeSpacing.lg,
                top = JadeSpacing.xs,
                bottom = bottomContentPadding,
            ),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            if (state.errorMessage != null) {
                item(key = "assets_error") {
                    ErrorRetryCard(
                        message = state.errorMessage,
                        onRetry = viewModel::refresh,
                        onDismiss = viewModel::clearError,
                    )
                }
            }

            if (!state.isLoaded) {
                item(key = "assets_skel_hero") { SummarySkeletonCard() }
                item(key = "assets_skel_1") { DayGroupSkeletonCard(rowCount = 3) }
                item(key = "assets_skel_2") { DayGroupSkeletonCard(rowCount = 2) }
                return@LazyColumn
            }

            item(key = "assets_hero") {
                NetWorthHeroCard(
                    summary = state.netWorthSummary,
                    privacyMask = privacyMask,
                    onOpenTransfer = onOpenTransfer,
                    onAddAccount = onAddAccount,
                )
            }

            if (state.accountGroups.isEmpty()) {
                item(key = "assets_empty") {
                    EmptyStateCard(
                        icon = Icons.Rounded.AccountBalanceWallet,
                        illustrationRes = R.drawable.art_empty_assets,
                        title = "暂无启用账户",
                        subtitle = if (archivedAccounts.isNotEmpty()) {
                            "当前有 ${archivedAccounts.size} 个已归档账户，可在下方展开恢复或新建常用账户。"
                        } else {
                            "添加微信、支付宝、银行卡或现金账户来跟踪净资产变化。"
                        },
                        primaryActionLabel = "添加账户",
                        onPrimaryAction = onAddAccount,
                    )
                }
            } else {
                items(state.accountGroups, key = { "group_${it.key}" }) { group ->
                    AccountGroupCard(
                        group = group,
                        privacyMask = privacyMask,
                        channelsByAccountId = channelsByAccountId,
                        onOpenAccount = onOpenAccount,
                    )
                }
            }

            if (archivedAccounts.isNotEmpty()) {
                item(key = "assets_archived_section") {
                    ArchivedAccountsSection(
                        archivedAccounts = archivedAccounts,
                        privacyMask = privacyMask,
                        onOpenAccount = onOpenAccount,
                        onRestoreAccount = { accountId -> viewModel.restoreAccount(accountId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AssetsTopBar(
    privacyMask: Boolean,
    rootHealthy: Boolean?,
    onTogglePrivacy: () -> Unit,
    onAddAccount: () -> Unit,
    onOpenRootCenter: () -> Unit,
    onOpenMine: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(start = JadeSpacing.lg, end = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "资产",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onTogglePrivacy, modifier = Modifier.size(42.dp)) {
            Icon(
                imageVector = if (privacyMask) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                contentDescription = if (privacyMask) "显示金额" else "隐藏金额",
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        IconButton(onClick = onAddAccount, modifier = Modifier.size(42.dp)) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = "添加账户",
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        PrimaryTabTrailingActions(
            rootHealthy = rootHealthy,
            onOpenRootCenter = onOpenRootCenter,
            onOpenMine = onOpenMine,
        )
    }
}

private val CHANNEL_BADGE_ORDER: Map<String, Int> = mapOf(
    "wechat" to 0,
    "alipay" to 1,
    "abc" to 2,
    "abc_bank" to 2,
)

/** Formats plain-language auto-default badge text for an account's bound channels (excluding `"default"`). */
internal fun formatAccountAutoDefaultBadge(channels: Collection<String>): String? {
    val labels = channels
        .asSequence()
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() && it != AccountChannelResolver.CHANNEL_DEFAULT }
        .sortedWith(compareBy<String>({ CHANNEL_BADGE_ORDER[it] ?: Int.MAX_VALUE }, { it }))
        .map { channel ->
            when (channel) {
                "wechat" -> "微信"
                "alipay" -> "支付宝"
                "abc", "abc_bank" -> "农行"
                else -> channelDisplayLabel(channel)
            }
        }
        .distinct()
        .toList()
    if (labels.isEmpty()) return null
    return "${labels.joinToString("/")}自动默认"
}

/** Builds active-account ID -> plain-language auto-default badge map, ignoring archived/dangling/default rows. */
internal fun buildAccountChannelBadges(
    channelDefaults: List<ChannelDefaultAccount>,
    accounts: List<Account>,
): Map<Long, String> {
    if (channelDefaults.isEmpty() || accounts.isEmpty()) return emptyMap()
    val activeAccountIds = accounts
        .asSequence()
        .filter { !it.isArchived && it.id > 0L }
        .map { it.id }
        .toHashSet()
    if (activeAccountIds.isEmpty()) return emptyMap()
    return channelDefaults
        .asSequence()
        .filter { it.accountId in activeAccountIds }
        .groupBy({ it.accountId }, { it.channel })
        .mapNotNull { (accountId, channels) ->
            formatAccountAutoDefaultBadge(channels)?.let { badge -> accountId to badge }
        }
        .toMap()
}
