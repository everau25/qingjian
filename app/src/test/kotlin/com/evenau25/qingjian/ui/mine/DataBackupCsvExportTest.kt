/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.CsvImportFormat
import com.evenau25.qingjian.core.bookkeeping.CsvImportParsers
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.Test
import java.time.ZoneId

/**
 * Unit tests for `P0-6`: verifies [DataBackupImportActions.buildCsvExportRows] maps each refund's
 * `refundOfId` to its parent transaction's stable `uid` and exports each row's `reviewState`
 * losslessly through [CsvExporter] and [CsvImportParsers].
 */
class DataBackupCsvExportTest {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    @Test
    fun `P0-6 buildCsvExportRows preserves refundOfUid and reviewState across CsvExporter and CsvImportParsers round-trip`() {
        val ledger = Ledger(id = 1L, uid = "ledger_main", name = "日常账本", isDefault = true)
        val wx = Account(id = 10L, uid = "acc_wx", name = "微信零钱", nameNormalized = "微信零钱", accountType = AccountType.ASSET)
        val card = Account(id = 11L, uid = "acc_card", name = "信用花销", nameNormalized = "信用花销", accountType = AccountType.LIABILITY)
        val food = Category(id = 20L, uid = "cat_food", name = "餐饮美食", direction = Direction.EXPENSE)

        val baseTs = 1_750_000_000_000L
        val expense = Transaction(
            id = 101L,
            uid = "tx-exp-101",
            ledgerId = ledger.id,
            type = TransactionKind.EXPENSE,
            amountCents = 8_000L,
            categoryId = food.id,
            accountId = wx.id,
            merchant = "示例餐馆",
            occurredAtMs = baseTs,
            source = TransactionSource.MANUAL,
            reviewState = TransactionReviewState.POSTED,
        )
        val postedRefund = Transaction(
            id = 102L,
            uid = "tx-ref-102",
            ledgerId = ledger.id,
            type = TransactionKind.REFUND,
            amountCents = 2_000L,
            categoryId = food.id,
            accountId = wx.id,
            refundOfId = expense.id,
            merchant = "示例餐馆",
            occurredAtMs = baseTs + 60_000L,
            source = TransactionSource.MANUAL,
            reviewState = TransactionReviewState.POSTED,
        )
        val reviewRefund = Transaction(
            id = 103L,
            uid = "tx-ref-103",
            ledgerId = ledger.id,
            type = TransactionKind.REFUND,
            amountCents = 1_000L,
            categoryId = food.id,
            accountId = wx.id,
            refundOfId = expense.id,
            merchant = "示例餐馆",
            occurredAtMs = baseTs + 120_000L,
            source = TransactionSource.NOTIFICATION,
            origin = "bank:cmb",
            reviewState = TransactionReviewState.REVIEW,
        )
        val reviewTransfer = Transaction(
            id = 104L,
            uid = "tx-tr-104",
            ledgerId = ledger.id,
            type = TransactionKind.TRANSFER,
            amountCents = 5_000L,
            accountId = wx.id,
            toAccountId = card.id,
            merchant = "信用卡还款",
            occurredAtMs = baseTs + 180_000L,
            source = TransactionSource.NOTIFICATION,
            origin = "bank:cmb",
            reviewState = TransactionReviewState.REVIEW,
        )

        // Room TransactionDao.getAll() returns rows in reverse chronological order (refunds before expense).
        val rows = DataBackupImportActions.buildCsvExportRows(
            txs = listOf(reviewTransfer, reviewRefund, postedRefund, expense),
            ledgersById = mapOf(ledger.id to ledger),
            accountsById = mapOf(wx.id to wx, card.id to card),
            catsById = mapOf(food.id to food),
        )
        rows shouldHaveSize 4
        rows.single { it.uid == expense.uid }.also {
            it.refundOfUid shouldBe null
            it.reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED
        }
        rows.single { it.uid == postedRefund.uid }.also {
            it.refundOfUid shouldBe expense.uid
            it.reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED
        }
        rows.single { it.uid == reviewRefund.uid }.also {
            it.refundOfUid shouldBe expense.uid
            it.reviewState shouldBe CsvCodecSupport.REVIEW_STATE_REVIEW
        }
        rows.single { it.uid == reviewTransfer.uid }.also {
            it.refundOfUid shouldBe null
            it.reviewState shouldBe CsvCodecSupport.REVIEW_STATE_REVIEW
        }

        val bytes = CsvExporter.exportToBytes(rows, shanghai)
        val parsed = CsvImportParsers.parseBytes(bytes, shanghai)
        parsed.format shouldBe CsvImportFormat.QINGJIAN
        parsed.errors.shouldBeEmpty()
        parsed.rows shouldHaveSize 4

        val parsedByUid = parsed.rows.associateBy { it.uid }
        parsedByUid.getValue(expense.uid).reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED
        parsedByUid.getValue(postedRefund.uid).refundOfUid shouldBe expense.uid
        parsedByUid.getValue(postedRefund.uid).reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED
        parsedByUid.getValue(reviewRefund.uid).refundOfUid shouldBe expense.uid
        parsedByUid.getValue(reviewRefund.uid).reviewState shouldBe CsvCodecSupport.REVIEW_STATE_REVIEW
        parsedByUid.getValue(reviewTransfer.uid).refundOfUid shouldBe null
        parsedByUid.getValue(reviewTransfer.uid).reviewState shouldBe CsvCodecSupport.REVIEW_STATE_REVIEW
    }
}
