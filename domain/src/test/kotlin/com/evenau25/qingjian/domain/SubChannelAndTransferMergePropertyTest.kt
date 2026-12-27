/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.IncomingTransferLeg
import com.evenau25.qingjian.core.InternalTransferMatcher
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.PaymentSubChannel
import com.evenau25.qingjian.core.RecentTransferLeg
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.TransferMatchDecision
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant

/**
 * Property-based tests for M4 sub-channel routing & internal transfer / credit-card repayment
 * pairing (`BUG-DOMAIN-11`):
 * - Non-tail sub-channels (花呗/余额宝/零钱通/分付/白条/月付) match existing user accounts without
 *   auto-creating accounts, and ignore promotional copy (`花呗立减`/`月付福利`).
 * - Two opposite-direction legs (asset outflow + liability repayment inflow) within 5 minutes
 *   atomically upgrade to a balanced `TRANSFER` conserving exact balances & zero inflated stats.
 * - Single-leg explicit repayment/withdrawal is flagged `REVIEW` until matched or edited.
 */
class SubChannelAndTransferMergePropertyTest {

    @Test
    fun `BUG-DOMAIN-11 sub-channel routes to existing user account ignores promo banners and never auto-creates`() = runBugProperty(
        bugId = "BUG-DOMAIN-11",
        testName = "sub_channel_routing_promo_guard_and_no_auto_create",
    ) { config ->
        val subArb = Arb.element(PaymentSubChannel.entries)
        checkAll(config, subArb, SyntheticArbs.realisticBillCents(), Arb.boolean()) { sub, cents, hasSubAccount ->
            val db = FakeDomainDatabase()
            val clock = TestClockPort(Instant.parse("2026-12-24T09:00:00Z").toEpochMilli())
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()

            val alipayMain = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, 500_000L)
            db.channelDefaultRepo.setChannelDefault("alipay", alipayMain.id)
            val subAcc = if (hasSubAccount) {
                db.seedAccount(
                    "a_${sub.channelKey}",
                    sub.label,
                    if (sub.preferLiability) AccountType.LIABILITY else AccountType.ASSET,
                    0L,
                )
            } else {
                null
            }
            val initialCount = db.accountRepo.getAll(includeArchived = true).size

            // Explicit payment method line -> matches user's sub-channel account when present
            val screenText = "支付成功\n¥${Money.format(cents)}\n支付方式\n${sub.label}\n完成"
            SubChannelResolver.extract(screenText) shouldBe sub

            val prep = fixture.capture.prepareCandidate(
                capture = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", screenText, clock.nowMillis()),
                bill = ParsedBill(cents, Direction.EXPENSE, "星河咖啡", "餐饮美食", clock.nowMillis(), null, true, "ok"),
                eventKey = "sub:${sub.channelKey}:$cents",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()

            if (hasSubAccount) {
                prep.candidate.accountId shouldBe subAcc!!.id
            } else {
                prep.candidate.accountId shouldBe alipayMain.id
            }
            db.accountRepo.getAll(includeArchived = true).size shouldBe initialCount

            // Promo banner MUST NOT hijack sub-channel routing
            val promoOnly = "支付成功\n¥${Money.format(cents)}\n${sub.label}立减5元优惠券\n完成"
            SubChannelResolver.extract(promoOnly).shouldBeNull()
        }
    }

