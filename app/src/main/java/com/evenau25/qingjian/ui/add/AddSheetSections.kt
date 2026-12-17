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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.parseColorHex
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
                        text = kindDisplayLabel(opt),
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
    LazyVerticalGrid(
        columns = GridCells.Fixed(5),
        contentPadding = PaddingValues(vertical = JadeSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(categories, key = { it.id }) { cat ->
            val active = cat.id == selectedId
            val color = parseColorHex(cat.colorHex)
            Column(
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { onSelect(cat) }.padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                GlyphBadge(
                    icon = iconForKey(cat.iconKey),
                    tint = if (active) MaterialTheme.colorScheme.onPrimary else color,
                    containerColor = if (active) MaterialTheme.colorScheme.primary else color.copy(alpha = 0.14f),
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
            TransferEndpoint("转出账户", from, Alignment.Start, onPickFrom, Modifier.weight(1f))
            Surface(onClick = onSwap, shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(44.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.SwapHoriz, contentDescription = "互换账户", tint = MaterialTheme.colorScheme.primary)
                }
            }
            TransferEndpoint("转入账户", to, Alignment.End, onPickTo, Modifier.weight(1f))
        }
    }
}

@Composable
private fun TransferEndpoint(
    label: String,
    account: Account?,
    alignment: Alignment.Horizontal,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier = modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(8.dp),
        horizontalAlignment = alignment,
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Text(account?.name ?: "请选择", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        account?.let {
            Text(BookkeepingMath.formatCents(it.balanceCents, true), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun RefundLinkSection(
    original: Transaction?,
    allTransactions: List<Transaction>,
    excludeRefundTxId: Long?,
    categoriesById: Map<Long, Category>,
    zoneId: ZoneId,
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
                    Text("关联原支出账单", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("点击选择最近支出，退款将自动扣减净支出（不计入收入）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    val remain = remainingRefundableCents(original, allTransactions, excludeRefundTxId)
                    val catName = original.categoryId?.let { categoriesById[it]?.name } ?: "其他"
                    Text(original.merchant.ifBlank { original.note.ifBlank { catName } }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "原单 ${BookkeepingMath.formatCents(original.amountCents, true)} · 还可退 ${BookkeepingMath.formatCents(remain, true)}",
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
    accountName: String,
    dateLabel: String,
    showLedger: Boolean,
    ledgerName: String,
    note: String,
    onNoteChange: (String) -> Unit,
    onPickAccount: () -> Unit,
    onPickDate: () -> Unit,
    onPickLedger: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = JadeSpacing.md, vertical = JadeSpacing.sm),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showAccount) MetaChip(Icons.Rounded.AccountBalanceWallet, accountName, onPickAccount)
        MetaChip(Icons.Rounded.CalendarToday, dateLabel, onPickDate)
        if (showLedger) MetaChip(Icons.Rounded.Book, ledgerName, onPickLedger)
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(0.5.dp, LocalJadeColors.current.hairline),
            modifier = Modifier.widthIn(min = 130.dp, max = 220.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Rounded.Edit, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(15.dp))
                Box {
                    if (note.isEmpty()) {
                        Text("备注 / 商户…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    BasicTextField(
                        value = note,
                        onValueChange = onNoteChange,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.widthIn(min = 84.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MetaChip(icon: ImageVector, label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, LocalJadeColors.current.hairline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(15.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
