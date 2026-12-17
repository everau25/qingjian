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
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant

class QrReceivePropertyTest {

    private data class QrHost(
        val pkg: String,
        val activity: String,
        val arrivalPrefix: String,
    )

    private val hosts = listOf(
        QrHost(PaymentApps.WECHAT, "com.tencent.mm.plugin.collect.ui.CollectMainUI", "微信收款到账"),
        QrHost(PaymentApps.ALIPAY, "com.alipay.mobile.payee.ui.PayeeQRActivity", "支付宝到账"),
    )

    @Test
    fun `BUG-CORE-09 idle fixed-amount QR and payer-in-progress screens are always rejected`() = runBugProperty(
        bugId = "BUG-CORE-09",
        testName = "idle_qr_and_paying_state_rejected",
    ) { config ->
        val amountArb = Arb.long(1L..1_000_000L).withEdgecases(100L, 1000L, 5000L)
        val countArb = Arb.int(0..999).withEdgecases(0, 1, 10)
        val extraSumArb = Arb.long(0L..1_000_000L)

        checkAll(config, Arb.element(hosts), amountArb, countArb, extraSumArb) { host, amount, count, extra ->
            val dailySum = amount + extra
            // Idle fixed-amount QR screen (no arrival cue)
            val idlePage = PaymentPage(
                packageName = host.pkg,
                windowId = 1,
                activity = host.activity,
                texts = listOf(
                    "二维码收款",
                    "扫一扫向我付钱",
                    "¥${Money.format(amount)}",
                    "今日收款${count}笔",
                    "今日合计 ¥${Money.format(dailySum)}",
                    "设置金额",
                    "保存收款码",
                ),
            )
            PaymentPageDetector.detect(idlePage).shouldBeNull()

            // Customer scanning / typing ("正在付款")
            val payingPage = PaymentPage(
                packageName = host.pkg,
                windowId = 2,
                activity = host.activity,
                texts = listOf(
                    "二维码收款",
                    "扫一扫向我付钱",
                    "顾客正在付款",
                    "${host.arrivalPrefix} ¥${Money.format(amount)}",
                    "今日收款${count}笔",
                    "今日合计 ¥${Money.format(dailySum)}",
                ),
            )
            val payingDiag = PaymentPageDetector.diagnose(payingPage)
            payingDiag.match.shouldBeNull()
            payingDiag.reason shouldBe "qr_prohibited:0"
        }
    }

    @Test
    fun `BUG-CORE-09 live arrival extracts arrival amount not daily sum and distinguishes count or payer`() = runBugProperty(
        bugId = "BUG-CORE-09",
        testName = "qr_live_arrival_amount_and_identity_distinction",
    ) { config ->
        val amountArb = Arb.long(1L..1_000_000L).withEdgecases(1000L, 1L, 9999L)
        val deltaSumArb = Arb.long(1L..500_000L).withEdgecases(100L, 3500L)
        val countArb = Arb.int(1..998).withEdgecases(1, 2, 50)
        val nowMs = Instant.parse("2026-06-15T10:00:00Z").toEpochMilli()

        checkAll(
            config,
            Arb.element(hosts),
            amountArb,
            deltaSumArb,
            countArb,
            SyntheticArbs.syntheticRecipientHandle(),
        ) { host, amount, delta, count, payerA ->
            val dailySum = amount + delta // guaranteed dailySum != amount
            val payerB = "${payerA}乙"
            val amtStr = Money.format(amount)
            val sumStr = Money.format(dailySum)

            val baseTexts = listOf(
                "二维码收款",
                "扫一扫向我付钱",
                "${host.arrivalPrefix} ¥$amtStr",
                "$payerA 已付款",
                "今日收款${count}笔",
                "今日合计 ¥$sumStr",
            )
            val page1 = PaymentPage(host.pkg, windowId = 10, activity = host.activity, texts = baseTexts + "10:01")
            val page1Repoll = PaymentPage(host.pkg, windowId = 99, activity = host.activity, texts = baseTexts + "10:02")

            val match1 = PaymentPageDetector.detect(page1, nowMs = nowMs)
            val match1Repoll = PaymentPageDetector.detect(page1Repoll, nowMs = nowMs)
            match1.shouldNotBeNull()
            match1Repoll.shouldNotBeNull()
            match1.direction shouldBe Direction.INCOME
            // Re-poll across windowId and clock ticks yields IDENTICAL eventIdentity.
            match1.eventIdentity shouldBe match1Repoll.eventIdentity

            // Parser must extract arrival amount `amount`, NEVER hijacked by `dailySum`.
            val ocrLines = listOf(
                SyntheticArbs.ocrLine("二维码收款", 320, 120, 300, 44),
                SyntheticArbs.ocrLine("扫一扫向我付钱", 300, 200, 340, 40),
                SyntheticArbs.ocrLine("${host.arrivalPrefix} ¥$amtStr", 220, 420, 500, 68),
                SyntheticArbs.ocrLine("$payerA 已付款", 260, 510, 320, 40),
                SyntheticArbs.ocrLine("今日收款${count}笔", 200, 820, 280, 40),
                SyntheticArbs.ocrLine("今日合计 ¥$sumStr", 500, 820, 340, 40),
            )
            val parsed = LocalOcrBillParser.parse(
                lines = ocrLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                origin = "payment_auto:${host.pkg}",
            )
            parsed.shouldNotBeNull()
            parsed.direction shouldBe Direction.INCOME
            parsed.amountCents shouldBe amount
            parsed.reliable.shouldBeTrue()

            // Incrementing receipt count for 2nd customer paying exact same amount MUST yield strictly distinct identity.
            val nextCountPage = PaymentPage(
                host.pkg,
                windowId = 10,
                activity = host.activity,
                texts = listOf(
                    "二维码收款",
                    "扫一扫向我付钱",
                    "${host.arrivalPrefix} ¥$amtStr",
                    "$payerA 已付款",
                    "今日收款${count + 1}笔",
                    "今日合计 ¥${Money.format(dailySum + amount)}",
                ),
            )
            val nextCountMatch = PaymentPageDetector.detect(nextCountPage, nowMs = nowMs)
            nextCountMatch.shouldNotBeNull()
            nextCountMatch.eventIdentity shouldNotBe match1.eventIdentity

            // Different payer with same amount and same count MUST yield strictly distinct identity.
            val diffPayerPage = PaymentPage(
                host.pkg,
                windowId = 10,
                activity = host.activity,
                texts = listOf(
                    "二维码收款",
                    "扫一扫向我付钱",
                    "${host.arrivalPrefix} ¥$amtStr",
                    "$payerB 已付款",
                    "今日收款${count}笔",
                    "今日合计 ¥$sumStr",
                ),
            )
            val diffPayerMatch = PaymentPageDetector.detect(diffPayerPage, nowMs = nowMs)
            diffPayerMatch.shouldNotBeNull()
            diffPayerMatch.eventIdentity shouldNotBe match1.eventIdentity
        }
    }
}
