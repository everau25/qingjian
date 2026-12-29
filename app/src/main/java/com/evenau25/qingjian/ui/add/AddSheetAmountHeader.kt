/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero

/**
 * Amount and optional discount headline rendered at the top of [AddTransactionSheet].
 * Uses compact vertical padding and headline sizing when [compact] is enabled on short windows.
 */
@Composable
internal fun AddSheetAmountHeader(
    form: AddSheetFormState,
    amountColor: Color,
    compact: Boolean,
    onClearFocus: () -> Unit,
    onClearDiscount: () -> Unit,
) {
    val jade = LocalJadeColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClearFocus)
            .padding(
                horizontal = JadeSpacing.xl,
                vertical = if (compact) 2.dp else JadeSpacing.sm,
            ),
        horizontalAlignment = Alignment.End,
    ) {
        if (form.kind == TransactionKind.EXPENSE && form.discountCents > 0L) {
            val actualForOrig = (form.calcState.valueCents ?: 0L).coerceAtLeast(0L)
            val origCents = runCatching {
                BookkeepingMath.originalAmountCents(actualForOrig, form.discountCents)
            }.getOrDefault(actualForOrig)
            val bannerText = if (actualForOrig > 0L) {
                "原价 ${BookkeepingMath.formatCents(origCents, includeSymbol = true)} · 惠 ${BookkeepingMath.formatCents(form.discountCents, includeSymbol = true)}"
            } else {
                "惠 ${BookkeepingMath.formatCents(form.discountCents, includeSymbol = true)}"
            }
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(jade.discountContainer)
                    .padding(start = 9.dp, end = 6.dp, top = 2.5.dp, bottom = 2.5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = bannerText,
                    style = MaterialTheme.typography.labelSmall,
                    color = jade.discount,
                    maxLines = 1,
                )
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "清除优惠",
                    tint = jade.discount,
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onClearDiscount),
                )
            }
        }
        if (form.calcState.hasPendingOperator) {
            Text(
                text = form.calcState.expression,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val previewCents = form.calcState.valueCents
        val headline = if (form.calcState.hasPendingOperator && previewCents != null) {
            "= ¥${BookkeepingMath.formatCents(previewCents)}"
        } else {
            "¥${form.calcState.displayText}"
        }
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (form.kind == TransactionKind.EXPENSE && form.discountCents > 0L) {
                Text(
                    text = "实付",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = if (compact) 3.dp else 6.dp),
                )
            }
            Text(
                text = headline,
                style = MoneyHero.copy(fontSize = if (compact) 26.sp else 34.sp),
                color = amountColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
