/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * Full-channel discount extraction & false-positive rejection tests covering:
 * - All 11 OCR platforms (Alipay, WeChat, Taobao/Flash Buy, Meituan, Meituan Waimai,
 *   Dianping, JD, PDD, Douyin, Douyin Mall, ABC Bank).
 * - Bank & Wallet notifications (applied 立减金/优惠券 vs promo pushes, 实付 priority,
 *   parenthetical net debit without double-subtraction, transfer/income zero-discount).
 * - Strict rejection of promo/ad banners, prepaid E-cards, fee lines, transfers, income, refunds.
 */
class DiscountExtractionPropertyTest {
    private val nowMs = Instant.parse("2026-12-26T04:30:00Z").toEpochMilli()
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun `PHASE2-OCR-01 all 11 OCR platforms extract exact applied discountCents without regressing primary amountCents`() =
        runBugProperty(
            bugId = "PHASE2-OCR-01",
            testName = "all_11_platforms_applied_discount_extraction",
        ) { config ->
            data class PlatformSample(
                val pkg: String,
                val buildLines: (actual: Long, discount: Long) -> List<LocalOcrLine>,
            )

            val samples = listOf(
                // 1. Alipay NFC 碰一下立减 + explicit 订单金额 cross-check
                PlatformSample(PaymentApps.ALIPAY) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("碰一下支付成功", 320, 200, 440, 50),
                        SyntheticArbs.ocrLine("青禾茶舍", 340, 280, 320, 44),
                        SyntheticArbs.ocrLine("¥${Money.format(a)}", 300, 370, 360, 84),
                        SyntheticArbs.ocrLine("碰一下立减 -¥${Money.format(d)}", 240, 490, 520, 40),
                        SyntheticArbs.ocrLine("订单金额 ¥${Money.format(a + d)}", 240, 560, 520, 40),
                        SyntheticArbs.ocrLine("完成", 440, 1800, 200, 52),
                    )
                },
                // 2. WeChat 优惠说明 / 立减金抵扣
                PlatformSample(PaymentApps.WECHAT) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("支付成功", 360, 200, 280, 50),
                        SyntheticArbs.ocrLine("便利蜂门店", 320, 290, 340, 44),
                        SyntheticArbs.ocrLine("¥${Money.format(a)}", 300, 380, 360, 84),
                        SyntheticArbs.ocrLine("优惠说明 微信支付立减金抵扣${Money.format(d)}元", 180, 500, 720, 40),
                        SyntheticArbs.ocrLine("完成", 440, 1800, 200, 52),
                    )
                },
                // 3. Taobao / Flash Buy inline paired "已优惠¥D 实付¥A"
                PlatformSample(PaymentApps.TAOBAO) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("订单支付成功", 320, 200, 340, 50),
                        SyntheticArbs.ocrLine("青禾旗舰店", 120, 300, 360, 44),
                        SyntheticArbs.ocrLine("商品小计 ¥${Money.format(a + d + 300L)}", 120, 400, 560, 40),
                        SyntheticArbs.ocrLine("配送费 ¥3.00", 120, 460, 360, 40),
                        SyntheticArbs.ocrLine("已优惠¥${Money.format(d)} 实付¥${Money.format(a)}", 120, 540, 720, 48),
                    )
                },
                // 4. Meituan itemized 美团神券 -¥D (with bare 满30减8 tag that must NOT double-count)
                PlatformSample(PaymentApps.MEITUAN) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("老王牛肉面(高新店)", 120, 300, 460, 44),
                        SyntheticArbs.ocrLine("美团神券 -¥${Money.format(d)}", 120, 420, 500, 40),
                        SyntheticArbs.ocrLine("满30减8", 120, 470, 240, 36),
                        SyntheticArbs.ocrLine("实付 ¥${Money.format(a)}", 120, 540, 420, 48),
                    )
                },
                // 5. Meituan Waimai summary 已优惠 overrides itemized children (no double counting)
                PlatformSample(PaymentApps.MEITUAN_WAIMAI) { a, d ->
                    val half = (d / 2L).coerceAtLeast(1L)
                    val rest = (d - half).coerceAtLeast(1L)
                    listOf(
                        SyntheticArbs.ocrLine("商家已接单", 120, 200, 320, 50),
                        SyntheticArbs.ocrLine("味千拉面(软件园店)", 120, 300, 460, 44),
                        SyntheticArbs.ocrLine("店铺满减 -¥${Money.format(half)}", 120, 400, 460, 40),
                        SyntheticArbs.ocrLine("美团红包 -¥${Money.format(rest)}", 120, 460, 460, 40),
                        SyntheticArbs.ocrLine("已优惠 ¥${Money.format(d)}", 120, 540, 420, 42),
                        SyntheticArbs.ocrLine("实付 ¥${Money.format(a)}", 560, 540, 380, 46),
                    )
                },
                // 6. Dianping 买单立减
                PlatformSample(PaymentApps.DIANPING) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("买单成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("大龙燚火锅(中心店)", 120, 300, 460, 44),
                        SyntheticArbs.ocrLine("买单立减 -¥${Money.format(d)}", 120, 420, 500, 40),
                        SyntheticArbs.ocrLine("实付 ¥${Money.format(a)}", 120, 520, 420, 48),
                    )
                },
                // 7. JD 京东支付立减 / 优惠券 (with E-card ignored)
                PlatformSample(PaymentApps.JD) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("京东自营官方店", 120, 300, 420, 44),
                        SyntheticArbs.ocrLine("京东E卡 -¥10.00", 120, 400, 420, 40),
                        SyntheticArbs.ocrLine("京豆抵扣 -¥${Money.format(d)}", 120, 460, 460, 40),
                        SyntheticArbs.ocrLine("实付款 ¥${Money.format(a)}", 120, 540, 420, 48),
                    )
                },
                // 8. PDD 多多支付立减 + noisy promo banners ignored
                PlatformSample(PaymentApps.PINDUODUO) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("青禾果园", 120, 300, 340, 44),
                        SyntheticArbs.ocrLine("多多支付立减 -¥${Money.format(d)}", 120, 400, 520, 40),
                        SyntheticArbs.ocrLine("拆红包领50元现金奖励", 120, 480, 560, 40),
                        SyntheticArbs.ocrLine("实付 ¥${Money.format(a)}", 120, 560, 420, 48),
                    )
                },
                // 9. Douyin 优惠明细 summary
                PlatformSample(PaymentApps.DOUYIN) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("星辰服饰旗舰店", 120, 300, 420, 44),
                        SyntheticArbs.ocrLine("优惠明细 -¥${Money.format(d)}", 120, 420, 480, 40),
                        SyntheticArbs.ocrLine("实付款 ¥${Money.format(a)}", 120, 520, 420, 48),
                    )
                },
                // 10. Douyin Mall 抖音月付立减
                PlatformSample(PaymentApps.DOUYIN_MALL) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("订单支付成功", 320, 200, 340, 50),
                        SyntheticArbs.ocrLine("极光数码专营店", 120, 300, 420, 44),
                        SyntheticArbs.ocrLine("抖音支付立减 -¥${Money.format(d)}", 120, 420, 520, 40),
                        SyntheticArbs.ocrLine("实付款 ¥${Money.format(a)}", 120, 520, 420, 48),
                    )
                },
                // 11. ABC Bank UnionPay scan payment with 农行立减
                PlatformSample(PaymentApps.ABC_BANK) { a, d ->
                    listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("星巴克咖啡", 300, 280, 320, 44),
                        SyntheticArbs.ocrLine("实付金额 ¥${Money.format(a)}", 180, 380, 480, 48),
                        SyntheticArbs.ocrLine("农行立减 ¥${Money.format(d)}", 180, 460, 460, 40),
                        SyntheticArbs.ocrLine("订单金额 ¥${Money.format(a + d)}", 180, 530, 480, 40),
                    )
                },
            )

            checkAll(
                config,
                Arb.element(samples),
                Arb.long(100L..80_000L),
                Arb.long(2L..5_000L),
            ) { sample, actualCents, discountCents ->
                val parsed = LocalOcrBillParser.parse(
                    lines = sample.buildLines(actualCents, discountCents),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${sample.pkg}",
                ).shouldNotBeNull()
                parsed.reliable.shouldBeTrue()
                parsed.direction shouldBe Direction.EXPENSE
                parsed.amountCents shouldBe actualCents
                parsed.discountCents shouldBe discountCents
            }
        }

    @Test
    fun `PHASE2-OCR-02 promo banners prepaid cards delivery fees transfers income and refunds yield strictly zero discount`() =
        runBugProperty(
            bugId = "PHASE2-OCR-02",
            testName = "ocr_discount_false_positive_immunity",
        ) { config ->
            val fakePromoLines = Arb.of(
                "花呗立减最高88元",
                "碰一下随机立减最高88元",
                "点击领取随机红包 3.88元",
                "下笔满10减2",
                "满100减20",
                "5元立减券 (10张0.5元)",
                "限时奖励 下次支付可抵扣0.01元",
                "开通美团月付立减5元",
                "开通京东白条立减20元",
                "开通抖音月付立减10元",
                "拼单返现 ¥12.00",
                "全额返 ¥35.00",
                "拆红包领50元",
                "抽免单最高100元",
                "券后价 ¥19.90",
                "预估到手价 ¥18.00",
                "京东E卡 -¥20.00",
                "礼品卡抵扣 -¥15.00",
                "猫超卡 -¥10.00",
                "储值卡 -¥25.00",
                "余额抵扣 -¥10.00",
                "手续费优惠 -¥2.00",
                "商品总价 ¥50.00",
                "商品小计 ¥45.00",
                "零钱通收益 1.25元",
                "已存入零钱，可用于发红包",
            )

            checkAll(config, fakePromoLines, Arb.long(500L..20_000L)) { fakeLine, actualCents ->
                val lines = listOf(
                    SyntheticArbs.ocrLine("支付成功", 360, 200, 280, 50),
                    SyntheticArbs.ocrLine("青禾茶舍", 320, 290, 320, 44),
                    SyntheticArbs.ocrLine("实付款 ¥${Money.format(actualCents)}", 240, 390, 480, 52),
                    SyntheticArbs.ocrLine(fakeLine, 120, 520, 760, 40),
                )
                val parsed = LocalOcrBillParser.parse(
                    lines = lines,
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                ).shouldNotBeNull()
                parsed.amountCents shouldBe actualCents
                parsed.discountCents shouldBe 0L
            }

            // Transfer screen with fee waiver MUST yield discountCents == 0L.
            val transferParsed = LocalOcrBillParser.parse(
                lines = listOf(
                    SyntheticArbs.ocrLine("转账成功", 360, 200, 280, 50),
                    SyntheticArbs.ocrLine("转账金额 ¥500.00", 200, 340, 500, 50),
                    SyntheticArbs.ocrLine("手续费优惠 -¥2.00", 200, 430, 500, 40),
                    SyntheticArbs.ocrLine("已优惠 ¥2.00", 200, 500, 500, 40),
                ),
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.ABC_BANK}",
            ).shouldNotBeNull()
            transferParsed.amountCents shouldBe 50_000L
            transferParsed.discountCents shouldBe 0L

            // Income screen MUST yield discountCents == 0L.
            val incomeParsed = LocalOcrBillParser.parse(
                lines = listOf(
                    SyntheticArbs.ocrLine("已收钱", 360, 200, 260, 50),
                    SyntheticArbs.ocrLine("¥128.00", 320, 320, 360, 80),
                    SyntheticArbs.ocrLine("已存入零钱，可用于发红包", 200, 430, 680, 40),
                    SyntheticArbs.ocrLine("已优惠 ¥5.00", 200, 510, 400, 40),
                ),
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = false,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            ).shouldNotBeNull()
            incomeParsed.direction shouldBe Direction.INCOME
            incomeParsed.discountCents shouldBe 0L

            // Partial refund screen MUST yield discountCents == 0L.
            val refundParsed = LocalOcrBillParser.parse(
                lines = listOf(
                    SyntheticArbs.ocrLine("已部分退款", 320, 200, 320, 50),
                    SyntheticArbs.ocrLine("原付款金额 ¥100.00", 180, 320, 520, 44),
                    SyntheticArbs.ocrLine("累计退款 ¥20.00", 180, 400, 480, 44),
                    SyntheticArbs.ocrLine("已优惠 ¥5.00", 180, 480, 420, 40),
                    SyntheticArbs.ocrLine("交易单号 42000012345678901234", 180, 560, 680, 40),
                    SyntheticArbs.ocrLine("支付时间 2026-12-26 12:00:00", 180, 640, 640, 40),
                ),
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = null,
                expenseOnly = false,
                origin = "manual:${PaymentApps.WECHAT}",
                automatic = false,
            ).shouldNotBeNull()
            refundParsed.refund.shouldNotBeNull()
            refundParsed.discountCents shouldBe 0L
        }

    @Test
    fun `PHASE2-NOTIFY-01 bank and wallet notifications extract discounts prioritize 实付 never double-subtract and reject promo pushes`() =
        runBugProperty(
            bugId = "PHASE2-NOTIFY-01",
            testName = "notification_discount_extraction_and_promo_guards",
        ) { config ->
            checkAll(config, Arb.long(500L..50_000L), Arb.long(1L..400L)) { actualCents, discountCents ->
                val grossCents = actualCents + discountCents

                // 1. Bank push with explicit 消费 gross + 优惠 + 实付 actual -> prioritizes 实付!
                val bankExplicit = BankNotificationParser.parse(
                    packageName = "com.android.bankabc",
                    title = "中国农业银行",
                    body = "您尾号为1375的农行信用卡于12月26日12:26消费${Money.format(grossCents)}元，立减金抵扣${Money.format(discountCents)}元，实付${Money.format(actualCents)}元。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                bankExplicit.amountCents shouldBe actualCents
                bankExplicit.discountCents shouldBe discountCents
                bankExplicit.toParsedBill().discountCents shouldBe discountCents

                // 2. Bank push with net debit + parenthetical discount (NO 实付) -> NEVER subtract again!
                val bankParenthetical = BankNotificationParser.parse(
                    packageName = "com.icbc",
                    title = "中国工商银行",
                    body = "您尾号为8812的工行信用卡于12月26日12:26消费${Money.format(actualCents)}元（已使用优惠券抵扣${Money.format(discountCents)}元），当前余额5000.00元。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                bankParenthetical.amountCents shouldBe actualCents
                bankParenthetical.discountCents shouldBe discountCents

                // 3. WeChat Pay push mentioning applied 立减金 -> accepted (no longer falsely blocked by noise!)
                val wechatApplied = BankNotificationParser.parse(
                    packageName = PaymentApps.WECHAT,
                    title = "微信支付",
                    body = "微信支付：已支付¥${Money.format(actualCents)}（微信支付立减金抵扣${Money.format(discountCents)}元）",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                wechatApplied.amountCents shouldBe actualCents
                wechatApplied.discountCents shouldBe discountCents

                // 4. Alipay push with 实付 + 碰一下立减
                val alipayApplied = BankNotificationParser.parse(
                    packageName = PaymentApps.ALIPAY,
                    title = "交易提醒",
                    body = "你有一笔实付${Money.format(actualCents)}元的支出，碰一下立减${Money.format(discountCents)}元",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                alipayApplied.amountCents shouldBe actualCents
                alipayApplied.discountCents shouldBe discountCents

                // 5. Promo pushes mentioning 立减金 / 优惠券 MUST still be rejected!
                BankNotificationParser.parse(
                    packageName = "com.android.bankabc",
                    title = "中国农业银行",
                    body = "农行信用卡福利活动：消费满100元免费领5元立减金，回T退订。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldBeNull()

                BankNotificationParser.parse(
                    packageName = PaymentApps.WECHAT,
                    title = "微信支付",
                    body = "微信支付：您有2.00元立减金待领取，下次支付可抵扣。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldBeNull()

                // 6. Transfer / Repayment bank notification NEVER gets a discount.
                val transferNotify = BankNotificationParser.parse(
                    packageName = "com.icbc",
                    title = "中国工商银行",
                    body = "您尾号为8812的储蓄卡转出${Money.format(actualCents)}元，优惠手续费2.00元。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                transferNotify.amountCents shouldBe actualCents
                transferNotify.discountCents shouldBe 0L
            }
        }

    @Test
    fun `P0-5 prepaid cards and delivery fees never bypass discount guards while leading minus-yen and combined itemized discounts extract accurately`() =
        runBugProperty(
            bugId = "P0-5",
            testName = "prepaid_fee_gross_guard_leading_minus_yen_and_combined_discounts",
        ) { config ->
            val grossLabelArb = Arb.of("订单金额", "商品总额", "应付金额")
            val prepaidLineArb = Arb.of("京东E卡 -¥40.00", "猫超卡 -¥40.00", "余额抵扣 -¥40.00")
            val feeLabelArb = Arb.of("配送费", "打包费", "运费")
            val minusSignArb = Arb.of("-", "−")
            val currencyArb = Arb.of("¥", "￥")

            checkAll(
                config,
                grossLabelArb,
                prepaidLineArb,
                feeLabelArb,
                minusSignArb,
                currencyArb,
            ) { grossLabel, prepaidLine, feeLabel, minusSign, currency ->
                // 1a. JD 100元 + 5元优惠券 + 40元京东E卡/猫超卡/余额抵扣 + 实付55元 -> MUST be 500 (NEVER 4500!).
                val jdWithCoupon = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("京东自营店", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("$grossLabel ¥100.00", 120, 380, 460, 40),
                        SyntheticArbs.ocrLine("优惠券 ${minusSign}${currency}5.00", 120, 440, 460, 40),
                        SyntheticArbs.ocrLine(prepaidLine, 120, 500, 460, 40),
                        SyntheticArbs.ocrLine("实付款 ¥55.00", 120, 580, 440, 48),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.JD}",
                ).shouldNotBeNull()
                jdWithCoupon.amountCents shouldBe 5_500L
                jdWithCoupon.discountCents shouldBe 500L

                // 1b. Prepaid card ONLY (no real coupon): 100元 + 40元E卡 + 实付60元 -> MUST be 0 (Tier 3 disabled!).
                val jdPrepaidOnly = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("京东自营店", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("$grossLabel ¥100.00", 120, 380, 460, 40),
                        SyntheticArbs.ocrLine(prepaidLine, 120, 440, 460, 40),
                        SyntheticArbs.ocrLine("实付款 ¥60.00", 120, 520, 440, 48),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.JD}",
                ).shouldNotBeNull()
                jdPrepaidOnly.amountCents shouldBe 6_000L
                jdPrepaidOnly.discountCents shouldBe 0L

                // 2. Delivery 30元 + 红包减5元 + 配送费/打包费/运费 3元 + 实付28元 -> MUST be 500 (NEVER 200!).
                val waimaiWithFee = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("商家已接单", 120, 200, 320, 50),
                        SyntheticArbs.ocrLine("老王牛肉面", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("$grossLabel ¥30.00", 120, 370, 420, 40),
                        SyntheticArbs.ocrLine("红包减5元", 120, 430, 420, 40),
                        SyntheticArbs.ocrLine("$feeLabel ¥3.00", 120, 490, 420, 40),
                        SyntheticArbs.ocrLine("实付 ¥28.00", 120, 570, 420, 48),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.MEITUAN_WAIMAI}",
                ).shouldNotBeNull()
                waimaiWithFee.amountCents shouldBe 2_800L
                waimaiWithFee.discountCents shouldBe 500L

                // 3a. Leading minus before currency symbol: -¥1.06 / −￥1.06 in inline summary, payment-side & 优惠说明 prose.
                val inlineLeadingMinus = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("订单支付成功", 320, 200, 340, 50),
                        SyntheticArbs.ocrLine("青禾旗舰店", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("已优惠 ${minusSign}${currency}1.06 实付 ¥13.94", 120, 420, 720, 48),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                ).shouldNotBeNull()
                inlineLeadingMinus.amountCents shouldBe 1_394L
                inlineLeadingMinus.discountCents shouldBe 106L

                val alipayTrailingNoteMinus = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("碰一下支付成功", 320, 200, 360, 50),
                        SyntheticArbs.ocrLine("星巴克咖啡", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("¥13.94", 320, 380, 320, 80),
                        SyntheticArbs.ocrLine("碰一下立减 ${minusSign}${currency}1.06（已抵扣）", 120, 500, 720, 40),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.ALIPAY}",
                ).shouldNotBeNull()
                alipayTrailingNoteMinus.amountCents shouldBe 1_394L
                alipayTrailingNoteMinus.discountCents shouldBe 106L

                val noteLeadingMinus = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("星巴克咖啡", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("¥13.94", 320, 380, 320, 80),
                        SyntheticArbs.ocrLine("优惠说明：微信支付立减${minusSign}${currency}1.06", 120, 500, 720, 40),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                ).shouldNotBeNull()
                noteLeadingMinus.amountCents shouldBe 1_394L
                noteLeadingMinus.discountCents shouldBe 106L

                // 3b. Multi-line combined discounts (店铺满减 + 平台红包) accumulate accurately (incl. equal amounts!).
                val multiLineCombined = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("青禾旗舰店", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("店铺满减 ${minusSign}${currency}5.00", 120, 380, 460, 40),
                        SyntheticArbs.ocrLine("平台红包 ${minusSign}${currency}3.00", 120, 440, 460, 40),
                        SyntheticArbs.ocrLine("实付款 ¥42.00", 120, 520, 440, 48),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                ).shouldNotBeNull()
                multiLineCombined.amountCents shouldBe 4_200L
                multiLineCombined.discountCents shouldBe 800L

                // 3c. Mixed Tier-1B + Tier-2 lines (店铺满减 + 红包抵扣) & same-line pair MUST NOT drop either item!
                val mixedTierCombined = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("青禾旗舰店", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("店铺满减 ${minusSign}${currency}5.00", 120, 380, 460, 40),
                        SyntheticArbs.ocrLine("红包抵扣 ${minusSign}${currency}5.00", 120, 440, 460, 40),
                        SyntheticArbs.ocrLine("实付款 ¥40.00", 120, 520, 440, 48),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                ).shouldNotBeNull()
                mixedTierCombined.amountCents shouldBe 4_000L
                mixedTierCombined.discountCents shouldBe 1_000L

                val sameLineCombined = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("青禾旗舰店", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("店铺满减 ${minusSign}${currency}5.00 平台红包 ${minusSign}${currency}3.00", 120, 380, 760, 40),
                        SyntheticArbs.ocrLine("实付款 ¥42.00", 120, 520, 440, 48),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                ).shouldNotBeNull()
                sameLineCombined.amountCents shouldBe 4_200L
                sameLineCombined.discountCents shouldBe 800L

                // 4. Clean "商品总额 50.00 / 实付款 42.00" (no E-card, no delivery fee) -> Tier 3 STILL derives 800!
                val pureTier3 = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 320, 200, 280, 50),
                        SyntheticArbs.ocrLine("青禾旗舰店", 120, 290, 360, 44),
                        SyntheticArbs.ocrLine("商品总额 ¥50.00", 120, 380, 460, 40),
                        SyntheticArbs.ocrLine("实付款 ¥42.00", 120, 480, 440, 48),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                ).shouldNotBeNull()
                pureTier3.amountCents shouldBe 4_200L
                pureTier3.discountCents shouldBe 800L
            }
        }

    @Test
    fun `U-1 JD inline channel paid with discount extracts exact discount including missing yen while promo tags stay zero`() =
        runBugProperty(
            bugId = "U-1",
            testName = "jd_inline_channel_discount_and_zero_promo_discount",
        ) { config ->
            val inlineStyleArb = Arb.of("yen", "yuan", "bare", "reversed")
            val promoTagArb = Arb.of(
                "领¥100补贴",
                "3.27元支付券",
                "1元包邮",
                "3元3件加码补贴",
                "20元无门槛券",
                "¥16.6首单价已售3000+",
                "¥20.8 全网热销1000+",
                "大促价¥8.53",
            )

            checkAll(
                config,
                Arb.long(100L..50_000L),
                Arb.long(1L..5_000L),
                inlineStyleArb,
                promoTagArb,
            ) { actualCents, discountCents, style, promoTag ->
                val actualStr = Money.format(actualCents)
                val discountStr = Money.format(discountCents)
                val lineText = when (style) {
                    "yen" -> "京东支付¥$actualStr，共优惠¥$discountStr"
                    "yuan" -> "京东支付¥$actualStr，共优惠${discountStr}元"
                    "bare" -> "京东支付¥$actualStr，共优惠$discountStr"
                    else -> "共优惠¥$discountStr，京东支付¥$actualStr"
                }

                val parsed = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 360, 200, 280, 50),
                        SyntheticArbs.ocrLine("回首页", 840, 200, 160, 44),
                        SyntheticArbs.ocrLine(lineText, 160, 320, 760, 52),
                        SyntheticArbs.ocrLine("查看訂单", 360, 440, 260, 46),
                        SyntheticArbs.ocrLine(promoTag, 160, 680, 560, 44),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.JD}",
                ).shouldNotBeNull()
                parsed.amountCents shouldBe actualCents
                parsed.discountCents shouldBe discountCents
                parsed.reliable.shouldBeTrue()

                // Without 共优惠, bottom promo/recommendation tags MUST yield strictly 0 discount.
                val noDiscountParsed = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 360, 200, 280, 50),
                        SyntheticArbs.ocrLine("京东支付¥$actualStr", 240, 320, 520, 52),
                        SyntheticArbs.ocrLine("查看訂单", 360, 440, 260, 46),
                        SyntheticArbs.ocrLine(promoTag, 160, 680, 560, 44),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.JD}",
                ).shouldNotBeNull()
                noDiscountParsed.amountCents shouldBe actualCents
                noDiscountParsed.discountCents shouldBe 0L
            }
        }

    @Test
    fun `U-2 PDD current-order 本单已省 ignores cumulative 累计已省 and handles multi-box split rows`() =
        runBugProperty(
            bugId = "U-2",
            testName = "pdd_order_saved_ignores_cumulative_and_split_boxes",
        ) { config ->
            val cumulativePrefixArb = Arb.of(
                "拼多多累计为你省",
                "拼多多累计已省",
                "累计已省",
                "累计为你已省",
                "历史已省",
                "年度共省",
                "全年已省",
            )

            checkAll(
                config,
                Arb.long(100L..50_000L).withEdgecases(1_525L),
                Arb.long(1L..10_000L).withEdgecases(2_453L),
                Arb.long(100_000L..999_999L).withEdgecases(165_907L),
                cumulativePrefixArb,
                Arb.int(),
            ) { actualCents, discountCents, cumulativeCents, cumulativePrefix, permSeed ->
                val actualStr = Money.format(actualCents)
                val discountStr = Money.format(discountCents)
                val cumulativeStr = Money.format(cumulativeCents)

                // 1. Single-line 本单已省 + 累计已省/累计为你省 -> extracts ONLY 本单已省!
                val singleLineParsed = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 360, 200, 280, 50),
                        SyntheticArbs.ocrLine("实付款 ¥$actualStr", 300, 320, 440, 56),
                        SyntheticArbs.ocrLine("本单已省${discountStr}元，${cumulativePrefix}${cumulativeStr}元", 120, 460, 840, 44),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.PINDUODUO}",
                ).shouldNotBeNull()
                singleLineParsed.amountCents shouldBe actualCents
                singleLineParsed.discountCents shouldBe discountCents

                // 2. Same-row 3-box split (shuffled!) -> still extracts exact 本单已省!
                val splitRowLines = listOf(
                    SyntheticArbs.ocrLine("支付成功", 360, 200, 280, 50),
                    SyntheticArbs.ocrLine("实付款 ¥$actualStr", 300, 320, 440, 56),
                    LocalOcrLine("本单已省", left = 120, top = 460, right = 280, bottom = 504),
                    LocalOcrLine("${discountStr}元", left = 286, top = 460, right = 440, bottom = 504),
                    LocalOcrLine("，${cumulativePrefix}${cumulativeStr}元", left = 444, top = 460, right = 940, bottom = 504),
                ).shuffled(kotlin.random.Random(permSeed))
                val splitRowParsed = LocalOcrBillParser.parse(
                    lines = splitRowLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.PINDUODUO}",
                ).shouldNotBeNull()
                splitRowParsed.amountCents shouldBe actualCents
                splitRowParsed.discountCents shouldBe discountCents

                // 3. Standalone cumulative-savings line WITHOUT 本单已省 MUST yield strictly 0L!
                val cumulativeOnlyParsed = LocalOcrBillParser.parse(
                    lines = listOf(
                        SyntheticArbs.ocrLine("支付成功", 360, 200, 280, 50),
                        SyntheticArbs.ocrLine("实付款 ¥$actualStr", 300, 320, 440, 56),
                        SyntheticArbs.ocrLine("${cumulativePrefix}${cumulativeStr}元", 160, 460, 720, 44),
                    ),
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.PINDUODUO}",
                ).shouldNotBeNull()
                cumulativeOnlyParsed.amountCents shouldBe actualCents
                cumulativeOnlyParsed.discountCents shouldBe 0L
            }
        }

    @Test
    fun `P1-7 notification discount extractor narrows promo activity welfare and recipient top-up guards without allowing real promo ads`() =
        runBugProperty(
            bugId = "P1-7",
            testName = "notification_discount_narrowed_promo_and_non_discount_guards",
        ) { config ->
            val actualArb = SyntheticArbs.realisticBillCents().withEdgecases(1_290L, 4_800L, 9_900L)
            val discountArb = Arb.long(1L..1_500L).withEdgecases(100L, 200L, 500L)
            val consumerTopupArb = Arb.of("话费充值", "流量充值", "电费充值", "油卡充值", "会员充值")
            val walletTopupArb = Arb.of("零钱充值", "余额充值", "钱包充值", "账户充值", "卡内充值")
            val recipientLabelArb = Arb.of("收款方", "收款商户", "收款人", "收款账户")
            val realPromoArb = Arb.of(
                "农行信用卡福利活动：消费满100元免费领5元立减金，回T退订。",
                "限时领福利：参与活动领8元微信立减金，先到先得。",
                "活动奖励通知：您有10元优惠券福利待领取，点击查看。",
                "周末特惠活动：刷卡消费可享立减金抽奖福利。",
            )

            checkAll(
                config,
                actualArb,
                discountArb,
                consumerTopupArb,
                walletTopupArb,
                recipientLabelArb,
                realPromoArb,
            ) { actualCents, discountCents, consumerTopup, walletTopup, recipientLabel, realPromo ->
                val grossCents = actualCents + discountCents
                val actualStr = Money.format(actualCents)
                val discountStr = Money.format(discountCents)
                val grossStr = Money.format(grossCents)

                // 1. Legitimate expense mentioning 活动 / 福利 in merchant or applied discount MUST NOT be dropped or zeroed.
                val activityRes = BankNotificationParser.parse(
                    packageName = "com.android.bankabc",
                    title = "中国农业银行",
                    body = "您尾号为1375的农行信用卡于12月26日12:26在社区活动中心消费${grossStr}元，参与活动立减金抵扣${discountStr}元，实付${actualStr}元。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                activityRes.amountCents shouldBe actualCents
                activityRes.discountCents shouldBe discountCents

                val welfareRes = BankNotificationParser.parse(
                    packageName = "com.icbc",
                    title = "中国工商银行",
                    body = "您尾号为8812的工行信用卡于12月26日12:26在员工福利超市消费${actualStr}元（已使用优惠券抵扣${discountStr}元），当前余额5000.00元。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                welfareRes.amountCents shouldBe actualCents
                welfareRes.discountCents shouldBe discountCents

                // 2. Expense notification naming 收款方/收款商户/收款人 MUST keep applied discount.
                val recipientRes = BankNotificationParser.parse(
                    packageName = "com.icbc",
                    title = "中国工商银行",
                    body = "您尾号为8812的工行信用卡消费${actualStr}元（立减${discountStr}元），${recipientLabel}：星河咖啡。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                recipientRes.amountCents shouldBe actualCents
                recipientRes.discountCents shouldBe discountCents

                // 3. Consumer bill top-ups (话费/电费/油卡/会员充值) with real discount MUST keep discountCents.
                val consumerTopupRes = BankNotificationParser.parse(
                    packageName = "com.android.bankabc",
                    title = "中国农业银行",
                    body = "您尾号为1375的农行信用卡${consumerTopup}消费${grossStr}元，立减${discountStr}元，实付${actualStr}元。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                consumerTopupRes.amountCents shouldBe actualCents
                consumerTopupRes.discountCents shouldBe discountCents

                // 4. Account / wallet balance top-ups MUST still yield 0L discount.
                val walletTopupRes = BankNotificationParser.parse(
                    packageName = "com.icbc",
                    title = "中国工商银行",
                    body = "您尾号为8812的储蓄卡支出${actualStr}元（${walletTopup}），优惠${discountStr}元。",
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldNotBeNull()
                walletTopupRes.discountCents shouldBe 0L

                // 5. Real promo ads with 活动/福利 + 立减金/优惠券 MUST still be blocked completely.
                BankNotificationParser.parse(
                    packageName = "com.android.bankabc",
                    title = "中国农业银行",
                    body = realPromo,
                    postedAtMs = nowMs,
                    zoneId = zone,
                ).parsed.shouldBeNull()
            }
        }
}
