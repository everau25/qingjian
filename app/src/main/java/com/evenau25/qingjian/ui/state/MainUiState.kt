/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import androidx.compose.runtime.Immutable
import com.evenau25.qingjian.core.bookkeeping.CalendarGrid
import com.evenau25.qingjian.core.bookkeeping.MonthGrid
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetStatusItem
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.PeriodStatsSummary
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionTemplate
import java.time.LocalDate
import java.time.YearMonth

/** Aggregated monthly header metrics for [com.evenau25.qingjian.ui.home.HomeScreen]. */
@Immutable
data class HomeSummary(
    val grossExpenseCents: Long = 0L,
    val refundedCents: Long = 0L,
    val netExpenseCents: Long = 0L,
    val totalIncomeCents: Long = 0L,
    val netBalanceCents: Long = 0L,
    val overallBudget: BudgetStatusItem? = null,
)

/** Aggregated asset, liability, and net-worth metrics (only `includeInNetWorth == true`). */
@Immutable
data class NetWorthSummary(
    val netWorthCents: Long = 0L,
    val totalAssetsCents: Long = 0L,
    val totalLiabilitiesCents: Long = 0L,
)

/** Day-grouped transaction block displayed as a single warm-paper receipt card. */
@Immutable
data class DayGroup(
    val date: LocalDate,
    val transactions: List<Transaction>,
    val netExpenseCents: Long,
    val totalIncomeCents: Long,
)

/** Compact per-day totals used in the fixed 6x7 calendar grid and selected-day header. */
@Immutable
data class DayTotals(
    val netExpenseCents: Long = 0L,
    val totalIncomeCents: Long = 0L,
    val count: Int = 0,
)

/** Logical group of accounts displayed on the Assets tab. */
@Immutable
data class AccountGroup(
    val key: String,
    val label: String,
    val accounts: List<Account>,
    val subtotalCents: Long,
)

/** Filter criteria applied on top of [MainUiState.monthTransactions]. */
@Immutable
data class TransactionFilter(
    val searchQuery: String = "",
    val kind: TransactionKind? = null,
    val accountId: Long? = null,
    val categoryId: Long? = null,
    val minCents: Long? = null,
    val maxCents: Long? = null,
) {
    val isActive: Boolean
        get() = searchQuery.isNotBlank() ||
            kind != null ||
            accountId != null ||
            categoryId != null ||
            minCents != null ||
            maxCents != null
}

/**
 * Single Activity-scoped immutable snapshot driving the 4 primary tabs, Add Sheet, and management
 * screens. [isLoaded] stays `false` until Room and DataStore have delivered their first emission so
 * screens never flash `¥0.00` or empty-ledger states on cold launch.
 */
@Immutable
data class MainUiState(
    val isLoaded: Boolean = false,
    val ledgers: List<Ledger> = emptyList(),
    val activeLedger: Ledger? = null,
    val accounts: List<Account> = emptyList(),
    val allAccounts: List<Account> = emptyList(),
    val categories: List<Category> = emptyList(),
    val allCategories: List<Category> = emptyList(),
    val channelDefaults: List<ChannelDefaultAccount> = emptyList(),
    val templates: List<TransactionTemplate> = emptyList(),
    val budgets: List<Budget> = emptyList(),
    val recurringRules: List<RecurringRule> = emptyList(),
    val importBatches: List<ImportBatch> = emptyList(),
    val selectedMonth: YearMonth = YearMonth.now(),
    val selectedDate: LocalDate = LocalDate.now(),
    val searchQuery: String = "",
    val filterKind: TransactionKind? = null,
    val filterAccountId: Long? = null,
    val filterCategoryId: Long? = null,
    val filterMinCents: Long? = null,
    val filterMaxCents: Long? = null,
    val monthTransactions: List<Transaction> = emptyList(),
    val allLedgerTransactions: List<Transaction> = emptyList(),
    val filteredMonthTransactions: List<Transaction> = emptyList(),
    val homeDayGroups: List<DayGroup> = emptyList(),
    val refundedByOriginalId: Map<Long, Long> = emptyMap(),
    val existingTxIds: Set<Long> = emptySet(),
    val accountsById: Map<Long, Account> = emptyMap(),
    val categoriesById: Map<Long, Category> = emptyMap(),
    val homeSummary: HomeSummary = HomeSummary(),
    val netWorthSummary: NetWorthSummary = NetWorthSummary(),
    val accountGroups: List<AccountGroup> = emptyList(),
    val calendarMonthGrid: MonthGrid = CalendarGrid.buildMonthGrid(YearMonth.now()),
    val calendarDayTotals: Map<LocalDate, DayTotals> = emptyMap(),
    val selectedDayTransactions: List<Transaction> = emptyList(),
    val statsSummary: PeriodStatsSummary? = null,
    val statsPeriodType: StatsPeriodType = StatsPeriodType.MONTH,
    val statsIsIncome: Boolean = false,
    val statsAnchorDate: LocalDate = LocalDate.now(),
    val prefs: AppPreferences = AppPreferences(),
    val viewKey: String = "",
    val errorMessage: String? = null,
    val today: LocalDate = LocalDate.now(),
) {
    val activeFilter: TransactionFilter
        get() = TransactionFilter(
            searchQuery = searchQuery,
            kind = filterKind,
            accountId = filterAccountId,
            categoryId = filterCategoryId,
            minCents = filterMinCents,
            maxCents = filterMaxCents,
        )

    val hasAnyLedgerTransactions: Boolean
        get() = allLedgerTransactions.isNotEmpty()
}
