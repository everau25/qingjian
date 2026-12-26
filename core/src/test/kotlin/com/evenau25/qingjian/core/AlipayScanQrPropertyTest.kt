/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.platforms.ActivityRole
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant

/**
 * Property-based tests for Alipay scan-QR completion detection, heads-up banner occlusion,
 * OCR merchant filtering, and `.payee.` payer-vs-receiver Activity isolation (`BUG-ALI-QR-01`).
 */
class AlipayScanQrPropertyTest {

    private val scanQrResultHosts = listOf(
        "com.alipay.mobile.payee.ui.PayeeQRPayerPayResultActivity",
        "com.alipay.android.msp.ui.views.MspContainerActivity",
        "com.alipay.android.msp.ui.views.MspUniRenderActivity",
        "com.alipay.android.app.flybird.ui.window.FlyBirdWindowActivity",
        "com.flybird.app.FBAppWindowActivity",
        "com.alipay.mobile.nebulax.xriver.activity.XRiverActivity",
        "com.alipay.mobile.nebulacore.ui.H5TransActivity",
    )

    private val dedicatedResultHosts = listOf(
        "com.alipay.mobile.payee.ui.PayeeQRPayerPayResultActivity",
        "com.alipay.android.msp.ui.views.MspContainerActivity",
        "com.alipay.android.msp.ui.views.MspUniRenderActivity",
        "com.alipay.android.app.flybird.ui.window.FlyBirdWindowActivity",
        "com.flybird.app.FBAppWindowActivity",
        "com.flybird.app.FBAppWindowRotateActivity",
        "com.alipay.android.phone.offlinepay.ui.OPSuccessActivity",
        "com.alipay.android.phone.businesscommon.ucdp.nfc.activity.NResPageActivity",
    )

    private val genericWebResultHosts = listOf(
        "com.alipay.mobile.nebulax.xriver.activity.XRiverActivity",
        "com.alipay.mobile.nebulacore.ui.H5TransActivity",
    )

    @Test
    fun `BUG-ALI-QR-01 Alipay heads-up banner occluding scan-QR result matches EXPENSE and parses exact merchant`() = runBugProperty(
        bugId = "BUG-ALI-QR-01",
        testName = "alipay_headsup_banner_occluded_scan_qr_expense_and_parser",
    ) { config ->
        val nowMs = Instant.parse("2026-12-24T08:05:00Z").toEpochMilli()
        val hostArb = Arb.element(scanQrResultHosts)
        val bannerTitleArb = Arb.of("交易提醒", "动账提醒", "支付宝", "支付提醒", "付款提醒")
        val merchantArb = Arb.choice(
            Arb.of("巴比馒头（**亮）", "巴比馒头(**亮)", "青禾早点（**鑫）", "星澜小厨(**鑫)"),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticMerchant().map { "$it（**鑫）" },
            SyntheticArbs.syntheticRecipientHandle().map { "$it（**鑫）" },
        )

        checkAll(
            config,
            hostArb,
            bannerTitleArb,
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 100L, 400L, 5410L, 999_999L),
            merchantArb,
            Arb.boolean(),
        ) { host, bannerTitle, cents, merchant, recentCashier ->
            PaymentActivityRegistry.isAutoProbeActivity(PaymentApps.ALIPAY, host).shouldBeTrue()
            PaymentActivityRegistry.isQrReceiveActivity(PaymentApps.ALIPAY, host).shouldBeFalse()

            val amtStr = Money.format(cents)
            val bannerBody = "你有一笔${amtStr}元的支出"
            val page = PaymentPage(
                packageName = PaymentApps.ALIPAY,
                windowId = 301,
                activity = host,
                texts = listOf(bannerTitle, "耳刚刚", bannerBody, merchant, "¥$amtStr", "完成"),
            )
            val diag = PaymentPageDetector.diagnose(
                page = page,
                nowMs = nowMs,
                recentCashierTransition = recentCashier,
            )
            diag.reason shouldBe "matched_expense"
            diag.match.shouldNotBeNull()
            diag.match!!.direction shouldBe Direction.EXPENSE
            diag.signals?.hasBannerCrossCheck shouldBe true
            diag.signals?.statusKind shouldBe "banner_cross_check"

            val ocrLines = listOf(
                SyntheticArbs.ocrLine(bannerTitle, 160, 120, 220, 42),
                SyntheticArbs.ocrLine("耳刚刚", 760, 120, 140, 38),
                SyntheticArbs.ocrLine(bannerBody, 160, 180, 620, 44),
                SyntheticArbs.ocrLine(merchant, 280, 440, 520, 52),
                SyntheticArbs.ocrLine("¥$amtStr", 350, 540, 380, 92),
                SyntheticArbs.ocrLine("完成", 440, 1860, 200, 64),
            )
            val parsed = LocalOcrBillParser.parse(
                lines = ocrLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.ALIPAY}",
            )
            parsed.shouldNotBeNull()
            parsed.direction shouldBe Direction.EXPENSE
            parsed.amountCents shouldBe cents
            parsed.merchant shouldBe normalize(merchant)
            parsed.merchant shouldNotBe "支付宝"
            parsed.merchant shouldNotBe "耳刚刚"
            parsed.merchant shouldNotContain "提醒"
            parsed.merchant shouldNotContain "支出"
            parsed.reliable.shouldBeTrue()

