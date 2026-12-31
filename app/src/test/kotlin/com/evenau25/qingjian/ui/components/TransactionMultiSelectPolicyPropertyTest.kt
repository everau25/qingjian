/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.components

import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.set
import io.kotest.property.checkAll
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * Property & structural tests for shared transaction multi-select ("全选今日" / "全选所有")
 * and cross-screen consistency between [com.evenau25.qingjian.ui.home.HomeScreen] and
 * [com.evenau25.qingjian.ui.assets.AccountDetailScreen].
 */
class TransactionMultiSelectPolicyPropertyTest {

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun sampleTx(
        id: Long,
        occurredAtMs: Long,
        ledgerId: Long = 1L,
        reviewState: TransactionReviewState = TransactionReviewState.POSTED,
    ) = Transaction(
        id = id,
        uid = "tx-ms-$id",
        ledgerId = ledgerId,
        type = TransactionKind.EXPENSE,
        amountCents = 1_200L,
        accountId = 1L,
        occurredAtMs = occurredAtMs,
        reviewState = reviewState,
    )

    @Test
    fun `extractTodayTransactionIds respects exact zone midnight boundaries across dates`() = runBugProperty(
        bugId = "MS-01",
        testName = "extract_today_ids_respects_zone_midnight_boundaries",
        iterations = 60,
    ) { config ->
        checkAll(
            config,
            Arb.int(2024..2027),
            Arb.int(1..12),
            Arb.int(1..28),
        ) { year, month, day ->
            val today = LocalDate.of(year, month, day)
            val startOfTodayMs = today.atStartOfDay(shanghai).toInstant().toEpochMilli()
            val endOfYesterdayMs = startOfTodayMs - 1L
            val endOfTodayMs = today.plusDays(1).atStartOfDay(shanghai).toInstant().toEpochMilli() - 1L
            val startOfTomorrowMs = endOfTodayMs + 1L

            val txs = listOf(
                sampleTx(id = 1L, occurredAtMs = endOfYesterdayMs),
                sampleTx(id = 2L, occurredAtMs = startOfTodayMs),
                sampleTx(id = 3L, occurredAtMs = startOfTodayMs + 3_600_000L),
                sampleTx(id = 4L, occurredAtMs = endOfTodayMs),
                sampleTx(id = 5L, occurredAtMs = startOfTomorrowMs),
            )

            extractTodayTransactionIds(txs, today, shanghai) shouldContainExactlyInAnyOrder setOf(2L, 3L, 4L)
        }
    }

    @Test
    fun `toggleSelectToday replaces prior non-today selection, toggles off on exact match, and is safe when empty`() =
        runBugProperty(
            bugId = "MS-01",
            testName = "toggle_select_today_replace_toggle_and_empty_guard",
            iterations = 80,
        ) { config ->
            checkAll(
                config,
                Arb.set(Arb.long(1L..20L), 0..8),
                Arb.set(Arb.long(1L..10L), 0..6),
            ) { currentSelected, todayVisible ->
                val result = toggleSelectToday(currentSelected, todayVisible)
                when {
                    todayVisible.isEmpty() -> {
                        isExactTodaySelection(currentSelected, todayVisible).shouldBeFalse()
                        result shouldBe currentSelected
                    }
                    currentSelected == todayVisible -> {
                        isExactTodaySelection(currentSelected, todayVisible).shouldBeTrue()
                        result.shouldBeEmpty()
                    }
                    else -> {
                        isExactTodaySelection(currentSelected, todayVisible).shouldBeFalse()
                        // Must REPLACE any prior non-today items so yesterday's long-pressed bill is never deleted by mistake.
                        result shouldBe todayVisible
                        isExactTodaySelection(result, todayVisible).shouldBeTrue()
                    }
                }
            }
        }

    @Test
    fun `toggleSelectAllVisible and reconcileVisibleSelection strictly bound selection to visible IDs`() =
        runBugProperty(
            bugId = "MS-01",
            testName = "toggle_select_all_and_reconcile_visible_invariants",
            iterations = 80,
        ) { config ->
            checkAll(
                config,
                Arb.boolean(),
                Arb.set(Arb.long(1L..30L), 0..10),
                Arb.set(Arb.long(1L..20L), 0..10),
            ) { active, rawSelected, visibleIds ->
                val reconciled = reconcileVisibleSelection(
                    selectionModeActive = active,
                    selectedIds = rawSelected,
                    visibleIds = visibleIds,
                )
                // Reconciled selection NEVER contains ghost/off-screen IDs.
                (reconciled.selectedIds - visibleIds).shouldBeEmpty()
                if (!active || visibleIds.isEmpty()) {
                    reconciled.selectionModeActive.shouldBeFalse()
                    reconciled.selectedIds.shouldBeEmpty()
                } else {
                    // Staying in multi-select with 0 selected items is preserved until explicit exit or empty list.
                    reconciled.selectionModeActive.shouldBeTrue()
                    reconciled.selectedIds shouldBe rawSelected.intersect(visibleIds)
                }

                val toggledAll = toggleSelectAllVisible(reconciled.selectedIds, visibleIds)
                if (visibleIds.isEmpty()) {
                    isAllVisibleSelected(reconciled.selectedIds, visibleIds).shouldBeFalse()
                    toggledAll.shouldBeEmpty()
                } else if (reconciled.selectedIds.containsAll(visibleIds)) {
                    isAllVisibleSelected(reconciled.selectedIds, visibleIds).shouldBeTrue()
                    toggledAll.shouldBeEmpty()
                } else {
                    isAllVisibleSelected(reconciled.selectedIds, visibleIds).shouldBeFalse()
                    toggledAll shouldBe visibleIds
                }
            }
        }

