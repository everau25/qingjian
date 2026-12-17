/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.platforms.AbcBankPlatformRule
import com.evenau25.qingjian.core.platforms.ActivityRole
import com.evenau25.qingjian.core.platforms.MeituanFamilySupport
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import org.junit.Test
import java.text.Normalizer
import java.time.Instant

class MeituanFamilyPropertyTest {
    private val nowMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()

    private val meituanAppsArb = Arb.element(
        PaymentApps.MEITUAN,
        PaymentApps.MEITUAN_WAIMAI,
        PaymentApps.DIANPING,
    )

    private val postCashierHostArb = Arb.of(
        "com.meituan.android.pay.PayResultActivity",
        "com.meituan.android.mrn.container.MRNBaseActivity",
        "com.sankuai.titans.TitansWebViewActivity",
        "com.dianping.v1.DianpingPayResultActivity",
        "com.sankuai.waimai.TakeoutOrderActivity",
    )

    @Test
    fun `BUG-CORE-19 Meituan Waimai and Dianping browsing menu and review screens stay strictly IGNORE`() = runBugProperty(
        bugId = "BUG-CORE-19",
        testName = "meituan_family_zero_idle_wakeup_redline",
    ) { config ->
        val browsingActArb = Arb.of(
            "com.sankuai.meituan.MainActivity",
            "com.sankuai.meituan.HomeActivity",
            "com.sankuai.meituan.takeoutnew.TakeoutMainActivity",
            "com.sankuai.waimai.WaimaiMainActivity",
            "com.sankuai.waimai.FoodPoiActivity",
            "com.sankuai.waimai.PoiDetailActivity",
            "com.sankuai.waimai.RestaurantActivity",
            "com.dianping.v1.DianpingMainActivity",
            "com.dianping.v1.ShopInfoActivity",
            "com.dianping.v1.ShopDetailActivity",
            "com.dianping.v1.MerchantDetailActivity",
            "com.dianping.v1.ReviewActivity",
            "com.dianping.v1.CommentActivity",
            "com.sankuai.meituan.SearchActivity",
            "com.sankuai.meituan.FeedActivity",
            "com.sankuai.meituan.MenuActivity",
            "com.sankuai.meituan.CartActivity",
        )
        checkAll(config, meituanAppsArb, browsingActArb, SyntheticArbs.realisticBillCents()) { pkg, act, cents ->
            val rule = PaymentPlatformRegistry.ruleFor(pkg)!!
            rule.supportsPostCashierWindow.shouldBeTrue()
            rule.postCashierWindowMs shouldBe 45_000L
            rule.classifyActivity(act) shouldBe ActivityRole.IGNORE
            rule.isEligibleActivity(act).shouldBeFalse()
            rule.isAutoProbeActivity(act).shouldBeFalse()
            rule.isPostCashierResultActivity(act).shouldBeFalse()

            val page = PaymentPage(pkg, 60, act, listOf("支付成功", "实付 ¥${Money.format(cents)}"))
            PaymentPageDetector.detect(page, recentCashierTransition = true).shouldBeNull()
        }
    }

    @Test
    fun `BUG-CORE-19 45s post-cashier gate rejects without cashier transition and extracts exact paid amount immune to dish and fees`() = runBugProperty(
        bugId = "BUG-CORE-19",
        testName = "post_cashier_gate_and_fee_promo_isolation",
    ) { config ->
        val statusArb = Arb.element(OcrTextLexicon.MEITUAN_POST_CASHIER_STATUSES)
        val paidLabelArb = Arb.element("实付", "实付款", "实付金额", "合计", "总计", "小计")

        checkAll(
            config,
            meituanAppsArb,
            postCashierHostArb,
            statusArb,
            paidLabelArb,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticBranchStore(),
        ) { pkg, hostAct, status, label, paidCents, rawDishCents, storeName ->
            val dishCents = if (rawDishCents == paidCents) paidCents + 500L else rawDishCents
            val deliveryCents = 350L
            val packingCents = 200L
            val discountCents = 800L

            val texts = listOf(
                status,
                storeName,
                "招牌卤肉饭 ×1",
                "¥${Money.format(dishCents)}",
                "配送费 ¥${Money.format(deliveryCents)}",
                "打包费 ¥${Money.format(packingCents)}",
                "美团神券 -¥${Money.format(discountCents)}",
                "满30减8",
                "$label ¥${Money.format(paidCents)}",
                "联系商家",
            )
            val page = PaymentPage(pkg, 61, hostAct, texts)

            // Without recentCashierTransition -> ALWAYS rejected!
            val noGate = PaymentPageDetector.diagnose(page, recentCashierTransition = false)
            noGate.match.shouldBeNull()
            noGate.reason shouldBe "no_recent_cashier_transition"

            // With recentCashierTransition -> matches EXPENSE!
            val gated = PaymentPageDetector.diagnose(page, recentCashierTransition = true)
            gated.reason shouldBe "matched_expense"
            gated.match.shouldNotBeNull()
            gated.match!!.direction shouldBe Direction.EXPENSE

            // Parser extracts exact paid amount and store name, never hijacked by dish/delivery/packing/promo!
            val ocrLines = texts.mapIndexed { idx, line ->
                SyntheticArbs.ocrLine(line, 100, 180 + idx * 70, 620, 44)
            }
            val parsed = LocalOcrBillParser.parse(
                lines = ocrLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:$pkg",
            )
            parsed.shouldNotBeNull()
            parsed.direction shouldBe Direction.EXPENSE
            parsed.amountCents shouldBe paidCents
            parsed.reliable.shouldBeTrue()
            parsed.merchant shouldBe Normalizer.normalize(storeName, Normalizer.Form.NFKC)

            // Dish-only / fee-only page (no labeled paid total) MUST be rejected!
            val dishOnlyTexts = listOf(
                status,
                storeName,
                "招牌卤肉饭 ×1",
                "¥${Money.format(dishCents)}",
                "配送费 ¥${Money.format(deliveryCents)}",
                "打包费 ¥${Money.format(packingCents)}",
                "商品总价 ¥${Money.format(dishCents + deliveryCents)}",
            )
            PaymentPageDetector.detect(
                PaymentPage(pkg, 62, hostAct, dishOnlyTexts),
                recentCashierTransition = true,
            ).shouldBeNull()
        }
    }

