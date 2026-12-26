/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * End-to-end domain tests for Phase 2 safe discount reconciliation (Q6 稳健防串单版):
 * - Forward 30s reconcile + merchant-conflict guard + explicit 余额/零钱 OCR method guard.
 * - Bank-first -> OCR-second exact-amount discount & merchant enrichment.
 * - Bank-first -> larger OCR-second MUST NOT merge (prevents rapid back-to-back false merges!).
 * - Exact-gross stacked two-app dedup (both arrival orders) + zero unparsed-discount guessing.
 * - Transfer & refund zero-discount invariants.
 */
class DiscountReconciliationPipelinePropertyTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun `PHASE2-RECON-01 merchant conflict and explicit wallet balance OCR rows block forward bank discount merge`() =
        runBugProperty(
            bugId = "PHASE2-RECON-01",
            testName = "forward_reconcile_merchant_conflict_and_explicit_balance_guards",
            iterations = 40,
        ) { config ->
            checkAll(config, Arb.long(1_000L..20_000L), Arb.long(10L..300L)) { origCents, discountCents ->
                val actualCents = origCents - discountCents
                val baseMs = Instant.parse("2026-12-26T04:26:37Z").toEpochMilli()

                // 1. Conflicting concrete merchants ("星巴克" vs "中国移动") MUST stay 2 separate bills!
                run {
                    val clock = TestClockPort(baseMs)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val alipayAcc = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, 50_000L)
                    val abcCc = db.seedAccount("a_cc_1375", "农行1375", AccountType.LIABILITY, 0L)
                    db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)

                    val screenPrep = fixture.capture.prepareCandidate(
                        capture = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n星巴克\n¥${Money.format(origCents)}", baseMs),
                        bill = ParsedBill(origCents, Direction.EXPENSE, "星巴克", "餐饮美食", baseMs, null, true, "ok", false),
                        eventKey = "conflict:$baseMs",
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(screenPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val bankMs = baseMs + 5_000L
                    val bankPush = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为1375的农行信用卡于12月26日12:26在商户：中国移动 消费${Money.format(actualCents)}元",
                        postedAtMs = bankMs,
                        zoneId = zone,
                    ).parsed!!
                    val bankPrep = fixture.capture.prepareCandidate(
                        capture = bankPush.toCapture(bankMs),
                        bill = bankPush.toParsedBill(),
                        eventKey = bankPush.eventIdentity,
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(bankPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    db.txRepo.getAll().size shouldBe 2
                    db.accountRepo.getById(alipayAcc.id)!!.balanceCents shouldBe (50_000L - origCents)
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe actualCents
                }

                // 2. Explicit OCR payment-method row "支付方式：余额" blocks unrelated bank push!
                run {
                    val clock = TestClockPort(baseMs)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val alipayAcc = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, 50_000L)
                    val abcCc = db.seedAccount("a_cc_1375", "农行1375", AccountType.LIABILITY, 0L)
                    db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)

                    val screenPrep = fixture.capture.prepareCandidate(
                        capture = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n支付方式：余额\n¥${Money.format(origCents)}", baseMs),
                        bill = ParsedBill(origCents, Direction.EXPENSE, "便利店", "日用百货", baseMs, null, true, "ok", false),
                        eventKey = "balance_method:$baseMs",
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(screenPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val bankMs = baseMs + 5_000L
                    val bankPush = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为1375的农行信用卡于12月26日12:26消费${Money.format(actualCents)}元",
                        postedAtMs = bankMs,
                        zoneId = zone,
                    ).parsed!!
                    val bankPrep = fixture.capture.prepareCandidate(
                        capture = bankPush.toCapture(bankMs),
                        bill = bankPush.toParsedBill(),
                        eventKey = bankPush.eventIdentity,
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(bankPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    db.txRepo.getAll().size shouldBe 2
                    db.accountRepo.getById(alipayAcc.id)!!.balanceCents shouldBe (50_000L - origCents)
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe actualCents
                }
            }
        }

    @Test
    fun `PHASE2-RECON-02 bank-first exact OCR enriches merchant and discount while larger OCR strictly stays separate`() =
        runBugProperty(
            bugId = "PHASE2-RECON-02",
            testName = "bank_first_exact_enrich_vs_no_reverse_larger_ocr_guess",
            iterations = 40,
        ) { config ->
            checkAll(config, Arb.long(1_000L..20_000L), Arb.long(10L..400L)) { actualCents, discountCents ->
                val baseMs = Instant.parse("2026-12-26T04:26:37Z").toEpochMilli()

                // (c1) Bank arrives first with actualCents; OCR arrives second with EXACT actualCents + discountCents.
                run {
                    val clock = TestClockPort(baseMs)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val abcCc = db.seedAccount("a_cc_1375", "农行1375", AccountType.LIABILITY, 0L)

                    val bankPush = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为1375的农行信用卡于12月26日12:26消费${Money.format(actualCents)}元",
                        postedAtMs = baseMs,
                        zoneId = zone,
                    ).parsed!!
                    val bankPrep = fixture.capture.prepareCandidate(
                        bankPush.toCapture(baseMs), bankPush.toParsedBill(), bankPush.eventIdentity, false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(bankPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val ocrMs = baseMs + 4_000L
                    val ocrPrep = fixture.capture.prepareCandidate(
                        capture = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n瑞幸咖啡\n¥${Money.format(actualCents)}\n碰一下立减 ¥${Money.format(discountCents)}", ocrMs),
                        bill = ParsedBill(actualCents, Direction.EXPENSE, "瑞幸咖啡", "餐饮美食", ocrMs, null, true, "ok", false, discountCents = discountCents),
                        eventKey = "c1:$ocrMs",
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                    ocrPrep.enrichedMerchant shouldBe "瑞幸咖啡"
                    ocrPrep.enrichedDiscountCents shouldBe discountCents

                    db.txRepo.getAll().size shouldBe 1
                    val tx = db.txRepo.getAll().single()
                    tx.amountCents shouldBe actualCents
                    tx.discountCents shouldBe discountCents
                    tx.merchant shouldBe "瑞幸咖啡"
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe actualCents
                }

                // Q6 strict guard: Bank arrives first (actualCents); larger OCR (actualCents + discountCents) MUST NOT merge!
                run {
                    val clock = TestClockPort(baseMs)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val alipayAcc = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, 50_000L)
                    val abcCc = db.seedAccount("a_cc_1375", "农行1375", AccountType.LIABILITY, 0L)
                    db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)

                    val bankPush = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为1375的农行信用卡于12月26日12:26消费${Money.format(actualCents)}元",
                        postedAtMs = baseMs,
                        zoneId = zone,
                    ).parsed!!
                    val bankPrep = fixture.capture.prepareCandidate(
                        bankPush.toCapture(baseMs), bankPush.toParsedBill(), bankPush.eventIdentity, false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(bankPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val ocrMs = baseMs + 4_000L
                    val largerOcr = actualCents + discountCents
                    val ocrPrep = fixture.capture.prepareCandidate(
                        capture = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n瑞幸咖啡\n¥${Money.format(largerOcr)}", ocrMs),
                        bill = ParsedBill(largerOcr, Direction.EXPENSE, "瑞幸咖啡", "餐饮美食", ocrMs, null, true, "ok", false),
                        eventKey = "c2_blocked:$ocrMs",
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(ocrPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    db.txRepo.getAll().size shouldBe 2
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe actualCents
                    db.accountRepo.getById(alipayAcc.id)!!.balanceCents shouldBe (50_000L - largerOcr)
                }
            }
        }

    @Test
    fun `PHASE2-RECON-03 cross-app stacked merge requires exact gross arithmetic in both orders and never guesses without wallet discount`() =
        runBugProperty(
            bugId = "PHASE2-RECON-03",
            testName = "cross_app_exact_gross_stacking_both_orders_and_no_unparsed_guess",
            iterations = 40,
        ) { config ->
            checkAll(
                config,
                Arb.long(1_000L..15_000L),
                Arb.long(50L..300L),
                Arb.long(100L..800L),
                Arb.boolean(),
            ) { walletActual, walletDiscount, merchantDiscount, walletFirst ->
                val merchantActual = walletActual + walletDiscount
                val baseMs = Instant.parse("2026-12-26T04:26:37Z").toEpochMilli()

                // 1. Exact gross proof (walletActual + walletDiscount == merchantActual) merges cleanly in BOTH orders!
                run {
                    val clock = TestClockPort(baseMs)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val alipayAcc = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, 100_000L)
                    db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)

                    val walletCapture = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n美团平台商户\n¥${Money.format(walletActual)}\n立减 ¥${Money.format(walletDiscount)}", baseMs)
                    val walletBill = ParsedBill(walletActual, Direction.EXPENSE, "美团平台商户", "餐饮美食", baseMs, null, true, "ok", false, discountCents = walletDiscount)
                    val merchantCapture = Capture(Source.OCR, "payment_auto:${PaymentApps.MEITUAN_WAIMAI}", "商家已接单\n老王牛肉面(软件园店)\n美团神券 -¥${Money.format(merchantDiscount)}\n实付 ¥${Money.format(merchantActual)}", baseMs + 5_000L)
                    val merchantBill = ParsedBill(merchantActual, Direction.EXPENSE, "老王牛肉面(软件园店)", "餐饮美食", baseMs + 5_000L, null, true, "ok", false, discountCents = merchantDiscount)

                    if (walletFirst) {
                        val p1 = fixture.capture.prepareCandidate(walletCapture, walletBill, "w:$baseMs", false)
                            .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                        fixture.capture.commitCandidate(p1.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                        val p2 = fixture.capture.prepareCandidate(merchantCapture, merchantBill, "m:$baseMs", false)
                            .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                        p2.enrichedMerchant shouldBe "老王牛肉面(软件园店)"
                        p2.enrichedDiscountCents shouldBe (walletDiscount + merchantDiscount)
                    } else {
                        val p1 = fixture.capture.prepareCandidate(merchantCapture, merchantBill, "m:$baseMs", false)
                            .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                        fixture.capture.commitCandidate(p1.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                        val p2 = fixture.capture.prepareCandidate(walletCapture, walletBill, "w:$baseMs", false)
                            .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                        p2.correctedAmountCents shouldBe walletActual
                    }

                    db.txRepo.getAll().size shouldBe 1
                    val tx = db.txRepo.getAll().single()
                    tx.amountCents shouldBe walletActual
                    tx.discountCents shouldBe (walletDiscount + merchantDiscount)
                    tx.originalAmountCents shouldBe (merchantActual + merchantDiscount)
                    tx.merchant shouldBe "老王牛肉面(软件园店)"
                    db.accountRepo.getById(alipayAcc.id)!!.balanceCents shouldBe (100_000L - walletActual)
                }

                // 2. Q6 strict guard: Wallet has discountCents == 0 (unparsed) -> MUST NOT guess-merge with larger merchant bill!
                run {
                    val clock = TestClockPort(baseMs)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val alipayAcc = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, 100_000L)
                    db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)

                    val walletPrep = fixture.capture.prepareCandidate(
                        Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n美团平台商户\n¥${Money.format(walletActual)}", baseMs),
                        ParsedBill(walletActual, Direction.EXPENSE, "美团平台商户", "餐饮美食", baseMs, null, true, "ok", false, discountCents = 0L),
                        "w_nodisc:$baseMs",
                        false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(walletPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val merchantPrep = fixture.capture.prepareCandidate(
                        Capture(Source.OCR, "payment_auto:${PaymentApps.MEITUAN_WAIMAI}", "商家已接单\n老王牛肉面(软件园店)\n实付 ¥${Money.format(merchantActual)}", baseMs + 5_000L),
                        ParsedBill(merchantActual, Direction.EXPENSE, "老王牛肉面(软件园店)", "餐饮美食", baseMs + 5_000L, null, true, "ok", false, discountCents = merchantDiscount),
                        "m_nodisc:$baseMs",
                        false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(merchantPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    db.txRepo.getAll().size shouldBe 2
                }
            }
        }

    @Test
    fun `PHASE2-RECON-04 discounted expense never merges into transfer and bank stack updates existing discount cleanly`() =
        runBugProperty(
            bugId = "PHASE2-RECON-04",
            testName = "discounted_expense_transfer_guard_and_bank_stack",
            iterations = 30,
        ) { config ->
            checkAll(config, Arb.long(2_000L..20_000L), Arb.long(100L..500L), Arb.long(10L..200L)) { bankActual, merchantDisc, bankDisc ->
                val baseMs = Instant.parse("2026-12-26T04:26:37Z").toEpochMilli()
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                db.seedBasicLedgerAndCategories()
                val alipayAcc = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, 100_000L)
                val abcCc = db.seedAccount("a_cc_1375", "农行1375", AccountType.LIABILITY, 0L)
                db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)

                // Screen booked with platform coupon (amount = bankActual + bankDisc, discount = merchantDisc).
                val screenAmount = bankActual + bankDisc
                val screenPrep = fixture.capture.prepareCandidate(
                    Capture(Source.OCR, "payment_auto:${PaymentApps.MEITUAN_WAIMAI}", "商家已接单\n老王牛肉面(软件园店)\n美团神券 -¥${Money.format(merchantDisc)}\n实付 ¥${Money.format(screenAmount)}", baseMs),
                    ParsedBill(screenAmount, Direction.EXPENSE, "老王牛肉面(软件园店)", "餐饮美食", baseMs, null, true, "ok", false, discountCents = merchantDisc),
                    "stack_screen:$baseMs",
                    false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                fixture.capture.commitCandidate(screenPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                // Bank push arrives 6s later with lower bankActual & explicit bank discount -> stacks discount = merchantDisc + bankDisc!
                val bankMs = baseMs + 6_000L
                val bankPush = BankNotificationParser.parse(
                    packageName = "com.android.bankabc",
                    title = "中国农业银行",
                    body = "您尾号为1375的农行信用卡于12月26日12:26消费${Money.format(bankActual)}元（农行立减${Money.format(bankDisc)}元）",
                    postedAtMs = bankMs,
                    zoneId = zone,
                ).parsed!!
                val bankPrep = fixture.capture.prepareCandidate(
                    bankPush.toCapture(bankMs), bankPush.toParsedBill(), bankPush.eventIdentity, false,
                ).shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                bankPrep.correctedAmountCents shouldBe bankActual
                bankPrep.upgradedAccountName shouldBe "农行1375"

                val tx = db.txRepo.getAll().single()
                tx.type shouldBe TransactionKind.EXPENSE
                tx.amountCents shouldBe bankActual
                tx.discountCents shouldBe (merchantDisc + bankDisc)
                tx.originalAmountCents shouldBe (screenAmount + merchantDisc)
                tx.note.contains(CrossAppDedupCoordinator.DISCOUNT_RECONCILE_WINDOW_MS.toString()).shouldBeFalse()
                db.accountRepo.getById(alipayAcc.id)!!.balanceCents shouldBe 100_000L
                db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe bankActual

                // Opposite-direction credit inflow on a different account MUST NOT merge discounted expense into TRANSFER!
                val inflowMs = baseMs + 20_000L
                val inflowPrep = fixture.capture.prepareCandidate(
                    Capture(Source.NOTIFICATION, "bank_notify:com.icbc", "中国工商银行\n尾号8812储蓄卡转入${Money.format(bankActual)}元", inflowMs),
                    ParsedBill(bankActual, Direction.INCOME, "工商银行入账", "其他", inflowMs, null, true, "ok", true),
                    "inflow:$inflowMs",
                    false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                fixture.capture.commitCandidate(inflowPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                db.txRepo.getById(tx.id)!!.type shouldBe TransactionKind.EXPENSE
                db.txRepo.getById(tx.id)!!.discountCents shouldBe (merchantDisc + bankDisc)
            }
        }
}
