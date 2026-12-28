/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.usecase.BudgetCycleCalculator
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.TransactionFilter
import com.evenau25.qingjian.ui.state.computeHomeSummary
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.set
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.enum
import org.junit.Test
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Property-based & unit tests for `BUG-029` HomeScreen interaction invariants:
 * - Multi-select (`selectedIds`) clears immediately whenever active ledger, selected month, or
 *   active filter changes, and stays intact when the scope is unchanged.
 * - Top-bar search / `X` toggle visual and click semantics stay 100% consistent across all 4
 *   `(searchExpanded, hasActiveFilter)` states, specifically guaranteeing that after tab switches
 *   (`searchExpanded == false && hasActiveFilter == true`), clicking `X` clears filters and
 *   collapses in a single click instead of expanding the search bar.
 */
@OptIn(ExperimentalKotest::class)
class HomeScreenPolicyPropertyTest {

    @Test
    fun `BUG-029 multi-select clears whenever active ledger, month, or any filter facet changes`() = runBugProperty(
        bugId = "BUG-029",
        testName = "home_multiselect_auto_clears_on_scope_change",
    ) { config ->
        checkAll(
            config,
            Arb.long(1L..10L),
            Arb.int(2020..2028),
            Arb.int(1..12),
            Arb.enum<TransactionKind>(),
            Arb.set(Arb.long(1L..500L), 1..8),
        ) { ledgerId, year, month, kind, selected ->
            val baseMonth = YearMonth.of(year, month)
            val baseState = MainUiState(
                activeLedger = Ledger(id = ledgerId, uid = "l-$ledgerId", name = "账本$ledgerId"),
                selectedMonth = baseMonth,
                searchQuery = "咖啡",
                filterKind = kind,
            )
            val baseScope = selectionScopeOf(baseState)

            // Same ledger + month + filter keeps current selection intact.
            reconcileSelectionOnScopeChange(baseScope, baseScope, selected) shouldBe selected

            // Switching active ledger clears selectedIds.
            val nextLedgerScope = selectionScopeOf(
                baseState.copy(activeLedger = Ledger(id = ledgerId + 1L, uid = "l-next", name = "另一个账本")),
            )
            reconcileSelectionOnScopeChange(baseScope, nextLedgerScope, selected).shouldBeEmpty()

            // Switching selected month clears selectedIds.
            val nextMonthScope = selectionScopeOf(baseState.copy(selectedMonth = baseMonth.plusMonths(1)))
            reconcileSelectionOnScopeChange(baseScope, nextMonthScope, selected).shouldBeEmpty()

            // Changing ANY filter facet clears selectedIds.
            val filterVariants = listOf(
                baseState.copy(searchQuery = "奶茶"),
                baseState.copy(searchQuery = ""),
                baseState.copy(filterKind = null),
                baseState.copy(filterAccountId = 42L),
                baseState.copy(filterCategoryId = 7L),
                baseState.copy(filterMinCents = 1000L),
                baseState.copy(filterMaxCents = 9000L),
            )
            filterVariants.forEach { mutatedState ->
                val mutatedScope = selectionScopeOf(mutatedState)
                reconcileSelectionOnScopeChange(baseScope, mutatedScope, selected).shouldBeEmpty()
            }

            // Clearing active ledger to null also clears selectedIds.
            val nullLedgerScope = HomeSelectionScope(null, baseMonth, TransactionFilter(searchQuery = "咖啡", kind = kind))
            reconcileSelectionOnScopeChange(baseScope, nullLedgerScope, selected).shouldBeEmpty()
        }
    }

