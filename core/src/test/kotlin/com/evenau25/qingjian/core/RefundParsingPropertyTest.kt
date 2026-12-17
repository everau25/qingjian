/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class RefundParsingPropertyTest {
    private val zone = ZoneId.systemDefault()
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val capturedAt = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()
    private val origPayAt = Instant.parse("2026-06-14T09:15:00Z").toEpochMilli()
    private val refundAt = Instant.parse("2026-06-15T10:30:00Z").toEpochMilli()

    @Test
    fun `BUG-CORE-14 automatic flag decoupling rejects order-only screens when automatic=true and livePaymentAt=null`() = runBugProperty(
        bugId = "BUG-CORE-14",
        testName = "automatic_flag_decoupling",
    ) { config ->
        checkAll(config, SyntheticArbs.syntheticMerchant(), SyntheticArbs.realisticBillCents()) { merchant, cents ->
            val orderOnlyLines = listOf(
                SyntheticArbs.ocrLine(merchant, 120, 220, 420, 44),
                SyntheticArbs.ocrLine("实付款 ¥${Money.format(cents)}", 120, 340, 420, 48),
                SyntheticArbs.ocrLine("查看物流", 120, 480, 220, 40),
            )
            // Queued automatic capture without livePaymentAt must NOT fall into manualExpense.
            LocalOcrBillParser.parse(
                lines = orderOnlyLines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                livePaymentAt = null,
                expenseOnly = false,
                origin = "payment_auto:${PaymentApps.TAOBAO}",
                automatic = true,
            ).shouldBeNull()

            // Explicit manual capture (shake/import) accepts the same order receipt.
            val manual = LocalOcrBillParser.parse(
                lines = orderOnlyLines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                livePaymentAt = null,
                expenseOnly = false,
                origin = "shake:${PaymentApps.TAOBAO}",
                automatic = false,
            )
            manual.shouldNotBeNull()
            manual.amountCents shouldBe cents
            manual.reliable.shouldBeTrue()
        }
    }

    @Test
    fun `BUG-CORE-14 cumulative refund computes exact net cents across glyph variants and rejects ref greater than orig`() = runBugProperty(
        bugId = "BUG-CORE-14",
        testName = "cumulative_refund_bounds_and_glyphs",
    ) { config ->
        val origArb = SyntheticArbs.positiveCents(Money.MAX_CENTS)
        val glyphArb = Arb.element("金额", "金額", "金额額")
        val providerArb = Arb.element(PaymentApps.WECHAT to "wechat", PaymentApps.ALIPAY to "alipay")

        checkAll(
            config,
            origArb,
            Arb.long(0L..1000L),
            glyphArb,
            providerArb,
            SyntheticArbs.syntheticTxId(),
        ) { orig, ratioBucket, glyph, (pkg, expectedProvider), txId ->
            val ref = when (ratioBucket) {
                0L -> 1L
                1L -> orig
                else -> ((orig - 1L).coerceAtLeast(0L) * (ratioBucket % 100L) / 100L).coerceIn(1L, orig)
            }
            val payTimeStr = Instant.ofEpochMilli(origPayAt).atZone(zone).format(fmt)
            val lines = listOf(
                SyntheticArbs.ocrLine("已部分退款", 320, 180, 300, 48),
                SyntheticArbs.ocrLine("青禾茶舍1号", 320, 260, 320, 44),
                SyntheticArbs.ocrLine("原付款$glyph：¥${Money.format(orig)}", 120, 360, 620, 44),
                SyntheticArbs.ocrLine("累计退款$glyph：¥${Money.format(ref)}", 120, 430, 620, 44),
                SyntheticArbs.ocrLine("原支付时间：$payTimeStr", 120, 500, 620, 42),
                SyntheticArbs.ocrLine("交易单号：$txId", 120, 570, 620, 42),
            )
            val parsed = LocalOcrBillParser.parse(
                lines = lines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                origin = "shake:$pkg",
                automatic = false,
            )
            parsed.shouldNotBeNull()
            parsed.direction shouldBe Direction.EXPENSE
            parsed.amountCents shouldBe (orig - ref)
            parsed.reliable.shouldBeTrue()
            parsed.refund shouldBe RefundInfo(
                provider = expectedProvider,
                originalAmountCents = orig,
                refundedCents = ref,
                mode = "cumulative",
                refundId = null,
            )

            // Excessive refund (ref > orig) MUST yield refund == null and reliable == false.
            if (orig < Money.MAX_CENTS) {
                val excessRef = orig + 1L
                val excessLines = listOf(
                    SyntheticArbs.ocrLine("已部分退款", 320, 180, 300, 48),
                    SyntheticArbs.ocrLine("原付款$glyph：¥${Money.format(orig)}", 120, 360, 620, 44),
                    SyntheticArbs.ocrLine("累计退款$glyph：¥${Money.format(excessRef)}", 120, 430, 620, 44),
                    SyntheticArbs.ocrLine("原支付时间：$payTimeStr", 120, 500, 620, 42),
                    SyntheticArbs.ocrLine("交易单号：$txId", 120, 570, 620, 42),
                )
                val excessParsed = LocalOcrBillParser.parse(
                    lines = excessLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = capturedAt,
                    origin = "shake:$pkg",
                    automatic = false,
                )
                excessParsed.shouldNotBeNull()
                excessParsed.refund.shouldBeNull()
                excessParsed.reliable.shouldBeFalse()
            }
        }
    }

    @Test
    fun `BUG-CORE-14 single refund requires refundId and never reuses refund time as original payment time`() = runBugProperty(
        bugId = "BUG-CORE-14",
        testName = "single_refund_id_and_timestamp_isolation",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.realisticBillCents().withEdgecases(5000L, 1990L),
            SyntheticArbs.syntheticTxId(),
            SyntheticArbs.syntheticTxId(),
        ) { orig, txId, rawRefId ->
            val ref = (orig / 2L).coerceAtLeast(1L)
            val refundId = "RF$rawRefId"
            val payTimeStr = Instant.ofEpochMilli(origPayAt).atZone(zone).format(fmt)
            val refTimeStr = Instant.ofEpochMilli(refundAt).atZone(zone).format(fmt)

            // Valid single refund with refundId and distinct 原支付时间 vs 退款时间
            val validLines = listOf(
                SyntheticArbs.ocrLine("退款成功", 340, 180, 260, 48),
                SyntheticArbs.ocrLine("原付款金额：¥${Money.format(orig)}", 120, 320, 600, 44),
                SyntheticArbs.ocrLine("本次退款金额：¥${Money.format(ref)}", 120, 390, 600, 44),
                SyntheticArbs.ocrLine("原支付时间：$payTimeStr", 120, 460, 600, 42),
                SyntheticArbs.ocrLine("退款时间：$refTimeStr", 120, 530, 600, 42),
                SyntheticArbs.ocrLine("原交易单号：$txId", 120, 600, 600, 42),
                SyntheticArbs.ocrLine("退款单号：$refundId", 120, 670, 600, 42),
            )
            val valid = LocalOcrBillParser.parse(
                lines = validLines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                origin = "shake:${PaymentApps.ALIPAY}",
                automatic = false,
            )
            valid.shouldNotBeNull()
            valid.reliable.shouldBeTrue()
            valid.occurredAt shouldBe origPayAt
            valid.refund shouldBe RefundInfo("alipay", orig, ref, mode = "single", refundId = refundId)

            // Missing refundId -> refund == null and unreliable
            val noIdLines = validLines.filterNot { it.text.startsWith("退款单号") }
            val missingId = LocalOcrBillParser.parse(
                lines = noIdLines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                origin = "shake:${PaymentApps.ALIPAY}",
                automatic = false,
            )
            missingId.shouldNotBeNull()
            missingId.refund.shouldBeNull()
            missingId.reliable.shouldBeFalse()

            // Only 退款时间 (no 原支付时间) -> NEVER reuses refundAt as occurredAt!
            val noOrigTimeLines = validLines.filterNot { it.text.startsWith("原支付时间") }
            val noOrigTime = LocalOcrBillParser.parse(
                lines = noOrigTimeLines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                origin = "shake:${PaymentApps.ALIPAY}",
                automatic = false,
            )
            noOrigTime.shouldNotBeNull()
            noOrigTime.timeExplicit.shouldBeFalse()
            noOrigTime.reliable.shouldBeFalse()
            (noOrigTime.occurredAt == refundAt).shouldBeFalse()
        }
    }

    @Test
    fun `BUG-CORE-14 pending closed standalone refund rejected while normal paid order with refund button succeeds`() = runBugProperty(
        bugId = "BUG-CORE-14",
        testName = "rejection_states_and_service_button_safety",
    ) { config ->
        val rejectedStatusArb = Arb.of(
            "退款处理中", "退款申请中", "退款审核中", "退款中", "待退款",
            "退款失败", "交易已关闭", "订单已关闭", "订单已取消", "已全额退款",
        )
        checkAll(config, rejectedStatusArb, SyntheticArbs.realisticBillCents()) { status, cents ->
            val raw = "$status\n实付款：¥${Money.format(cents)}"
            TransactionRejection.reason(raw).shouldNotBeNull()
            val lines = listOf(
                SyntheticArbs.ocrLine(status, 320, 200, 300, 48),
                SyntheticArbs.ocrLine("实付款 ¥${Money.format(cents)}", 240, 340, 440, 52),
            )
            LocalOcrBillParser.parse(
                lines = lines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                origin = "shake:${PaymentApps.WECHAT}",
                automatic = false,
            ).shouldBeNull()
        }

        // Standalone refund arrival receipt (no original payment total) is rejected.
        val standaloneRaw = "退款成功\n¥39.90\n退款方式：原路退回\n查看原账单"
        StandaloneRefundReceipt.matches(standaloneRaw).shouldBeTrue()
        TransactionRejection.reason(standaloneRaw).shouldNotBeNull()

        // Normal paid order containing "申请退款" or "极速退款" action buttons must still parse cleanly!
        val serviceButtonArb = Arb.of("申请退款", "极速退款")
        checkAll(config, serviceButtonArb, SyntheticArbs.realisticBillCents()) { btn, cents ->
            val lines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 200, 260, 48),
                SyntheticArbs.ocrLine("青禾书屋1号", 320, 280, 320, 44),
                SyntheticArbs.ocrLine("实付款 ¥${Money.format(cents)}", 260, 380, 440, 56),
                SyntheticArbs.ocrLine(btn, 720, 720, 220, 44),
            )
            TransactionRejection.reason(lines.joinToString("\n") { it.text }).shouldBeNull()
            val parsed = LocalOcrBillParser.parse(
                lines = lines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                livePaymentAt = capturedAt,
                origin = "payment_auto:${PaymentApps.TAOBAO}",
            )
            parsed.shouldNotBeNull()
            parsed.amountCents shouldBe cents
            parsed.reliable.shouldBeTrue()
        }
    }
}