    @Test
    fun `toggleSingleTransactionSelection ignores invisible IDs and toggles visible IDs cleanly`() {
        val visible = setOf(1L, 2L, 3L)
        toggleSingleTransactionSelection(setOf(1L, 99L), 2L, visible) shouldBe setOf(1L, 2L)
        toggleSingleTransactionSelection(setOf(1L, 2L), 2L, visible) shouldBe setOf(1L)
        toggleSingleTransactionSelection(setOf(1L), 1L, visible).shouldBeEmpty()
        toggleSingleTransactionSelection(setOf(1L, 99L), 50L, visible) shouldBe setOf(1L)
    }

    @Test
    fun `pending review, cross-ledger counts, and batch delete copy handle multi-ledger selections accurately`() {
        val nowMs = LocalDate.of(2026, 12, 31).atTime(10, 0).atZone(shanghai).toInstant().toEpochMilli()
        val txs = listOf(
            sampleTx(id = 1L, occurredAtMs = nowMs, ledgerId = 1L, reviewState = TransactionReviewState.POSTED),
            sampleTx(id = 2L, occurredAtMs = nowMs, ledgerId = 2L, reviewState = TransactionReviewState.REVIEW),
            sampleTx(id = 3L, occurredAtMs = nowMs, ledgerId = 3L, reviewState = TransactionReviewState.REVIEW),
        )

        countSelectedPendingReview(txs, setOf(1L, 2L, 3L)) shouldBe 2
        countSelectedPendingReview(txs, setOf(1L)) shouldBe 0
        countSelectedCrossLedger(txs, setOf(1L, 2L, 3L), activeLedgerId = 1L) shouldBe 2
        countSelectedCrossLedger(txs, setOf(1L), activeLedgerId = 1L) shouldBe 0
        countSelectedCrossLedger(txs, setOf(1L, 2L), activeLedgerId = null) shouldBe 0

        val plainMsg = formatBatchDeleteDialogMessage(selectedCount = 3, crossLedgerCount = 0)
        plainMsg shouldContain "3 笔"
        plainMsg shouldContain "30 天"
        plainMsg.contains("其他账本").shouldBeFalse()

        val crossMsg = formatBatchDeleteDialogMessage(selectedCount = 3, crossLedgerCount = 2)
        crossMsg shouldContain "3 笔"
        crossMsg shouldContain "2 笔其他账本"

        formatBatchDeleteSuccessMessage(4) shouldContain "4 笔"
        formatBatchDeleteSuccessMessage(4) shouldContain "30 天"
    }

    @Test
    fun `structural guards enforce showFullDate forwarding in SwipeableTransactionRow and SSOT wiring across Home and AccountDetail`() {
        val repoRoot = locateRepoRoot()
        val rowSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/components/TransactionRow.kt",
        ).readText(Charsets.UTF_8)
        val swipeBody = rowSrc.substringAfter("fun SwipeableTransactionRow(")
        swipeBody shouldContain "showFullDate: Boolean = false"
        Regex("""showFullDate\s*=\s*showFullDate""").findAll(swipeBody).count() shouldBe 2

        val homeSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/home/HomeScreen.kt",
        ).readText(Charsets.UTF_8)
        homeSrc shouldContain "TransactionMultiSelectBar("
        homeSrc shouldContain "extractTodayTransactionIds("
        homeSrc shouldContain "toggleSelectToday("
        homeSrc shouldContain "toggleSelectAllVisible("
        homeSrc shouldContain "reconcileVisibleSelection("
        homeSrc shouldContain "formatBatchDeleteSuccessMessage("

        val detailSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/assets/AccountDetailScreen.kt",
        ).readText(Charsets.UTF_8)
        detailSrc shouldContain "TransactionMultiSelectBar("
        detailSrc shouldContain "TransactionDetailSheet("
        detailSrc shouldContain "SwipeableTransactionRow("
        detailSrc shouldContain "showFullDate = true"
        detailSrc shouldContain "key(tx.id)"
        detailSrc shouldContain "accountDetail.refundParentsById"
        detailSrc shouldContain "deleteTransactionWithUndo("
        detailSrc shouldContain "deleteTransactionsBatch("
        detailSrc shouldContain "shouldShowInAppModal("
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
        error("Unable to locate qingjian repository root")
    }
}
