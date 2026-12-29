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
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.usecase.AccountChannelResolver
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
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

/**
 * `BUG-ROOT-12` + `BUG-CORE-20` use-case-level property tests for `CapturePipelineUseCase` &
 * `AccountChannelResolver`:
 * - Bare `"农行"` / `"农业银行"` in merchant or memo NEVER hijacks WeChat/Alipay channel routing.
 * - Explicit ABC card or payment-method context routes to `"abc"` iff `hasAbcDefault`.
 * - Two-phase `prepare -> dismiss` writes ZERO transactions and remembers the event key.
 * - `prepare -> commit -> undo` restores exact pre-capture account balance.
 * - Meituan/Waimai/Dianping post-cashier detection within 120s of a WeChat/Alipay payment suppresses
 *   duplicate creation and enriches a generic external merchant name (while keeping exact balance).
 */
class CapturePipelineAndCrossAppPropertyTest {

    @Test
    fun `BUG-ROOT-12 bare 农行 in merchant or memo never hijacks WeChat or Alipay channel routing`() = runBugProperty(
        bugId = "BUG-ROOT-12",
        testName = "bare_abc_never_hijacks_wechat_alipay",
    ) { config ->
        val bareAbcTexts = Arb.element(
            "付款给 农行食堂\n支付成功\n¥18.50\n支付方式：零钱",
            "商户：农业银行大厦咖啡馆\n付款成功\n¥24.00\n付款方式：余额宝",
            "备注：去农行门口取快递\n交易成功\n¥12.00\n零钱通",
            "收款方：农行旁便利店\n¥9.90\n支付方式：微信零钱",
            "中国农业银行分行附近早餐店\n¥8.00",
        )
        val walletOriginArb = Arb.element(
            PaymentApps.WECHAT to "wechat",
            PaymentApps.ALIPAY to "alipay",
        )
        checkAll(config, walletOriginArb, bareAbcTexts, Arb.boolean()) { (pkg, expectedChannel), rawText, hasAbcDefault ->
            val db = FakeDomainDatabase()
            val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 100_000L)
            val ali = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 100_000L)
            val abc = db.seedAccount("a_abc", "农行卡", AccountType.ASSET, 100_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", wx.id)
            db.channelDefaultRepo.setChannelDefault("alipay", ali.id)
            if (hasAbcDefault) {
                db.channelDefaultRepo.setChannelDefault("abc", abc.id)
            }

            val resolved = AccountChannelResolver.resolve(
                origin = "payment_auto:$pkg",
                rawText = rawText,
                channelDefaultRepo = db.channelDefaultRepo,
                accountRepo = db.accountRepo,
            )
            resolved.channel shouldBe expectedChannel
            resolved.account?.id shouldBe (if (expectedChannel == "wechat") wx.id else ali.id)
        }
    }

    @Test
    fun `BUG-ROOT-12 explicit ABC card or payment-method context routes to abc iff hasAbcDefault`() = runBugProperty(
        bugId = "BUG-ROOT-12",
        testName = "explicit_abc_context_routes_iff_configured",
    ) { config ->
        val explicitAbcTexts = Arb.element(
            "支付成功\n¥35.00\n支付方式：农业银行储蓄卡(0001)",
            "付款成功\n¥88.00\n付款方式：农行信用卡(1234)",
            "交易成功\n¥42.50\n扣款方式：中国农业银行借记卡",
            "支付成功\n¥19.90\n支付方式：微信支付 农业银行",
            "付款成功\n¥60.00\n付款方式：\n农行",
        )
        val walletOriginArb = Arb.element(
            PaymentApps.WECHAT to "wechat",
            PaymentApps.ALIPAY to "alipay",
        )
        checkAll(config, walletOriginArb, explicitAbcTexts, Arb.boolean()) { (pkg, fallbackChannel), rawText, hasAbcDefault ->
            val db = FakeDomainDatabase()
            val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 100_000L)
            val ali = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 100_000L)
            val abc = db.seedAccount("a_abc", "农行卡", AccountType.ASSET, 100_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", wx.id)
            db.channelDefaultRepo.setChannelDefault("alipay", ali.id)
            if (hasAbcDefault) {
                db.channelDefaultRepo.setChannelDefault("abc", abc.id)
            }

            val resolved = AccountChannelResolver.resolve(
                origin = "payment_auto:$pkg",
                rawText = rawText,
                channelDefaultRepo = db.channelDefaultRepo,
                accountRepo = db.accountRepo,
            )
            if (hasAbcDefault) {
                resolved.channel shouldBe "abc"
                resolved.account?.id shouldBe abc.id
            } else {
                resolved.channel shouldBe fallbackChannel
                resolved.account?.id shouldBe (if (fallbackChannel == "wechat") wx.id else ali.id)
            }
        }
    }

    @Test
    fun `BUG-ROOT-12 two-phase prepare-dismiss writes zero transactions and prepare-commit-undo restores exact balance`() = runBugProperty(
        bugId = "BUG-ROOT-12",
        testName = "two_phase_prepare_dismiss_and_commit_undo",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticNumericTxId(),
            Arb.boolean(),
            Arb.boolean(),
        ) { ts, amount, merchant, txId, dismiss, overrideMerchant ->
            val clock = TestClockPort(ts)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val initBalance = 500_000L
            val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, initBalance)
            db.channelDefaultRepo.setChannelDefault("wechat", wx.id)

            val eventKey = "evt-$ts-$txId"
            val capture = Capture(
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.WECHAT}",
                text = "支付成功\n$merchant\n¥${com.evenau25.qingjian.core.Money.format(amount)}\n交易单号：$txId",
                receivedAt = ts,
            )
            val bill = ParsedBill(
                amountCents = amount,
                direction = Direction.EXPENSE,
                merchant = merchant,
                category = "餐饮美食",
                occurredAt = ts,
                transactionId = txId,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )

            val prep = fixture.capture.prepareCandidate(capture, bill, eventKey, requireReview = false)
            val ready = prep.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            // Phase 1 MUST NOT write any transaction or alter any account balance!
            db.txRepo.getAll() shouldBe emptyList()
            db.accountRepo.getById(wx.id)!!.balanceCents shouldBe initBalance

            if (dismiss) {
                fixture.capture.dismissCandidate(eventKey, ts)
                db.txRepo.getAll() shouldBe emptyList()
                db.accountRepo.getById(wx.id)!!.balanceCents shouldBe initBalance
                fixture.capture.hasCaptureEvent(eventKey).shouldBeTrue()
                // Re-preparing dismissed event returns Ignored immediately.
                fixture.capture.prepareCandidate(capture, bill, eventKey, requireReview = false) shouldBe CapturePrepOutcome.Ignored
            } else {
                val overrides = if (overrideMerchant) {
                    CaptureUserOverrides(merchant = "${merchant}改", note = "手改备注", confirmPosted = true)
                } else null
                val result = fixture.capture.commitCandidate(ready.candidate, overrides)
                val saved = result.shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved.isRefundDelta.shouldBeFalse()
                saved.summary.amountCents shouldBe amount
                db.txRepo.getAll().size shouldBe 1
                db.accountRepo.getById(wx.id)!!.balanceCents shouldBe (initBalance - amount)
                if (overrideMerchant) {
                    saved.summary.merchant shouldBe "${merchant}改"
                }

                // Wrong UID undo must do nothing.
                fixture.capture.undoTransaction(saved.summary.transactionId, "wrong-uid").shouldBeFalse()
                db.txRepo.getAll().size shouldBe 1

                // Matching UID undo deletes transaction and restores exact balance.
                fixture.capture.undoTransaction(saved.summary.transactionId, saved.summary.uid).shouldBeTrue()
                db.txRepo.getAll() shouldBe emptyList()
                db.accountRepo.getById(wx.id)!!.balanceCents shouldBe initBalance
            }
        }
    }

    @Test
    fun `BUG-CORE-20 Meituan Waimai Dianping post-cashier within 120s suppresses duplicate and enriches generic merchant`() = runBugProperty(
        bugId = "BUG-CORE-20",
        testName = "cross_app_dedup_within_120s_and_enrichment",
    ) { config ->
        val walletArb = Arb.element(PaymentApps.WECHAT, PaymentApps.ALIPAY)
        val merchantAppArb = Arb.element(PaymentApps.MEITUAN, PaymentApps.MEITUAN_WAIMAI, PaymentApps.DIANPING)
        val genericMerchantArb = Arb.element("美团平台商户", "北京三快在线科技有限公司", "美团商户", "美团外卖", "大众点评", "上海汉涛信息咨询有限公司")
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            walletArb,
            merchantAppArb,
            genericMerchantArb,
            SyntheticArbs.syntheticBranchStore(),
            Arb.long(-120_000L..120_000L),
            Arb.boolean(),
        ) { baseTs, amount, walletPkg, merchantPkg, genericName, specificStore, deltaMs, existingWasGeneric ->
            val clock = TestClockPort(baseTs)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val initBalance = 500_000L
            val walletAcc = db.seedAccount("a_wallet", "钱包", AccountType.ASSET, initBalance)
            db.channelDefaultRepo.setChannelDefault("wechat", walletAcc.id)
            db.channelDefaultRepo.setChannelDefault("alipay", walletAcc.id)

            // 1. Book confirmed external wallet payment (WeChat or Alipay).
            val initialMerchant = if (existingWasGeneric) genericName else "已有具体门店88号"
            val walletCap = Capture(
                source = Source.OCR,
                origin = "payment_auto:$walletPkg",
                text = "支付成功\n$initialMerchant\n¥${com.evenau25.qingjian.core.Money.format(amount)}",
                receivedAt = baseTs,
            )
            val walletBill = ParsedBill(
                amountCents = amount,
                direction = Direction.EXPENSE,
                merchant = initialMerchant,
                category = "餐饮美食",
                occurredAt = baseTs,
                transactionId = "W${baseTs}_${amount}",
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            val walletReady = fixture.capture.prepareCandidate(walletCap, walletBill, "evt-w-$baseTs", false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val walletSaved = fixture.capture.commitCandidate(walletReady.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()

            // 2. Post-cashier detection returns inside Meituan/Waimai/Dianping within ±120_000ms (external wallet, NOT 美团月付).
            val returnTs = (baseTs + deltaMs).coerceAtLeast(1L)
            val returnCap = Capture(
                source = Source.OCR,
                origin = "payment_auto:$merchantPkg",
                text = "等待商家接单\n$specificStore\n实付 ¥${com.evenau25.qingjian.core.Money.format(amount)}",
                receivedAt = maxOf(baseTs, returnTs),
            )
            val returnBill = ParsedBill(
                amountCents = amount,
                direction = Direction.EXPENSE,
                merchant = specificStore,
                category = "餐饮美食",
                occurredAt = returnTs,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )

            val prep2 = fixture.capture.prepareCandidate(returnCap, returnBill, "evt-m-$baseTs", false)
            val dup = prep2.shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
            dup.existing.transactionId shouldBe walletSaved.summary.transactionId

            // Strictly NO second transaction created and account balance unchanged!
            db.txRepo.getAll().size shouldBe 1
            db.accountRepo.getById(walletAcc.id)!!.balanceCents shouldBe (initBalance - amount)

            // Generic merchant is enriched; already-specific merchant is preserved.
            val stored = db.txRepo.getById(walletSaved.summary.transactionId)!!
            if (existingWasGeneric) {
                dup.enrichedMerchant shouldBe java.text.Normalizer.normalize(specificStore, java.text.Normalizer.Form.NFKC).trim()
                stored.merchant shouldBe dup.enrichedMerchant
            } else {
                dup.enrichedMerchant.shouldBeNull()
                stored.merchant shouldBe initialMerchant
            }
        }
    }

    @Test
    fun `BUG-CORE-20 Meituan internal wallet payment or detection outside 120s is NOT suppressed as duplicate`() = runBugProperty(
        bugId = "BUG-CORE-20",
        testName = "cross_app_dedup_outside_window_or_internal_wallet_allowed",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticBranchStore(),
            Arb.boolean(),
        ) { baseTs, amount, store, isInternalWallet ->
            val clock = TestClockPort(baseTs)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val walletAcc = db.seedAccount("a_wallet", "微信零钱", AccountType.ASSET, 500_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", walletAcc.id)

            val walletCap = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "支付成功\n美团平台商户", baseTs)
            val walletBill = ParsedBill(amount, Direction.EXPENSE, "美团平台商户", "餐饮美食", baseTs, "W$baseTs", true, "ok", true)
            val ready1 = fixture.capture.prepareCandidate(walletCap, walletBill, "evt1-$baseTs", false).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            fixture.capture.commitCandidate(ready1.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()

            val secondTs = if (isInternalWallet) baseTs + 5_000L else baseTs + 125_000L
            val text = if (isInternalWallet) "支付成功\n$store\n支付方式：美团月付" else "等待商家接单\n$store\n实付 ¥${com.evenau25.qingjian.core.Money.format(amount)}"
            val cap2 = Capture(Source.OCR, "payment_auto:${PaymentApps.MEITUAN_WAIMAI}", text, secondTs)
            val bill2 = ParsedBill(amount, Direction.EXPENSE, store, "餐饮美食", secondTs, null, true, "ok", true)

            val prep2 = fixture.capture.prepareCandidate(cap2, bill2, "evt2-$baseTs", false)
            prep2.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
        }
    }

    @Test
    fun `BUG-003 exact dedup matches legacy app-scoped Taobao and Meituan identities as well as cross-source canonical labels`() = runBugProperty(
        bugId = "BUG-003",
        testName = "legacy_taobao_meituan_scope_dedup_compat",
    ) { config ->
        val platformArb = Arb.element(
            Triple("淘宝订单号", PaymentApps.TAOBAO, "taobao"),
            Triple("美团订单号", PaymentApps.MEITUAN, "meituan"),
        )
        checkAll(
            config,
            platformArb,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticTxId(),
        ) { (label, pkg, canonical), ts, amount, orderId ->
            val clock = TestClockPort(ts)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("a_main", "主账户", AccountType.ASSET, 500_000L)
            db.channelDefaultRepo.setChannelDefault("default", acc.id)

            // Seed a pre-existing transaction persisted with the historical "app:<pkg>" identity scope.
            val existing = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = amount,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    merchant = "历史商户",
                    occurredAtMs = ts - 3_600_000L,
                    origin = "payment_auto:$pkg",
                    externalTxId = orderId,
                    identities = listOf(TransactionIdentity("app:$pkg", orderId)),
                ),
            )

            // 1. New capture with canonical scope ("taobao"/"meituan") from native app MUST match legacy DB row.
            val nativeCap = Capture(
                source = Source.OCR,
                origin = "payment_auto:$pkg",
                text = "支付成功\n测试门店\n¥${com.evenau25.qingjian.core.Money.format(amount)}\n订单编号：$orderId",
                receivedAt = ts,
            )
            val nativeBill = ParsedBill(amount, Direction.EXPENSE, "测试门店", "餐饮美食", ts, orderId, true, "ok", true)
            val dupNative = fixture.capture.prepareCandidate(nativeCap, nativeBill, "evt-native-$ts", false)
                .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
            dupNative.existing.transactionId shouldBe existing.id

            // 2. New capture from Alipay containing explicit "淘宝订单号/美团订单号" MUST ALSO match legacy DB row.
            val crossCap = Capture(
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.ALIPAY}",
                text = "支付成功\n测试门店\n¥${com.evenau25.qingjian.core.Money.format(amount)}\n$label：$orderId",
                receivedAt = ts + 1_000L,
            )
            val crossBill = ParsedBill(amount, Direction.EXPENSE, "测试门店", "餐饮美食", ts + 1_000L, null, true, "ok", true)
            val dupCross = fixture.capture.prepareCandidate(crossCap, crossBill, "evt-cross-$ts", false)
                .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
            dupCross.existing.transactionId shouldBe existing.id

            // 3. Verify fresh canonical write + cross-source lookup aligns end-to-end.
            val freshOrderId = "${orderId}N"
            val freshCap1 = Capture(
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.ALIPAY}",
                text = "支付成功\n新门店\n¥${com.evenau25.qingjian.core.Money.format(amount)}\n$label：$freshOrderId",
                receivedAt = ts + 10_000L,
            )
            val freshBill1 = ParsedBill(amount, Direction.EXPENSE, "新门店", "餐饮美食", ts + 10_000L, null, true, "ok", true)
            val ready = fixture.capture.prepareCandidate(freshCap1, freshBill1, "evt-f1-$ts", false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val saved = fixture.capture.commitCandidate(ready.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            db.identityRepo.getByTransactionId(saved.summary.transactionId) shouldBe listOf(TransactionIdentity(canonical, freshOrderId))

            val freshCap2 = Capture(
                source = Source.OCR,
                origin = "payment_auto:$pkg",
                text = "支付成功\n新门店\n¥${com.evenau25.qingjian.core.Money.format(amount)}\n订单编号：$freshOrderId",
                receivedAt = ts + 20_000L,
            )
            val freshBill2 = ParsedBill(amount, Direction.EXPENSE, "新门店", "餐饮美食", ts + 20_000L, freshOrderId, true, "ok", true)
            val dupFresh = fixture.capture.prepareCandidate(freshCap2, freshBill2, "evt-f2-$ts", false)
                .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
            dupFresh.existing.transactionId shouldBe saved.summary.transactionId
        }
    }

    @Test
    fun `BUG-014 unreliable refund lands in REVIEW and cumulative refunds recompute delta atomically on commit`() =
        runBugProperty(
            bugId = "BUG-014",
            testName = "unreliable_refund_review_and_cumulative_refund_recompute",
        ) { config ->
            checkAll(config, SyntheticArbs.wholeSecondEpochMs()) { ts ->
                val clock = TestClockPort(ts)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                db.seedBasicLedgerAndCategories()
                val ledger = db.ledgerRepo.getDefault()!!
                val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 500_000L)
                val expCat = db.categoryRepo.getFallbackCategory(Direction.EXPENSE)

                val origTxId = "42000012345678901234"
                val orig = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = ledger.id,
                        type = TransactionKind.EXPENSE,
                        amountCents = 10_000L,
                        categoryId = expCat?.id,
                        accountId = wx.id,
                        merchant = "测试商户",
                        occurredAtMs = ts,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        externalTxId = origTxId,
                        identities = listOf(TransactionIdentity("wechat", origTxId)),
                    ),
                )

                // 1. Unreliable OCR refund (bill.reliable == false, requireReview == false) MUST land in REVIEW
                val unreliableCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                    text = "已部分退款 30.00元\n交易单号：$origTxId",
                    receivedAt = ts + 5_000L,
                )
                val unreliableBill = ParsedBill(
                    amountCents = 7_000L,
                    direction = Direction.EXPENSE,
                    merchant = "测试商户",
                    category = "餐饮美食",
                    occurredAt = ts + 5_000L,
                    transactionId = origTxId,
                    reliable = false,
                    reason = "退款原付款时间不明确",
                    refund = RefundInfo(provider = "wechat", originalAmountCents = 10_000L, refundedCents = 3_000L, mode = "cumulative"),
                )
                val unreliableReady = fixture.capture.prepareCandidate(
                    unreliableCap, unreliableBill, "ref-unreliable-$ts", requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                unreliableReady.candidate.reviewState shouldBe TransactionReviewState.REVIEW

                // 2. Two concurrently prepared cumulative refunds (3000 & 3000, plus an escalating 5000):
                //    committing A (3000) -> committing B (3000) MUST skip (delta = 0 <= 0),
                //    committing C (5000) MUST recompute delta = 5000 - 3000 = 2000 (total == 5000, never 8000!)
                val cumBill30 = unreliableBill.copy(reliable = true, reason = "ok")
                val cumBill50 = cumBill30.copy(
                    amountCents = 5_000L,
                    refund = RefundInfo("wechat", 10_000L, 5_000L, mode = "cumulative"),
                )
                val candA = fixture.capture.prepareCandidate(unreliableCap, cumBill30, "ref-a-$ts", false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>().candidate
                val candB = fixture.capture.prepareCandidate(unreliableCap, cumBill30, "ref-b-$ts", false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>().candidate
                val candC = fixture.capture.prepareCandidate(unreliableCap, cumBill50, "ref-c-$ts", false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>().candidate

                val savedA = fixture.capture.commitCandidate(candA, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                savedA.summary.amountCents shouldBe 3_000L

                fixture.capture.commitCandidate(candB, null).shouldBeInstanceOf<CaptureIngestResult.DuplicateSkipped>()
                fixture.capture.hasCaptureEvent("ref-b-$ts").shouldBeTrue()

                val savedC = fixture.capture.commitCandidate(candC, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                savedC.summary.amountCents shouldBe 2_000L
                db.txRepo.getLinkedRefunds(orig.id).sumOf { it.amountCents } shouldBe 5_000L
            }
        }

    @Test
    fun `BUG-014 cross-source merge persists incoming identities atomically and direction flip reselects matching category`() =
        runBugProperty(
            bugId = "BUG-014",
            testName = "cross_source_identity_merge_and_direction_override_category",
        ) { config ->
            checkAll(config, SyntheticArbs.wholeSecondEpochMs(), SyntheticArbs.realisticBillCents()) { ts, amount ->
                val clock = TestClockPort(ts)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                db.seedBasicLedgerAndCategories()
                db.categoryRepo.upsert(
                    com.evenau25.qingjian.domain.model.Category(
                        uid = "cat_inc_salary",
                        name = "工资薪酬",
                        direction = Direction.INCOME,
                        isSystem = true,
                    ),
                )
                val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 500_000L)
                db.channelDefaultRepo.setChannelDefault("wechat", wx.id)
                db.channelDefaultRepo.setChannelDefault("meituan", wx.id)

                // 1. CrossAppDedup merge MUST merge incoming order identity into existing tx atomically
                val wxTxId = "420000999900001111"
                val wxCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                    text = "支付成功\n美团平台商户\n¥${com.evenau25.qingjian.core.Money.format(amount)}\n交易单号：$wxTxId",
                    receivedAt = ts,
                )
                val wxBill = ParsedBill(amount, Direction.EXPENSE, "美团平台商户", "餐饮美食", ts, wxTxId, true, "ok", true)
                val wxReady = fixture.capture.prepareCandidate(wxCap, wxBill, "wx-$ts", false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val wxSaved = fixture.capture.commitCandidate(wxReady.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                val mtOrderId = "MT202612250000999"
                val mtCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.MEITUAN}",
                    text = "支付成功\n星澜咖啡馆(高新店)\n实付 ¥${com.evenau25.qingjian.core.Money.format(amount)}\n订单编号：$mtOrderId",
                    receivedAt = ts + 5_000L,
                )
                val mtBill = ParsedBill(amount, Direction.EXPENSE, "星澜咖啡馆(高新店)", "餐饮美食", ts + 5_000L, mtOrderId, true, "ok", true)
                val merged = fixture.capture.prepareCandidate(mtCap, mtBill, "mt-$ts", false)
                    .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                merged.existing.transactionId shouldBe wxSaved.summary.transactionId
                val mergedIds = db.identityRepo.getByTransactionId(wxSaved.summary.transactionId)
                (TransactionIdentity("meituan", mtOrderId) in mergedIds).shouldBeTrue()
                fixture.capture.hasCaptureEvent("mt-$ts").shouldBeTrue()

                // 2. Flipping EXPENSE -> INCOME via overrides.type MUST auto-reselect an INCOME category
                //    even if overrides.categoryId is null OR still carries the old EXPENSE categoryId!
                val flipCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                    text = "支付成功\n星河科技工资发放\n¥${com.evenau25.qingjian.core.Money.format(amount + 100L)}",
                    receivedAt = ts + 300_000L,
                )
                val flipBill = ParsedBill(amount + 100L, Direction.EXPENSE, "星河科技工资发放", "餐饮美食", ts + 300_000L, null, true, "ok", true)
                val flipReady = fixture.capture.prepareCandidate(flipCap, flipBill, "flip-$ts", false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val oldExpCatId = flipReady.candidate.categoryId
                val oldExpCat = db.categoryRepo.getById(oldExpCatId!!)!!
                oldExpCat.direction shouldBe Direction.EXPENSE

                val flippedSaved = fixture.capture.commitCandidate(
                    candidate = flipReady.candidate,
                    overrides = CaptureUserOverrides(
                        type = TransactionKind.INCOME,
                        categoryId = oldExpCatId,
                        confirmPosted = true,
                    ),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                val savedTx = db.txRepo.getById(flippedSaved.summary.transactionId)!!
                savedTx.type shouldBe TransactionKind.INCOME
                val savedCat = db.categoryRepo.getById(savedTx.categoryId!!)!!
                savedCat.direction shouldBe Direction.INCOME
                savedCat.name shouldBe "工资薪酬"

                // 3. Same direction flip with overrides.categoryId == null also reselects INCOME category
                val flipNullCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                    text = "支付成功\n星河科技奖金补贴\n¥${com.evenau25.qingjian.core.Money.format(amount + 200L)}",
                    receivedAt = ts + 600_000L,
                )
                val flipNullBill = ParsedBill(amount + 200L, Direction.EXPENSE, "星河科技奖金补贴", "餐饮美食", ts + 600_000L, null, true, "ok", true)
                val flipNullReady = fixture.capture.prepareCandidate(flipNullCap, flipNullBill, "flip-null-$ts", false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val flipNullSaved = fixture.capture.commitCandidate(
                    candidate = flipNullReady.candidate,
                    overrides = CaptureUserOverrides(
                        type = TransactionKind.INCOME,
                        categoryId = null,
                        confirmPosted = true,
                    ),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                val flipNullTx = db.txRepo.getById(flipNullSaved.summary.transactionId)!!
                flipNullTx.type shouldBe TransactionKind.INCOME
                db.categoryRepo.getById(flipNullTx.categoryId!!)!!.direction shouldBe Direction.INCOME

                // 4. BankCrossSource merge atomicity: a fault mid-merge rolls back identities, account upgrade & eventKey together
                val cmb = db.seedAccount("a_cmb", "招商银行储蓄卡(8888)", AccountType.ASSET, 500_000L)
                val bankCap = Capture(
                    source = Source.NOTIFICATION,
                    origin = "bank_notify:cmb",
                    text = "招商银行 您尾号8888储蓄卡消费人民币${com.evenau25.qingjian.core.Money.format(amount)}元",
                    receivedAt = ts + 10_000L,
                )
                val bankBill = ParsedBill(amount, Direction.EXPENSE, "银行卡消费", "其他", ts + 10_000L, "CMB999888", true, "ok", true)
                val snapBefore = db.snapshot()
                db.failAfterWrites = 2
                val failed = runCatching { fixture.capture.prepareCandidate(bankCap, bankBill, "bank-fault-$ts", false) }
                failed.isFailure.shouldBeTrue()
                db.failAfterWrites = null
                db.snapshot() shouldBe snapBefore
                fixture.capture.hasCaptureEvent("bank-fault-$ts") shouldBe false

                // Retry without fault: upgrades account to CMB, merges identity, and remembers eventKey atomically
                val bankMerged = fixture.capture.prepareCandidate(bankCap, bankBill, "bank-ok-$ts", false)
                    .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                bankMerged.existing.transactionId shouldBe wxSaved.summary.transactionId
                bankMerged.upgradedAccountName shouldBe cmb.name
                db.txRepo.getById(wxSaved.summary.transactionId)!!.accountId shouldBe cmb.id
                fixture.capture.hasCaptureEvent("bank-ok-$ts").shouldBeTrue()
            }
        }

    @Test
    fun `REG-04 auto-captured refund of REVIEW original expense lands in REVIEW and stays REVIEW even on confirmPosted`() =
        runBugProperty(
            bugId = "REG-04",
            testName = "refund_of_review_parent_stays_review_across_prepare_and_commit",
        ) { config ->
            val refundModeArb = Arb.element("single", "cumulative")
            val accountTypeArb = Arb.element(AccountType.ASSET, AccountType.LIABILITY)
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                Arb.long(300L..100_000L),
                refundModeArb,
                accountTypeArb,
            ) { ts, origAmount, refundMode, accType ->
                val clock = TestClockPort(ts)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val initBalance = 500_000L
                val acc = db.seedAccount("a_wx", "微信零钱", accType, initBalance)

                val firstRefund = (origAmount / 3L).coerceAtLeast(1L)
                val secondRefund = (origAmount / 3L).coerceAtLeast(1L)
                val thirdRefund = (origAmount - firstRefund - secondRefund).coerceAtLeast(1L)

                // Seed a REVIEW original expense (zero account effect).
                val reviewOrigTxId = "420000111122223333"
                val reviewOrig = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "测试商户",
                        occurredAtMs = ts,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        externalTxId = reviewOrigTxId,
                        reviewState = TransactionReviewState.REVIEW,
                        identities = listOf(TransactionIdentity("wechat", reviewOrigTxId)),
                    ),
                )
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe initBalance

                fun buildRefundCaptureAndBill(
                    refundCents: Long,
                    cumulativeTotalCents: Long,
                    refundId: String,
                    offsetMs: Long,
                    txId: String,
                ): Pair<Capture, ParsedBill> {
                    val info = RefundInfo(
                        provider = "wechat",
                        originalAmountCents = origAmount,
                        refundedCents = if (refundMode == "cumulative") cumulativeTotalCents else refundCents,
                        mode = refundMode,
                        refundId = if (refundMode == "single") refundId else null,
                    )
                    val cap = Capture(
                        source = Source.OCR,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        text = "已部分退款\n交易单号：$txId",
                        receivedAt = ts + offsetMs,
                    )
                    val bill = ParsedBill(
                        amountCents = (origAmount - cumulativeTotalCents).coerceAtLeast(1L),
                        direction = Direction.EXPENSE,
                        merchant = "测试商户",
                        category = "餐饮美食",
                        occurredAt = ts + offsetMs,
                        transactionId = txId,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                        refund = info,
                    )
                    return cap to bill
                }

                // (a) Reliable OCR refund matching REVIEW original expense auto-lands in REVIEW.
                val (cap1, bill1) = buildRefundCaptureAndBill(
                    refundCents = firstRefund,
                    cumulativeTotalCents = firstRefund,
                    refundId = "REF1-$ts",
                    offsetMs = 5_000L,
                    txId = reviewOrigTxId,
                )
                val ready1 = fixture.capture.prepareCandidate(cap1, bill1, "reg04-a-$ts", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                ready1.candidate.refundOfId shouldBe reviewOrig.id
                ready1.candidate.reviewState shouldBe TransactionReviewState.REVIEW

                val saved1 = fixture.capture.commitCandidate(ready1.candidate, null)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved1.isRefundDelta.shouldBeTrue()
                saved1.summary.reviewState shouldBe TransactionReviewState.REVIEW
                val persisted1 = db.txRepo.getById(saved1.summary.transactionId)!!
                persisted1.reviewState shouldBe TransactionReviewState.REVIEW
                persisted1.accountEffectCents shouldBe 0L
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe initBalance

                // (b) Floating overlay "立即保存" (confirmPosted = true) while parent is STILL REVIEW
                //     MUST keep REVIEW without throwing BUG-003 DomainValidationException.
                val (cap2, bill2) = buildRefundCaptureAndBill(
                    refundCents = secondRefund,
                    cumulativeTotalCents = firstRefund + secondRefund,
                    refundId = "REF2-$ts",
                    offsetMs = 10_000L,
                    txId = reviewOrigTxId,
                )
                val ready2 = fixture.capture.prepareCandidate(cap2, bill2, "reg04-b-$ts", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                ready2.candidate.reviewState shouldBe TransactionReviewState.REVIEW

                val saved2 = fixture.capture.commitCandidate(
                    candidate = ready2.candidate,
                    overrides = CaptureUserOverrides(confirmPosted = true),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved2.isRefundDelta.shouldBeTrue()
                saved2.summary.reviewState shouldBe TransactionReviewState.REVIEW
                val persisted2 = db.txRepo.getById(saved2.summary.transactionId)!!
                persisted2.reviewState shouldBe TransactionReviewState.REVIEW
                persisted2.accountEffectCents shouldBe 0L
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe initBalance

                // (c) If parent is confirmed to POSTED before commit, confirmPosted = true proceeds to POSTED normally.
                val (cap3, bill3) = buildRefundCaptureAndBill(
                    refundCents = thirdRefund,
                    cumulativeTotalCents = firstRefund + secondRefund + thirdRefund,
                    refundId = "REF3-$ts",
                    offsetMs = 15_000L,
                    txId = reviewOrigTxId,
                )
                val ready3 = fixture.capture.prepareCandidate(cap3, bill3, "reg04-c-$ts", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                ready3.candidate.reviewState shouldBe TransactionReviewState.REVIEW

                // Confirm original expense from REVIEW -> POSTED before committing the prepared refund.
                fixture.commit.update(
                    reviewOrig.id,
                    TransactionDraft(
                        uid = reviewOrig.uid,
                        ledgerId = reviewOrig.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = reviewOrig.amountCents,
                        categoryId = reviewOrig.categoryId,
                        accountId = reviewOrig.accountId,
                        merchant = reviewOrig.merchant,
                        occurredAtMs = reviewOrig.occurredAtMs,
                        origin = reviewOrig.origin,
                        externalTxId = reviewOrig.externalTxId,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val expectedAfterOrigPost = initBalance + BookkeepingMath.computeAccountEffect(
                    kind = TransactionKind.EXPENSE,
                    amountCents = origAmount,
                    fromType = accType,
                ).fromAccountDeltaCents
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe expectedAfterOrigPost

                val saved3 = fixture.capture.commitCandidate(
                    candidate = ready3.candidate,
                    overrides = CaptureUserOverrides(confirmPosted = true),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved3.summary.reviewState shouldBe TransactionReviewState.POSTED
                val expectedRefundDelta = BookkeepingMath.computeAccountEffect(
                    kind = TransactionKind.REFUND,
                    amountCents = thirdRefund,
                    fromType = accType,
                ).fromAccountDeltaCents
                db.txRepo.getById(saved3.summary.transactionId)!!.accountEffectCents shouldBe expectedRefundDelta
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (expectedAfterOrigPost + expectedRefundDelta)

                // (d) Parent downgraded from POSTED -> REVIEW between prepare and commit still forces REVIEW safely.
                val raceOrigTxId = "420000444455556666"
                val raceOrig = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "测试商户",
                        occurredAtMs = ts + 20_000L,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        externalTxId = raceOrigTxId,
                        reviewState = TransactionReviewState.POSTED,
                        identities = listOf(TransactionIdentity("wechat", raceOrigTxId)),
                    ),
                )
                val (raceCap, raceBill) = buildRefundCaptureAndBill(
                    refundCents = firstRefund,
                    cumulativeTotalCents = firstRefund,
                    refundId = "REF-RACE-$ts",
                    offsetMs = 25_000L,
                    txId = raceOrigTxId,
                )
                val raceReady = fixture.capture.prepareCandidate(raceCap, raceBill, "reg04-race-$ts", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                raceReady.candidate.reviewState shouldBe TransactionReviewState.POSTED

                fixture.commit.update(
                    raceOrig.id,
                    TransactionDraft(
                        uid = raceOrig.uid,
                        ledgerId = raceOrig.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = raceOrig.amountCents,
                        categoryId = raceOrig.categoryId,
                        accountId = raceOrig.accountId,
                        merchant = raceOrig.merchant,
                        occurredAtMs = raceOrig.occurredAtMs,
                        origin = raceOrig.origin,
                        externalTxId = raceOrig.externalTxId,
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                )
                val balanceBeforeRaceCommit = db.accountRepo.getById(acc.id)!!.balanceCents
                val raceSaved = fixture.capture.commitCandidate(raceReady.candidate, null)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                raceSaved.summary.reviewState shouldBe TransactionReviewState.REVIEW
                db.txRepo.getById(raceSaved.summary.transactionId)!!.accountEffectCents shouldBe 0L
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe balanceBeforeRaceCommit
            }
        }

    @Test
    fun `REG-04 reliable refund of POSTED original expense remains POSTED and updates balance normally`() =
        runBugProperty(
            bugId = "REG-04",
            testName = "refund_of_posted_parent_unaffected",
        ) { config ->
            val accountTypeArb = Arb.element(AccountType.ASSET, AccountType.LIABILITY)
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                Arb.long(200L..100_000L),
                accountTypeArb,
                Arb.boolean(),
            ) { ts, origAmount, accType, useConfirmOverride ->
                val clock = TestClockPort(ts)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val initBalance = 500_000L
                val acc = db.seedAccount("a_wx", "微信零钱", accType, initBalance)

                val refundAmount = (origAmount / 2L).coerceAtLeast(1L)
                val origTxId = "420000777788889999"
                val orig = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "正常商户",
                        occurredAtMs = ts,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        externalTxId = origTxId,
                        reviewState = TransactionReviewState.POSTED,
                        identities = listOf(TransactionIdentity("wechat", origTxId)),
                    ),
                )
                val balanceAfterOrig = db.accountRepo.getById(acc.id)!!.balanceCents

                val cap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                    text = "已部分退款\n交易单号：$origTxId",
                    receivedAt = ts + 5_000L,
                )
                val bill = ParsedBill(
                    amountCents = (origAmount - refundAmount).coerceAtLeast(1L),
                    direction = Direction.EXPENSE,
                    merchant = "正常商户",
                    category = "餐饮美食",
                    occurredAt = ts + 5_000L,
                    transactionId = origTxId,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                    refund = RefundInfo(
                        provider = "wechat",
                        originalAmountCents = origAmount,
                        refundedCents = refundAmount,
                        mode = "single",
                        refundId = "REF-POSTED-$ts",
                    ),
                )

                val ready = fixture.capture.prepareCandidate(cap, bill, "reg04-posted-$ts", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                ready.candidate.refundOfId shouldBe orig.id
                ready.candidate.reviewState shouldBe TransactionReviewState.POSTED

                val overrides = if (useConfirmOverride) CaptureUserOverrides(confirmPosted = true) else null
                val saved = fixture.capture.commitCandidate(ready.candidate, overrides)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved.isRefundDelta.shouldBeTrue()
                saved.summary.reviewState shouldBe TransactionReviewState.POSTED

                val expectedRefundDelta = BookkeepingMath.computeAccountEffect(
                    kind = TransactionKind.REFUND,
                    amountCents = refundAmount,
                    fromType = accType,
                ).fromAccountDeltaCents
                db.txRepo.getById(saved.summary.transactionId)!!.accountEffectCents shouldBe expectedRefundDelta
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (balanceAfterOrig + expectedRefundDelta)
            }
        }

    @Test
    fun `REG-10 refund candidate rejects INCOME category override, preserves REFUND direction ledgerId and REG-04 review`() =
        runBugProperty(
            bugId = "REG-10",
            testName = "refund_override_income_direction_validation_and_stats_conservation",
        ) { config ->
            val parentReviewArb = Arb.element(TransactionReviewState.POSTED, TransactionReviewState.REVIEW)
            val overrideTypeArb = Arb.element(
                TransactionKind.INCOME,
                TransactionKind.EXPENSE,
                TransactionKind.TRANSFER,
                TransactionKind.REFUND,
            )
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                Arb.long(300L..100_000L),
                parentReviewArb,
                overrideTypeArb,
            ) { ts, origAmount, parentReview, requestedOverrideType ->
                val clock = TestClockPort(ts)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val secondLedgerId = db.ledgerRepo.upsert(Ledger(uid = "ledger_biz", name = "出差账本", isDefault = false))
                val salaryCatId = db.categoryRepo.upsert(
                    Category(uid = "cat_inc_salary", name = "工资薪酬", direction = Direction.INCOME, isSystem = true),
                )
                val shoppingCatId = db.categoryRepo.upsert(
                    Category(uid = "cat_exp_shop", name = "购物消费", direction = Direction.EXPENSE, isSystem = true),
                )
                val archivedExpCatId = db.categoryRepo.upsert(
                    Category(uid = "cat_exp_old", name = "旧餐饮", direction = Direction.EXPENSE, isArchived = true),
                )
                val initBalance = 500_000L
                val acc = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, initBalance)

                val firstRefund = (origAmount / 3L).coerceAtLeast(1L)
                val secondRefund = (origAmount / 3L).coerceAtLeast(1L)
                val thirdRefund = (origAmount - firstRefund - secondRefund).coerceAtLeast(1L)
                val origTxId = "420000999900001111"

                // Seed original expense in non-default secondLedgerId to also verify REG-01 ledger preservation.
                val orig = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = secondLedgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "测试餐厅",
                        occurredAtMs = ts,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        externalTxId = origTxId,
                        reviewState = parentReview,
                        identities = listOf(TransactionIdentity("wechat", origTxId)),
                    ),
                )

                suspend fun prepRefund(amount: Long, refundId: String, offsetMs: Long): CapturePrepOutcome.Ready {
                    val cap = Capture(
                        source = Source.OCR,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        text = "已部分退款\n交易单号：$origTxId",
                        receivedAt = ts + offsetMs,
                    )
                    val bill = ParsedBill(
                        amountCents = (origAmount - amount).coerceAtLeast(1L),
                        direction = Direction.EXPENSE,
                        merchant = "测试餐厅",
                        category = "餐饮美食",
                        occurredAt = ts + offsetMs,
                        transactionId = origTxId,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                        refund = RefundInfo(
                            provider = "wechat",
                            originalAmountCents = origAmount,
                            refundedCents = amount,
                            mode = "single",
                            refundId = refundId,
                        ),
                    )
                    return fixture.capture.prepareCandidate(cap, bill, "reg10-$refundId-$ts", requireReview = false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                }

                // (a) Switching REFUND -> INCOME (or any type) with an INCOME category override MUST stay REFUND,
                //     REJECT the INCOME category, keep original EXPENSE category, ledgerId (REG-01) and REVIEW (REG-04).
                val ready1 = prepRefund(firstRefund, "R1-$ts", 5_000L)
                ready1.candidate.ledgerId shouldBe secondLedgerId
                val saved1 = fixture.capture.commitCandidate(
                    candidate = ready1.candidate,
                    overrides = CaptureUserOverrides(
                        type = requestedOverrideType,
                        categoryId = salaryCatId,
                        confirmPosted = true,
                    ),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved1.isRefundDelta.shouldBeTrue()
                val tx1 = db.txRepo.getById(saved1.summary.transactionId)!!
                tx1.type shouldBe TransactionKind.REFUND
                tx1.refundOfId shouldBe orig.id
                tx1.ledgerId shouldBe secondLedgerId
                tx1.reviewState shouldBe parentReview
                tx1.categoryId shouldBe basics.foodCategoryId
                db.categoryRepo.getById(tx1.categoryId!!)!!.direction shouldBe Direction.EXPENSE

                // (b) Valid active EXPENSE category override on refund is accepted while keeping REFUND & REG-04.
                val ready2 = prepRefund(secondRefund, "R2-$ts", 10_000L)
                val saved2 = fixture.capture.commitCandidate(
                    candidate = ready2.candidate,
                    overrides = CaptureUserOverrides(
                        type = requestedOverrideType,
                        categoryId = shoppingCatId,
                        confirmPosted = true,
                    ),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                val tx2 = db.txRepo.getById(saved2.summary.transactionId)!!
                tx2.type shouldBe TransactionKind.REFUND
                tx2.refundOfId shouldBe orig.id
                tx2.reviewState shouldBe parentReview
                tx2.categoryId shouldBe shoppingCatId
                db.categoryRepo.getById(tx2.categoryId!!)!!.direction shouldBe Direction.EXPENSE

                // (c) Archived EXPENSE category override on refund is rejected and falls back to candidate's EXPENSE category.
                val ready3 = prepRefund(thirdRefund, "R3-$ts", 15_000L)
                val saved3 = fixture.capture.commitCandidate(
                    candidate = ready3.candidate,
                    overrides = CaptureUserOverrides(
                        type = TransactionKind.REFUND,
                        categoryId = archivedExpCatId,
                        confirmPosted = true,
                    ),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                val tx3 = db.txRepo.getById(saved3.summary.transactionId)!!
                tx3.type shouldBe TransactionKind.REFUND
                tx3.categoryId shouldBe basics.foodCategoryId

                // (d) Stats verification for POSTED parent: net expense equals 0 and no INCOME category leaks into expense stats.
                if (parentReview == TransactionReviewState.POSTED) {
                    val stats = fixture.stats.loadForPeriod(
                        ledgerId = secondLedgerId,
                        periodType = StatsPeriodType.MONTH,
                        anchorDate = clock.today(),
                    )
                    stats.grossExpenseCents shouldBe origAmount
                    stats.refundedCents shouldBe origAmount
                    stats.netExpenseCents shouldBe 0L
                    stats.totalIncomeCents shouldBe 0L
                    stats.categoryBreakdown.none { it.categoryId == salaryCatId }.shouldBeTrue()
                }
            }
        }

    @Test
    fun `REG-10 adjacent transitions and edge cases preserve direction invariants and reject orphan refund overrides`() =
        runBugProperty(
            bugId = "REG-10",
            testName = "adjacent_direction_transitions_and_refund_category_edge_cases",
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                Arb.long(200L..50_000L),
            ) { ts, amount ->
                val clock = TestClockPort(ts)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val salaryCatId = db.categoryRepo.upsert(
                    Category(uid = "cat_inc_salary", name = "工资薪酬", direction = Direction.INCOME, isSystem = true),
                )
                val archivedFoodCatId = db.categoryRepo.upsert(
                    Category(uid = "cat_exp_archived", name = "历史餐饮", direction = Direction.EXPENSE, isArchived = true),
                )
                val acc = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 500_000L)

                // 1. Refund of uncategorized original expense (categoryId == null) rejects INCOME category override -> stays null.
                val uncatOrigTxId = "420000101010101010"
                val uncatOrig = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = null,
                        accountId = acc.id,
                        merchant = "无分类店",
                        occurredAtMs = ts,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        externalTxId = uncatOrigTxId,
                        identities = listOf(TransactionIdentity("wechat", uncatOrigTxId)),
                    ),
                )
                val uncatRefundReady = fixture.capture.prepareCandidate(
                    capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "已退款\n交易单号：$uncatOrigTxId", ts + 1_000L),
                    bill = ParsedBill(
                        amountCents = 1L,
                        direction = Direction.EXPENSE,
                        merchant = "无分类店",
                        category = "",
                        occurredAt = ts + 1_000L,
                        transactionId = uncatOrigTxId,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                        refund = RefundInfo("wechat", amount, amount, "single", "REF-UNCAT-$ts"),
                    ),
                    eventKey = "reg10-uncat-$ts",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val uncatSaved = fixture.capture.commitCandidate(
                    candidate = uncatRefundReady.candidate,
                    overrides = CaptureUserOverrides(type = TransactionKind.INCOME, categoryId = salaryCatId, confirmPosted = true),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                val uncatRefundTx = db.txRepo.getById(uncatSaved.summary.transactionId)!!
                uncatRefundTx.type shouldBe TransactionKind.REFUND
                uncatRefundTx.refundOfId shouldBe uncatOrig.id
                uncatRefundTx.categoryId.shouldBeNull()

                // 2. Refund of original expense with historical archived EXPENSE category rejects INCOME override
                //    and preserves the original expense's historical EXPENSE category.
                val archOrigTxId = "420000202020202020"
                val archOrig = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = archivedFoodCatId,
                        accountId = acc.id,
                        merchant = "历史老店",
                        occurredAtMs = ts + 2_000L,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        externalTxId = archOrigTxId,
                        identities = listOf(TransactionIdentity("wechat", archOrigTxId)),
                    ),
                )
                val archRefundReady = fixture.capture.prepareCandidate(
                    capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "已退款\n交易单号：$archOrigTxId", ts + 3_000L),
                    bill = ParsedBill(
                        amountCents = 1L,
                        direction = Direction.EXPENSE,
                        merchant = "历史老店",
                        category = "",
                        occurredAt = ts + 3_000L,
                        transactionId = archOrigTxId,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                        refund = RefundInfo("wechat", amount, amount, "single", "REF-ARCH-$ts"),
                    ),
                    eventKey = "reg10-arch-$ts",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val archSaved = fixture.capture.commitCandidate(
                    candidate = archRefundReady.candidate,
                    overrides = CaptureUserOverrides(type = TransactionKind.INCOME, categoryId = salaryCatId, confirmPosted = true),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                val archRefundTx = db.txRepo.getById(archSaved.summary.transactionId)!!
                archRefundTx.type shouldBe TransactionKind.REFUND
                archRefundTx.refundOfId shouldBe archOrig.id
                archRefundTx.categoryId shouldBe archivedFoodCatId

                // 3. INCOME -> EXPENSE flip with stale INCOME categoryId reselects an EXPENSE category and keeps refundOfId == null.
                val incReady = fixture.capture.prepareCandidate(
                    capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "收款\n瑞幸咖啡\n¥${com.evenau25.qingjian.core.Money.format(amount)}", ts + 400_000L),
                    bill = ParsedBill(amount, Direction.INCOME, "瑞幸咖啡", "工资薪酬", ts + 400_000L, null, true, "ok", true),
                    eventKey = "reg10-inc2exp-$ts",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                incReady.candidate.type shouldBe TransactionKind.INCOME
                val incToExpSaved = fixture.capture.commitCandidate(
                    candidate = incReady.candidate,
                    overrides = CaptureUserOverrides(type = TransactionKind.EXPENSE, categoryId = salaryCatId, confirmPosted = true),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                val incToExpTx = db.txRepo.getById(incToExpSaved.summary.transactionId)!!
                incToExpTx.type shouldBe TransactionKind.EXPENSE
                incToExpTx.refundOfId.shouldBeNull()
                db.categoryRepo.getById(incToExpTx.categoryId!!)!!.direction shouldBe Direction.EXPENSE

                // 4. Same-type EXPENSE commit with wrong-direction INCOME categoryId rejects INCOME category.
                val expReady = fixture.capture.prepareCandidate(
                    capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "付款\n便利店\n¥${com.evenau25.qingjian.core.Money.format(amount + 10L)}", ts + 800_000L),
                    bill = ParsedBill(amount + 10L, Direction.EXPENSE, "便利店", "餐饮美食", ts + 800_000L, null, true, "ok", true),
                    eventKey = "reg10-exp-badcat-$ts",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val expSaved = fixture.capture.commitCandidate(
                    candidate = expReady.candidate,
                    overrides = CaptureUserOverrides(type = TransactionKind.EXPENSE, categoryId = salaryCatId, confirmPosted = true),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                val expTx = db.txRepo.getById(expSaved.summary.transactionId)!!
                expTx.type shouldBe TransactionKind.EXPENSE
                expTx.categoryId shouldBe basics.foodCategoryId
                db.categoryRepo.getById(expTx.categoryId!!)!!.direction shouldBe Direction.EXPENSE

                // 5. Non-refund candidate overridden to REFUND (without refundOfId) MUST fail loudly with DomainValidationException.
                val badRefReady = fixture.capture.prepareCandidate(
                    capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "付款\n书店\n¥${com.evenau25.qingjian.core.Money.format(amount + 20L)}", ts + 1_200_000L),
                    bill = ParsedBill(amount + 20L, Direction.EXPENSE, "书店", "餐饮美食", ts + 1_200_000L, null, true, "ok", true),
                    eventKey = "reg10-nonref2ref-$ts",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val orphanRefResult = runCatching {
                    fixture.capture.commitCandidate(
                        candidate = badRefReady.candidate,
                        overrides = CaptureUserOverrides(type = TransactionKind.REFUND, categoryId = basics.foodCategoryId, confirmPosted = true),
                    )
                }
                orphanRefResult.exceptionOrNull().shouldBeInstanceOf<DomainValidationException>()
            }
        }

    @Test
    fun `P1-3 Phase-2 commitCandidate applies overlay overrides before cross-app duplicate and transfer checks`() =
        runBugProperty(
            bugId = "P1-3",
            testName = "phase2_commit_applies_overlay_overrides_before_dedup_and_transfer",
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents().withEdgecases(1_500L, 2_890L),
                SyntheticArbs.syntheticTxId(),
            ) { ts, amount, txId ->
                val clock = TestClockPort(ts)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val aliAcc = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 500_000L)
                db.channelDefaultRepo.setChannelDefault("alipay", aliAcc.id)

                // 1. Concrete merchant override prevents false cross-app (d1b) merge with a different concrete merchant.
                val existingTb = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = basics.foodCategoryId,
                        accountId = aliAcc.id,
                        merchant = "星河咖啡",
                        occurredAtMs = ts,
                        origin = "payment_auto:${PaymentApps.TAOBAO}",
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val aliCap1 = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n¥${com.evenau25.qingjian.core.Money.format(amount)}", ts + 15_000L)
                val aliBill1 = ParsedBill(amount, Direction.EXPENSE, "支付宝支出", "餐饮美食", ts + 15_000L, null, true, "ok", true)
                val aliCand1 = PendingCaptureCandidate(
                    eventKey = "p13-override-conflict-$ts",
                    capture = aliCap1,
                    bill = aliBill1,
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = amount,
                    categoryId = basics.foodCategoryId,
                    categoryName = "餐饮美食",
                    accountId = aliAcc.id,
                    accountName = aliAcc.name,
                    merchant = "支付宝支出",
                    note = "",
                    occurredAtMs = ts + 15_000L,
                    timeExplicit = true,
                    reviewState = TransactionReviewState.POSTED,
                )
                val savedDifferentMerchant = fixture.capture.commitCandidate(
                    candidate = aliCand1,
                    overrides = CaptureUserOverrides(merchant = "麦当劳", confirmPosted = true),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                savedDifferentMerchant.summary.merchant shouldBe "麦当劳"
                db.txRepo.getById(existingTb.id)!!.merchant shouldBe "星河咖啡"

                // 2. Concrete merchant override enriches an existing generic wallet bill on cross-app (d1) merge.
                val genericAli = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount + 100L,
                        categoryId = basics.foodCategoryId,
                        accountId = aliAcc.id,
                        merchant = "支付宝支出",
                        occurredAtMs = ts + 300_000L,
                        origin = "payment_auto:${PaymentApps.ALIPAY}",
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val tbCap2 = Capture(Source.OCR, "payment_auto:${PaymentApps.TAOBAO}", "支付成功\n¥${com.evenau25.qingjian.core.Money.format(amount + 100L)}", ts + 315_000L)
                val tbBill2 = ParsedBill(amount + 100L, Direction.EXPENSE, "淘宝消费", "日用购物", ts + 315_000L, null, true, "ok", true)
                val tbCand2 = aliCand1.copy(
                    eventKey = "p13-override-enrich-$ts",
                    capture = tbCap2,
                    bill = tbBill2,
                    amountCents = amount + 100L,
                    merchant = "淘宝消费",
                    occurredAtMs = ts + 315_000L,
                )
                val enrichedDup = fixture.capture.commitCandidate(
                    candidate = tbCand2,
                    overrides = CaptureUserOverrides(merchant = "肯德基", confirmPosted = true),
                ).shouldBeInstanceOf<CaptureIngestResult.DuplicateSkipped>()
                enrichedDup.existing.transactionId shouldBe genericAli.id
                enrichedDup.enrichedMerchant shouldBe "肯德基"
                db.txRepo.getById(genericAli.id)!!.merchant shouldBe "肯德基"

                // 3. Amount override prevents false DuplicateDetector.Exact suppression against an old same-txId bill.
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount + 200L,
                        categoryId = basics.foodCategoryId,
                        accountId = aliAcc.id,
                        merchant = "全家便利店",
                        occurredAtMs = ts + 600_000L,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        externalTxId = txId,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val wxCap = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "支付成功\n全家便利店", ts + 605_000L)
                val wxBill = ParsedBill(amount + 200L, Direction.EXPENSE, "全家便利店", "日用购物", ts + 605_000L, txId, true, "ok", true)
                val wxCand = aliCand1.copy(
                    eventKey = "p13-override-amount-$ts",
                    capture = wxCap,
                    bill = wxBill,
                    amountCents = amount + 200L,
                    merchant = "全家便利店",
                    occurredAtMs = ts + 605_000L,
                )
                val editedAmount = amount + 500L
                val savedEditedAmount = fixture.capture.commitCandidate(
                    candidate = wxCand,
                    overrides = CaptureUserOverrides(amountCents = editedAmount, confirmPosted = true),
                ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                savedEditedAmount.summary.amountCents shouldBe editedAmount
            }
        }

    @Test
    fun `P1-18 cross-app dedup suppresses duplicates against REVIEW transactions in both directions while preserving REVIEW state and guards`() =
        runBugProperty(
            bugId = "P1-18",
            testName = "cross_app_dedup_matches_review_transactions_without_double_booking",
            iterations = 40,
        ) { config ->
            val walletArb = Arb.element(PaymentApps.WECHAT, PaymentApps.ALIPAY)
            val merchantAppArb = Arb.element(
                PaymentApps.MEITUAN,
                PaymentApps.MEITUAN_WAIMAI,
                PaymentApps.DIANPING,
                PaymentApps.TAOBAO,
            )
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                walletArb,
                merchantAppArb,
                SyntheticArbs.syntheticBranchStore(),
                Arb.long(-120_000L..120_000L),
                Arb.boolean(),
            ) { baseTs, amount, walletPkg, merchantPkg, specificStore, deltaMs, walletBookedFirst ->
                val clock = TestClockPort(baseTs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                db.seedBasicLedgerAndCategories()
                val initBalance = 500_000L
                val walletAcc = db.seedAccount("a_wallet", "微信零钱", AccountType.ASSET, initBalance)
                db.channelDefaultRepo.setChannelDefault("wechat", walletAcc.id)
                db.channelDefaultRepo.setChannelDefault("alipay", walletAcc.id)

                val amtStr = com.evenau25.qingjian.core.Money.format(amount)
                val genericName = if (merchantPkg == PaymentApps.TAOBAO) "淘宝平台商户" else "美团平台商户"

                val walletCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:$walletPkg",
                    text = "支付成功\n$genericName\n¥$amtStr",
                    receivedAt = baseTs,
                )
                val walletBill = ParsedBill(
                    amountCents = amount,
                    direction = Direction.EXPENSE,
                    merchant = genericName,
                    category = "餐饮美食",
                    occurredAt = baseTs,
                    transactionId = "W_REV_${baseTs}_$amount",
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )

                val returnTs = (baseTs + deltaMs).coerceAtLeast(1L)
                val merchantCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:$merchantPkg",
                    text = "等待商家接单\n$specificStore\n实付 ¥$amtStr",
                    receivedAt = maxOf(baseTs, returnTs),
                )
                val merchantBill = ParsedBill(
                    amountCents = amount,
                    direction = Direction.EXPENSE,
                    merchant = specificStore,
                    category = "餐饮美食",
                    occurredAt = returnTs,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )

                // 1. First leg lands in REVIEW state (e.g. requireReview = true), so balance is untouched.
                val firstCap = if (walletBookedFirst) walletCap else merchantCap
                val firstBill = if (walletBookedFirst) walletBill else merchantBill
                val secondCap = if (walletBookedFirst) merchantCap else walletCap
                val secondBill = if (walletBookedFirst) merchantBill else walletBill

                val ready1 = fixture.capture.prepareCandidate(firstCap, firstBill, "p18-first-$baseTs", requireReview = true)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                ready1.candidate.reviewState shouldBe TransactionReviewState.REVIEW
                val saved1 = fixture.capture.commitCandidate(ready1.candidate)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved1.summary.reviewState shouldBe TransactionReviewState.REVIEW
                db.accountRepo.getById(walletAcc.id)!!.balanceCents shouldBe initBalance

                // 2. Second leg within ±120s MUST suppress duplicate against the REVIEW transaction.
                val prep2 = fixture.capture.prepareCandidate(secondCap, secondBill, "p18-second-$baseTs", requireReview = false)
                val dup = prep2.shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                dup.existing.transactionId shouldBe saved1.summary.transactionId
                dup.existing.reviewState shouldBe TransactionReviewState.REVIEW

                // Strictly 1 transaction, still REVIEW, balance still untouched, generic merchant enriched when wallet came first.
                db.txRepo.getAll().size shouldBe 1
                val stored = db.txRepo.getById(saved1.summary.transactionId)!!
                stored.reviewState shouldBe TransactionReviewState.REVIEW
                db.accountRepo.getById(walletAcc.id)!!.balanceCents shouldBe initBalance
                if (walletBookedFirst) {
                    val normalizedStore = java.text.Normalizer.normalize(specificStore, java.text.Normalizer.Form.NFKC).trim()
                    dup.enrichedMerchant shouldBe normalizedStore
                    stored.merchant shouldBe normalizedStore
                } else {
                    stored.merchant shouldBe specificStore
                }

                // 3. Outside 120s window is still allowed as a new transaction even when the prior leg is REVIEW.
                val outsideTs = maxOf(baseTs, returnTs) + 300_000L
                val outsideCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:$merchantPkg",
                    text = "等待商家接单\n$specificStore\n实付 ¥$amtStr",
                    receivedAt = outsideTs,
                )
                val outsideBill = merchantBill.copy(occurredAt = outsideTs)
                fixture.capture.prepareCandidate(outsideCap, outsideBill, "p18-outside-$baseTs", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            }
        }

    @Test
    fun `P2-3 OCR refund fallback enforces chronological order and remaining refundable capacity`() =
        runBugProperty(
            bugId = "P2-3",
            testName = "ocr_refund_fallback_chronology_and_capacity",
            iterations = 20,
        ) { _ ->
            val baseTs = 1_780_000_000_000L
            val clock = TestClockPort(baseTs + 7_200_000L)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val ledger = db.ledgerRepo.getDefault()!!
            val wx = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 500_000L)
            val expCat = db.categoryRepo.getFallbackCategory(Direction.EXPENSE)

            // 1. Only a FUTURE expense (+2h after refund) exists -> fallback MUST NOT match future expense!
            val futureExpense = fixture.commit.add(
                TransactionDraft(
                    ledgerId = ledger.id,
                    type = TransactionKind.EXPENSE,
                    amountCents = 10_000L,
                    categoryId = expCat?.id,
                    accountId = wx.id,
                    merchant = "测试商户",
                    occurredAtMs = baseTs + 7_200_000L,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                ),
            )
            val refundCap = Capture(
                source = Source.OCR,
                origin = "shake:${PaymentApps.WECHAT}",
                text = "退款成功\n原付款金额：¥100.00\n本次退款金额：¥30.00",
                receivedAt = baseTs,
            )
            val refundBill = ParsedBill(
                amountCents = 7_000L,
                direction = Direction.EXPENSE,
                merchant = "测试商户",
                category = "餐饮美食",
                occurredAt = baseTs,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
                refund = RefundInfo("wechat", 10_000L, 3_000L, mode = "single", refundId = "RF-P23-CHRONO"),
            )
            fixture.capture.prepareCandidate(refundCap, refundBill, "p23-future-only", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Skipped>()

            // 2. Add two past expenses: older (#1, unrefunded) and newer (#2, already fully refunded).
            val olderRefundable = fixture.commit.add(
                TransactionDraft(
                    ledgerId = ledger.id,
                    type = TransactionKind.EXPENSE,
                    amountCents = 10_000L,
                    categoryId = expCat?.id,
                    accountId = wx.id,
                    merchant = "测试商户",
                    occurredAtMs = baseTs - 4L * 3_600_000L,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                ),
            )
            val newerExhausted = fixture.commit.add(
                TransactionDraft(
                    ledgerId = ledger.id,
                    type = TransactionKind.EXPENSE,
                    amountCents = 10_000L,
                    categoryId = expCat?.id,
                    accountId = wx.id,
                    merchant = "测试商户",
                    occurredAtMs = baseTs - 3_600_000L,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                ),
            )
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = ledger.id,
                    type = TransactionKind.REFUND,
                    amountCents = 10_000L,
                    categoryId = expCat?.id,
                    accountId = wx.id,
                    merchant = "测试商户",
                    occurredAtMs = baseTs - 1_800_000L,
                    refundOfId = newerExhausted.id,
                ),
            )

            // Fallback must skip BOTH futureExpense AND newerExhausted, matching olderRefundable!
            val matched = fixture.capture.prepareCandidate(refundCap, refundBill, "p23-capacity", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            matched.candidate.refundOfId shouldBe olderRefundable.id
            (matched.candidate.refundOfId == futureExpense.id).shouldBeFalse()
            (matched.candidate.refundOfId == newerExhausted.id).shouldBeFalse()
        }

    @Test
    fun `P2-3 bank-confirmed status persists across process restart via transaction_identities`() =
        runBugProperty(
            bugId = "P2-3",
            testName = "bank_confirmed_flag_persists_across_restart",
            iterations = 20,
        ) { _ ->
            val baseTs = 1_780_000_000_000L
            val clock = TestClockPort(baseTs)
            val db = FakeDomainDatabase()
            db.seedBasicLedgerAndCategories()
            val abcCard = db.seedAccount("a_abc", "农行信用卡(1375)", AccountType.LIABILITY, 0L)

            // Process 1: Screen expense booked first (¥100.00), then ABC bank notification confirms real deduction (¥95.00).
            val fixture1 = db.useCases(clock)
            val screenCap = Capture(
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.WECHAT}",
                text = "支付成功\n瑞幸咖啡\n¥100.00\n农业银行信用卡(1375)",
                receivedAt = baseTs,
            )
            val screenBill = ParsedBill(
                amountCents = 10_000L,
                direction = Direction.EXPENSE,
                merchant = "瑞幸咖啡",
                category = "餐饮美食",
                occurredAt = baseTs,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            val ready1 = fixture1.capture.prepareCandidate(screenCap, screenBill, "p23-screen-1", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val saved1 = fixture1.capture.commitCandidate(ready1.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()

            val bankCap = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:com.android.bankabc",
                text = "您尾号为1375的农行信用卡于12月17日14:01发生一笔消费95.00元，已享立减5.00元。",
                receivedAt = baseTs + 10_000L,
            )
            val bankBill = ParsedBill(
                amountCents = 9_500L,
                direction = Direction.EXPENSE,
                merchant = "农业银行信用卡消费",
                category = "其他",
                occurredAt = baseTs + 10_000L,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
                discountCents = 500L,
            )
            val bankMerged = fixture1.capture.prepareCandidate(bankCap, bankBill, "p23-bank-1", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
            bankMerged.existing.transactionId shouldBe saved1.summary.transactionId
            db.txRepo.getById(saved1.summary.transactionId)!!.accountId shouldBe abcCard.id

            // Verify persisted marker is valid for backup/restore and does not collide across transactions.
            val persistedIds = db.identityRepo.getByTransactionId(saved1.summary.transactionId)
            persistedIds.any {
                it.scope == com.evenau25.qingjian.core.TransactionIdentities.BANK_CONFIRMED_SCOPE &&
                    com.evenau25.qingjian.core.TransactionIdentities.valid(it)
            }.shouldBeTrue()

            // Simulate process restart: brand-new useCases/CaptureDedupResolver with empty in-memory maps!
            val fixture2 = db.useCases(clock)

            // 1. A second bank charge of identical ¥95.00 on the same card 25s later MUST NOT be swallowed!
            val secondBankSameAmtCap = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:com.android.bankabc",
                text = "您尾号为1375的农行信用卡于12月17日14:02发生一笔消费95.00元。",
                receivedAt = baseTs + 25_000L,
            )
            val secondBankSameAmtBill = ParsedBill(
                amountCents = 9_500L,
                direction = Direction.EXPENSE,
                merchant = "农业银行信用卡消费",
                category = "其他",
                occurredAt = baseTs + 25_000L,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            fixture2.capture.prepareCandidate(secondBankSameAmtCap, secondBankSameAmtBill, "p23-after-restart-same", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()

            // 2. A second bank charge of lower ¥90.00 (with discount) MUST NOT overwrite the already bank-confirmed ¥95.00 tx!
            val secondBankLowerCap = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:com.android.bankabc",
                text = "您尾号为1375的农行信用卡于12月17日14:02发生一笔消费90.00元，已享立减5.00元。",
                receivedAt = baseTs + 28_000L,
            )
            val secondBankLowerBill = secondBankSameAmtBill.copy(
                amountCents = 9_000L,
                occurredAt = baseTs + 28_000L,
                discountCents = 500L,
            )
            fixture2.capture.prepareCandidate(secondBankLowerCap, secondBankLowerBill, "p23-after-restart-lower", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            db.txRepo.getById(saved1.summary.transactionId)!!.amountCents shouldBe 9_500L
        }

    @Test
    fun `A04 three-source all 6 arrival orders survive restart without premature bank confirmation`() =
        runBugProperty(
            bugId = "A04",
            testName = "three_source_all_six_orders_and_restart_and_fourth_charge",
            iterations = 1,
        ) { _ ->
            val permutations = listOf(
                listOf("SCREEN", "WALLET", "BANK"),
                listOf("WALLET", "SCREEN", "BANK"),
                listOf("SCREEN", "BANK", "WALLET"),
                listOf("WALLET", "BANK", "SCREEN"),
                listOf("BANK", "SCREEN", "WALLET"),
                listOf("BANK", "WALLET", "SCREEN"),
            )

            suspend fun runScenario(order: List<String>, fourthIsSms: Boolean) {
                val baseTs = 1_780_100_000_000L
                val clock = TestClockPort(baseTs)
                val db = FakeDomainDatabase()
                db.seedBasicLedgerAndCategories()
                val aliAcc = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 500_000L)
                val icbcAcc = db.seedAccount("a_icbc", "工行储蓄卡(1234)", AccountType.ASSET, 500_000L)
                db.channelDefaultRepo.setChannelDefault("alipay", aliAcc.id)

                fun buildEvent(kind: String, ts: Long): Pair<Capture, ParsedBill> = when (kind) {
                    "SCREEN" -> Capture(
                        source = Source.OCR,
                        origin = "payment_auto:${PaymentApps.ALIPAY}",
                        text = "支付成功\n瑞幸咖啡\n¥28.50",
                        receivedAt = ts,
                    ) to ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "瑞幸咖啡",
                        category = "餐饮美食",
                        occurredAt = ts,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = false,
                    )
                    "WALLET" -> Capture(
                        source = Source.NOTIFICATION,
                        origin = "bank_notify:${PaymentApps.ALIPAY}",
                        text = "支付宝支出28.50元",
                        receivedAt = ts,
                    ) to ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "支付宝支出",
                        category = "其他",
                        occurredAt = ts,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                    "BANK" -> Capture(
                        source = Source.NOTIFICATION,
                        origin = "bank_notify:com.icbc",
                        text = "您尾号1234的工商银行储蓄卡于12月17日14:01消费28.50元。",
                        receivedAt = ts,
                    ) to ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "工商银行消费",
                        category = "其他",
                        occurredAt = ts,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                    else -> error("Unknown event kind: $kind")
                }

                val tag = "${order.joinToString("_")}_${if (fourthIsSms) "sms" else "app"}"
                val fixtureBeforeRestart = db.useCases(clock)

                // Arrival 1
                val (cap1, bill1) = buildEvent(order[0], baseTs)
                val ready1 = fixtureBeforeRestart.capture
                    .prepareCandidate(cap1, bill1, "a04-$tag-1", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val saved1 = fixtureBeforeRestart.capture
                    .commitCandidate(ready1.candidate)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                val tx1Id = saved1.summary.transactionId

                // Arrival 2
                val t2 = baseTs + 3_000L
                clock.setNow(t2)
                val (cap2, bill2) = buildEvent(order[1], t2)
                val dup2 = fixtureBeforeRestart.capture
                    .prepareCandidate(cap2, bill2, "a04-$tag-2", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                dup2.existing.transactionId shouldBe tx1Id

                // (a) SCREEN_CAPTURE + WALLET_NOTIFY (either order) MUST NOT persist BANK_CONFIRMED_SCOPE
                val hasBankConfirmedAfter2 = db.identityRepo.getByTransactionId(tx1Id)
                    .any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }
                if ("BANK" !in order.take(2)) {
                    hasBankConfirmedAfter2.shouldBeFalse()
                } else {
                    hasBankConfirmedAfter2.shouldBeTrue()
                }

                // Process restart between 2nd and 3rd arrival: fresh CaptureDedupResolver, same DB
                val t3 = baseTs + 8_000L
                clock.setNow(t3)
                val fixtureAfterRestart = db.useCases(clock)

                // Arrival 3
                val (cap3, bill3) = buildEvent(order[2], t3)
                val dup3 = fixtureAfterRestart.capture
                    .prepareCandidate(cap3, bill3, "a04-$tag-3", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                dup3.existing.transactionId shouldBe tx1Id

                // (b) Exactly 1 tx, upgraded to ICBC card, merchant "瑞幸咖啡", BANK_CONFIRMED_SCOPE persisted
                db.txRepo.getAll().size shouldBe 1
                val stored = db.txRepo.getById(tx1Id)!!
                stored.accountId shouldBe icbcAcc.id
                stored.merchant shouldBe "瑞幸咖啡"
                stored.amountCents shouldBe 2_850L
                db.accountRepo.getById(icbcAcc.id)!!.balanceCents shouldBe (500_000L - 2_850L)
                db.accountRepo.getById(aliAcc.id)!!.balanceCents shouldBe 500_000L
                db.identityRepo.getByTransactionId(tx1Id).any {
                    it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE && TransactionIdentities.valid(it)
                }.shouldBeTrue()

                // (c) 4th independent same-amount real bank charge within 120s MUST NOT be swallowed
                val t4 = baseTs + 25_000L
                clock.setNow(t4)
                val (cap4, bill4) = if (fourthIsSms) {
                    Capture(
                        source = Source.NOTIFICATION,
                        origin = "bank_notify:com.oplus.mms",
                        text = "【工商银行】您尾号1234的储蓄卡于12月17日14:02消费28.50元。",
                        receivedAt = t4,
                    ) to ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "工商银行消费",
                        category = "其他",
                        occurredAt = t4,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                } else {
                    buildEvent("BANK", t4)
                }
                val ready4 = fixtureAfterRestart.capture
                    .prepareCandidate(cap4, bill4, "a04-$tag-4", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val saved4 = fixtureAfterRestart.capture
                    .commitCandidate(ready4.candidate)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                (saved4.summary.transactionId != tx1Id).shouldBeTrue()
                db.txRepo.getAll().size shouldBe 2
                db.accountRepo.getById(icbcAcc.id)!!.balanceCents shouldBe (500_000L - 2L * 2_850L)
            }

            for (order in permutations) {
                runScenario(order, fourthIsSms = false)
                if (order.first() == "BANK") {
                    runScenario(order, fourthIsSms = true)
                }
            }
        }

    @Test
    fun `A04 forward discount wallet notify does not block subsequent bank upgrade after restart`() =
        runBugProperty(
            bugId = "A04",
            testName = "forward_discount_wallet_notify_then_restart_then_bank_app",
            iterations = 1,
        ) { _ ->
            val baseTs = 1_780_200_000_000L
            val clock = TestClockPort(baseTs)
            val db = FakeDomainDatabase()
            db.seedBasicLedgerAndCategories()
            val aliAcc = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 500_000L)
            val icbcAcc = db.seedAccount("a_icbc", "工行储蓄卡(1234)", AccountType.ASSET, 500_000L)
            db.channelDefaultRepo.setChannelDefault("alipay", aliAcc.id)

            val fixture1 = db.useCases(clock)

            // 1. Alipay screenshot ¥15.00
            val screenCap = Capture(
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.ALIPAY}",
                text = "支付成功\n瑞幸咖啡\n¥15.00",
                receivedAt = baseTs,
            )
            val screenBill = ParsedBill(
                amountCents = 1_500L,
                direction = Direction.EXPENSE,
                merchant = "瑞幸咖啡",
                category = "餐饮美食",
                occurredAt = baseTs,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = false,
            )
            val ready1 = fixture1.capture.prepareCandidate(screenCap, screenBill, "a04-disc-1", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val saved1 = fixture1.capture.commitCandidate(ready1.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            val tx1Id = saved1.summary.transactionId

            // 2. Same-wallet WALLET_NOTIFY ¥13.94 (discount ¥1.06) reconciles forward WITHOUT bank confirmation
            val t2 = baseTs + 3_000L
            clock.setNow(t2)
            val walletCap = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:${PaymentApps.ALIPAY}",
                text = "支付宝支出13.94元，已优惠1.06元",
                receivedAt = t2,
            )
            val walletBill = ParsedBill(
                amountCents = 1_394L,
                direction = Direction.EXPENSE,
                merchant = "支付宝支出",
                category = "其他",
                occurredAt = t2,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
                discountCents = 106L,
            )
            val walletMerged = fixture1.capture.prepareCandidate(walletCap, walletBill, "a04-disc-2", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
            walletMerged.existing.transactionId shouldBe tx1Id
            walletMerged.correctedAmountCents shouldBe 1_394L
            db.identityRepo.getByTransactionId(tx1Id)
                .any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }
                .shouldBeFalse()

            // 3. Process restart -> BANK_APP ¥13.94 merges into the same 1 tx, upgrading account & setting BANK_CONFIRMED_SCOPE
            val t3 = baseTs + 8_000L
            clock.setNow(t3)
            val fixture2 = db.useCases(clock)
            val bankCap = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:com.icbc",
                text = "您尾号1234的工商银行储蓄卡于12月17日14:01消费13.94元。",
                receivedAt = t3,
            )
            val bankBill = ParsedBill(
                amountCents = 1_394L,
                direction = Direction.EXPENSE,
                merchant = "工商银行消费",
                category = "其他",
                occurredAt = t3,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            val bankMerged = fixture2.capture.prepareCandidate(bankCap, bankBill, "a04-disc-3", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
            bankMerged.existing.transactionId shouldBe tx1Id

            db.txRepo.getAll().size shouldBe 1
            val stored = db.txRepo.getById(tx1Id)!!
            stored.accountId shouldBe icbcAcc.id
            stored.amountCents shouldBe 1_394L
            stored.discountCents shouldBe 106L
            stored.merchant shouldBe "瑞幸咖啡"
            db.accountRepo.getById(icbcAcc.id)!!.balanceCents shouldBe (500_000L - 1_394L)
            db.accountRepo.getById(aliAcc.id)!!.balanceCents shouldBe 500_000L
            db.identityRepo.getByTransactionId(tx1Id).any {
                it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE && TransactionIdentities.valid(it)
            }.shouldBeTrue()

            // 4. Subsequent real bank charge ¥13.94 within 120s commits as 2nd independent tx
            val t4 = baseTs + 25_000L
            clock.setNow(t4)
            val bankCap4 = bankCap.copy(receivedAt = t4)
            val bankBill4 = bankBill.copy(occurredAt = t4)
            val ready4 = fixture2.capture.prepareCandidate(bankCap4, bankBill4, "a04-disc-4", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            fixture2.capture.commitCandidate(ready4.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()
            db.txRepo.getAll().size shouldBe 2
        }

    @Test
    fun `A07 bank booked in DB does not swallow explicit wallet balance or sub-channel screenshot within 120s`() =
        runBugProperty(
            bugId = "A07",
            testName = "bank_booked_then_explicit_non_bank_screenshot_allows_new",
            iterations = 1,
        ) { _ ->
            val baseTs = 1_780_300_000_000L
            val variants = listOf(
                Triple("alipay_balance", PaymentApps.ALIPAY, "支付成功\n星巴克\n¥28.50\n付款方式：余额"),
                Triple("wechat_lingqian", PaymentApps.WECHAT, "支付成功\n星巴克\n¥28.50\n支付方式：零钱"),
                Triple("alipay_huabei", PaymentApps.ALIPAY, "支付成功\n星巴克\n¥28.50\n付款方式：花呗"),
            )
            for ((label, pkg, screenText) in variants) {
                for (deltaMs in listOf(119_000L, 121_000L)) {
                    val clock = TestClockPort(baseTs)
                    val db = FakeDomainDatabase()
                    db.seedBasicLedgerAndCategories()
                    val icbcAcc = db.seedAccount("a_icbc", "工行储蓄卡(1234)", AccountType.ASSET, 500_000L)
                    val walletAcc = db.seedAccount("a_wallet", "钱包主账户", AccountType.ASSET, 500_000L)
                    db.channelDefaultRepo.setChannelDefault("alipay", walletAcc.id)
                    db.channelDefaultRepo.setChannelDefault("wechat", walletAcc.id)
                    val fixture = db.useCases(clock)

                    // 1. Bank notification booked in DB
                    val bankCap = Capture(
                        source = Source.NOTIFICATION,
                        origin = "bank_notify:com.icbc",
                        text = "您尾号1234的工商银行储蓄卡于12月17日14:00在星巴克消费28.50元。",
                        receivedAt = baseTs,
                    )
                    val bankBill = ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "星巴克",
                        category = "餐饮美食",
                        occurredAt = baseTs,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                    val bankReady = fixture.capture
                        .prepareCandidate(bankCap, bankBill, "a07-a-bank-$label-$deltaMs", requireReview = false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val bankSaved = fixture.capture.commitCandidate(bankReady.candidate)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    db.txRepo.getById(bankSaved.summary.transactionId)!!.accountId shouldBe icbcAcc.id

                    // 2. Explicit non-bank screenshot at 119s or 121s MUST NOT merge into the bank tx
                    val t2 = baseTs + deltaMs
                    clock.setNow(t2)
                    val screenCap = Capture(
                        source = Source.OCR,
                        origin = "payment_auto:$pkg",
                        text = screenText,
                        receivedAt = t2,
                    )
                    val screenBill = ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "星巴克",
                        category = "餐饮美食",
                        occurredAt = t2,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                    val screenReady = fixture.capture
                        .prepareCandidate(screenCap, screenBill, "a07-a-screen-$label-$deltaMs", requireReview = false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val screenSaved = fixture.capture.commitCandidate(screenReady.candidate)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    (screenSaved.summary.transactionId != bankSaved.summary.transactionId).shouldBeTrue()
                    db.txRepo.getAll().size shouldBe 2
                }
            }
        }

    @Test
    fun `A07 reverse order bound-card regression and strong external ID preservation on DB booked path`() =
        runBugProperty(
            bugId = "A07",
            testName = "reverse_order_bound_card_regression_and_strong_id_preservation",
            iterations = 1,
        ) { _ ->
            val baseTs = 1_780_400_000_000L

            // (b) Reverse order: explicit wallet balance or sub-channel screenshot booked in DB (without dedicated
            // sub-channel account) -> 119s & 121s later bank notify -> Ready & 2 independent txs (tx1 account preserved)
            val reverseVariants = listOf(
                Triple("alipay_balance", PaymentApps.ALIPAY, "支付成功\n星巴克\n¥28.50\n付款方式：余额"),
                Triple("wechat_lingqian", PaymentApps.WECHAT, "支付成功\n星巴克\n¥28.50\n支付方式：零钱"),
                Triple("alipay_huabei_no_acc", PaymentApps.ALIPAY, "支付成功\n星巴克\n¥28.50\n付款方式：花呗"),
            )
            for ((label, pkg, screenText) in reverseVariants) {
                for (deltaMs in listOf(119_000L, 121_000L)) {
                    val clock = TestClockPort(baseTs)
                    val db = FakeDomainDatabase()
                    db.seedBasicLedgerAndCategories()
                    val walletAcc = db.seedAccount("a_wallet", "支付宝", AccountType.ASSET, 500_000L)
                    val icbcAcc = db.seedAccount("a_icbc", "工行储蓄卡(1234)", AccountType.ASSET, 500_000L)
                    db.channelDefaultRepo.setChannelDefault("alipay", walletAcc.id)
                    db.channelDefaultRepo.setChannelDefault("wechat", walletAcc.id)
                    val fixture = db.useCases(clock)

                    val screenCap = Capture(
                        source = Source.OCR,
                        origin = "payment_auto:$pkg",
                        text = screenText,
                        receivedAt = baseTs,
                    )
                    val screenBill = ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "星巴克",
                        category = "餐饮美食",
                        occurredAt = baseTs,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                    val ready1 = fixture.capture.prepareCandidate(screenCap, screenBill, "a07-b-1-$label-$deltaMs", requireReview = false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val saved1 = fixture.capture.commitCandidate(ready1.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    db.txRepo.getById(saved1.summary.transactionId)!!.accountId shouldBe walletAcc.id

                    val t2 = baseTs + deltaMs
                    clock.setNow(t2)
                    val bankCap = Capture(
                        source = Source.NOTIFICATION,
                        origin = "bank_notify:com.icbc",
                        text = "您尾号1234的工商银行储蓄卡于12月17日14:02在星巴克消费28.50元。",
                        receivedAt = t2,
                    )
                    val bankBill = ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "星巴克",
                        category = "餐饮美食",
                        occurredAt = t2,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                    val ready2 = fixture.capture.prepareCandidate(bankCap, bankBill, "a07-b-2-$label-$deltaMs", requireReview = false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val saved2 = fixture.capture.commitCandidate(ready2.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    (saved2.summary.transactionId != saved1.summary.transactionId).shouldBeTrue()
                    db.txRepo.getAll().size shouldBe 2
                    db.txRepo.getById(saved1.summary.transactionId)!!.accountId shouldBe walletAcc.id
                    db.txRepo.getById(saved2.summary.transactionId)!!.accountId shouldBe icbcAcc.id
                }
            }

            // (c) Bound-card regression: no explicit balance/sub-channel -> 119s DuplicateSkipped (1 tx), 121s Ready (2 txs)
            val boundVariants = listOf(
                "alipay_method_row" to "支付成功\n星巴克\n¥28.50\n付款方式：支付宝",
                "no_method_row" to "支付成功\n星巴克\n¥28.50",
            )
            for ((label, screenText) in boundVariants) {
                for (deltaMs in listOf(119_000L, 121_000L)) {
                    val clock = TestClockPort(baseTs)
                    val db = FakeDomainDatabase()
                    db.seedBasicLedgerAndCategories()
                    val aliAcc = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 500_000L)
                    db.seedAccount("a_icbc", "工行储蓄卡(1234)", AccountType.ASSET, 500_000L)
                    db.channelDefaultRepo.setChannelDefault("alipay", aliAcc.id)
                    val fixture = db.useCases(clock)

                    val bankCap = Capture(
                        source = Source.NOTIFICATION,
                        origin = "bank_notify:com.icbc",
                        text = "您尾号1234的工商银行储蓄卡于12月17日14:00在星巴克消费28.50元。",
                        receivedAt = baseTs,
                    )
                    val bankBill = ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "星巴克",
                        category = "餐饮美食",
                        occurredAt = baseTs,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                    val bankReady = fixture.capture
                        .prepareCandidate(bankCap, bankBill, "a07-c-1-$label-$deltaMs", requireReview = false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val bankSaved = fixture.capture.commitCandidate(bankReady.candidate)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val t2 = baseTs + deltaMs
                    clock.setNow(t2)
                    val screenCap = Capture(
                        source = Source.OCR,
                        origin = "payment_auto:${PaymentApps.ALIPAY}",
                        text = screenText,
                        receivedAt = t2,
                    )
                    val screenBill = ParsedBill(
                        amountCents = 2_850L,
                        direction = Direction.EXPENSE,
                        merchant = "星巴克",
                        category = "餐饮美食",
                        occurredAt = t2,
                        transactionId = null,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                    val outcome = fixture.capture
                        .prepareCandidate(screenCap, screenBill, "a07-c-2-$label-$deltaMs", requireReview = false)
                    if (deltaMs <= 120_000L) {
                        val dup = outcome.shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                        dup.existing.transactionId shouldBe bankSaved.summary.transactionId
                        db.txRepo.getAll().size shouldBe 1
                    } else {
                        val ready2 = outcome.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                        fixture.capture.commitCandidate(ready2.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                        db.txRepo.getAll().size shouldBe 2
                    }
                }
            }

            // (d) Strong external order ID preservation: even with 付款方式：余额, matching scoped TransactionIdentity MUST return DuplicateSkipped
            run {
                val clock = TestClockPort(baseTs)
                val db = FakeDomainDatabase()
                db.seedBasicLedgerAndCategories()
                val aliAcc = db.seedAccount("a_ali", "支付宝", AccountType.ASSET, 500_000L)
                db.seedAccount("a_icbc", "工行储蓄卡(1234)", AccountType.ASSET, 500_000L)
                db.channelDefaultRepo.setChannelDefault("alipay", aliAcc.id)
                val fixture = db.useCases(clock)

                val sharedOrderId = "202612172200148899001122"
                val bankCap = Capture(
                    source = Source.NOTIFICATION,
                    origin = "bank_notify:com.icbc",
                    text = "您尾号1234的工商银行储蓄卡于12月17日14:00在星巴克消费28.50元。\n支付宝交易号：$sharedOrderId",
                    receivedAt = baseTs,
                )
                val bankBill = ParsedBill(
                    amountCents = 2_850L,
                    direction = Direction.EXPENSE,
                    merchant = "星巴克",
                    category = "餐饮美食",
                    occurredAt = baseTs,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )
                val bankReady = fixture.capture.prepareCandidate(bankCap, bankBill, "a07-d-1", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val bankSaved = fixture.capture.commitCandidate(bankReady.candidate)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                db.identityRepo.getByTransactionId(bankSaved.summary.transactionId)
                    .contains(TransactionIdentity("alipay", sharedOrderId))
                    .shouldBeTrue()

                val t2 = baseTs + 119_000L
                clock.setNow(t2)
                val screenCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.ALIPAY}",
                    text = "支付成功\n星巴克\n¥28.50\n付款方式：余额\n支付宝交易号：$sharedOrderId",
                    receivedAt = t2,
                )
                val screenBill = ParsedBill(
                    amountCents = 2_850L,
                    direction = Direction.EXPENSE,
                    merchant = "星巴克",
                    category = "餐饮美食",
                    occurredAt = t2,
                    transactionId = sharedOrderId,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )
                val dup = fixture.capture.prepareCandidate(screenCap, screenBill, "a07-d-2", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                dup.existing.transactionId shouldBe bankSaved.summary.transactionId
                db.txRepo.getAll().size shouldBe 1
            }
        }
}