            // When banner lines sit directly above the header amount without a merchant row,
            // parser must fall back to "支付宝支出" and never leak banner chrome as merchant.
            val noMerchantLines = listOf(
                SyntheticArbs.ocrLine(bannerTitle, 420, 340, 240, 42),
                SyntheticArbs.ocrLine("耳刚刚", 440, 392, 200, 38),
                SyntheticArbs.ocrLine(bannerBody, 220, 445, 640, 44),
                SyntheticArbs.ocrLine("¥$amtStr", 350, 540, 380, 92),
                SyntheticArbs.ocrLine("完成", 440, 1860, 200, 64),
            )
            val fallbackParsed = LocalOcrBillParser.parse(
                lines = noMerchantLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.ALIPAY}",
            )
            fallbackParsed.shouldNotBeNull()
            fallbackParsed.amountCents shouldBe cents
            fallbackParsed.merchant shouldBe "支付宝支出"
        }
    }

    @Test
    fun `BUG-ALI-QR-01 mismatched Alipay heads-up banner amount vs body amount is always rejected`() = runBugProperty(
        bugId = "BUG-ALI-QR-01",
        testName = "mismatched_alipay_banner_amount_rejected",
    ) { config ->
        val hostArb = Arb.element(scanQrResultHosts)
        val bannerTitleArb = Arb.of("交易提醒", "动账提醒", "支付宝")
        val deltaArb = Arb.long(1L..50_000L).withEdgecases(1L, 100L, 800L)

        checkAll(
            config,
            hostArb,
            bannerTitleArb,
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 400L, 1200L),
            deltaArb,
            Arb.boolean(),
            SyntheticArbs.syntheticMerchant(),
            Arb.boolean(),
        ) { host, bannerTitle, bodyCents, delta, addDelta, merchant, recentCashier ->
            val bannerCents = if (addDelta || bodyCents <= delta) bodyCents + delta else bodyCents - delta
            val page = PaymentPage(
                packageName = PaymentApps.ALIPAY,
                windowId = 310,
                activity = host,
                texts = listOf(
                    bannerTitle,
                    "耳刚刚",
                    "你有一笔${Money.format(bannerCents)}元的支出",
                    merchant,
                    "¥${Money.format(bodyCents)}",
                    "完成",
                ),
            )
            PaymentPageDetector.detect(page, recentCashierTransition = recentCashier).shouldBeNull()
        }
    }

    @Test
    fun `BUG-ALI-QR-01 non-Alipay banner occlusion matches dedicated result hosts only when recentCashierTransition is true`() = runBugProperty(
        bugId = "BUG-ALI-QR-01",
        testName = "non_alipay_banner_dedicated_host_post_auth_gate",
    ) { config ->
        val dedicatedHostArb = Arb.element(dedicatedResultHosts)
        val genericWebHostArb = Arb.element(genericWebResultHosts)
        val nonAlipayBannerArb = Arb.of(
            listOf("好友消息", "耳刚刚", "中午一起吃饭吗"),
            listOf("短信通知", "刚刚", "您的快递已放至驿站"),
            listOf("银行动账", "耳刚刚", "账户余额¥8888.88"),
            listOf("系统通知", "刚刚", "日程提醒：10:00 开会"),
        )
        val guardMarkerArb = Arb.of(
            "付款给巴比馒头",
            "付款给",
            "金额",
            "正在加..",
            "正在加载",
            "添加备注",
            "转账给",
            "收钱码",
            "向我付钱",
            "确认付款",
            "立即支付",
            "待你收款",
            "确认收款",
            "已退还",
            "收款成功",
        )

        checkAll(
            config,
            dedicatedHostArb,
            genericWebHostArb,
            nonAlipayBannerArb,
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 400L, 5410L),
            guardMarkerArb,
        ) { dedicatedHost, webHost, bannerLines, merchant, cents, guardMarker ->
            val amtStr = Money.format(cents)
            val baseTexts = bannerLines + listOf(merchant, "¥$amtStr", "完成")
            val dedicatedPage = PaymentPage(
                packageName = PaymentApps.ALIPAY,
                windowId = 320,
                activity = dedicatedHost,
                texts = baseTexts,
            )

            // Without recentCashierTransition, non-Alipay banner occlusion MUST be rejected.
            PaymentPageDetector.detect(dedicatedPage, recentCashierTransition = false).shouldBeNull()

            // With recentCashierTransition=true on a dedicated Alipay result host, MUST match EXPENSE.
            val diag = PaymentPageDetector.diagnose(dedicatedPage, recentCashierTransition = true)
            diag.reason shouldBe "matched_expense"
            diag.match.shouldNotBeNull()
            diag.match!!.direction shouldBe Direction.EXPENSE
            diag.signals?.statusKind shouldBe "post_auth_occluded"
            diag.signals?.hasBannerCrossCheck shouldBe true

            // Guard markers (pre-payment / loading / pending / bare income) MUST still reject.
            val guardedPage = dedicatedPage.copy(texts = baseTexts + guardMarker)
            PaymentPageDetector.detect(guardedPage, recentCashierTransition = true).shouldBeNull()

            // Non-Alipay banner occlusion on generic web/mini-app hosts without explicit Alipay banner
            // cross-check stays rejected even when recentCashierTransition=true.
            val genericWebPage = dedicatedPage.copy(activity = webHost)
            PaymentPageDetector.detect(genericWebPage, recentCashierTransition = false).shouldBeNull()
            PaymentPageDetector.detect(genericWebPage, recentCashierTransition = true).shouldBeNull()
        }
    }

    @Test
    fun `BUG-ALI-QR-01 payee payer activities are never QR receive while PayeeQRActivity is`() = runBugProperty(
        bugId = "BUG-ALI-QR-01",
        testName = "alipay_payee_payer_vs_qr_receive_isolation",
    ) { config ->
        val qrReceiveActivity = "com.alipay.mobile.payee.ui.PayeeQRActivity"
        PaymentActivityRegistry.isQrReceiveActivity(PaymentApps.ALIPAY, qrReceiveActivity).shouldBeTrue()
        PaymentActivityRegistry.classifyActivity(PaymentApps.ALIPAY, qrReceiveActivity) shouldBe ActivityRole.QR_RECEIVE

        val payerResultActivities = listOf(
            "com.alipay.mobile.payee.ui.PayeeQRPayerPayResultActivity",
            "com.alipay.mobile.payee.ui.PayeePayResultActivity",
            "com.alipay.mobile.payee.ui.PayeeScanPayActivity",
            "com.alipay.mobile.payee.ui.PayeePaySuccessActivity",
            "com.alipay.mobile.payee.ui.PayeeTradePayActivity",
        )
        val allPayerActivities = payerResultActivities + listOf(
            "com.alipay.mobile.payee.ui.PayeeQRPayFormActivity",
        )

        checkAll(
            config,
            Arb.element(allPayerActivities),
            Arb.element(payerResultActivities),
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 400L, 5410L),
            SyntheticArbs.syntheticMerchant(),
        ) { payerAct, resultAct, cents, merchant ->
            PaymentActivityRegistry.isQrReceiveActivity(PaymentApps.ALIPAY, payerAct).shouldBeFalse()
            PaymentActivityRegistry.isAutoProbeActivity(PaymentApps.ALIPAY, payerAct).shouldBeTrue()
            PaymentActivityRegistry.classifyActivity(PaymentApps.ALIPAY, payerAct) shouldBe ActivityRole.AUTO_PROBE

            // Explicit expense result on a `.payee.` payer result host must resolve to EXPENSE,
            // never misrouted into QR-receive INCOME mode.
            val expensePage = PaymentPage(
                packageName = PaymentApps.ALIPAY,
                windowId = 330,
                activity = resultAct,
                texts = listOf("支付成功", merchant, "¥${Money.format(cents)}", "完成"),
            )
            val match = PaymentPageDetector.detect(expensePage)
            match.shouldNotBeNull()
            match.direction shouldBe Direction.EXPENSE
        }
    }

    @Test
    fun `BUG-ALI-QR-01 incoming payer banner and deposit markers never match EXPENSE while title-cropped banner still matches`() = runBugProperty(
        bugId = "BUG-ALI-QR-01",
        testName = "alipay_incoming_banner_exclusion_and_title_cropped_pattern1",
    ) { config ->
        val nowMs = Instant.parse("2026-12-24T08:10:00Z").toEpochMilli()

        // Pin exact incoming banner attack: "交易提醒：张三向你付款4.00元" must NEVER match EXPENSE.
        scanQrResultHosts.forEach { host ->
            listOf(false, true).forEach { recentCashier ->
                val incomingBannerPage = PaymentPage(
                    packageName = PaymentApps.ALIPAY,
                    windowId = 340,
                    activity = host,
                    texts = listOf("交易提醒：张三向你付款4.00元", "¥4.00", "完成"),
                )
                val match = PaymentPageDetector.detect(incomingBannerPage, nowMs = nowMs, recentCashierTransition = recentCashier)
                if (match != null) {
                    match.direction shouldNotBe Direction.EXPENSE
                }
                match.shouldBeNull()
            }
        }

        // Pin exact title-cropped banner (status bar trimmed "支付宝"/"交易提醒" on tall displays)
        // on XRiverActivity and H5TransActivity -> MUST match EXPENSE via Pattern 1.
        genericWebResultHosts.forEach { webHost ->
            val croppedPage = PaymentPage(
                packageName = PaymentApps.ALIPAY,
                windowId = 341,
                activity = webHost,
                texts = listOf("你有一笔4.00元的支出", "巴比馒头（**亮）", "¥4.00", "完成"),
            )
            val diag = PaymentPageDetector.diagnose(croppedPage, nowMs = nowMs, recentCashierTransition = false)
            diag.reason shouldBe "matched_expense"
            diag.match.shouldNotBeNull()
            diag.match!!.direction shouldBe Direction.EXPENSE
            diag.signals?.statusKind shouldBe "banner_cross_check"
            diag.signals?.hasBannerCrossCheck shouldBe true
        }

        val incomingDepositArb = Arb.of(
            "向你付款",
            "向您付款",
            "已存入余额",
            "存入余额",
            "已转入余额",
            "转入余额",
            "已到账",
            "支付宝到账",
            "收款到账",
            "二维码收款",
        )
        val incomingPrefixArb = Arb.of("交易提醒：", "动账提醒：", "支付宝：", "支付提醒：", "付款提醒：")
        val incomingVerbArb = Arb.of("向你付款", "向您付款", "向你付款成功", "向你已付款", "给你付款")
        val allowedExpenseCopyArb = Arb.of("收款方", "余额宝")
        val hostPairArb = Arb.bind(
            Arb.element(scanQrResultHosts),
            Arb.element(genericWebResultHosts),
        ) { host, webHost -> host to webHost }
        val partyPairArb = Arb.bind(
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticRecipientHandle(),
        ) { merchant, payer -> merchant to payer }
        val bannerCopyArb = Arb.bind(
            incomingPrefixArb,
            incomingVerbArb,
            incomingDepositArb,
            allowedExpenseCopyArb,
        ) { prefix, verb, depositCue, allowedCopy ->
            listOf(prefix, verb, depositCue, allowedCopy)
        }

        checkAll(
            config,
            hostPairArb,
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 100L, 400L, 5410L),
            partyPairArb,
            bannerCopyArb,
            Arb.boolean(),
        ) { (host, webHost), cents, (merchant, payer), copyParts, recentCashier ->
            val (prefix, verb, depositCue, allowedCopy) = copyParts
            val amtStr = Money.format(cents)

            // Incoming-payer banner ("交易提醒：<payer>向你付款X.XX元") must NEVER match EXPENSE.
            val incomingBannerPage = PaymentPage(
                packageName = PaymentApps.ALIPAY,
                windowId = 342,
                activity = host,
                texts = listOf("$prefix$payer$verb${amtStr}元", merchant, "¥$amtStr", "完成"),
            )
            val incomingMatch = PaymentPageDetector.detect(
                incomingBannerPage,
                nowMs = nowMs,
                recentCashierTransition = recentCashier,
            )
            if (incomingMatch != null) {
                incomingMatch.direction shouldNotBe Direction.EXPENSE
            }

            // Unambiguous incoming deposit markers suppress banner-occluded EXPENSE even with Pattern 1.
            val depositBlockedPage = PaymentPage(
                packageName = PaymentApps.ALIPAY,
                windowId = 343,
                activity = host,
                texts = listOf("你有一笔${amtStr}元的支出", depositCue, merchant, "¥$amtStr", "完成"),
            )
            val depositMatch = PaymentPageDetector.detect(
                depositBlockedPage,
                nowMs = nowMs,
                recentCashierTransition = recentCashier,
            )
            if (depositMatch != null) {
                depositMatch.direction shouldNotBe Direction.EXPENSE
            }

            // Title-cropped Pattern 1 (no "支付宝"/"交易提醒" header) still matches EXPENSE on
            // XRiverActivity / H5TransActivity and preserves legitimate expense labels ("收款方"/"余额宝").
            val croppedExpensePage = PaymentPage(
                packageName = PaymentApps.ALIPAY,
                windowId = 344,
                activity = webHost,
                texts = listOf("你有一笔${amtStr}元的支出", merchant, "¥$amtStr", allowedCopy, "完成"),
            )
            val diag = PaymentPageDetector.diagnose(
                croppedExpensePage,
                nowMs = nowMs,
                recentCashierTransition = recentCashier,
            )
            diag.reason shouldBe "matched_expense"
            diag.match.shouldNotBeNull()
            diag.match!!.direction shouldBe Direction.EXPENSE
            diag.signals?.statusKind shouldBe "banner_cross_check"

            val ocrLines = listOf(
                SyntheticArbs.ocrLine("你有一笔${amtStr}元的支出", 160, 180, 620, 44),
                SyntheticArbs.ocrLine(merchant, 280, 440, 520, 52),
                SyntheticArbs.ocrLine("¥$amtStr", 350, 540, 380, 92),
                SyntheticArbs.ocrLine(allowedCopy, 380, 920, 180, 40),
                SyntheticArbs.ocrLine("完成", 440, 1860, 200, 64),
            )
            val parsed = LocalOcrBillParser.parse(
                lines = ocrLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.ALIPAY}",
            )
            parsed.shouldNotBeNull()
            parsed.direction shouldBe Direction.EXPENSE
            parsed.amountCents shouldBe cents
            parsed.merchant shouldBe normalize(merchant)
            parsed.reliable.shouldBeTrue()
        }
    }
}