    @Test
    fun `BUG-029 search toggle X button is 100 percent consistent across all states including tab-return`() = runBugProperty(
        bugId = "BUG-029",
        testName = "home_search_toggle_icon_and_action_consistency",
    ) { config ->
        val visited = mutableSetOf<Pair<Boolean, Boolean>>()

        checkAll(
            config.copy(iterations = 4),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
        ) { searchExpanded, hasActiveFilter ->
            visited += searchExpanded to hasActiveFilter

            val showsCloseIcon = isHomeSearchActive(searchExpanded, hasActiveFilter)
            val result = resolveHomeSearchToggle(searchExpanded, hasActiveFilter)

            if (showsCloseIcon) {
                // Clicking `X` MUST ALWAYS collapse (never expand) and clear active filters if present.
                result.nextSearchExpanded.shouldBeFalse()
                result.shouldClearFilters shouldBe hasActiveFilter

                // After applying the click action, search is inactive in a single tap.
                val nextFilterActive = if (result.shouldClearFilters) false else hasActiveFilter
                isHomeSearchActive(result.nextSearchExpanded, nextFilterActive).shouldBeFalse()
            } else {
                // Clicking `Search` MUST expand the search bar and leave filters untouched.
                result.nextSearchExpanded.shouldBeTrue()
                result.shouldClearFilters.shouldBeFalse()
                isHomeSearchActive(result.nextSearchExpanded, hasActiveFilter).shouldBeTrue()
            }
        }

        visited.size shouldBe 4

        // Explicit regression check for tab-switch return: searchExpanded=false while filter is active.
        isHomeSearchActive(searchExpanded = false, hasActiveFilter = true).shouldBeTrue()
        val tabReturnClick = resolveHomeSearchToggle(searchExpanded = false, hasActiveFilter = true)
        tabReturnClick shouldBe HomeSearchToggleResult(nextSearchExpanded = false, shouldClearFilters = true)
    }

