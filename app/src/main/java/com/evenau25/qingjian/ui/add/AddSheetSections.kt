/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Book
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.LocalOffer
import androidx.compose.material.icons.rounded.Storefront
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.ui.components.AccountBadge
import com.evenau25.qingjian.ui.components.AccountMiniIcon
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.transactionKindLabel
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.ZoneId

@Composable
internal fun KindSegmentedPill(
    selected: TransactionKind,
    onSelect: (TransactionKind) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = listOf(TransactionKind.EXPENSE, TransactionKind.INCOME, TransactionKind.TRANSFER, TransactionKind.REFUND)
    Surface(modifier = modifier, shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(modifier = Modifier.padding(3.dp)) {
            options.forEach { opt ->
                val active = opt == selected
                Surface(
                    onClick = { onSelect(opt) },
                    shape = CircleShape,
                    color = if (active) MaterialTheme.colorScheme.surface else Color.Transparent,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = transactionKindLabel(opt),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 7.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun DraftRestoredBanner(onClear: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = JadeSpacing.lg, vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.primaryContainer)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("已恢复上次草稿", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
        Text(
            text = "清空",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clickable(onClick = onClear),
        )
    }
}

@Composable
internal fun CategoryGrid(
    categories: List<Category>,
    selectedId: Long?,
    onSelect: (Category) -> Unit,
    onManage: () -> Unit,
) {
    val jade = LocalJadeColors.current
    LazyVerticalGrid(
        columns = GridCells.Fixed(5),
        contentPadding = PaddingValues(vertical = JadeSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(categories, key = { it.id }) { cat ->
            val active = cat.id == selectedId
            val isIncome = cat.direction == Direction.INCOME
            val colors = resolveBadgeColors(
                rawHex = cat.colorHex,
                iconKey = cat.iconKey,
                isIncome = isIncome,
                isDark = jade.isDark,
                fallback = MaterialTheme.colorScheme.primary,
            )
            val artRes = resolveCategoryArtworkRes(cat.iconKey, isIncome = isIncome)
            Column(
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { onSelect(cat) }.padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                GlyphBadge(
                    icon = iconForKey(cat.iconKey),
                    tint = if (active && artRes == null) MaterialTheme.colorScheme.onPrimary else colors.foreground,
                    containerColor = if (active) {
                        if (artRes != null) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.primary
                    } else {
                        colors.container
                    },
                    containerBottomColor = if (active && artRes != null) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
                    } else if (active) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        colors.containerBottom
                    },
                    borderColor = if (active) MaterialTheme.colorScheme.primary else colors.border,
                    artworkRes = artRes,
                    size = 44.dp,
                )
                Text(
                    text = cat.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        item(key = "manage_cats") {
            Column(
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onManage).padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                GlyphBadge(
                    icon = Icons.Rounded.Add,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    size = 44.dp,
                )
                Text("管理", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun TransferAccountCard(
    from: Account?,
    to: Account?,
    privacyMask: Boolean = false,
    onPickFrom: () -> Unit,
    onPickTo: () -> Unit,
    onSwap: () -> Unit,
) {
    PaperCard(modifier = Modifier.fillMaxWidth().padding(top = JadeSpacing.lg)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(JadeSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TransferEndpoint("转出账户", from, privacyMask, Alignment.Start, onPickFrom, Modifier.weight(1f))
            Surface(onClick = onSwap, shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(44.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.SwapHoriz, contentDescription = "互换账户", tint = MaterialTheme.colorScheme.primary)
                }
            }
            TransferEndpoint("转入账户", to, privacyMask, Alignment.End, onPickTo, Modifier.weight(1f))
        }
    }
}

@Composable
private fun TransferEndpoint(
    label: String,
    account: Account?,
    privacyMask: Boolean,
    alignment: Alignment.Horizontal,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier = modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(8.dp),
        horizontalAlignment = alignment,
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        AccountBadge(account = account, size = 34.dp)
        Spacer(Modifier.height(6.dp))
        Text(
            text = formatAddSheetAccountLabel(account, fallback = "请选择"),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = if (alignment == Alignment.End) TextAlign.End else TextAlign.Start,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        account?.let {
            Text(formatDisplayMoney(it.balanceCents, privacyMask), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun RefundLinkSection(
    original: Transaction?,
    allTransactions: List<Transaction>,
    loadedEdit: LoadedEditTransaction?,
    loadedRefundOriginal: LoadedRefundOriginal? = null,
    isLoadingOriginal: Boolean = false,
    categoriesById: Map<Long, Category>,
    zoneId: ZoneId,
    privacyMask: Boolean = false,
    onPickOriginal: () -> Unit,
) {
    PaperCard(modifier = Modifier.fillMaxWidth().padding(top = JadeSpacing.lg), onClick = onPickOriginal) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlyphBadge(
                icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                tint = LocalJadeColors.current.refund,
                containerColor = LocalJadeColors.current.refundContainer,
                size = 42.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                if (original == null) {
                    Text(
                        text = if (isLoadingOriginal) "正在加载原支出账单…" else "关联原支出账单",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (isLoadingOriginal) {
                            "正在从所属账本同步原支出信息，也可点击手动更换"
                        } else {
                            "点击选择最近支出，退款将自动扣减支出（不计入收入）"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val remain = resolveRemainingRefundableForEdit(original, allTransactions, loadedEdit, loadedRefundOriginal)
                    val catName = original.categoryId?.let { categoriesById[it]?.name } ?: "其他"
                    Text(original.merchant.ifBlank { original.note.ifBlank { catName } }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "原单 ${formatDisplayMoney(original.amountCents, privacyMask)} · 还可退 ${formatDisplayMoney(remain, privacyMask)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalJadeColors.current.refund,
                    )
                    Text(
                        text = "${formatShortTxTime(original.occurredAtMs, zoneId)} · 点击更换",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun AddMetadataStrip(
    showAccount: Boolean,
    selectedAccount: Account?,
    accountName: String,
    dateLabel: String,
    showLedger: Boolean,
    ledgerName: String,
    showDiscount: Boolean,
    discountCents: Long,
    showMerchant: Boolean,
    merchant: String,
    onMerchantChange: (String) -> Unit,
    note: String,
    onNoteChange: (String) -> Unit,
    onPickAccount: () -> Unit,
    onPickDate: () -> Unit,
    onPickLedger: () -> Unit,
    onPickDiscount: () -> Unit,
    trailingChips: (@Composable RowScope.() -> Unit)? = null,
) {
    val jade = LocalJadeColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = JadeSpacing.md, vertical = JadeSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showAccount) {
                MetaChip(
                    icon = Icons.Rounded.AccountBalanceWallet,
                    label = accountName,
                    onClick = onPickAccount,
                    leading = selectedAccount?.let { acc -> { AccountMiniIcon(account = acc, size = 16.dp) } },
                )
            }
            MetaChip(Icons.Rounded.CalendarToday, dateLabel, onPickDate)
            if (showLedger) MetaChip(Icons.Rounded.Book, ledgerName, onPickLedger)
            if (showDiscount) {
                val active = discountCents > 0L
                val label = if (active) "惠 ${BookkeepingMath.formatCents(discountCents, includeSymbol = true)}" else "+ 优惠"
                MetaChip(
                    icon = Icons.Rounded.LocalOffer,
                    label = label,
                    onClick = onPickDiscount,
                    containerColor = if (active) jade.discountContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    contentTint = if (active) jade.discount else MaterialTheme.colorScheme.primary,
                    labelColor = if (active) jade.discount else MaterialTheme.colorScheme.onSurface,
                    borderColor = if (active) jade.discount.copy(alpha = 0.35f) else jade.hairline,
                )
            }
            trailingChips?.invoke(this)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showMerchant) {
                InlineMetaField(
                    icon = Icons.Rounded.Storefront,
                    value = merchant,
                    placeholder = "商户名…",
                    onValueChange = onMerchantChange,
                    maxLength = CsvCodecSupport.MAX_MERCHANT_LENGTH,
                    modifier = Modifier.weight(1f),
                )
            }
            InlineMetaField(
                icon = Icons.Rounded.Edit,
                value = note,
                placeholder = "备注…",
                onValueChange = onNoteChange,
                maxLength = CsvCodecSupport.MAX_NOTE_LENGTH,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun InlineMetaField(
    icon: ImageVector,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    maxLength: Int? = null,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, LocalJadeColors.current.hairline),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(15.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (value.isEmpty()) {
                    Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                BasicTextField(
                    value = value,
                    onValueChange = { proposed ->
                        val next = if (maxLength != null) {
                            applySoftMaxLengthInput(value, proposed, maxLength)
                        } else {
                            proposed
                        }
                        if (next != value) onValueChange(next)
                    },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun MetaChip(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    contentTint: Color = MaterialTheme.colorScheme.primary,
    labelColor: Color = MaterialTheme.colorScheme.onSurface,
    borderColor: Color = LocalJadeColors.current.hairline,
    leading: (@Composable () -> Unit)? = null,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(0.5.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (leading != null) {
                leading()
            } else {
                Icon(icon, contentDescription = null, tint = contentTint, modifier = Modifier.size(15.dp))
            }
            Text(label, style = MaterialTheme.typography.bodyMedium, color = labelColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
