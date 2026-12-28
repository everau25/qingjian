/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.ui.components.LedgerCoverBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/** Active-ledger banner shown on [BudgetManageScreen] when multiple ledgers exist. */
@Composable
internal fun BudgetActiveLedgerCard(
    ledger: Ledger,
    onSwitchLedger: () -> Unit,
) {
    PaperCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onSwitchLedger)
                .padding(horizontal = JadeSpacing.lg, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LedgerCoverBadge(iconKey = ledger.iconKey, name = ledger.name, size = 34.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "当前账本",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = ledger.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
            ) {
                Row(
                    modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "切换账本",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = "切换账本",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/** Inline warning box shown inside [BudgetEditDialog] when a duplicate scope is chosen. */
@Composable
internal fun BudgetDuplicateConflictNotice(message: String) {
    val jade = LocalJadeColors.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = jade.statusWarn,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}

/** Period, category scope, and limit fields hosted inside `BudgetEditDialog`. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BudgetEditScopeFields(
    periodOptions: List<BudgetPeriodType>,
    periodType: BudgetPeriodType,
    onSelectPeriod: (BudgetPeriodType) -> Unit,
    selectableCategories: List<Category>,
    categoryId: Long?,
    onSelectCategory: (Long?) -> Unit,
    limitText: String,
    onLimitChange: (String) -> Unit,
) {
    Text("预算周期", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        periodOptions.forEach { option ->
            FilterChip(
                selected = periodType == option,
                onClick = { onSelectPeriod(option) },
                label = { Text(budgetPeriodDisplayLabel(option)) },
            )
        }
    }
    Text("预算范围", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(
            selected = categoryId == null,
            onClick = { onSelectCategory(null) },
            label = { Text(budgetOverallDisplayTitle(periodType)) },
        )
        selectableCategories.forEach { cat ->
            val label = if (cat.isArchived) "${cat.name}（已归档）" else cat.name
            FilterChip(
                selected = categoryId == cat.id,
                onClick = { onSelectCategory(cat.id) },
                label = { Text(label) },
            )
        }
    }
    OutlinedTextField(
        value = limitText,
        onValueChange = onLimitChange,
        label = { Text(budgetLimitFieldLabel(periodType)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}