    @Test
    fun `T4-HOME-BUDGET HomeSummaryCard displays weekly-only, monthly-only, or toggleable dual budgets and custom start day`() =
        runBugProperty(
            bugId = "T4-HOME-BUDGET",
            testName = "home_budget_display_mode_weekly_only_and_custom_start_day",
        ) { config ->
            val zone = ZoneId.of("Asia/Shanghai")
            val today = LocalDate.of(2026, 12, 10)
            val customWindow = BudgetCycleCalculator.resolveMonthlyCycle(today, 15)
            val naturalWindow = BudgetCycleCalculator.resolveMonthlyCycle(today, 1)
            val weekWindow = BudgetCycleCalculator.resolveWeeklyCycle(today, DayOfWeek.MONDAY)

            val monthlyItem = BudgetCycleCalculator.evaluateBudget(
                budget = Budget(id = 1L, ledgerId = 1L, periodType = BudgetPeriodType.MONTHLY, limitCents = 200_000L),
                spentCents = 50_000L,
                cycleWindow = customWindow,
                today = today,
            )
            val naturalMonthlyItem = BudgetCycleCalculator.evaluateBudget(
                budget = Budget(id = 1L, ledgerId = 1L, periodType = BudgetPeriodType.MONTHLY, limitCents = 200_000L),
                spentCents = 50_000L,
                cycleWindow = naturalWindow,
                today = today,
            )
            val weeklyItem = BudgetCycleCalculator.evaluateBudget(
                budget = Budget(id = 2L, ledgerId = 1L, periodType = BudgetPeriodType.WEEKLY, limitCents = 70_000L),
                spentCents = 14_000L,
                cycleWindow = weekWindow,
                today = today,
            )

            // Exhaustive 8-state check across (hasMonthly, hasWeekly, preferredMode)
            checkAll(
                config.copy(iterations = 8),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.enum<HomeBudgetDisplayMode>(),
            ) { hasMonthly, hasWeekly, preferred ->
                val resolved = resolveHomeBudgetDisplay(
                    monthlyBudget = if (hasMonthly) monthlyItem else null,
                    weeklyBudget = if (hasWeekly) weeklyItem else null,
                    preferredMode = preferred,
                )
                when {
                    hasMonthly && hasWeekly -> {
                        val d = resolved.shouldNotBeNull()
                        d.canToggle.shouldBeTrue()
                        d.activeMode shouldBe preferred
                        d.activeBudget shouldBe if (preferred == HomeBudgetDisplayMode.WEEKLY) weeklyItem else monthlyItem
                    }
                    hasMonthly -> {
                        val d = resolved.shouldNotBeNull()
                        d.canToggle.shouldBeFalse()
                        d.activeMode shouldBe HomeBudgetDisplayMode.MONTHLY
                        d.activeBudget shouldBe monthlyItem
                    }
                    hasWeekly -> {
                        val d = resolved.shouldNotBeNull()
                        d.canToggle.shouldBeFalse()
                        d.activeMode shouldBe HomeBudgetDisplayMode.WEEKLY
                        d.activeBudget shouldBe weeklyItem
                    }
                    else -> resolved.shouldBeNull()
                }
            }

            // Title & daily detail formatting
            formatHomeBudgetTitle(naturalMonthlyItem) shouldBe "月度总预算"
            formatHomeBudgetTitle(monthlyItem) shouldBe "月度总预算 11.15–12.14"
            formatHomeBudgetTitle(weeklyItem) shouldBe "每周总预算 12.07–12.13"
            formatHomeBudgetDetailLine(weeklyItem, privacyMask = false) shouldContain "日均"
            formatHomeBudgetDetailLine(weeklyItem, privacyMask = true) shouldBe "剩 **** · 日均 ****"

            // computeHomeSummary evaluates custom monthly cycle over allTransactions while keeping natural-month expense total
            val decTx = Transaction(
                id = 1L,
                uid = "h1",
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 12_000L,
                occurredAtMs = today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli(),
                source = TransactionSource.MANUAL,
                reviewState = TransactionReviewState.POSTED,
            )
            val novInCustomCycleTx = Transaction(
                id = 2L,
                uid = "h2",
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 25_000L,
                occurredAtMs = LocalDate.of(2026, 11, 20).atTime(10, 0).atZone(zone).toInstant().toEpochMilli(),
                source = TransactionSource.MANUAL,
                reviewState = TransactionReviewState.POSTED,
            )
            val summary = computeHomeSummary(
                monthTransactions = listOf(decTx),
                budgets = listOf(
                    Budget(id = 1L, ledgerId = 1L, periodType = BudgetPeriodType.MONTHLY, limitCents = 100_000L),
                    Budget(id = 2L, ledgerId = 1L, periodType = BudgetPeriodType.WEEKLY, limitCents = 50_000L),
                ),
                selectedMonth = YearMonth.of(2026, 12),
                allTransactions = listOf(decTx, novInCustomCycleTx),
                today = today,
                zoneId = zone,
                monthBudgetStartDay = 15,
                weekStartsOn = DayOfWeek.MONDAY,
            )
            summary.netExpenseCents shouldBe 12_000L
            summary.overallBudget.shouldNotBeNull().spentCents shouldBe 37_000L
            summary.weeklyOverallBudget.shouldNotBeNull().spentCents shouldBe 12_000L
        }

