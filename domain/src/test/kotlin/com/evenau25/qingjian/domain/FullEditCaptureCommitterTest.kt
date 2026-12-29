/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.usecase.FullEditCaptureContext
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * Red -> Green domain verification suite for A02 (`FullEditCaptureCommitter` + `CapturePipelineUseCase`):
 * - Concurrent bank/cross-source already persisted in DB before full-edit save reconciles in-place (zero double-book).
 * - OCR misread amount corrected in full edit reconciles against already-persisted bank alert.
 * - User edits (amount/merchant/account/category/note/type) win over generic defaults while preserving
 *   bank card account upgrades when account was not manually edited.
 * - NFC forward-discount reconciliation when bank debited less before full-edit save or as attached follow-up.
 * - Dual-path refund full-edit reconciliation.
 * - Strict A04 bank-tier `BANK_CONFIRMED` gating across 3 sources (OCR + Wallet Notify + Bank App).
 * - Strict A07 bidirectional explicit non-bank method protection (both orders).
 * - Probe 3 strictly excludes `MANUAL` entries and stale pre-existing captures.
 * - Subsequent independent same-amount real spend immediately after settlement books cleanly.
 * - Linked-refund invariants remain strictly enforced on reconciliation.
 */
class FullEditCaptureCommitterTest {

    private fun ocrCandidate(
        amountCents: Long,
        merchant: String,
        atMs: Long,
        pkg: String = PaymentApps.WECHAT,
        rawText: String = "支付成功\n¥${amountCents / 100}.${(amountCents % 100).toString().padStart(2, '0')}\n$merchant",
        txId: String? = null,
    ): Pair<Capture, ParsedBill> = Capture(
        source = Source.OCR,
        origin = "payment_auto:$pkg",
        text = rawText,
        receivedAt = atMs,
    ) to ParsedBill(
        amountCents = amountCents,
        direction = Direction.EXPENSE,
        merchant = merchant,
        category = "餐饮美食",
        occurredAt = atMs,
        transactionId = txId,
        reliable = true,
        reason = "ok",
        timeExplicit = true,
    )

    private fun bankNotify(
        amountCents: Long,
        atMs: Long,
        pkg: String = "cmb.pb",
        cardTail: String = "1234",
        merchant: String = "招商银行消费",
        rawText: String = "您尾号${cardTail}支出${amountCents / 100}.${(amountCents % 100).toString().padStart(2, '0')}元",
        refund: RefundInfo? = null,
    ): Pair<Capture, ParsedBill> = Capture(
        source = Source.NOTIFICATION,
        origin = "bank_notify:$pkg",
        text = rawText,
        receivedAt = atMs,
    ) to ParsedBill(
        amountCents = amountCents,
        direction = Direction.EXPENSE,
        merchant = merchant,
        category = "其他",
        occurredAt = atMs,
        transactionId = null,
        reliable = true,
        reason = "bank_notify",
        timeExplicit = true,
        refund = refund,
    )

    private fun draftFromCandidate(
        c: PendingCaptureCandidate,
        type: TransactionKind = c.type,
        amountCents: Long = c.amountCents,
        categoryId: Long? = c.categoryId,
        accountId: Long? = c.accountId,
        toAccountId: Long? = null,
        refundOfId: Long? = c.refundOfId,
        merchant: String = c.merchant,
        note: String = c.note,
        occurredAtMs: Long = c.occurredAtMs,
        discountCents: Long = c.discountCents,
    ): TransactionDraft = TransactionDraft(
        ledgerId = c.ledgerId,
        type = type,
        amountCents = amountCents,
        categoryId = categoryId,
        accountId = accountId,
        toAccountId = toAccountId,
        refundOfId = refundOfId,
        merchant = merchant,
        note = note,
        occurredAtMs = occurredAtMs,
        timeExplicit = c.timeExplicit,
        source = if (c.capture.source == Source.NOTIFICATION) TransactionSource.NOTIFICATION else TransactionSource.OCR,
        origin = c.capture.origin,
        externalTxId = c.bill.transactionId,
        externalRefundId = c.externalRefundId,
        reviewState = TransactionReviewState.POSTED,
        identities = if (type == TransactionKind.REFUND) emptyList() else c.identities,
        discountCents = if (type == TransactionKind.EXPENSE) discountCents else 0L,
    )