    @Test
    fun `BUG-DOMAIN-11 debit outflow and credit card repayment inflow within 5 min atomically merge to balanced TRANSFER`() = runBugProperty(
        bugId = "BUG-DOMAIN-11",
        testName = "credit_card_repayment_bidirectional_merge_conserves_balances",
    ) { config ->
        val baseMs = Instant.parse("2026-12-24T10:00:00Z").toEpochMilli()
        checkAll(config, SyntheticArbs.realisticBillCents(), Arb.long(0L..290_000L)) { cents, delayMs ->
            val clock = TestClockPort(baseMs)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()

            val debitInit = 1_000_000L
            val ccInit = 500_000L // ¥5000 credit card debt (liability positive = owed)
            val debit = db.seedAccount("a_abc_debit", "农行储蓄卡 2211", AccountType.ASSET, debitInit)
            val cc = db.seedAccount("a_cmb_cc", "招行信用卡 8899", AccountType.LIABILITY, ccInit)

            // Leg 1: Debit bank notification for credit-card repayment -> booked first with REVIEW hint
            val leg1Capture = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:com.android.bankabc",
                text = "您尾号为2211的农行储蓄卡信用卡还款支出${Money.format(cents)}元",
                receivedAt = baseMs,
            )
            val leg1Bill = ParsedBill(cents, Direction.EXPENSE, "信用卡还款", "其他", baseMs, null, true, "ok")
            val prep1 = fixture.capture.prepareCandidate(leg1Capture, leg1Bill, "leg1:$baseMs:$cents", false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep1.candidate.accountId shouldBe debit.id
            prep1.candidate.reviewState shouldBe TransactionReviewState.REVIEW
            fixture.capture.commitCandidate(prep1.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

            // Leg 2: Credit card repayment inflow arrives within 5 min -> MUST atomically upgrade Leg 1 to TRANSFER!
            val t2 = baseMs + delayMs
            val leg2Capture = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:cmb.pb",
                text = "您尾号为8899的招行信用卡还款入账${Money.format(cents)}元",
                receivedAt = t2,
            )
            val leg2Bill = ParsedBill(cents, Direction.INCOME, "招行信用卡还款", "其他", t2, null, true, "ok")
            val prep2 = fixture.capture.prepareCandidate(leg2Capture, leg2Bill, "leg2:$t2:$cents", false)
                .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()

            prep2.mergedAsTransfer.shouldBeTrue()
            db.txRepo.getAll().size shouldBe 1
            val merged = db.txRepo.getAll().single()
            merged.type shouldBe TransactionKind.TRANSFER
            merged.accountId shouldBe debit.id
            merged.toAccountId shouldBe cc.id
            merged.categoryId.shouldBeNull()
            merged.reviewState shouldBe TransactionReviewState.POSTED

            // Exact accounting conservation: debit asset drops by cents, credit card liability drops by cents!
            db.accountRepo.getById(debit.id)!!.balanceCents shouldBe (debitInit - cents)
            db.accountRepo.getById(cc.id)!!.balanceCents shouldBe (ccInit - cents)
        }
    }