    @Test
    fun `P1-5 TransactionDetailSheet and LedgerPickerSheet wrap body content in bounded verticalScroll keeping actions reachable`() {
        val repoRoot = locateRepoRoot()
        val detailSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/home/TransactionDetailSheet.kt",
        ).readText(Charsets.UTF_8)
        val pickersSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/home/HomePickers.kt",
        ).readText(Charsets.UTF_8)

        // TransactionDetailSheet must scroll detail content inside weight(1f, fill = false) while keeping action buttons pinned below.
        detailSrc shouldContain "verticalScroll(rememberScrollState())"
        detailSrc shouldContain ".weight(1f, fill = false)"
        val scrollIdx = detailSrc.indexOf("verticalScroll(rememberScrollState())")
        val confirmIdx = detailSrc.indexOf("Text(\"确认入账\")")
        val deleteIdx = detailSrc.indexOf("Text(\"删除\"")
        val editIdx = detailSrc.indexOf("Text(\"编辑\")")
        (scrollIdx in 1 until confirmIdx).shouldBeTrue()
        (confirmIdx < deleteIdx).shouldBeTrue()
        (deleteIdx < editIdx).shouldBeTrue()

        // LedgerPickerSheet must also wrap its ledger list in bounded verticalScroll + navigationBarsPadding.
        val ledgerSheetSrc = pickersSrc.substringAfter("fun LedgerPickerSheet(").substringBefore("fun YearMonthPickerDialog(")
        ledgerSheetSrc shouldContain "verticalScroll(rememberScrollState())"
        ledgerSheetSrc shouldContain ".weight(1f, fill = false)"
        ledgerSheetSrc shouldContain "navigationBarsPadding()"
    }

    @Test
    fun `P1-6 HomeScreen forwards errorMessage and mutation failures to Snackbar so scrolled-down errors stay visible`() =
        runBugProperty(
            bugId = "P1-6",
            testName = "home_error_snackbar_forwarding_and_dedup_policy",
        ) { config ->
            // Blank / null messages never trigger an error Snackbar; non-blank messages trim cleanly.
            resolveHomeErrorSnackbarMessage(null).shouldBeNull()
            resolveHomeErrorSnackbarMessage("").shouldBeNull()
            resolveHomeErrorSnackbarMessage("   \n\t  ").shouldBeNull()
            resolveHomeErrorSnackbarMessage("  该支出存在关联退款，请先删除退款  ") shouldBe "该支出存在关联退款，请先删除退款"

            // Effect-level dedup prevents double-popping the same error after direct callback display,
            // yet re-arms once errorMessage clears or changes to a distinct message.
            val msgA = "该支出存在关联退款，请先删除退款"
            val msgB = "加载账本数据失败，请重试"
            shouldShowHomeErrorEffectSnackbar(incomingError = null, lastHandledError = null).shouldBeFalse()
            shouldShowHomeErrorEffectSnackbar(incomingError = "   ", lastHandledError = null).shouldBeFalse()
            shouldShowHomeErrorEffectSnackbar(incomingError = msgA, lastHandledError = null).shouldBeTrue()
            shouldShowHomeErrorEffectSnackbar(incomingError = msgA, lastHandledError = msgA).shouldBeFalse()
            shouldShowHomeErrorEffectSnackbar(incomingError = "  $msgA  ", lastHandledError = msgA).shouldBeFalse()
            shouldShowHomeErrorEffectSnackbar(incomingError = msgB, lastHandledError = msgA).shouldBeTrue()

            checkAll(
                config.copy(iterations = 4),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
            ) { hasIncoming, matchesPrevious ->
                val incoming = if (hasIncoming) msgA else null
                val previous = if (matchesPrevious) msgA else null
                shouldShowHomeErrorEffectSnackbar(incoming, previous) shouldBe (hasIncoming && !matchesPrevious)
            }

            // Structural wiring guard: HomeScreen must forward state.errorMessage via LaunchedEffect
            // and surface failures from delete/batch/confirm actions directly to snackbarHostState.
            val repoRoot = locateRepoRoot()
            val homeSrc = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/home/HomeScreen.kt",
            ).readText(Charsets.UTF_8)
            homeSrc shouldContain "LaunchedEffect(state.errorMessage)"
            homeSrc shouldContain "resolveHomeErrorSnackbarMessage"
            homeSrc shouldContain "shouldShowHomeErrorEffectSnackbar"
            homeSrc shouldContain "showErrorSnackbar("
            homeSrc shouldContain "onFailure ="
            homeSrc shouldContain "viewModel.clearError()"
        }

    @Test
    fun `P2-2 HomeFilterBar disambiguates same-name expense vs income categories, labels archived items, and guards stale selection`() {
        val expOther = com.evenau25.qingjian.domain.model.Category(
            id = 1L,
            uid = "c-exp-other",
            name = "其他",
            direction = com.evenau25.qingjian.core.Direction.EXPENSE,
        )
        val incOther = com.evenau25.qingjian.domain.model.Category(
            id = 2L,
            uid = "c-inc-other",
            name = "其他",
            direction = com.evenau25.qingjian.core.Direction.INCOME,
        )
        val expFood = com.evenau25.qingjian.domain.model.Category(
            id = 3L,
            uid = "c-food",
            name = "餐饮美食",
            direction = com.evenau25.qingjian.core.Direction.EXPENSE,
        )
        val archivedExp = com.evenau25.qingjian.domain.model.Category(
            id = 4L,
            uid = "c-old",
            name = "旧房租",
            direction = com.evenau25.qingjian.core.Direction.EXPENSE,
            isArchived = true,
        )
        val archivedIncOther = com.evenau25.qingjian.domain.model.Category(
            id = 5L,
            uid = "c-old-coffee",
            name = "咖啡",
            direction = com.evenau25.qingjian.core.Direction.INCOME,
            isArchived = true,
        )
        val expCoffee = com.evenau25.qingjian.domain.model.Category(
            id = 6L,
            uid = "c-exp-coffee",
            name = "咖啡",
            direction = com.evenau25.qingjian.core.Direction.EXPENSE,
        )
        val allCats = listOf(expOther, incOther, expFood, archivedExp, archivedIncOther, expCoffee)

        // Dialog option labels ALWAYS distinguish direction and archived status.
        formatHomeFilterCategoryOptionLabel(expOther) shouldBe "其他（支出）"
        formatHomeFilterCategoryOptionLabel(incOther) shouldBe "其他（收入）"
        formatHomeFilterCategoryOptionLabel(expFood) shouldBe "餐饮美食（支出）"
        formatHomeFilterCategoryOptionLabel(archivedExp) shouldBe "旧房租（支出 · 已归档）"
        formatHomeFilterCategoryOptionLabel(archivedIncOther) shouldBe "咖啡（收入 · 已归档）"

        // Chip labels keep unique active names concise, disambiguate opposite-direction duplicates, and mark archived.
        formatHomeFilterCategoryChipLabel(null, allCats) shouldBe "分类"
        formatHomeFilterCategoryChipLabel(expFood, allCats) shouldBe "分类: 餐饮美食"
        formatHomeFilterCategoryChipLabel(expOther, allCats) shouldBe "分类: 其他（支出）"
        formatHomeFilterCategoryChipLabel(incOther, allCats) shouldBe "分类: 其他（收入）"
        formatHomeFilterCategoryChipLabel(archivedExp, allCats) shouldBe "分类: 旧房租（已归档）"
        formatHomeFilterCategoryChipLabel(archivedIncOther, allCats) shouldBe "分类: 咖啡（收入 · 已归档）"

        // Account dialog & chip labels surface archived status cleanly.
        val activeAcc = com.evenau25.qingjian.domain.model.Account(
            id = 1L,
            uid = "a1",
            name = "微信零钱",
            nameNormalized = com.evenau25.qingjian.domain.model.normalizeAccountName("微信零钱"),
            accountType = com.evenau25.qingjian.core.bookkeeping.AccountType.ASSET,
        )
        val archivedAcc = activeAcc.copy(id = 2L, uid = "a2", name = "旧招行卡", isArchived = true)
        formatHomeFilterAccountOptionLabel(activeAcc) shouldBe "微信零钱"
        formatHomeFilterAccountOptionLabel(archivedAcc) shouldBe "旧招行卡（已归档）"
        formatHomeFilterAccountChipLabel(null) shouldBe "账户"
        formatHomeFilterAccountChipLabel(activeAcc) shouldBe "账户: 微信零钱"
        formatHomeFilterAccountChipLabel(archivedAcc) shouldBe "账户: 旧招行卡（已归档）"

        // Structural guard: HomeFilterBar uses the formatters and ties chip selection to resolved entities.
        val repoRoot = locateRepoRoot()
        val filterBarSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/home/HomeFilterBar.kt",
        ).readText(Charsets.UTF_8)
        filterBarSrc shouldContain "selected = selectedAccount != null"
        filterBarSrc shouldContain "selected = selectedCategory != null"
        filterBarSrc shouldContain "formatHomeFilterAccountOptionLabel("
        filterBarSrc shouldContain "formatHomeFilterCategoryOptionLabel("
        filterBarSrc shouldContain "formatHomeFilterCategoryChipLabel("
    }

    @Test
    fun `P2-3 HomeScreen uses stable date-only stickyHeader key and collapses revealed swipe tray on vertical scroll`() {
        val d1 = LocalDate.of(2026, 12, 10)
        val d2 = LocalDate.of(2026, 12, 11)
        homeDayStickyHeaderKey(d1) shouldBe "day_header_2026-12-10"
        homeDayStickyHeaderKey(d2) shouldBe "day_header_2026-12-11"
        (homeDayStickyHeaderKey(d1) != homeDayStickyHeaderKey(d2)).shouldBeTrue()

        val repoRoot = locateRepoRoot()
        val homeSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/home/HomeScreen.kt",
        ).readText(Charsets.UTF_8)
        homeSrc shouldContain "stickyHeader(key = homeDayStickyHeaderKey(group.date))"
        homeSrc.contains("day_header_\${group.date}_\${state.viewKey}").shouldBeFalse()
        homeSrc shouldContain "rememberLazyListState()"
        homeSrc shouldContain "LaunchedEffect(listState.isScrollInProgress)"
        homeSrc shouldContain "shouldCollapseRevealedRowOnScroll("
        homeSrc shouldContain "state = listState"
    }

    @Test
    fun `P2-5 resolveHomeMonthlyBudgetAnchor maps consecutive months to contiguous non-duplicate cycles across all start days`() =
        runBugProperty(
            bugId = "P2-5",
            testName = "home_monthly_budget_anchor_contiguous_without_duplicates_or_skips",
            iterations = 100,
        ) { config ->
            val zone = ZoneId.of("Asia/Shanghai")
            val edgeToday = listOf(
                LocalDate.of(2026, 12, 10),
                LocalDate.of(2026, 12, 15),
                LocalDate.of(2026, 12, 20),
                LocalDate.of(2024, 2, 28),
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2026, 2, 27),
                LocalDate.of(2026, 2, 28),
                LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 3, 1),
            )
            val todayArb = com.evenau25.qingjian.pbt.SyntheticArbs.localDate(2023, 2028)
            val startDayArb = Arb.int(1..31)

            // 1. Golden regression: startDay=15, today=2026-12-10 -> Nov=10.15-11.14, Dec=11.15-12.14, Jan=12.15-01.14.
            val dec10 = LocalDate.of(2026, 12, 10)
            val novAnchor = com.evenau25.qingjian.ui.state.resolveHomeMonthlyBudgetAnchor(YearMonth.of(2026, 11), dec10, 15)
            val decAnchor = com.evenau25.qingjian.ui.state.resolveHomeMonthlyBudgetAnchor(YearMonth.of(2026, 12), dec10, 15)
            val janAnchor = com.evenau25.qingjian.ui.state.resolveHomeMonthlyBudgetAnchor(YearMonth.of(2027, 1), dec10, 15)

            val novWin = BudgetCycleCalculator.resolveMonthlyCycle(novAnchor, 15)
            val decWin = BudgetCycleCalculator.resolveMonthlyCycle(decAnchor, 15)
            val janWin = BudgetCycleCalculator.resolveMonthlyCycle(janAnchor, 15)

            novWin.startDate shouldBe LocalDate.of(2026, 10, 15)
            novWin.endInclusiveDate shouldBe LocalDate.of(2026, 11, 14)
            decWin.startDate shouldBe LocalDate.of(2026, 11, 15)
            decWin.endInclusiveDate shouldBe LocalDate.of(2026, 12, 14)
            janWin.startDate shouldBe LocalDate.of(2026, 12, 15)
            janWin.endInclusiveDate shouldBe LocalDate.of(2027, 1, 14)

            // Verify computeHomeSummary reflects distinct spend across Nov vs Dec when stepping months.
            val oct20Tx = Transaction(
                id = 1L,
                uid = "p25-oct",
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 11_000L,
                occurredAtMs = LocalDate.of(2026, 10, 20).atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                source = TransactionSource.MANUAL,
                reviewState = TransactionReviewState.POSTED,
            )
            val nov20Tx = Transaction(
                id = 2L,
                uid = "p25-nov",
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 25_000L,
                occurredAtMs = LocalDate.of(2026, 11, 20).atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                source = TransactionSource.MANUAL,
                reviewState = TransactionReviewState.POSTED,
            )
            val dec05Tx = Transaction(
                id = 3L,
                uid = "p25-dec",
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 8_000L,
                occurredAtMs = LocalDate.of(2026, 12, 5).atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                source = TransactionSource.MANUAL,
                reviewState = TransactionReviewState.POSTED,
            )
            val budget = Budget(id = 1L, ledgerId = 1L, periodType = BudgetPeriodType.MONTHLY, limitCents = 100_000L)
            val allTxs = listOf(oct20Tx, nov20Tx, dec05Tx)
            val novSummary = computeHomeSummary(
                monthTransactions = listOf(nov20Tx),
                budgets = listOf(budget),
                selectedMonth = YearMonth.of(2026, 11),
                allTransactions = allTxs,
                today = dec10,
                zoneId = zone,
                monthBudgetStartDay = 15,
            )
            val decSummary = computeHomeSummary(
                monthTransactions = listOf(dec05Tx),
                budgets = listOf(budget),
                selectedMonth = YearMonth.of(2026, 12),
                allTransactions = allTxs,
                today = dec10,
                zoneId = zone,
                monthBudgetStartDay = 15,
            )
            novSummary.overallBudget.shouldNotBeNull().spentCents shouldBe 11_000L
            novSummary.overallBudget!!.cycleStartDate shouldBe LocalDate.of(2026, 10, 15)
            decSummary.overallBudget.shouldNotBeNull().spentCents shouldBe 33_000L
            decSummary.overallBudget!!.cycleStartDate shouldBe LocalDate.of(2026, 11, 15)

            // 2. Explicit leap/short/boundary edge sweep + property check across random dates & startDays 1..31.
            for (today in edgeToday) {
                for (startDay in listOf(1, 2, 15, 28, 29, 30, 31)) {
                    val curYm = YearMonth.from(today)
                    val windows = (-2L..2L).map { offset ->
                        val ym = curYm.plusMonths(offset)
                        val anchor = com.evenau25.qingjian.ui.state.resolveHomeMonthlyBudgetAnchor(ym, today, startDay)
                        YearMonth.from(anchor) shouldBe ym
                        BudgetCycleCalculator.resolveMonthlyCycle(anchor, startDay)
                    }
                    // Current month window ALWAYS contains today.
                    val curWin = windows[2]
                    today.isBefore(curWin.startDate).shouldBeFalse()
                    today.isAfter(curWin.endInclusiveDate).shouldBeFalse()
                    // Consecutive windows are strictly seamless: zero duplicates, zero gaps, zero overlaps.
                    for (i in 0 until windows.lastIndex) {
                        windows[i].endExclusiveDate shouldBe windows[i + 1].startDate
                    }
                }
            }

            checkAll(config, todayArb, startDayArb) { today, startDay ->
                val curYm = YearMonth.from(today)
                val windows = (-2L..2L).map { offset ->
                    val ym = curYm.plusMonths(offset)
                    val anchor = com.evenau25.qingjian.ui.state.resolveHomeMonthlyBudgetAnchor(ym, today, startDay)
                    YearMonth.from(anchor) shouldBe ym
                    BudgetCycleCalculator.resolveMonthlyCycle(anchor, startDay)
                }
                val curWin = windows[2]
                today.isBefore(curWin.startDate).shouldBeFalse()
                today.isAfter(curWin.endInclusiveDate).shouldBeFalse()
                for (i in 0 until windows.lastIndex) {
                    windows[i].endExclusiveDate shouldBe windows[i + 1].startDate
                }
            }
        }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").isFile && File(current, "app/build.gradle.kts").isFile) {
                return current
            }
            val child = File(current, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                return child
            }
            current = current.parentFile
        }
        error("Unable to locate repository root")
    }
}
