/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.double
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import org.junit.Test
import java.time.Instant
import kotlin.math.roundToInt

class TaobaoFlashBuyPropertyTest {
    private val tmsActivity = "com.taobao.themis.container.app.TMSActivity"
    private val ultronActivity = "com.alibaba.android.ultron.vfw.weex2.highPerformance.widget.UltronTradeHybridActivity"
    private val nowMs = Instant.parse("2026-12-27T04:00:00Z").toEpochMilli()

    @Test
    fun `BUG-CORE-10 exhaustive 64-state Alipay heads-up banner cross-check passes ONLY on 111111`() = runBugProperty(
        bugId = "BUG-CORE-10",
        testName = "exhaustive_6_gate_alipay_banner_bitmask",
    ) {
        var passedCount = 0
        checkAll(
            Exhaustive.boolean(), // gate1: recentCashierTransition
            Exhaustive.boolean(), // gate2: "交易提醒" title
            Exhaustive.boolean(), // gate3: "刚刚" recency
            Exhaustive.boolean(), // gate4: bannerAmt == pageAmt
            Exhaustive.boolean(), // gate5: amount > 0
            Exhaustive.boolean(), // gate6: non-sensitive
        ) { postCashier, hasTitle, hasJustNow, amtMatches, positiveAmt, nonSensitive ->
            val pageCents = if (positiveAmt) 1990L else 0L
            val bannerCents = if (amtMatches) pageCents else pageCents + 500L
            val texts = mutableListOf(
                if (hasTitle) "交易提醒" else "系统消息",
                if (hasJustNow) "刚刚" else "5分钟前",
                "你有一笔${Money.format(bannerCents)}元的支出",
                "确认订单",
                "小计 ¥${Money.format(pageCents)}",
                "立即支付",
            )
            if (!nonSensitive) {
                texts += "请输入支付密码"
            }
            val page = PaymentPage(
                packageName = PaymentApps.TAOBAO,
                windowId = 30,
                activity = tmsActivity,
                texts = texts,
                editable = false,
            )
            val diag = PaymentPageDetector.diagnose(page, recentCashierTransition = postCashier)
            val expectedPass = postCashier && hasTitle && hasJustNow && amtMatches && positiveAmt && nonSensitive
            if (expectedPass) {
                diag.reason shouldBe "matched_expense"
                diag.match.shouldNotBeNull()
                diag.signals?.hasBannerCrossCheck shouldBe true
                passedCount++
            } else {
                diag.match.shouldBeNull()
            }
        }
        passedCount shouldBe 1
    }

    @Test
    fun `BUG-CORE-10 all flash live statuses including qishi rebrand and arrows require post-cashier gate`() = runBugProperty(
        bugId = "BUG-CORE-10",
        testName = "taobao_flash_live_statuses_and_arrows",
    ) { config ->
        val statusArb = Arb.element(OcrTextLexicon.TAOBAO_FLASH_LIVE_STATUSES)
        val arrowArb = Arb.element("", ">", "〉", "›", "》", "→")
        val amountLabelArb = Arb.element("实付", "实付款", "小计", "合计")
        val mapClutterArb = Arb.of(
            listOf("距你1.2km", "高新大道", "预计12:30送达", "联系骑士", "催单"),
            listOf("蜂鸟专送", "号码保护", "食无忧", "修改地址", "取消订单"),
            listOf("淘宝闪购", "爆品团", "准时宝", "到店自取", "出示取餐码"),
        )

        checkAll(
            config,
            statusArb,
            arrowArb,
            amountLabelArb,
            SyntheticArbs.realisticBillCents(),
            mapClutterArb,
        ) { status, arrow, label, cents, clutter ->
            val texts = listOf("$status$arrow") + clutter + listOf("$label ¥${Money.format(cents)}")
            val page = PaymentPage(
                packageName = PaymentApps.TAOBAO,
                windowId = 31,
                activity = tmsActivity,
                texts = texts,
            )
            // Without recentCashierTransition, MUST ALWAYS reject.
            PaymentPageDetector.detect(page, recentCashierTransition = false).shouldBeNull()

            // With recentCashierTransition and explicit labeled total, MUST match EXPENSE.
            val diag = PaymentPageDetector.diagnose(page, recentCashierTransition = true)
            diag.reason shouldBe "matched_expense"
            diag.match.shouldNotBeNull()
            diag.match!!.direction shouldBe Direction.EXPENSE
        }

        // Explicitly verify 2025-12-05 「骑士」 rebrand statuses match with post-cashier gate.
        val qishiStatuses = listOf("正在为您呼叫骑士", "等待骑士接单", "骑士已接单", "骑士正在赶往商家", "骑士配送中")
        qishiStatuses.forEach { st ->
            val page = PaymentPage(
                PaymentApps.TAOBAO,
                32,
                tmsActivity,
                listOf("$st>", "小计 ¥18.50", "联系骑士"),
            )
            PaymentPageDetector.diagnose(page, recentCashierTransition = true).reason shouldBe "matched_expense"
        }
    }