    @Test
    fun `A02 full-edit save reconciles in-place when bank notification already persisted in DB, preserving bank account and user edits`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val officeCatId = db.categoryRepo.upsert(Category(uid = "cat_office", name = "办公用品", direction = Direction.EXPENSE))
            val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 100_000L)
            val cmb = db.seedAccount("a_cmb", "招商银行 1234", AccountType.ASSET, 200_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", wx.id)

            // 1. WeChat OCR prepares candidate for ¥28.50 "瑞幸咖啡" (handed off to full edit).
            val (ocrCap, ocrBill) = ocrCandidate(2850L, "瑞幸咖啡", t0)
            val readyOcr = fixture.capture.prepareCandidate(ocrCap, ocrBill, eventKey = "wx-ocr-1", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate

            // 2. While user is in full edit, CMB bank notification arrives 2s later and persists into DB.
            clock.advanceMillis(2_000L)
            val (bankCap, bankBill) = bankNotify(2850L, clock.nowMillis())
            val readyBank = fixture.capture.prepareCandidate(bankCap, bankBill, eventKey = "cmb-1", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val bankSaved = fixture.capture.commitCandidate(readyBank, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary
            db.transactions.size shouldBe 1
            db.accounts[cmb.id]?.balanceCents shouldBe 197_150L
            db.accounts[wx.id]?.balanceCents shouldBe 100_000L

            // 3. User edits category=办公用品 & note="团队咖啡" (keeps default account) and saves full edit.
            val draft = draftFromCandidate(readyOcr, categoryId = officeCatId, note = "团队咖啡")
            val outcome = fixture.capture.commitFullEditHandoff(
                draft = draft,
                context = FullEditCaptureContext(originCandidate = readyOcr),
            )

            // Single reconciled transaction, zero double-booking, exact balance conservation!
            db.transactions.size shouldBe 1
            outcome.reconciledExistingTxId shouldBe bankSaved.transactionId
            outcome.mergedExistingWasBankTier.shouldBeTrue()
            outcome.transaction.id shouldBe bankSaved.transactionId
            outcome.transaction.amountCents shouldBe 2850L
            outcome.transaction.merchant shouldBe "瑞幸咖啡"
            outcome.transaction.categoryId shouldBe officeCatId
            outcome.transaction.note shouldBe "团队咖啡"
            // User did NOT edit account -> bank card account upgrade preserved!
            outcome.transaction.accountId shouldBe cmb.id
            db.accounts[cmb.id]?.balanceCents shouldBe 197_150L
            db.accounts[wx.id]?.balanceCents shouldBe 100_000L
            // Event key remembered & real bank confirmation marker persisted.
            db.captureEventRepo.exists("wx-ocr-1").shouldBeTrue()
            db.identityRepo.getByTransactionId(outcome.transaction.id)
                .any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }
                .shouldBeTrue()

            // 4. Subsequent independent same-amount real spend 5s later MUST book normally!
            clock.advanceMillis(5_000L)
            val (bankCap2, bankBill2) = bankNotify(2850L, clock.nowMillis(), merchant = "招商银行消费")
            val readyBank2 = fixture.capture.prepareCandidate(bankCap2, bankBill2, eventKey = "cmb-2", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            fixture.capture.commitCandidate(readyBank2, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            db.transactions.size shouldBe 2
            db.accounts[cmb.id]?.balanceCents shouldBe 194_300L
        }

    @Test
    fun `A02 OCR misread amount corrected in full edit reconciles against already-persisted bank alert via Probe 2`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 100_000L)
            val cmb = db.seedAccount("a_cmb", "招商银行 1234", AccountType.ASSET, 200_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", wx.id)

            // OCR misreads ¥28.50 as ¥285.00; bank alert auto-books actual ¥28.50.
            val (ocrCap, ocrBill) = ocrCandidate(28_500L, "瑞幸咖啡", t0)
            val readyOcr = fixture.capture.prepareCandidate(ocrCap, ocrBill, eventKey = "wx-misread", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate

            clock.advanceMillis(2_000L)
            val (bankCap, bankBill) = bankNotify(2850L, clock.nowMillis())
            val readyBank = fixture.capture.prepareCandidate(bankCap, bankBill, eventKey = "cmb-actual", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val bankSaved = fixture.capture.commitCandidate(readyBank, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary

            // User fixes amount ¥285.00 -> ¥28.50 in full edit and saves -> Probe 2 matches bankSaved!
            val draft = draftFromCandidate(readyOcr, amountCents = 2850L, note = "修正金额")
            val outcome = fixture.capture.commitFullEditHandoff(
                draft = draft,
                context = FullEditCaptureContext(originCandidate = readyOcr, userEditedAmount = true),
            )

            db.transactions.size shouldBe 1
            outcome.reconciledExistingTxId shouldBe bankSaved.transactionId
            outcome.transaction.amountCents shouldBe 2850L
            outcome.transaction.merchant shouldBe "瑞幸咖啡"
            outcome.transaction.accountId shouldBe cmb.id
            db.accounts[cmb.id]?.balanceCents shouldBe 197_150L
        }

    @Test
    fun `A02 Probe 3 reconciles user-edited amount or transfer type against concurrent bank capture while strictly excluding MANUAL and stale captures`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 100_000L)
            val cmb = db.seedAccount("a_cmb", "招商银行 1234", AccountType.ASSET, 200_000L)
            val cash = db.seedAccount("a_cash", "现金", AccountType.ASSET, 50_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", wx.id)

            // Seed an earlier MANUAL ¥28.50 transaction right before capture -> MUST NEVER be matched by Probe 3!
            val manualTx = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2850L,
                    categoryId = basics.foodCategoryId,
                    accountId = cash.id,
                    merchant = "早餐店",
                    occurredAtMs = t0 - 2_000L,
                    source = TransactionSource.MANUAL,
                    origin = "",
                ),
            )

            // 1. OCR captures ¥28.50 at t0; user edits to ¥30.00 with NO concurrent bank capture -> MUST insert new (NOT touch manualTx!).
            val (ocrCap0, ocrBill0) = ocrCandidate(2850L, "便利店", t0)
            val readyOcr0 = fixture.capture.prepareCandidate(ocrCap0, ocrBill0, eventKey = "wx-no-bank", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val noBankOutcome = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(readyOcr0, amountCents = 3000L),
                context = FullEditCaptureContext(originCandidate = readyOcr0, userEditedAmount = true),
            )
            noBankOutcome.reconciledExistingTxId.shouldBeNull()
            db.transactions.size shouldBe 2
            db.transactions[manualTx.id]?.amountCents shouldBe 2850L

            // 2. New OCR captures ¥45.00 at t0+20s -> concurrent CMB ¥45.00 commits -> user edits amount to ¥22.50 (AA split)
            //    and explicitly picks account = cash -> Probe 3 reconciles bank row in-place with user's exact edits!
            clock.advanceMillis(20_000L)
            val t1 = clock.nowMillis()
            val (ocrCap1, ocrBill1) = ocrCandidate(4500L, "海底捞", t1)
            val readyOcr1 = fixture.capture.prepareCandidate(ocrCap1, ocrBill1, eventKey = "wx-aa", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate

            clock.advanceMillis(2_000L)
            val (bankCap1, bankBill1) = bankNotify(4500L, clock.nowMillis())
            val readyBank1 = fixture.capture.prepareCandidate(bankCap1, bankBill1, eventKey = "cmb-aa", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val bankSaved1 = fixture.capture.commitCandidate(readyBank1, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary

            val editedOutcome = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(
                    readyOcr1,
                    amountCents = 2250L,
                    accountId = cash.id,
                    merchant = "海底捞AA",
                    note = "朋友平摊",
                ),
                context = FullEditCaptureContext(
                    originCandidate = readyOcr1,
                    userEditedAmount = true,
                    userEditedAccount = true,
                    userEditedMerchant = true,
                ),
            )
            db.transactions.size shouldBe 3
            editedOutcome.reconciledExistingTxId shouldBe bankSaved1.transactionId
            editedOutcome.transaction.amountCents shouldBe 2250L
            editedOutcome.transaction.accountId shouldBe cash.id
            editedOutcome.transaction.merchant shouldBe "海底捞AA"
            // CMB balance fully reverted from -4500 back to 200_000; cash debited by -2250!
            db.accounts[cmb.id]?.balanceCents shouldBe 200_000L
            db.accounts[cash.id]?.balanceCents shouldBe (50_000L - 2850L - 2250L)

            // 3. Probe 3 also reconciles when user converts EXPENSE -> TRANSFER after concurrent bank capture persisted!
            clock.advanceMillis(20_000L)
            val t2 = clock.nowMillis()
            val (ocrCap2, ocrBill2) = ocrCandidate(6000L, "信用卡还款", t2)
            val readyOcr2 = fixture.capture.prepareCandidate(ocrCap2, ocrBill2, eventKey = "wx-tr", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            clock.advanceMillis(1_000L)
            val (bankCap2, bankBill2) = bankNotify(6000L, clock.nowMillis())
            val readyBank2 = fixture.capture.prepareCandidate(bankCap2, bankBill2, eventKey = "cmb-tr", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val bankSaved2 = fixture.capture.commitCandidate(readyBank2, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary

            val transferOutcome = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(
                    readyOcr2,
                    type = TransactionKind.TRANSFER,
                    categoryId = null,
                    accountId = cmb.id,
                    toAccountId = wx.id,
                    merchant = "",
                    note = "手动转入微信",
                ),
                context = FullEditCaptureContext(
                    originCandidate = readyOcr2,
                    userEditedType = true,
                    userEditedAccount = true,
                ),
            )
            db.transactions.size shouldBe 4
            transferOutcome.reconciledExistingTxId shouldBe bankSaved2.transactionId
            transferOutcome.transaction.type shouldBe TransactionKind.TRANSFER
            transferOutcome.transaction.accountId shouldBe cmb.id
            transferOutcome.transaction.toAccountId shouldBe wx.id
            db.accounts[cmb.id]?.balanceCents shouldBe 194_000L
            db.accounts[wx.id]?.balanceCents shouldBe (100_000L - 3000L + 6000L)
        }

    @Test
    fun `A02 NFC forward discount reconciles actual paid amount when bank debited less before full-edit save or as follow-up`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val ali = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 100_000L)
            val abc = db.seedAccount("a_abc", "农业银行储蓄卡 4321", AccountType.ASSET, 200_000L)
            db.channelDefaultRepo.setChannelDefault("alipay", ali.id)

            // Case A: Bank ¥13.94 ALREADY persisted before Alipay OCR ¥15.00 full-edit saves (user edited note only).
            val (ocrCapA, ocrBillA) = ocrCandidate(
                amountCents = 1500L,
                merchant = "全家便利店",
                atMs = t0,
                pkg = PaymentApps.ALIPAY,
                rawText = "支付成功\n¥15.00\n全家便利店\n付款方式\n农业银行储蓄卡(4321)",
            )
            val readyOcrA = fixture.capture.prepareCandidate(ocrCapA, ocrBillA, eventKey = "ali-nfc-a", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate

            clock.advanceMillis(2_000L)
            val (bankCapA, bankBillA) = bankNotify(
                amountCents = 1394L,
                atMs = clock.nowMillis(),
                pkg = "com.android.bankabc",
                cardTail = "4321",
                merchant = "农业银行消费",
            )
            val readyBankA = fixture.capture.prepareCandidate(bankCapA, bankBillA, eventKey = "abc-nfc-a", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val bankSavedA = fixture.capture.commitCandidate(readyBankA, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary

            val outcomeA = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(readyOcrA, note = "午饭立减"),
                context = FullEditCaptureContext(originCandidate = readyOcrA),
            )
            db.transactions.size shouldBe 1
            outcomeA.reconciledExistingTxId shouldBe bankSavedA.transactionId
            outcomeA.transaction.amountCents shouldBe 1394L
            outcomeA.transaction.discountCents shouldBe 106L
            outcomeA.transaction.merchant shouldBe "全家便利店"
            outcomeA.transaction.note shouldBe "午饭立减"
            outcomeA.transaction.accountId shouldBe abc.id
            db.accounts[abc.id]?.balanceCents shouldBe (200_000L - 1394L)

            // Case B: Full-edit saves FIRST, then attached bank ¥13.94 follow-up is absorbed via absorbFullEditFollowUp.
            clock.advanceMillis(180_000L)
            val tB = clock.nowMillis()
            val (ocrCapB, ocrBillB) = ocrCandidate(
                amountCents = 1500L,
                merchant = "罗森便利店",
                atMs = tB,
                pkg = PaymentApps.ALIPAY,
                rawText = "支付成功\n¥15.00\n罗森便利店\n付款方式\n农业银行储蓄卡(4321)",
            )
            val readyOcrB = fixture.capture.prepareCandidate(ocrCapB, ocrBillB, eventKey = "ali-nfc-b", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val ctxB = FullEditCaptureContext(originCandidate = readyOcrB)
            val outcomeB = fixture.capture.commitFullEditHandoff(draftFromCandidate(readyOcrB, note = "晚餐"), ctxB)
            outcomeB.reconciledExistingTxId.shouldBeNull()

            clock.advanceMillis(2_000L)
            val (bankCapB, bankBillB) = bankNotify(
                amountCents = 1394L,
                atMs = clock.nowMillis(),
                pkg = "com.android.bankabc",
                cardTail = "4321",
                merchant = "农业银行消费",
            )
            val absorbed = fixture.capture.absorbFullEditFollowUp(
                savedTxId = outcomeB.transaction.id,
                context = ctxB,
                capture = bankCapB,
                bill = bankBillB,
                eventKey = "abc-nfc-b",
            ).shouldNotBeNull()
            absorbed.correctedAmountCents shouldBe 1394L
            absorbed.transaction.amountCents shouldBe 1394L
            absorbed.transaction.discountCents shouldBe 106L
            absorbed.bankConfirmed.shouldBeTrue()
            db.transactions.size shouldBe 2
            db.captureEventRepo.exists("abc-nfc-b").shouldBeTrue()

            // Case C (reverse bank-overlay full-edit): Alipay OCR ¥15.00 ALREADY in DB -> user taps 完整编辑 on ABC ¥13.94 overlay
            // and saves (note only, not editing amount) -> reconciles in-place keeping actual ¥13.94 AND discountCents = 106L!
            clock.advanceMillis(180_000L)
            val tC = clock.nowMillis()
            val (ocrCapC, ocrBillC) = ocrCandidate(
                amountCents = 1500L,
                merchant = "711便利店",
                atMs = tC,
                pkg = PaymentApps.ALIPAY,
                rawText = "支付成功\n¥15.00\n711便利店\n付款方式\n农业银行储蓄卡(4321)",
            )
            val readyOcrC = fixture.capture.prepareCandidate(ocrCapC, ocrBillC, eventKey = "ali-nfc-c", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val ocrSavedC = fixture.capture.commitCandidate(readyOcrC, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary
            val abcBalanceBeforeC = db.accounts[abc.id]?.balanceCents ?: 0L

            clock.advanceMillis(2_000L)
            val (bankCapC, bankBillC) = bankNotify(
                amountCents = 1394L,
                atMs = clock.nowMillis(),
                pkg = "com.android.bankabc",
                cardTail = "4321",
                merchant = "农业银行消费",
            )
            // Bank overlay candidate prepared before OCR committed (or via full-edit handoff) saves against OCR already in DB.
            val syntheticBankOriginC = PendingCaptureCandidate(
                eventKey = "abc-nfc-c",
                capture = bankCapC,
                bill = bankBillC,
                ledgerId = readyOcrC.ledgerId,
                type = TransactionKind.EXPENSE,
                amountCents = 1394L,
                categoryId = readyOcrC.categoryId,
                categoryName = "餐饮美食",
                accountId = abc.id,
                accountName = abc.name,
                merchant = "农业银行消费",
                note = "",
                occurredAtMs = bankBillC.occurredAt,
                timeExplicit = true,
                reviewState = TransactionReviewState.POSTED,
            )
            val outcomeC = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(syntheticBankOriginC, note = "银行卡满减"),
                context = FullEditCaptureContext(originCandidate = syntheticBankOriginC),
            )
            db.transactions.size shouldBe 3
            outcomeC.reconciledExistingTxId shouldBe ocrSavedC.transactionId
            outcomeC.transaction.amountCents shouldBe 1394L
            outcomeC.transaction.discountCents shouldBe 106L
            outcomeC.transaction.merchant shouldBe "711便利店"
            outcomeC.transaction.note shouldBe "银行卡满减"
            outcomeC.transaction.accountId shouldBe abc.id
            db.accounts[abc.id]?.balanceCents shouldBe (abcBalanceBeforeC + 106L)
            db.identityRepo.getByTransactionId(outcomeC.transaction.id)
                .any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }
                .shouldBeTrue()
        }

    @Test
    fun `A02 dual-path refund full-edit reconciles against already-persisted bank refund without double-refunding`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val abc = db.seedAccount("a_abc", "农业银行 8888", AccountType.ASSET, 200_000L)

            val origExpense = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 5000L,
                    categoryId = basics.foodCategoryId,
                    accountId = abc.id,
                    merchant = "京东自营商品",
                    occurredAtMs = t0 - 3_600_000L,
                    source = TransactionSource.OCR,
                    origin = "payment_auto:${PaymentApps.JD}",
                ),
            )

            // JD refund notification prepares candidate (handed off to full edit).
            val (jdCap, jdBill) = bankNotify(
                amountCents = 5000L,
                atMs = t0,
                pkg = PaymentApps.JD,
                cardTail = "8888",
                merchant = "京东自营商品",
                rawText = "京东退款50.00元已原路退回尾号8888",
                refund = RefundInfo(provider = "jd", originalAmountCents = 5000L, refundedCents = 5000L, mode = "single", refundId = "jd-ref-1"),
            )
            val readyJd = fixture.capture.prepareCandidate(jdCap, jdBill, eventKey = "jd-ref-ev", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate

            // ABC bank refund notification arrives 3s later and commits first.
            clock.advanceMillis(3_000L)
            val (abcCap, abcBill) = bankNotify(
                amountCents = 5000L,
                atMs = clock.nowMillis(),
                pkg = "com.android.bankabc",
                cardTail = "8888",
                merchant = "农行退款",
                rawText = "您尾号8888退货入账50.00元",
                refund = RefundInfo(provider = "abc", originalAmountCents = 5000L, refundedCents = 5000L, mode = "single", refundId = null),
            )
            val readyAbc = fixture.capture.prepareCandidate(abcCap, abcBill, eventKey = "abc-ref-ev", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val abcRefundSaved = fixture.capture.commitCandidate(readyAbc, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary

            // User saves JD refund in full edit -> reconciles existing ABC refund row instead of exceeding refundable limit!
            val outcome = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(readyJd, refundOfId = origExpense.id, note = "退货退款"),
                context = FullEditCaptureContext(originCandidate = readyJd),
            )
            outcome.reconciledExistingTxId shouldBe abcRefundSaved.transactionId
            db.txRepo.getLinkedRefunds(origExpense.id).size shouldBe 1
            outcome.transaction.note shouldBe "退货退款"
            db.accounts[abc.id]?.balanceCents shouldBe 200_000L
        }

    @Test
    fun `A04 regression screen-capture plus wallet-notify full-edit never sets BANK_CONFIRMED so real bank alert still merges and upgrades`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val ali = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 100_000L)
            val icbc = db.seedAccount("a_icbc", "工商银行 5678", AccountType.ASSET, 200_000L)
            db.channelDefaultRepo.setChannelDefault("alipay", ali.id)

            // 1. Alipay OCR prepares candidate -> handed off to full edit.
            val (ocrCap, ocrBill) = ocrCandidate(2850L, "瑞幸咖啡", t0, pkg = PaymentApps.ALIPAY)
            val readyOcr = fixture.capture.prepareCandidate(ocrCap, ocrBill, eventKey = "ali-ocr-a04", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate

            // 2. Alipay WALLET_NOTIFY arrives & commits first (non-bank tier!).
            clock.advanceMillis(1_000L)
            val (walletCap, walletBill) = bankNotify(
                amountCents = 2850L,
                atMs = clock.nowMillis(),
                pkg = PaymentApps.ALIPAY,
                cardTail = "",
                merchant = "支付宝支出",
                rawText = "支付宝支付成功28.50元",
            )
            val readyWallet = fixture.capture.prepareCandidate(walletCap, walletBill, eventKey = "ali-wn-a04", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val walletSaved = fixture.capture.commitCandidate(readyWallet, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary

            // 3. Full-edit saves & reconciles against WALLET_NOTIFY -> MUST NOT set BANK_CONFIRMED!
            val outcome = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(readyOcr, note = "A04检查"),
                context = FullEditCaptureContext(originCandidate = readyOcr),
            )
            outcome.reconciledExistingTxId shouldBe walletSaved.transactionId
            outcome.mergedExistingWasBankTier.shouldBeFalse()
            db.identityRepo.getByTransactionId(outcome.transaction.id)
                .any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }
                .shouldBeFalse()

            // Also verify absorbFullEditFollowUp with WALLET_NOTIFY does NOT set BANK_CONFIRMED!
            val absorbedWallet = fixture.capture.absorbFullEditFollowUp(
                savedTxId = outcome.transaction.id,
                context = FullEditCaptureContext(originCandidate = readyOcr),
                capture = walletCap,
                bill = walletBill,
                eventKey = "ali-wn-a04-2",
            ).shouldNotBeNull()
            absorbedWallet.bankConfirmed.shouldBeFalse()
            db.identityRepo.getByTransactionId(outcome.transaction.id)
                .any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }
                .shouldBeFalse()

            // 4. Real ICBC bank alert arrives 2s later -> MUST STILL merge, upgrade account to ICBC 5678, and NOW mark BANK_CONFIRMED!
            clock.advanceMillis(2_000L)
            val (icbcCap, icbcBill) = bankNotify(
                amountCents = 2850L,
                atMs = clock.nowMillis(),
                pkg = "com.icbc",
                cardTail = "5678",
                merchant = "工商银行消费",
            )
            val mergedIcbc = fixture.capture.prepareCandidate(icbcCap, icbcBill, eventKey = "icbc-a04", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
            mergedIcbc.existing.transactionId shouldBe outcome.transaction.id
            mergedIcbc.upgradedAccountName shouldBe "工商银行 5678"
            db.identityRepo.getByTransactionId(outcome.transaction.id)
                .any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }
                .shouldBeTrue()
            db.transactions.size shouldBe 1
            db.accounts[icbc.id]?.balanceCents shouldBe 197_150L
            db.accounts[ali.id]?.balanceCents shouldBe 100_000L

            // 5. 4th independent ICBC ¥28.50 spend books as a brand-new 2nd transaction!
            clock.advanceMillis(5_000L)
            val (icbcCap2, icbcBill2) = bankNotify(
                amountCents = 2850L,
                atMs = clock.nowMillis(),
                pkg = "com.icbc",
                cardTail = "5678",
                merchant = "工商银行消费",
            )
            val readyIcbc2 = fixture.capture.prepareCandidate(icbcCap2, icbcBill2, eventKey = "icbc-a04-2", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            fixture.capture.commitCandidate(readyIcbc2, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            db.transactions.size shouldBe 2
        }

    @Test
    fun `A07 regression explicit wallet balance full-edit never merges with same-amount bank notification in either order`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val ali = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 100_000L)
            val icbc = db.seedAccount("a_icbc", "工商银行 1234", AccountType.ASSET, 200_000L)
            db.channelDefaultRepo.setChannelDefault("alipay", ali.id)

            // Order 1: Explicit wallet balance ("付款方式：余额") full-edit saves FIRST -> bank alert arrives 10s later -> MUST NOT merge!
            val (balCap1, balBill1) = ocrCandidate(
                amountCents = 2000L,
                merchant = "星巴克",
                atMs = t0,
                pkg = PaymentApps.ALIPAY,
                rawText = "支付成功\n¥20.00\n星巴克\n付款方式：余额",
            )
            val readyBal1 = fixture.capture.prepareCandidate(balCap1, balBill1, eventKey = "ali-bal-1", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val balOutcome1 = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(readyBal1),
                context = FullEditCaptureContext(originCandidate = readyBal1),
            )
            balOutcome1.reconciledExistingTxId.shouldBeNull()

            clock.advanceMillis(10_000L)
            val (icbcCap1, icbcBill1) = bankNotify(2000L, clock.nowMillis(), pkg = "com.icbc", cardTail = "1234", merchant = "星巴克")
            val readyIcbc1 = fixture.capture.prepareCandidate(icbcCap1, icbcBill1, eventKey = "icbc-a07-1", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            fixture.capture.commitCandidate(readyIcbc1, com.evenau25.qingjian.domain.port.CaptureUserOverrides(confirmPosted = true))
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            db.transactions.size shouldBe 2

            // Order 2: Bank alert already in DB -> explicit wallet balance full-edit saves 10s later -> MUST NOT reconcile into bank row!
            clock.advanceMillis(180_000L)
            val t2 = clock.nowMillis()
            val (icbcCap2, icbcBill2) = bankNotify(2000L, t2, pkg = "com.icbc", cardTail = "1234", merchant = "星巴克")
            val readyIcbc2 = fixture.capture.prepareCandidate(icbcCap2, icbcBill2, eventKey = "icbc-a07-2", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            fixture.capture.commitCandidate(readyIcbc2, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

            clock.advanceMillis(10_000L)
            val (balCap2, balBill2) = ocrCandidate(
                amountCents = 2000L,
                merchant = "星巴克",
                atMs = clock.nowMillis(),
                pkg = PaymentApps.ALIPAY,
                rawText = "支付成功\n¥20.00\n星巴克\n付款方式：余额",
            )
            val readyBal2 = fixture.capture.prepareCandidate(balCap2, balBill2, eventKey = "ali-bal-2", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val balOutcome2 = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(readyBal2),
                context = FullEditCaptureContext(originCandidate = readyBal2),
            )
            balOutcome2.reconciledExistingTxId.shouldBeNull()
            db.transactions.size shouldBe 4
            db.accounts[ali.id]?.balanceCents shouldBe 96_000L
            db.accounts[icbc.id]?.balanceCents shouldBe 196_000L
        }

    @Test
    fun `A02 absorbFullEditFollowUp preserves explicit user edits on amount, account, and merchant without double-booking`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 100_000L)
            val cmb = db.seedAccount("a_cmb", "招商银行 1234", AccountType.ASSET, 200_000L)
            val cash = db.seedAccount("a_cash", "现金", AccountType.ASSET, 50_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", wx.id)

            val (ocrCap, ocrBill) = ocrCandidate(2850L, "瑞幸咖啡", t0)
            val readyOcr = fixture.capture.prepareCandidate(ocrCap, ocrBill, eventKey = "wx-abs", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val ctx = FullEditCaptureContext(
                originCandidate = readyOcr,
                userEditedAmount = true,
                userEditedAccount = true,
                userEditedMerchant = true,
            )
            val saved = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(
                    readyOcr,
                    amountCents = 3000L,
                    accountId = cash.id,
                    merchant = "团队下午茶",
                    note = "含小费",
                ),
                context = ctx,
            ).transaction

            // Attached CMB ¥28.50 follow-up absorbed -> MUST NOT clobber ¥30.00, cash account, or merchant "团队下午茶"!
            clock.advanceMillis(1_000L)
            val (bankCap, bankBill) = bankNotify(2850L, clock.nowMillis(), merchant = "瑞幸咖啡(总店)")
            val absorbed = fixture.capture.absorbFullEditFollowUp(
                savedTxId = saved.id,
                context = ctx,
                capture = bankCap,
                bill = bankBill,
                eventKey = "cmb-abs",
            ).shouldNotBeNull()

            db.transactions.size shouldBe 1
            absorbed.transaction.amountCents shouldBe 3000L
            absorbed.transaction.accountId shouldBe cash.id
            absorbed.transaction.merchant shouldBe "团队下午茶"
            absorbed.upgradedAccountName.shouldBeNull()
            absorbed.enrichedMerchant.shouldBeNull()
            absorbed.correctedAmountCents.shouldBeNull()
            absorbed.bankConfirmed.shouldBeTrue()
            db.captureEventRepo.exists("cmb-abs").shouldBeTrue()
            db.accounts[cash.id]?.balanceCents shouldBe 47_000L
            db.accounts[cmb.id]?.balanceCents shouldBe 200_000L
        }

    @Test
    fun `A02 reconciliation preserves linked-refund invariants and rejects reducing below linked refund sum`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val cmb = db.seedAccount("a_cmb", "招商银行 1234", AccountType.ASSET, 200_000L)

            val (ocrCap, ocrBill) = ocrCandidate(5000L, "瑞幸咖啡", t0)
            val readyOcr = fixture.capture.prepareCandidate(ocrCap, ocrBill, eventKey = "wx-ref-guard", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate

            clock.advanceMillis(1_000L)
            val (bankCap, bankBill) = bankNotify(5000L, clock.nowMillis())
            val readyBank = fixture.capture.prepareCandidate(bankCap, bankBill, eventKey = "cmb-ref-guard", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val bankTx = fixture.capture.commitCandidate(readyBank, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary

            // Attach a ¥30.00 linked refund onto bankTx before full edit attempts to lower amount to ¥20.00.
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 3000L,
                    categoryId = basics.foodCategoryId,
                    accountId = cmb.id,
                    refundOfId = bankTx.transactionId,
                    merchant = "瑞幸咖啡",
                    occurredAtMs = clock.nowMillis() + 1_000L,
                ),
            )

            shouldThrow<DomainValidationException> {
                fixture.capture.commitFullEditHandoff(
                    draft = draftFromCandidate(readyOcr, amountCents = 2000L),
                    context = FullEditCaptureContext(originCandidate = readyOcr, userEditedAmount = true),
                )
            }
            // Atomic rollback: bankTx remains ¥50.00, no duplicate created, balance intact!
            db.transactions[bankTx.transactionId]?.amountCents shouldBe 5000L
            db.transactions.size shouldBe 2
            db.accounts[cmb.id]?.balanceCents shouldBe 198_000L
        }

    @Test
    fun `A02 Probe 3 strictly excludes earlier independent same-amount bank capture outside concurrent skew window`(): Unit =
        runBlocking {
            val t0 = 1_760_000_000_000L
            val clock = TestClockPort(t0)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 100_000L)
            val cmb = db.seedAccount("a_cmb", "招商银行 1234", AccountType.ASSET, 200_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", wx.id)

            // Earlier independent ¥28.50 bank spend at t0 (30s BEFORE the later OCR capture).
            val (oldBankCap, oldBankBill) = bankNotify(2850L, t0)
            val readyOldBank = fixture.capture.prepareCandidate(oldBankCap, oldBankBill, eventKey = "cmb-old", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                .candidate
            val oldBankTx = fixture.capture.commitCandidate(readyOldBank, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                .summary

            // 30s later (outside 10s Probe 3 concurrent skew window), user captures a brand-new WeChat OCR ¥28.50
            // (different concrete merchant or prepared before merge) and edits amount to ¥30.00 in full edit.
            clock.advanceMillis(30_000L)
            val (ocrCap, ocrBill) = ocrCandidate(2850L, "瑞幸咖啡", clock.nowMillis())
            val syntheticOrigin = PendingCaptureCandidate(
                eventKey = "wx-new-after-30s",
                capture = ocrCap,
                bill = ocrBill,
                ledgerId = db.ledgers.keys.first(),
                type = TransactionKind.EXPENSE,
                amountCents = 2850L,
                categoryId = db.categories.keys.first(),
                categoryName = "餐饮美食",
                accountId = wx.id,
                accountName = wx.name,
                merchant = "瑞幸咖啡",
                note = "",
                occurredAtMs = clock.nowMillis(),
                timeExplicit = true,
                reviewState = TransactionReviewState.POSTED,
            )

            val outcome = fixture.capture.commitFullEditHandoff(
                draft = draftFromCandidate(syntheticOrigin, amountCents = 3000L),
                context = FullEditCaptureContext(originCandidate = syntheticOrigin, userEditedAmount = true),
            )
            // MUST insert a brand-new transaction and NEVER clobber oldBankTx!
            outcome.reconciledExistingTxId.shouldBeNull()
            db.transactions.size shouldBe 2
            db.transactions[oldBankTx.transactionId]?.amountCents shouldBe 2850L
            outcome.transaction.amountCents shouldBe 3000L
        }
}