    @Test
    fun `BUG-017 unrelated retail expense plus credit refund never merge and refund-linked expense is excluded safely`() =
        runBugProperty(
            bugId = "BUG-017",
            testName = "transfer_evidence_tightening_and_refund_linked_exclusion",
        ) { config ->
            val baseMs = Instant.parse("2026-12-25T10:00:00Z").toEpochMilli()
            checkAll(config, SyntheticArbs.realisticBillCents(), SyntheticArbs.syntheticBranchStore()) { cents, store ->
                // 1. Debit retail purchase + Credit card refund within 5 min -> MUST NOT merge as repayment!
                val debitRetailLeg = RecentTransferLeg(
                    txId = 501L,
                    direction = Direction.EXPENSE,
                    amountCents = cents,
                    accountId = 1L,
                    isLiabilityAccount = false,
                    occurredAtMs = baseMs,
                    merchant = store,
                    note = "",
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                )
                val ccRefundLeg = IncomingTransferLeg(
                    direction = Direction.INCOME,
                    amountCents = cents,
                    accountId = 2L,
                    isLiabilityAccount = true,
                    occurredAtMs = baseMs + 60_000L,
                    merchant = "招商银行信用卡入账",
                    rawText = "您尾号8899招行信用卡退款到账${Money.format(cents)}元",
                    origin = "bank_notify:cmb.pb",
                )
                InternalTransferMatcher.evaluate(ccRefundLeg, listOf(debitRetailLeg)) shouldBe TransferMatchDecision.None

                // 2. Debit retail purchase + generic credit card inflow without repayment cue -> MUST NOT merge!
                val ccGenericInflow = IncomingTransferLeg(
                    direction = Direction.INCOME,
                    amountCents = cents,
                    accountId = 2L,
                    isLiabilityAccount = true,
                    occurredAtMs = baseMs + 60_000L,
                    merchant = "招商银行信用卡入账",
                    rawText = "您尾号8899招行信用卡入账${Money.format(cents)}元",
                    origin = "bank_notify:cmb.pb",
                )
                InternalTransferMatcher.evaluate(ccGenericInflow, listOf(debitRetailLeg)) shouldBe TransferMatchDecision.None

                // 3. Generic debit spend without transfer cue + generic credit inflow without transfer cue -> MUST NOT merge!
                val debitGenericSpend = debitRetailLeg.copy(merchant = "微信支出")
                InternalTransferMatcher.evaluate(ccGenericInflow, listOf(debitGenericSpend)) shouldBe TransferMatchDecision.None

                // 4. Real cross-bank transfer outflow + credit card inflow (explicit transfer cue) -> DOES merge!
                val debitCrossBankOut = debitRetailLeg.copy(
                    merchant = "农业银行储蓄卡转出",
                    note = "",
                    origin = "bank_notify:com.android.bankabc",
                )
                InternalTransferMatcher.evaluate(ccGenericInflow, listOf(debitCrossBankOut))
                    .shouldBeInstanceOf<TransferMatchDecision.MergeIntoTransfer>()

                // 5. End-to-end: an expense that ALREADY has a linked refund is excluded from transfer merge
                //    and does NOT throw DomainValidationException during ingest!
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                db.seedBasicLedgerAndCategories()
                val ledger = db.ledgerRepo.getDefault()!!
                val debit = db.seedAccount("a_abc_debit", "农行储蓄卡 2211", AccountType.ASSET, 1_000_000L)
                val cc = db.seedAccount("a_cmb_cc", "招行信用卡 8899", AccountType.LIABILITY, 500_000L)
                val expCat = db.categoryRepo.getFallbackCategory(Direction.EXPENSE)

                val origExp = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = ledger.id,
                        type = TransactionKind.EXPENSE,
                        amountCents = cents,
                        categoryId = expCat?.id,
                        accountId = debit.id,
                        merchant = "信用卡还款",
                        note = "信用卡还款",
                        occurredAtMs = baseMs,
                        origin = "bank_notify:com.android.bankabc",
                    ),
                )
                // Attach a linked refund to origExp so converting origExp to TRANSFER would be illegal
                val refundPart = (cents / 2L).coerceAtLeast(1L)
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = ledger.id,
                        type = TransactionKind.REFUND,
                        amountCents = refundPart,
                        categoryId = expCat?.id,
                        accountId = debit.id,
                        refundOfId = origExp.id,
                        merchant = "部分退回",
                        occurredAtMs = baseMs + 10_000L,
                    ),
                )

                val repaymentInflow = Capture(
                    source = Source.NOTIFICATION,
                    origin = "bank_notify:cmb.pb",
                    text = "您尾号为8899的招行信用卡还款入账${Money.format(cents)}元",
                    receivedAt = baseMs + 30_000L,
                )
                val repaymentBill = ParsedBill(cents, Direction.INCOME, "招行信用卡还款", "其他", baseMs + 30_000L, null, true, "ok")
                val prep = fixture.capture.prepareCandidate(repaymentInflow, repaymentBill, "repay-with-refund:$cents", false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val committed = fixture.capture.commitCandidate(prep.candidate, null)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                committed.summary.type shouldBe TransactionKind.INCOME
                // Original expense with linked refund MUST remain EXPENSE (never corrupted or crashing)
                db.txRepo.getById(origExp.id)!!.type shouldBe TransactionKind.EXPENSE
            }
        }

    @Test
    fun `P1-3 internal transfer merge preserves second-leg identities across prepareCandidate and commitCandidate`() =
        runBugProperty(
            bugId = "P1-3",
            testName = "internal_transfer_merge_preserves_second_leg_identities",
        ) { config ->
            val baseMs = Instant.parse("2026-12-25T10:00:00Z").toEpochMilli()
            checkAll(
                config,
                SyntheticArbs.realisticBillCents().withEdgecases(10_000L, 50_000L),
                SyntheticArbs.syntheticTxId(),
                SyntheticArbs.syntheticTxId(),
                Arb.boolean(),
            ) { cents, leg1TxId, rawLeg2TxId, mergeInPhase2 ->
                val leg2TxId = if (rawLeg2TxId == leg1TxId) "${rawLeg2TxId}B" else rawLeg2TxId
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                db.seedBasicLedgerAndCategories()
                val debitInit = 1_000_000L
                val wechatInit = 200_000L
                val debit = db.seedAccount("a_abc_debit", "农行储蓄卡 2211", AccountType.ASSET, debitInit)
                val wechatAcc = db.seedAccount("a_wechat", "微信零钱", AccountType.ASSET, wechatInit)
                db.channelDefaultRepo.setChannelDefault("wechat", wechatAcc.id)

                val leg1Cap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.ABC_BANK}",
                    text = "转账成功\n农行储蓄卡(2211)\n零钱充值\n¥${Money.format(cents)}\n交易单号：$leg1TxId",
                    receivedAt = baseMs,
                )
                val leg1Bill = ParsedBill(cents, Direction.EXPENSE, "零钱充值", "其他", baseMs, leg1TxId, true, "ok", true)

                val leg2Cap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                    text = "已存入零钱\n零钱充值\n¥${Money.format(cents)}\n微信支付单号：$leg2TxId",
                    receivedAt = baseMs + 20_000L,
                )
                val leg2Bill = ParsedBill(cents, Direction.INCOME, "零钱充值", "其他", baseMs + 20_000L, leg2TxId, true, "ok", true)

                val mergedTxId = if (!mergeInPhase2) {
                    // Phase 1 merge: commit Leg 1 first, then prepare Leg 2.
                    val prep1 = fixture.capture.prepareCandidate(leg1Cap, leg1Bill, "p13-l1-$cents", false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(prep1.candidate, null)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val prep2 = fixture.capture.prepareCandidate(leg2Cap, leg2Bill, "p13-l2-$cents", false)
                        .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                    prep2.mergedAsTransfer.shouldBeTrue()
                    prep2.existing.transactionId
                } else {
                    // Phase 2 merge: prepare Leg 2 before Leg 1 commits, then commit Leg 1, then commit Leg 2.
                    val prep2 = fixture.capture.prepareCandidate(leg2Cap, leg2Bill, "p13-l2-$cents", false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val prep1 = fixture.capture.prepareCandidate(leg1Cap, leg1Bill, "p13-l1-$cents", false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(prep1.candidate, null)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val commit2 = fixture.capture.commitCandidate(prep2.candidate, null)
                        .shouldBeInstanceOf<CaptureIngestResult.DuplicateSkipped>()
                    commit2.mergedAsTransfer.shouldBeTrue()
                    commit2.existing.transactionId
                }

                // Merged transfer MUST carry BOTH leg 1 and leg 2 scoped identities.
                val storedIds = db.identityRepo.getByTransactionId(mergedTxId)
                storedIds.any { it.scope == "wechat" && it.value == leg2TxId }.shouldBeTrue()

                // Replaying Leg 2 later with a brand-new eventKey MUST be suppressed by scoped identity!
                val replay2 = fixture.capture.prepareCandidate(
                    capture = leg2Cap.copy(receivedAt = baseMs + 600_000L),
                    bill = leg2Bill.copy(occurredAt = baseMs + 600_000L),
                    eventKey = "p13-l2-replay-$cents",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                replay2.existing.transactionId shouldBe mergedTxId
                db.txRepo.getAll().size shouldBe 1
                db.accountRepo.getById(debit.id)!!.balanceCents shouldBe (debitInit - cents)
                db.accountRepo.getById(wechatAcc.id)!!.balanceCents shouldBe (wechatInit + cents)
            }
        }
}