    @Test
    fun `BUG-CORE-10 below-fold unlabeled dish price and unpaid or promo copy are rejected`() = runBugProperty(
        bugId = "BUG-CORE-10",
        testName = "dish_price_guard_and_promo_unpaid_rejection",
    ) { config ->
        val statusArb = Arb.element(OcrTextLexicon.TAOBAO_FLASH_LIVE_STATUSES)
        val promoCopyArb = Arb.of(
            listOf("下单成功立减5元", "商品小计 ¥35.00", "实付价 ¥29.90", "去结算"),
            listOf("下单成功立减8元", "商品小计 ¥26.80", "立即支付"),
            listOf("待付款", "支付剩余 14:58", "实付款 ¥42.00"),
            listOf("确认订单", "实付款 ¥31.50", "提交订单"),
            listOf("选规格", "加入购物车", "实付价 ¥19.90"),
            listOf("订单已取消", "实付款 ¥25.00"),
        )

        checkAll(config, statusArb, SyntheticArbs.realisticBillCents()) { status, dishCents ->
            // Unlabeled dish price only (no 实付/小计/合计) must fail with taobao_flash_structure.
            val dishOnlyPage = PaymentPage(
                packageName = PaymentApps.TAOBAO,
                windowId = 33,
                activity = tmsActivity,
                texts = listOf(
                    "$status>",
                    "招牌牛肉面 ×1",
                    "¥${Money.format(dishCents)}",
                    "配送费 ¥3.00",
                    "打包费 ¥1.00",
                    "联系骑士",
                ),
            )
            val diag = PaymentPageDetector.diagnose(dishOnlyPage, recentCashierTransition = true)
            diag.match.shouldBeNull()
            diag.reason shouldBe "taobao_flash_structure"
        }

        checkAll(config, promoCopyArb) { promoTexts ->
            val page = PaymentPage(PaymentApps.TAOBAO, 34, tmsActivity, promoTexts)
            PaymentPageDetector.detect(page, recentCashierTransition = true).shouldBeNull()
            PaymentPageDetector.detect(page, recentCashierTransition = false).shouldBeNull()
        }
    }

