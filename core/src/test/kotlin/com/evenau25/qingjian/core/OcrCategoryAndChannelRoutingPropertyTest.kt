/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.platforms.DouyinMallPlatformRule
import com.evenau25.qingjian.core.platforms.DouyinPlatformRule
import com.evenau25.qingjian.core.platforms.MeituanFamilySupport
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
import java.time.Instant

/**
 * Unit & property-based tests covering `BUG-018`:
 * - OCR income bills infer categories using `Direction.INCOME` (not hardcoded `Direction.EXPENSE`).
 * - `SubChannelResolver.extract` prioritizes explicit payment-method rows over page promos/store names.
 * - `MeituanFamilySupport` ignores `"美团月付福利"` / `"奖励"` / `"领"` banners so cross-app dedup stays active.
 * - `DouyinPlatformRule` and `DouyinMallPlatformRule` differentiate `defaultMerchant` by `Direction`.
 */
class OcrCategoryAndChannelRoutingPropertyTest {
    private val capturedAtMs = Instant.parse("2026-12-25T09:00:00Z").toEpochMilli()

    @Test
    fun `BUG-018 OCR income bills infer income categories instead of falling back via expense lexicon`() {
        // 1. WeChat transfer receive page with friend nickname -> 转账收款 (NOT 其他 / 人情红包 from "可用于发红包")
        val wechatTransferReceive = listOf(
            LocalOcrLine("你已收钱", 300, 180, 780, 240),
            LocalOcrLine("¥88.00", 300, 280, 780, 380),
            LocalOcrLine("已存入零钱，可用于发红包", 200, 420, 880, 460),
            LocalOcrLine("转账时间", 80, 600, 260, 640),
            LocalOcrLine("2026年12月25日 16:58:00", 520, 600, 980, 640),
            LocalOcrLine("收钱时间", 80, 680, 260, 720),
            LocalOcrLine("2026年12月25日 16:59:00", 520, 680, 980, 720),
        )
        val parsedWechat = LocalOcrBillParser.parse(
            lines = wechatTransferReceive,
            width = 1080,
            height = 2400,
            capturedAt = capturedAtMs,
            origin = "payment_auto:${PaymentApps.WECHAT}",
        ).shouldNotBeNull()
        parsedWechat.direction shouldBe Direction.INCOME
        parsedWechat.category shouldBe "转账收款"

        // 2. Explicit income keywords map to matching income categories (工资薪酬 / 闲置出售 / 奖金补贴)
        val salaryLines = listOf(
            LocalOcrLine("交易类型：收入", 100, 100, 400, 140),
            LocalOcrLine("+12500.00", 300, 220, 780, 320),
            LocalOcrLine("收款成功", 360, 160, 680, 200),
            LocalOcrLine("对方户名", 80, 500, 260, 540),
            LocalOcrLine("星河科技工资发放", 500, 500, 960, 540),
        )
        val parsedSalary = LocalOcrBillParser.parse(
            lines = salaryLines,
            width = 1080,
            height = 2400,
            capturedAt = capturedAtMs,
            origin = "payment_auto:${PaymentApps.ALIPAY}",
        ).shouldNotBeNull()
        parsedSalary.direction shouldBe Direction.INCOME
        parsedSalary.category shouldBe "工资薪酬"

        // 3. Direct OcrMerchantExtractor.inferCategory respects direction parameter & default EXPENSE compatibility
        val dummyLines = listOf(LocalOcrLine("闲鱼二手交易", 0, 0, 100, 40))
        OcrMerchantExtractor.inferCategory(dummyLines, "闲鱼买家", Direction.INCOME) { _, _ -> emptyList() } shouldBe "闲置出售"
        OcrMerchantExtractor.inferCategory(dummyLines, "瑞幸咖啡") { _, _ -> emptyList() } shouldBe "餐饮美食"
    }

    @Test
    fun `BUG-018 SubChannelResolver prioritizes explicit payment method row and resists promos or store names`() =
        runBugProperty(
            bugId = "BUG-018",
            testName = "sub_channel_explicit_method_priority",
        ) { config ->
            val decoyBannerArb = Arb.of(
                "余额宝收益提升，七日年化2.15%",
                "美团月付福利：今日下单奖励现金券",
                "白条鱼烤鱼店(中关村店)",
                "花呗立减5元优惠券待领取",
                "抖音月付新人限时奖励",
            )
            val subArb = Arb.element(PaymentSubChannel.entries)

            checkAll(config, decoyBannerArb, subArb) { decoy, realSub ->
                // Explicit "支付方式：微信支付" must NEVER be hijacked by earlier promo banners or store names
                val wechatPaidScreen = "支付成功\n¥28.50\n$decoy\n支付方式：微信支付\n完成"
                SubChannelResolver.extract(wechatPaidScreen).shouldBeNull()

                // Explicit labeled sub-channel wins over earlier decoy banners / store names
                val subPaidScreen = "支付成功\n¥28.50\n$decoy\n付款方式\n${realSub.label}\n完成"
                SubChannelResolver.extract(subPaidScreen) shouldBe realSub

                // Decoy banner or store name alone without payment-method context returns null
                SubChannelResolver.extract("支付成功\n¥28.50\n$decoy\n完成").shouldBeNull()
            }
        }

    @Test
    fun `BUG-018 Meituan internal payment hint ignores welfare reward banners and Douyin differentiates income default merchant`() =
        runBugProperty(
            bugId = "BUG-018",
            testName = "meituan_promo_guard_and_douyin_income_default_merchant",
        ) { config ->
            val promoArb = Arb.of(
                "美团月付福利",
                "美团月付今日下单奖励",
                "美团月付领5元立减券",
                "美团月付现金券可抵扣",
                "使用美团月付领新人福利",
                "美团支付限时奖励待领",
            )
            checkAll(config, promoArb) { promo ->
                // Promo banner alone or alongside external payment method must NOT trigger internal payment
                MeituanFamilySupport.hasMeituanInternalPaymentHint("支付成功\n$promo\n实付 ¥18.00").shouldBeFalse()
                MeituanFamilySupport.hasMeituanInternalPaymentHint(
                    "支付成功\n$promo\n支付方式：微信支付\n实付 ¥18.00",
                ).shouldBeFalse()
            }

            // Explicit Meituan internal payment method still detected cleanly
            MeituanFamilySupport.hasMeituanInternalPaymentHint("支付成功\n支付方式：美团月付\n实付 ¥18.00").shouldBeTrue()
            MeituanFamilySupport.hasMeituanInternalPaymentHint("支付成功\n付款方式\n美团钱包\n实付 ¥18.00").shouldBeTrue()

            // Douyin & Douyin Mall differentiate defaultMerchant by Direction
            DouyinPlatformRule.defaultMerchant(Direction.INCOME, "") shouldBe "抖音收款"
            DouyinPlatformRule.defaultMerchant(Direction.EXPENSE, "") shouldBe "抖音商城消费"
            DouyinMallPlatformRule.defaultMerchant(Direction.INCOME, "") shouldBe "抖音收款"
            DouyinMallPlatformRule.defaultMerchant(Direction.EXPENSE, "") shouldBe "抖音商城消费"
        }
}
