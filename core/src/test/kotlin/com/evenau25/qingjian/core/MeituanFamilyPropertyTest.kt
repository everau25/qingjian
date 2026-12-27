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
import io.kotest.property.arbitrary.double
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.text.Normalizer
import java.time.Instant
import kotlin.math.roundToInt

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

    @Test
    fun `BUG-MT-01 in-cashier MTCashierActivity and HybridCashierActivity payment success matches without postCashier flag`() = runBugProperty(
        bugId = "BUG-MT-01",
        testName = "meituan_in_cashier_success_and_promo_isolation",
    ) { config ->
        val cashierActArb = Arb.of(
            "com.meituan.android.cashier.activity.MTCashierActivity",
            "com.meituan.android.hybridcashier.HybridCashierActivity",
        )
        val paidArb = Arb.element(1699L, 2500L, 100L, 9999L, 3850L)

        checkAll(config, meituanAppsArb, cashierActArb, paidArb) { pkg, cashierAct, paidCents ->
            // Real-world OnePlus 15T Meituan Waimai screenshot 1 layout (with promo clutter below).
            val successTexts = listOf(
                "静音",
                "支付成功 ¥${Money.format(paidCents)}",
                "支付方式",
                "中国农业银行信用卡(1375)",
                "本单使用【信用卡】支付成功",
                "点击查看您的交易明细",
                "**鑫 你有月付福利待领取",
                "5元立减券 (10张0.5...",
                "无门槛现金券 升级月付安心用可得",
                "领取",
                "今日下单奖励",
                "1张",
                "待领: 1张券",
                "1笔",
                "可领取: (1/1)笔支付奖励",
                "限时奖励 下次支付可抵扣0.01元",
                "完成",
            )
            val successPage = PaymentPage(pkg, 70, cashierAct, successTexts)
            // MUST match directly inside cashier even when recentCashierTransition = false!
            val diag = PaymentPageDetector.diagnose(successPage, recentCashierTransition = false)
            diag.reason shouldBe "matched_expense"
            diag.match.shouldNotBeNull()
            diag.match!!.direction shouldBe Direction.EXPENSE

            val ocrLines = successTexts.mapIndexed { idx, line ->
                SyntheticArbs.ocrLine(line, 100, 180 + idx * 70, 820, 44)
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
            parsed.amountCents shouldBe paidCents
            parsed.direction shouldBe Direction.EXPENSE
            parsed.reliable.shouldBeTrue()
            // Promo banners or bank lines must never leak into merchant.
            parsed.merchant.contains("立减券").shouldBeFalse()
            parsed.merchant.contains("交易明细").shouldBeFalse()
            parsed.merchant.contains("农业银行").shouldBeFalse()

            // Pre-payment cashier screen inside MTCashierActivity MUST still be rejected!
            val prePayTexts = listOf(
                "美团收银台",
                "¥${Money.format(paidCents)}",
                "支付方式",
                "中国农业银行信用卡(1375)",
                "确认支付",
            )
            PaymentPageDetector.detect(PaymentPage(pkg, 71, cashierAct, prePayTexts), recentCashierTransition = false)
                .shouldBeNull()
        }
    }

    @Test
    fun `BUG-MT-02 Meituan Waimai WMMPActivity and WMOrderDetailActivity require post-cashier gate`() = runBugProperty(
        bugId = "BUG-MT-02",
        testName = "meituan_waimai_wmmp_and_order_detail_post_cashier",
    ) { config ->
        val waimaiResultActArb = Arb.of(
            "com.sankuai.waimai.platform.machpro.container.WMMPActivity",
            "com.sankuai.waimai.bussiness.order.detail.WMOrderDetailActivity",
        )
        checkAll(config, waimaiResultActArb, SyntheticArbs.realisticBillCents()) { act, paidCents ->
            val rule = PaymentPlatformRegistry.ruleFor(PaymentApps.MEITUAN_WAIMAI)!!
            rule.classifyActivity(act) shouldBe ActivityRole.POST_CASHIER_RESULT
            rule.isAutoProbeActivity(act).shouldBeFalse()
            rule.isPostCashierResultActivity(act).shouldBeTrue()

            val page = PaymentPage(
                PaymentApps.MEITUAN_WAIMAI,
                72,
                act,
                listOf("等待商家接单", "麦当劳(科技园店)", "实付 ¥${Money.format(paidCents)}", "联系商家"),
            )
            PaymentPageDetector.diagnose(page, recentCashierTransition = false).reason shouldBe "no_recent_cashier_transition"
            PaymentPageDetector.diagnose(page, recentCashierTransition = true).reason shouldBe "matched_expense"
        }
    }

    @Test
    fun `BUG-PDD-01 Pinduoduo NewPageMaskActivity payment success isolates paid amount from coupon clutter`() = runBugProperty(
        bugId = "BUG-PDD-01",
        testName = "pdd_mask_popup_single_paid_amount",
    ) { config ->
        checkAll(config, SyntheticArbs.realisticBillCents()) { paidCents ->
            val pddPopupTexts = listOf(
                "支付成功",
                "¥${Money.format(paidCents)}",
                "全额返 ¥15.00",
                "拼单返现 ¥3.50",
                "下单返5元无门槛现金券",
                "完成",
            )
            val page = PaymentPage(
                PaymentApps.PINDUODUO,
                73,
                "com.xunmeng.pinduoduo.activity.NewPageMaskActivity",
                pddPopupTexts,
            )
            val diag = PaymentPageDetector.diagnose(page)
            diag.reason shouldBe "matched_expense"
            diag.match.shouldNotBeNull()
            diag.match!!.direction shouldBe Direction.EXPENSE
        }
    }

    @Test
    fun `U-2 Pinduoduo NewPageMaskActivity WeChat passwordless banner cross-check extracts paid amount discount and shields background prices`() =
        runBugProperty(
            bugId = "U-2",
            testName = "pdd_mask_wechat_passwordless_banner_cross_check",
        ) { config ->
            val pddMaskActivity = "com.xunmeng.pinduoduo.activity.NewPageMaskActivity"
            val freshnessArb = Arb.of("平刚刚<", "刚刚", "·刚刚⌄", "刚刚<", "刚刚∨")
            val chargeVerbArb = Arb.of("已扣费", "已支付", "已付款")
            val scaleArb = Arb.double(0.75..1.5).withEdgecases(0.75, 1.0, 1.5)

            checkAll(
                config,
                SyntheticArbs.realisticBillCents().withEdgecases(1_525L, 990L, 12_800L),
                SyntheticArbs.realisticBillCents().withEdgecases(2_453L, 100L, 5_000L),
                freshnessArb,
                chargeVerbArb,
                scaleArb,
                Arb.int(),
            ) { paidCents, discountCents, freshnessToken, chargeVerb, scale, permSeed ->
                val paidStr = Money.format(paidCents)
                val discountStr = Money.format(discountCents)
                val baseLines = listOf(
                    LocalOcrLine(freshnessToken, left = 820, top = 165, right = 960, bottom = 205),
                    LocalOcrLine("微信支付", left = 180, top = 165, right = 380, bottom = 208),
                    LocalOcrLine("${chargeVerb}¥$paidStr", left = 180, top = 216, right = 480, bottom = 260),
                    LocalOcrLine("本单已省${discountStr}元，拼多多累计为你省1659.07元", left = 120, top = 740, right = 960, bottom = 786),
                    LocalOcrLine("承诺后天送达，超时必赔", left = 240, top = 820, right = 840, bottom = 862),
                    LocalOcrLine("还差1人，赶快邀请好友来拼单吧", left = 180, top = 920, right = 900, bottom = 970),
                    LocalOcrLine("微信好友", left = 200, top = 1080, right = 420, bottom = 1130),
                    LocalOcrLine("QQ好友", left = 640, top = 1080, right = 840, bottom = 1130),
                    LocalOcrLine("继续逛逛", left = 180, top = 1240, right = 460, bottom = 1300),
                    LocalOcrLine("查看订单详情》", left = 560, top = 1240, right = 880, bottom = 1300),
                    LocalOcrLine("百亿补贴爆款好物", left = 80, top = 1620, right = 460, bottom = 1664),
                    LocalOcrLine("¥7.65", left = 80, top = 1680, right = 240, bottom = 1728),
                    LocalOcrLine("¥20.4", left = 560, top = 1680, right = 720, bottom = 1728),
                    LocalOcrLine("¥$paidStr", left = 560, top = 1790, right = 760, bottom = 1838),
                    LocalOcrLine("大促价¥8.53", left = 80, top = 1860, right = 360, bottom = 1906),
                    LocalOcrLine("券后¥9.9", left = 560, top = 1860, right = 780, bottom = 1906),
                )

                // 1. Live detection on NewPageMaskActivity with top WeChat Pay banner -> matched_expense.
                val page = PaymentPage(
                    packageName = PaymentApps.PINDUODUO,
                    windowId = 74,
                    activity = pddMaskActivity,
                    texts = baseLines.map { it.text },
                )
                val diag = PaymentPageDetector.diagnose(page)
                diag.reason shouldBe "matched_expense"
                diag.match.shouldNotBeNull().amountCents shouldBe paidCents
                diag.match!!.direction shouldBe Direction.EXPENSE
                diag.signals.shouldNotBeNull().statusKind shouldBe "banner_cross_check"
                diag.signals!!.hasBannerCrossCheck.shouldBeTrue()

                // 2. Live auto OCR parsing extracts exact paid amount, 本单已省 discount, and 拼多多消费 merchant.
                val parsedAuto = LocalOcrBillParser.parse(
                    lines = baseLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.PINDUODUO}",
                ).shouldNotBeNull()
                parsedAuto.amountCents shouldBe paidCents
                parsedAuto.discountCents shouldBe discountCents
                parsedAuto.merchant shouldBe "拼多多消费"
                parsedAuto.category shouldBe "购物消费"
                parsedAuto.direction shouldBe Direction.EXPENSE
                parsedAuto.reliable.shouldBeTrue()

                // 3. Manual screenshot parsing also works cleanly without grabbing background prices or banner text.
                val parsedManual = LocalOcrBillParser.parse(
                    lines = baseLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = null,
                    expenseOnly = false,
                    origin = "manual:${PaymentApps.PINDUODUO}",
                    automatic = false,
                ).shouldNotBeNull()
                parsedManual.amountCents shouldBe paidCents
                parsedManual.discountCents shouldBe discountCents
                parsedManual.merchant shouldBe "拼多多消费"
                parsedManual.reliable.shouldBeTrue()

                // 4. Scale + line-permutation invariance on geometric coordinates.
                val transformed = baseLines.map { line ->
                    LocalOcrLine(
                        text = line.text,
                        left = (line.left * scale).roundToInt(),
                        top = (line.top * scale).roundToInt(),
                        right = (line.right * scale).roundToInt(),
                        bottom = (line.bottom * scale).roundToInt(),
                    )
                }.shuffled(kotlin.random.Random(permSeed))
                val parsedShuffled = LocalOcrBillParser.parse(
                    lines = transformed,
                    width = (1080 * scale).roundToInt(),
                    height = (2400 * scale).roundToInt(),
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.PINDUODUO}",
                ).shouldNotBeNull()
                parsedShuffled.amountCents shouldBe paidCents
                parsedShuffled.discountCents shouldBe discountCents
                parsedShuffled.merchant shouldBe "拼多多消费"

                // 5. Split banner charge label + amount box (shuffled) and merged [2条]微信支付 banner both match.
                val splitBannerLines = listOf(
                    LocalOcrLine(freshnessToken, left = 820, top = 165, right = 960, bottom = 205),
                    LocalOcrLine("微信支付", left = 180, top = 165, right = 380, bottom = 208),
                    LocalOcrLine("已扣费", left = 180, top = 216, right = 310, bottom = 260),
                    LocalOcrLine("¥$paidStr", left = 318, top = 214, right = 480, bottom = 260),
                ) + baseLines.drop(3)
                val splitDiag = PaymentPageDetector.diagnose(
                    page.copy(texts = splitBannerLines.map { it.text }),
                )
                splitDiag.reason shouldBe "matched_expense"
                splitDiag.match.shouldNotBeNull().amountCents shouldBe paidCents
                val splitParsed = LocalOcrBillParser.parse(
                    lines = splitBannerLines.shuffled(kotlin.random.Random(permSeed)),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.PINDUODUO}",
                ).shouldNotBeNull()
                splitParsed.amountCents shouldBe paidCents
                splitParsed.discountCents shouldBe discountCents
                splitParsed.merchant shouldBe "拼多多消费"

                val mergedBannerTexts = listOf(freshnessToken, "[2条]微信支付：已扣费¥$paidStr") +
                    baseLines.drop(3).map { it.text }
                val mergedDiag = PaymentPageDetector.diagnose(page.copy(texts = mergedBannerTexts))
                mergedDiag.reason shouldBe "matched_expense"
                mergedDiag.match.shouldNotBeNull().amountCents shouldBe paidCents

                // 6. Zero-discount order (no 本单已省, but 还差1人拼单 + 查看订单详情》) still matches with discountCents == 0.
                val zeroDiscountLines = baseLines.filterNot { it.text.startsWith("本单已省") }
                val zeroDiscountDiag = PaymentPageDetector.diagnose(
                    page.copy(texts = zeroDiscountLines.map { it.text }),
                )
                zeroDiscountDiag.reason shouldBe "matched_expense"
                zeroDiscountDiag.match.shouldNotBeNull().amountCents shouldBe paidCents
                val zeroDiscountParsed = LocalOcrBillParser.parse(
                    lines = zeroDiscountLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.PINDUODUO}",
                ).shouldNotBeNull()
                zeroDiscountParsed.amountCents shouldBe paidCents
                zeroDiscountParsed.discountCents shouldBe 0L
                zeroDiscountParsed.merchant shouldBe "拼多多消费"

                // 7. On-page explicit 实付款 or 支付成功 ¥XX ALWAYS wins over a different top banner amount.
                val explicitPageCents = paidCents + 500L
                val explicitPage = page.copy(
                    texts = listOf(
                        freshnessToken,
                        "微信支付",
                        "已扣费¥$paidStr",
                        "支付成功",
                        "实付款 ¥${Money.format(explicitPageCents)}",
                        "本单已省${discountStr}元",
                        "查看订单详情》",
                    ),
                )
                val explicitDiag = PaymentPageDetector.diagnose(explicitPage)
                explicitDiag.reason shouldBe "matched_expense"
                explicitDiag.match.shouldNotBeNull().amountCents shouldBe explicitPageCents
                val explicitParsed = LocalOcrBillParser.parse(
                    lines = listOf(
                        LocalOcrLine(freshnessToken, 820, 165, 960, 205),
                        LocalOcrLine("微信支付", 180, 165, 380, 208),
                        LocalOcrLine("已扣费¥$paidStr", 180, 216, 480, 260),
                        LocalOcrLine("支付成功", 380, 420, 680, 480),
                        LocalOcrLine("实付款 ¥${Money.format(explicitPageCents)}", 300, 520, 760, 600),
                        LocalOcrLine("本单已省${discountStr}元", 240, 680, 760, 728),
                        LocalOcrLine("查看订单详情》", 380, 1020, 700, 1080),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.PINDUODUO}",
                ).shouldNotBeNull()
                explicitParsed.amountCents shouldBe explicitPageCents

                // 8. Negative guards: stale banner, social-proof 刚刚, dismissed banner, non-WeChat sender,
                // ordinary promo/assist popup, non-Mask activity, blocked headers, prohibited/refund screens.
                PaymentPageDetector.detect(
                    page.copy(texts = page.texts.map { if (it == freshnessToken) "5分钟前" else it }),
                ).shouldBeNull()

                PaymentPageDetector.detect(
                    page.copy(texts = page.texts.map { if (it == freshnessToken) "刚刚有328人拼单" else it }),
                ).shouldBeNull()

                PaymentPageDetector.detect(
                    page.copy(texts = baseLines.drop(3).map { it.text }),
                ).shouldBeNull()

                PaymentPageDetector.detect(
                    page.copy(texts = page.texts.map { if (it == "微信支付") "系统消息" else it }),
                ).shouldBeNull()

                PaymentPageDetector.detect(
                    page.copy(
                        texts = listOf(
                            freshnessToken,
                            "微信支付",
                            "已扣费¥$paidStr",
                            "邀请好友助力领100元现金",
                            "微信好友",
                            "QQ好友",
                            "继续逛逛",
                        ),
                    ),
                ).shouldBeNull()

                PaymentPageDetector.detect(
                    page.copy(activity = "com.xunmeng.pinduoduo.activity.NewPageActivity"),
                ).shouldBeNull()

                listOf("商品详情", "订单详情", "购物车", "待付款", "去支付", "提交订单", "立即支付", "退款成功").forEach { blocker ->
                    PaymentPageDetector.detect(
                        page.copy(texts = listOf(blocker) + page.texts),
                    ).shouldBeNull()
                }

                // Banner lines located down in page body (top > 0.35 * H) MUST NOT trigger parser override.
                val bodyLocatedBannerLines = listOf(
                    LocalOcrLine(freshnessToken, left = 820, top = 1480, right = 960, bottom = 1520),
                    LocalOcrLine("微信支付", left = 180, top = 1480, right = 380, bottom = 1524),
                    LocalOcrLine("已扣费¥$paidStr", left = 180, top = 1536, right = 480, bottom = 1580),
                ) + baseLines.drop(3)
                LocalOcrBillParser.parse(
                    lines = bodyLocatedBannerLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = null,
                    expenseOnly = false,
                    origin = "manual:${PaymentApps.PINDUODUO}",
                    automatic = false,
                ).shouldBeNull()
            }
        }
}