    @Test
    fun `U-1 Taobao Ultron explicit success extracts Alipay just-now banner amount and order-card product title while shielding recommendation prices`() =
        runBugProperty(
            bugId = "U-1",
            testName = "taobao_ultron_explicit_success_banner_product_title_and_recommend_shield",
        ) { config ->
            val bannerTitleArb = Arb.of("交易提醒", "支付提醒", "付款提醒", "动账提醒")
            val productTitleArb = Arb.of(
                "示例商品名",
                "医用外科口罩50只独立装",
                "纯棉短袖T恤男夏季宽松",
                "官方正品包邮防晒冰袖",
            )
            val ellipsisArb = Arb.of("..", "...", "…", "")
            val scaleArb = Arb.double(0.75..1.5).withEdgecases(0.75, 1.0, 1.5)

            checkAll(
                config,
                SyntheticArbs.realisticBillCents().withEdgecases(1_890L, 2_990L),
                bannerTitleArb,
                productTitleArb,
                ellipsisArb,
                Arb.boolean(),
                scaleArb,
                Arb.int(),
            ) { paidCents, bannerTitle, productTitle, ellipsis, recentCashier, scale, permSeed ->
                val baseLines = listOf(
                    LocalOcrLine(bannerTitle, left = 120, top = 80, right = 360, bottom = 120),
                    LocalOcrLine("刚刚", left = 840, top = 80, right = 940, bottom = 120),
                    LocalOcrLine(
                        "你有一笔${Money.format(paidCents)}元的支出，点击领取2个",
                        left = 120,
                        top = 132,
                        right = 920,
                        bottom = 174,
                    ),
                    LocalOcrLine("支付宝积分。", left = 120, top = 180, right = 360, bottom = 220),
                    LocalOcrLine("$productTitle$ellipsis", left = 240, top = 340, right = 780, bottom = 392),
                    LocalOcrLine("查看订单", left = 720, top = 430, right = 940, bottom = 482),
                    LocalOcrLine("已下单，预计后天送达", left = 120, top = 500, right = 680, bottom = 548),
                    LocalOcrLine("3元3件加码补贴", left = 120, top = 740, right = 520, bottom = 788),
                    LocalOcrLine("20元无门槛券", left = 580, top = 740, right = 920, bottom = 788),
                    LocalOcrLine("冰丝速干推荐热卖款", left = 100, top = 1120, right = 480, bottom = 1170),
                    LocalOcrLine("¥16.6首单价已售3000+", left = 100, top = 1185, right = 480, bottom = 1235),
                    LocalOcrLine("¥20.8 全网热销1000+", left = 560, top = 1185, right = 960, bottom = 1235),
                    LocalOcrLine("大促价¥8.53", left = 100, top = 1480, right = 380, bottom = 1525),
                    LocalOcrLine("¥12.9 已拼10万+件", left = 560, top = 1480, right = 920, bottom = 1525),
                )

                // 1. UltronTradeHybridActivity positive detection (works with OR without recentCashierTransition for passwordless pay).
                val page = PaymentPage(
                    packageName = PaymentApps.TAOBAO,
                    windowId = 35,
                    activity = ultronActivity,
                    texts = baseLines.map { it.text },
                )
                val diag = PaymentPageDetector.diagnose(page, recentCashierTransition = recentCashier)
                diag.reason shouldBe "matched_expense"
                diag.match.shouldNotBeNull().amountCents shouldBe paidCents
                diag.signals.shouldNotBeNull().hasBannerCrossCheck.shouldBeTrue()

                // 2. Parser extracts exact banner amount, clean order-card product title, and zero discount.
                val parsed = LocalOcrBillParser.parse(
                    lines = baseLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                ).shouldNotBeNull()
                parsed.amountCents shouldBe paidCents
                parsed.merchant shouldBe productTitle
                parsed.discountCents shouldBe 0L
                parsed.direction shouldBe Direction.EXPENSE
                parsed.reliable.shouldBeTrue()

                // 3. Scale + line-permutation invariance on geometric coordinates.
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
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                ).shouldNotBeNull()
                parsedShuffled.amountCents shouldBe paidCents
                parsedShuffled.merchant shouldBe productTitle
                parsedShuffled.discountCents shouldBe 0L

                // 4. Explicit on-page 实付款 ALWAYS takes precedence over a different top banner amount.
                val explicitPageCents = paidCents + 500L
                val explicitOverridePage = PaymentPage(
                    packageName = PaymentApps.TAOBAO,
                    windowId = 36,
                    activity = ultronActivity,
                    texts = baseLines.map { it.text } + "实付款 ¥${Money.format(explicitPageCents)}",
                )
                val overrideDiag = PaymentPageDetector.diagnose(explicitOverridePage, recentCashierTransition = true)
                overrideDiag.reason shouldBe "matched_expense"
                overrideDiag.match.shouldNotBeNull().amountCents shouldBe explicitPageCents

                // 5. Negative guards: stale banner (5分钟前), non-trade title, 订单详情 header, missing 查看订单, TMS without transition.
                PaymentPageDetector.detect(
                    page.copy(texts = page.texts.map { if (it == "刚刚") "5分钟前" else it }),
                    recentCashierTransition = true,
                ).shouldBeNull()

                PaymentPageDetector.detect(
                    page.copy(texts = page.texts.map { if (it == bannerTitle) "系统消息" else it }),
                    recentCashierTransition = true,
                ).shouldBeNull()

                PaymentPageDetector.detect(
                    page.copy(texts = listOf("订单详情") + page.texts),
                    recentCashierTransition = true,
                ).shouldBeNull()

                PaymentPageDetector.detect(
                    page.copy(texts = page.texts.filterNot { it == "查看订单" }),
                    recentCashierTransition = false,
                ).shouldBeNull()

                PaymentPageDetector.detect(
                    page.copy(activity = tmsActivity),
                    recentCashierTransition = false,
                ).shouldBeNull()

                // 6. Without an order-card product title above 查看订单, NEVER grab bottom guess-you-like title as merchant.
                val noCardProductParsed = LocalOcrBillParser.parse(
                    lines = baseLines.filterNot { it.text == "$productTitle$ellipsis" },
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                ).shouldNotBeNull()
                noCardProductParsed.amountCents shouldBe paidCents
                noCardProductParsed.merchant shouldNotBe "冰丝速干推荐热卖款"
                noCardProductParsed.merchant shouldNotBe "3元3件加码补贴"
            }
        }
}
