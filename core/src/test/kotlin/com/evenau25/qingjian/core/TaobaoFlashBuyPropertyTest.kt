/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import org.junit.Test

class TaobaoFlashBuyPropertyTest {
    private val tmsActivity = "com.taobao.themis.container.app.TMSActivity"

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
}