    @Test
    fun `BUG-CORE-19 internal Meituan wallet hints vs promo upsells and ABC context routing isolation`() = runBugProperty(
        bugId = "BUG-CORE-19",
        testName = "internal_cashier_vs_external_and_abc_routing",
    ) { config ->
        val positiveInternal = Arb.of(
            "支付方式：美团月付",
            "付款方式：美团钱包",
            "扣款方式：美团支付",
            "已使用 美团零钱",
        )
        val promoOrExternal = Arb.of(
            "开通美团月付立减5元",
            "免费开通美团月付",
            "美团月付优惠最高减10元",
            "美团支付立减3元",
            "支付方式：微信支付",
            "支付方式：支付宝",
        )

        checkAll(config, meituanAppsArb, positiveInternal, promoOrExternal) { pkg, posText, negText ->
            MeituanFamilySupport.hasMeituanInternalPaymentHint(posText).shouldBeTrue()
            MeituanFamilySupport.hasMeituanInternalPaymentHint(negText).shouldBeFalse()

            // Routing to "meituan" channel only when configured AND internal wallet hint present.
            PaymentPlatformRegistry.resolveDefaultChannel("payment_auto:$pkg", posText, setOf("meituan")) shouldBe "meituan"
            PaymentPlatformRegistry.resolveDefaultChannel("payment_auto:$pkg", posText, emptySet()).shouldBeNull()
            PaymentPlatformRegistry.resolveDefaultChannel("payment_auto:$pkg", negText, setOf("meituan")).shouldBeNull()
        }

        // ABC Bank explicit card / payment-method routing vs bare merchant/memo mention.
        val nonAbcPay = Arb.of(
            "收款方：中国农业银行食堂\n实付 ¥18.00",
            "备注：还农行贷款\n微信支付 ¥500.00",
            "商户：农行大厦便利店\n支付宝付款 ¥12.00",
        )
        val explicitAbcPay = Arb.of(
            "支付方式：农业银行储蓄卡(1234)",
            "付款方式：中国农业银行",
            "扣款方式：农行信用卡",
            "中国农业银行借记卡",
        )
        checkAll(config, nonAbcPay, explicitAbcPay) { bareText, explicitText ->
            AbcBankPlatformRule.hasAbcPaymentHint(bareText).shouldBeFalse()
            AbcBankPlatformRule.hasAbcPaymentHint(explicitText).shouldBeTrue()

            PaymentPlatformRegistry.resolveDefaultChannel("payment_auto:${PaymentApps.WECHAT}", bareText, setOf("abc")) shouldBe "wechat"
            PaymentPlatformRegistry.resolveDefaultChannel("payment_auto:${PaymentApps.ALIPAY}", bareText, setOf("abc")) shouldBe "alipay"
            PaymentPlatformRegistry.resolveDefaultChannel("payment_auto:${PaymentApps.WECHAT}", explicitText, setOf("abc")) shouldBe "abc"
            PaymentPlatformRegistry.resolveDefaultChannel("payment_auto:${PaymentApps.WECHAT}", explicitText, emptySet()) shouldBe "wechat"
            PaymentPlatformRegistry.resolveDefaultChannel("payment_auto:${PaymentApps.ABC_BANK}", bareText, emptySet()) shouldBe "abc"
        }
    }
}
