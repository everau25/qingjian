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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.ui.components.AccountBadge
import com.evenau25.qingjian.ui.components.AccountIconCategory
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.StatusPill
import com.evenau25.qingjian.ui.components.resolveAccountBrandSpec
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.util.Locale

/** Consumer-friendly account category preset mapping directly to domain `accountType`, `kind`, and brand icon. */
@Immutable
internal data class AccountTypePreset(
    val groupKey: String,
    val title: String,
    val subtitle: String,
    val accountType: AccountType,
    val kind: String,
    val iconKey: String,
    val defaultColorHex: String,
)

/** Result of applying a type preset re-selection inside the edit form. */
internal data class AccountPresetSelectionResult(
    val accountType: AccountType,
    val kind: String,
    val iconKey: String,
    val colorHex: String,
)

/** Five mainstream account presets aligned 1:1 with `accountKindGroupKey` and `AccountBrandIcons`. */
internal val AccountTypePresets: List<AccountTypePreset> = listOf(
    AccountTypePreset(
        groupKey = "mobile",
        title = "移动支付",
        subtitle = "微信、支付宝、云闪付、电子钱包等",
        accountType = AccountType.ASSET,
        kind = "ewallet",
        iconKey = "account_ewallet",
        defaultColorHex = resolveAccountBrandSpec(iconKey = "account_ewallet").defaultColorHex,
    ),
    AccountTypePreset(
        groupKey = "bank",
        title = "银行储蓄",
        subtitle = "各大银行借记卡、工资卡等",
        accountType = AccountType.ASSET,
        kind = "bank",
        iconKey = "account_bank",
        defaultColorHex = resolveAccountBrandSpec(iconKey = "account_bank").defaultColorHex,
    ),
    AccountTypePreset(
        groupKey = "cash",
        title = "现金",
        subtitle = "日常现金、零钱备用金",
        accountType = AccountType.ASSET,
        kind = "cash",
        iconKey = "account_cash",
        defaultColorHex = resolveAccountBrandSpec(iconKey = "account_cash").defaultColorHex,
    ),
    AccountTypePreset(
        groupKey = "liability",
        title = "信用负债",
        subtitle = "银行信用卡、花呗、白条、月付等",
        accountType = AccountType.LIABILITY,
        kind = "credit_card",
        iconKey = "account_credit",
        defaultColorHex = resolveAccountBrandSpec(iconKey = "account_credit").defaultColorHex,
    ),
    AccountTypePreset(
        groupKey = "other",
        title = "理财与其他",
        subtitle = "余额宝、基金、储值卡、其他资产",
        accountType = AccountType.ASSET,
        kind = "invest",
        iconKey = "account_invest",
        defaultColorHex = resolveAccountBrandSpec(iconKey = "account_invest").defaultColorHex,
    ),
)

/** Maps any persisted `(accountType, kind)` pair (including legacy kinds) to its canonical preset. */
internal fun resolveAccountTypePreset(
    accountType: AccountType,
    kind: String,
): AccountTypePreset {
    if (accountType == AccountType.LIABILITY) {
        return AccountTypePresets.first { it.groupKey == "liability" }
    }
    val normalizedKind = kind.trim().lowercase(Locale.ROOT)
    val groupKey = when {
        normalizedKind in setOf("wechat", "alipay", "ewallet") -> "mobile"
        normalizedKind.startsWith("bank") -> "bank"
        normalizedKind == "cash" -> "cash"
        else -> "other"
    }
    return AccountTypePresets.firstOrNull { it.groupKey == groupKey }
        ?: AccountTypePresets.last()
}

/** Enforces the balance-conservation rule: accounts with history cannot cross ASSET <-> LIABILITY. */
internal fun canSelectAccountTypePreset(
    preset: AccountTypePreset,
    currentType: AccountType,
    hasTransactions: Boolean,
): Boolean = !hasTransactions || preset.accountType == currentType

/** Compact single-line summary shown in the AccountEditScreen type row. */
internal fun formatAccountTypeSummary(
    accountType: AccountType,
    kind: String,
): String {
    val preset = resolveAccountTypePreset(accountType, kind)
    val attrLabel = if (accountType == AccountType.LIABILITY) "负债账户" else "资产账户"
    return "${preset.title} · $attrLabel"
}

