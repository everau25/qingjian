/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.assets

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.DayGroupSkeletonCard
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.MineEntryButton
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.StatusPill
import com.evenau25.qingjian.ui.components.SummarySkeletonCard
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.parseColorHex
import com.evenau25.qingjian.ui.state.AccountGroup
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.NetWorthSummary
import com.evenau25.qingjian.ui.state.channelDisplayLabel
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import com.evenau25.qingjian.ui.theme.MoneyRow

/** Primary 资产 tab displaying the Deep Jade net-worth hero card and grouped account cards. */
@Composable
fun AssetsScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    rootHealthy: Boolean?,
    bottomContentPadding: Dp,
    onOpenMine: () -> Unit,
    onAddAccount: () -> Unit,
    onOpenAccount: (Long) -> Unit,
) {
    val privacyMask = state.prefs.privacyMaskEnabled
    val channelsByAccountId = remember(state.channelDefaults) {
        state.channelDefaults
            .filter { it.channel != "default" }
            .groupBy({ it.accountId }, { channelDisplayLabel(it.channel) })
            .mapValues { (_, list) -> list.distinct().joinToString("/") }
    }
    val archivedCount = remember(state.allAccounts) { state.allAccounts.count { it.isArchived } }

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
                NetWorthHeroCard(summary = state.netWorthSummary, privacyMask = privacyMask)
            }

            if (state.accountGroups.isEmpty()) {
                item(key = "assets_empty") {
                    EmptyStateCard(
                        icon = Icons.Rounded.AccountBalanceWallet,
                        title = "暂无启用账户",
                        subtitle = if (archivedCount > 0) {
                            "当前有 $archivedCount 个已归档账户，你可以新建一个常用账户。"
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
                if (archivedCount > 0) {
                    item(key = "assets_archived_note") {
                        Text(
                            text = "另有 $archivedCount 个已归档账户（历史账单仍完整保留）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = JadeSpacing.xs, vertical = JadeSpacing.xs),
                        )
                    }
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
        IconButton(onClick = onTogglePrivacy, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = if (privacyMask) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                contentDescription = if (privacyMask) "显示金额" else "隐藏金额",
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        IconButton(onClick = onAddAccount, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = "添加账户",
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        MineEntryButton(rootHealthy = rootHealthy, onClick = onOpenMine)
    }
}

@Composable
private fun NetWorthHeroCard(
    summary: NetWorthSummary,
    privacyMask: Boolean,
) {
    val jade = LocalJadeColors.current
    val onHero = jade.onHeroCard
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(JadeRadii.hero),
        color = jade.heroCard,
        contentColor = onHero,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.padding(JadeSpacing.xl)) {
            Text(
                text = "净资产",
                style = MaterialTheme.typography.bodyMedium,
                color = onHero.copy(alpha = 0.82f),
            )
            Spacer(modifier = Modifier.height(JadeSpacing.xs))
            ClampedFontScale(1.15f) {
                Text(
                    text = formatDisplayMoney(summary.netWorthCents, privacyMask),
                    style = MoneyHero,
                    color = onHero,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(JadeSpacing.lg))
            HorizontalDivider(thickness = JadeRadii.hairline, color = onHero.copy(alpha = 0.22f))
            Spacer(modifier = Modifier.height(JadeSpacing.md))
            Row(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "总资产",
                        style = MaterialTheme.typography.labelMedium,
                        color = onHero.copy(alpha = 0.78f),
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = formatDisplayMoney(summary.totalAssetsCents, privacyMask),
                        style = MoneyRow,
                        color = onHero,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.width(JadeSpacing.lg))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "总负债",
                        style = MaterialTheme.typography.labelMedium,
                        color = onHero.copy(alpha = 0.78f),
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = formatDisplayMoney(summary.totalLiabilitiesCents, privacyMask),
                        style = MoneyRow,
                        color = onHero,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun AccountGroupCard(
    group: AccountGroup,
    privacyMask: Boolean,
    channelsByAccountId: Map<Long, String>,
    onOpenAccount: (Long) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = JadeSpacing.xs, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = group.label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatDisplayMoney(group.subtotalCents, privacyMask),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        PaperCard {
            group.accounts.forEachIndexed { index, account ->
                AccountListRow(
                    account = account,
                    channelText = channelsByAccountId[account.id],
                    privacyMask = privacyMask,
                    onClick = { onOpenAccount(account.id) },
                )
                if (index < group.accounts.lastIndex) {
                    PaperHairlineDivider(startIndent = 68.dp, endIndent = JadeSpacing.lg)
                }
            }
        }
    }
}

@Composable
private fun AccountListRow(
    account: Account,
    channelText: String?,
    privacyMask: Boolean,
    onClick: () -> Unit,
) {
    val accent = parseColorHex(account.colorHex, MaterialTheme.colorScheme.primary)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlyphBadge(
            icon = iconForKey(account.iconKey),
            tint = accent,
            containerColor = accent.copy(alpha = 0.13f),
            size = 40.dp,
        )
        Spacer(modifier = Modifier.width(JadeSpacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = account.name,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!channelText.isNullOrBlank() || !account.includeInNetWorth) {
                Spacer(modifier = Modifier.height(3.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (!channelText.isNullOrBlank()) {
                        StatusPill(
                            text = "自动关联：$channelText",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                        )
                    }
                    if (!account.includeInNetWorth) {
                        StatusPill(
                            text = "不计入净资产",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.width(JadeSpacing.sm))
        Text(
            text = formatDisplayMoney(account.balanceCents, privacyMask),
            style = MoneyRow,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        Spacer(modifier = Modifier.width(4.dp))
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
            modifier = Modifier.size(18.dp),
        )
    }
}
