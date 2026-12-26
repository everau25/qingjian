/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.assets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.usecase.LedgerManagementUseCase
import com.evenau25.qingjian.ui.components.AccountBadge
import com.evenau25.qingjian.ui.components.AccountBrandSpec
import com.evenau25.qingjian.ui.components.AccountIconCategory
import com.evenau25.qingjian.ui.components.GroupedAccountIconSpecs
import com.evenau25.qingjian.ui.components.parseColorHex
import com.evenau25.qingjian.ui.components.resolveAccountBrandSpec
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/** Short segmented-tab labels inside [AccountIconPickerSheet]. */
internal fun accountIconCategoryTabLabel(category: AccountIconCategory): String = when (category) {
    AccountIconCategory.PAYMENT_PLATFORM -> "支付钱包"
    AccountIconCategory.BANK -> "银行"
    AccountIconCategory.GENERAL -> "通用"
}

/** Resolves the `(iconKey, defaultColorHex)` pair automatically synced upon picking an account icon. */
internal fun resolveSelectedIconResult(spec: AccountBrandSpec): Pair<String, String> =
    spec.iconKey to spec.defaultColorHex

/** Tappable 52dp account badge with subtle corner edit indicator triggering [AccountIconPickerSheet]. */
@Composable
internal fun AccountEditableAvatar(
    iconKey: String,
    kind: String,
    name: String,
    colorHex: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(56.dp)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        AccountBadge(
            iconKey = iconKey,
            kind = kind,
            name = name.trim().ifBlank { null },
            colorHex = colorHex,
            size = 52.dp,
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size(20.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Edit,
                contentDescription = "更换账户图标",
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(11.dp),
            )
        }
    }
}

/** Compact single-line form row with trailing value and chevron used by type & auto-default pickers. */
@Composable
internal fun CompactFormPickerRow(
    title: String,
    subtitle: String?,
    subtitleIsError: Boolean,
    valueText: String,
    emphasizeValue: Boolean,
    onClick: () -> Unit,
) {
    val jade = LocalJadeColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(JadeRadii.input))
            .clickable(onClick = onClick)
            .padding(vertical = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (subtitleIsError) jade.expense else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(modifier = Modifier.width(JadeSpacing.sm))
        Text(
            text = valueText,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (emphasizeValue) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (emphasizeValue) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.width(2.dp))
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.size(18.dp),
        )
    }
}

/**
 * On-demand bottom sheet for picking an account icon across payment wallets, banks, and general artwork.
 * Selecting any icon automatically syncs its built-in brand color and dismisses the sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountIconPickerSheet(
    name: String,
    kind: String,
    iconKey: String,
    onSelectIcon: (iconKey: String, defaultColorHex: String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val resolvedSpec = remember(iconKey, kind, name) {
        resolveAccountBrandSpec(iconKey = iconKey, kind = kind, accountName = name.trim().ifBlank { null })
    }
    var selectedCategory by remember { mutableStateOf(resolvedSpec.category) }
    val activeSpecs = remember(selectedCategory) {
        GroupedAccountIconSpecs.firstOrNull { it.first == selectedCategory }?.second
            ?: GroupedAccountIconSpecs.firstOrNull()?.second.orEmpty()
    }
    val jade = LocalJadeColors.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = JadeRadii.hero, topEnd = JadeRadii.hero),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "选择账户图标",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "选择后自动匹配品牌色，改名后图标保持不变",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = resolvedSpec.displayName,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(modifier = Modifier.padding(3.dp)) {
                    GroupedAccountIconSpecs.forEach { (category, specs) ->
                        val active = category == selectedCategory
                        Surface(
                            onClick = { selectedCategory = category },
                            shape = CircleShape,
                            color = if (active) MaterialTheme.colorScheme.surface else Color.Transparent,
                            shadowElevation = if (active && !jade.isDark) 1.dp else 0.dp,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = "${accountIconCategoryTabLabel(category)}(${specs.size})",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                activeSpecs.chunked(4).forEach { rowSpecs ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowSpecs.forEach { spec ->
                            val selected = resolvedSpec.iconKey == spec.iconKey
                            val tileAccent = parseColorHex(spec.defaultColorHex, MaterialTheme.colorScheme.primary)
                            AccountIconGridTile(
                                spec = spec,
                                selected = selected,
                                accent = tileAccent,
                                onClick = {
                                    val (nextKey, nextColor) = resolveSelectedIconResult(spec)
                                    onSelectIcon(nextKey, nextColor)
                                    onDismiss()
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(4 - rowSpecs.size) { Spacer(modifier = Modifier.weight(1f)) }
                    }
                }
            }
            Spacer(modifier = Modifier.height(JadeSpacing.sm))
        }
    }
}

@Composable
private fun AccountIconGridTile(
    spec: AccountBrandSpec,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) accent.copy(alpha = 0.11f) else Color.Transparent,
        border = if (selected) {
            BorderStroke(1.5.dp, accent)
        } else {
            BorderStroke(JadeRadii.hairline, LocalJadeColors.current.hairline.copy(alpha = 0.5f))
        },
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            AccountBadge(iconKey = spec.iconKey, kind = null, name = null, colorHex = spec.defaultColorHex, size = 38.dp)
            Text(
                text = spec.displayName,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Lightweight multi-select dialog for binding/unbinding auto-bookkeeping default channels. */
@Composable
internal fun AccountChannelDefaultDialog(
    currentAccountId: Long?,
    initialChannels: Set<String>,
    origBoundChannels: Set<String>,
    allAccounts: List<Account>,
    channelDefaults: List<ChannelDefaultAccount>,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    var draft by remember { mutableStateOf(normalizeConfigurableChannels(initialChannels)) }
    val options = remember(origBoundChannels, initialChannels) {
        buildList {
            add(LedgerManagementUseCase.CHANNEL_WECHAT to "微信支付默认账户")
            add(LedgerManagementUseCase.CHANNEL_ALIPAY to "支付宝默认账户")
            if (LedgerManagementUseCase.CHANNEL_ABC in origBoundChannels ||
                LedgerManagementUseCase.CHANNEL_ABC in initialChannels
            ) {
                add(LedgerManagementUseCase.CHANNEL_ABC to "农行默认账户")
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("自动记账默认渠道") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(JadeSpacing.xs)) {
                Text(
                    text = "勾选后，对应渠道未识别到具体银行卡或子渠道时将自动落账至此账户。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(JadeSpacing.xs))
                options.forEach { (channel, label) ->
                    val checked = channel in draft
                    val otherOwner = currentOtherOwnerNameForChannel(channel, currentAccountId, allAccounts, channelDefaults)
                    val toggle = { draft = if (checked) draft - channel else draft + channel }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(JadeRadii.input))
                            .clickable(onClick = toggle)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { toggle() })
                        Spacer(modifier = Modifier.width(JadeSpacing.xs))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            if (!otherOwner.isNullOrBlank()) {
                                Text(
                                    text = if (checked) "保存后将从「$otherOwner」切换至此账户" else "当前默认：$otherOwner",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = { TextButton(onClick = { onConfirm(draft) }) { Text("确定") } },
    )
}
