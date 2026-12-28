/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.TrashRestoreResult
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.checkAll
import org.junit.Test
import java.io.File

/**
 * Unit & property-based tests covering `P1-14`:
 * `TrashBinScreen` must accurately reflect reference fallbacks (deleted account/category/ledger)
 * and whether balance actually changed instead of unconditionally claiming balance was updated.
 */
class TrashBinRestoreFeedbackPropertyTest {

    private fun sampleTx(
        reviewState: TransactionReviewState = TransactionReviewState.POSTED,
        categoryId: Long? = 1L,
        accountId: Long? = 1L,
    ) = Transaction(
        id = 10L,
        uid = "tx-10",
        ledgerId = 1L,
        type = TransactionKind.EXPENSE,
        amountCents = 10_000L,
        categoryId = categoryId,
        accountId = accountId,
        occurredAtMs = 1_700_000_000_000L,
        reviewState = reviewState,
    )

    @Test
    fun `P1-14 formatTrashRestoreSnackbar accurately reports balance updates and every fallback combination`() =
        runBugProperty(
            bugId = "P1-14",
            testName = "trashRestoreSnackbarReflectsBalanceAndFallbackFlags",
            iterations = 80,
        ) { config ->
            val ledgerNames = Arb.element("日常账本", "默认账本", "")
            checkAll(
                config,
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
                Arb.enum<TransactionReviewState>(),
                ledgerNames,
            ) { accCleared, rawAccFallback, catFallback, ledgerFallback, rawBalUpdated, reviewState, ledgerName ->
                val accFallback = !accCleared && rawAccFallback
                val balUpdated = !accCleared && reviewState == TransactionReviewState.POSTED && rawBalUpdated
                val tx = sampleTx(
                    reviewState = reviewState,
                    categoryId = if (catFallback && !accFallback) null else 2L,
                    accountId = if (accCleared) null else 1L,
                )
                val result = TrashRestoreResult(
                    transaction = tx,
                    accountCleared = accCleared,
                    accountFallback = accFallback,
                    categoryFallback = catFallback,
                    ledgerFallback = ledgerFallback,
                    balanceUpdated = balUpdated,
                    restoredLedgerName = ledgerName,
                )
                val msg = formatTrashRestoreSnackbar(result)

                if (!result.hasReferenceFallback) {
                    when {
                        balUpdated -> msg shouldBe "已恢复账单并同步更新余额"
                        reviewState == TransactionReviewState.REVIEW -> {
                            msg shouldContain "待核对"
                            msg shouldContain "确认入账后更新余额"
                            msg shouldNotContain "同步更新余额"
                        }
                        else -> {
                            msg shouldBe "已恢复账单"
                            msg shouldNotContain "更新余额"
                        }
                    }
                } else {
                    if (balUpdated) {
                        msg shouldContain "已恢复账单并更新余额，但"
                    } else {
                        msg shouldContain "已恢复账单，但"
                        msg shouldNotContain "并更新余额"
                        msg shouldNotContain "同步更新余额"
                    }
                    if (accCleared) {
                        msg shouldContain "原账户已删除"
                        msg shouldContain "未更新余额"
                        msg shouldContain "补选账户"
                    }
                    if (accFallback) {
                        msg shouldContain "原账户已删除"
                        msg shouldContain "原支出账户"
                    }
                    if (catFallback) {
                        msg shouldContain "原分类已删除"
                    }
                    if (ledgerFallback) {
                        msg shouldContain "原账本已删除"
                        msg shouldContain (ledgerName.ifBlank { "默认账本" })
                    }
                }
            }
        }

    @Test
    fun `P1-14 TrashBinScreen formats restore snackbar dynamically from TrashRestoreResult`() {
        val screenFile = File(
            locateRepoRoot(),
            "app/src/main/java/com/evenau25/qingjian/ui/manage/TrashBinScreen.kt",
        )
        screenFile.isFile shouldBe true
        val text = screenFile.readText(Charsets.UTF_8)
        text shouldContain "formatTrashRestoreSnackbar("
        text shouldContain "hasReferenceFallback"
        text shouldContain "SnackbarDuration.Long"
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
        error("Unable to locate QingJian repository root")
    }
}