/**
 * Applies a preset re-selection inside the edit form:
 * - Returns `null` when blocked by historical transactions (`ASSET <-> LIABILITY`).
 * - Keeps existing `kind`/`iconKey`/`colorHex` untouched when re-selecting the already-active preset.
 * - Preserves explicitly chosen specific brand/bank icons while updating generic preset icons & brand colors.
 */
internal fun applyAccountTypePresetReselection(
    preset: AccountTypePreset,
    currentType: AccountType,
    originalType: AccountType,
    currentKind: String,
    currentIconKey: String,
    currentColorHex: String,
    hasTransactions: Boolean,
): AccountPresetSelectionResult? {
    if (!canSelectAccountTypePreset(preset, originalType, hasTransactions)) return null
    val currentPreset = resolveAccountTypePreset(currentType, currentKind)
    if (currentPreset.groupKey == preset.groupKey && currentType == preset.accountType) {
        return AccountPresetSelectionResult(
            accountType = currentType,
            kind = currentKind,
            iconKey = currentIconKey,
            colorHex = currentColorHex,
        )
    }
    val syncGenericIcon = resolveAccountBrandSpec(iconKey = currentIconKey).category == AccountIconCategory.GENERAL
    return AccountPresetSelectionResult(
        accountType = preset.accountType,
        kind = preset.kind,
        iconKey = if (syncGenericIcon) preset.iconKey else currentIconKey,
        colorHex = if (syncGenericIcon) preset.defaultColorHex else currentColorHex,
    )
}

/** Full-screen step 1 shown when creating a new account. */
@Composable
internal fun AccountTypePresetStep(
    onSelectPreset: (AccountTypePreset) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        CleanTopBar(title = "选择账户类型", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            Text(
                text = "先选一个最贴近的类型，进入后可随时换图标或调整分类",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = JadeSpacing.xs),
            )
            AccountTypePresets.forEach { preset ->
                PaperCard(onClick = { onSelectPreset(preset) }) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AccountBadge(
                            iconKey = preset.iconKey,
                            colorHex = preset.defaultColorHex,
                            size = 44.dp,
                        )
                        Spacer(modifier = Modifier.width(JadeSpacing.md))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = preset.title,
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (preset.accountType == AccountType.LIABILITY) {
                                    StatusPill(
                                        text = "信用负债",
                                        tint = jade.expense,
                                        containerColor = jade.expense.copy(alpha = 0.12f),
                                    )
                                }
                            }
                            Text(
                                text = preset.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.width(JadeSpacing.xs))
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(JadeSpacing.md))
        }
    }
}

/** Modal bottom sheet for re-selecting account type inside the form, gated on [LocalAppLocked]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountTypePresetSheet(
    currentType: AccountType,
    originalType: AccountType,
    currentKind: String,
    hasTransactions: Boolean,
    onSelectPreset: (AccountTypePreset) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val currentPreset = resolveAccountTypePreset(currentType, currentKind)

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
            Text(
                text = "选择账户类型",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (hasTransactions) {
                Surface(
                    shape = RoundedCornerShape(JadeRadii.input),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "已有历史流水，不能在资产和信用负债之间切换",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = JadeSpacing.md, vertical = JadeSpacing.sm),
                    )
                }
            }
            PaperCard {
                AccountTypePresets.forEachIndexed { idx, preset ->
                    val allowed = canSelectAccountTypePreset(preset, originalType, hasTransactions)
                    val selected = preset.groupKey == currentPreset.groupKey && preset.accountType == currentType
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (allowed) 1f else 0.45f)
                            .clickable(enabled = allowed) {
                                onSelectPreset(preset)
                                onDismiss()
                            }
                            .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AccountBadge(
                            iconKey = preset.iconKey,
                            colorHex = preset.defaultColorHex,
                            size = 38.dp,
                        )
                        Spacer(modifier = Modifier.width(JadeSpacing.md))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = preset.title,
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (allowed) preset.subtitle else "已有历史流水，不可切换至该属性",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.width(JadeSpacing.sm))
                        if (selected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        } else if (!allowed) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    if (idx < AccountTypePresets.lastIndex) {
                        PaperHairlineDivider(startIndent = 66.dp, endIndent = JadeSpacing.lg)
                    }
                }
            }
            Spacer(modifier = Modifier.height(JadeSpacing.md))
        }
    }
}
