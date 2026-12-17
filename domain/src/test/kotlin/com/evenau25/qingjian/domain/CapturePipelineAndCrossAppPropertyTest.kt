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
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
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
}
