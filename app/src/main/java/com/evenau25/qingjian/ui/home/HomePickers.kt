/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.ui.components.LedgerCoverBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import java.time.YearMonth

/** Bottom sheet listing all user ledgers with single-tap switching. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LedgerPickerSheet(
    ledgers: List<Ledger>,
    activeLedgerId: Long?,
    onSelect: (Ledger) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = JadeRadii.hero, topEnd = JadeRadii.hero),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.sm),
        ) {
            Text(
                text = "选择账本",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = JadeSpacing.md),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                PaperCard {
                    ledgers.forEachIndexed { idx, ledger ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 58.dp)
                                .clickable { onSelect(ledger) }
                                .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LedgerCoverBadge(
                                iconKey = ledger.iconKey,
                                name = ledger.name,
                                size = 34.dp,
                            )
                            Spacer(modifier = Modifier.width(JadeSpacing.md))
                            Text(ledger.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            if (ledger.id == activeLedgerId) {
                                Icon(Icons.Rounded.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (idx < ledgers.lastIndex) PaperHairlineDivider(startIndent = 62.dp, endIndent = JadeSpacing.lg)
                    }
                }
                Spacer(modifier = Modifier.height(JadeSpacing.xxl))
            }
        }
    }
}

/** Shared year-and-month grid picker used by Home and Calendar headers. */
@Composable
fun YearMonthPickerDialog(
    initialMonth: YearMonth,
    onConfirm: (YearMonth) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    var year by remember { mutableIntStateOf(initialMonth.year) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { year -= 1 }) { Icon(Icons.Rounded.ChevronLeft, contentDescription = "上一年") }
                Text("${year}年", style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = { year += 1 }) { Icon(Icons.Rounded.ChevronRight, contentDescription = "下一年") }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(JadeSpacing.sm)) {
                for (row in 0..2) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
                    ) {
                        for (col in 1..4) {
                            val m = row * 4 + col
                            val selected = year == initialMonth.year && m == initialMonth.monthValue
                            Surface(
                                onClick = { onConfirm(YearMonth.of(year, m)) },
                                shape = RoundedCornerShape(JadeRadii.chip),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                                modifier = Modifier.weight(1f).height(42.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "${m}月",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onPrimary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
