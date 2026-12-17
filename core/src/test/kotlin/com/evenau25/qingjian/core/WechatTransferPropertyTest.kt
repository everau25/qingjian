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
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class WechatTransferPropertyTest {
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    @Test
    fun `BUG-CORE-07 incoming pending WeChat transfer never cross-matches outgoing regex`() = runBugProperty(
        bugId = "BUG-CORE-07",
        testName = "pending_incoming_transfer_never_matches_outgoing",
    ) { config ->
        val pendingHeader = Arb.of("待收款", "待你收款", "待你确认收款", "待收款，请确认收款")
        val hostActivity = Arb.of(
            PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
            PaymentActivityRegistry.WECHAT_REMITTANCE_DETAIL,
        )
        val distractor = Arb.of("24小时内未确认将退还对方", "转账说明：聚餐", "查看详情", "立即收款")

        checkAll(
            config,
            pendingHeader,
            SyntheticArbs.realisticBillCents().withEdgecases(100L),
            hostActivity,
            distractor,
            Arb.int(),
        ) { header, cents, activity, extra, seed ->
            val lines = listOf(header, "¥${Money.format(cents)}", "确认收款", extra)
                .shuffled(kotlin.random.Random(seed))
            val joined = lines.joinToString("|")

            OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_STATUS.matches(joined).shouldBeFalse()
            OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_INLINE.containsMatchIn(joined).shouldBeFalse()
            OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_ANY.containsMatchIn(joined).shouldBeFalse()
            lines.forEach { line ->
                val compact = line.replace(" ", "")
                OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_STATUS.matches(compact).shouldBeFalse()
                OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_INLINE.containsMatchIn(compact).shouldBeFalse()
                OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_CAPTURE.matches(compact).shouldBeFalse()
            }

            val page = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 10,
                activity = activity,
                texts = lines,
            )
            PaymentPageDetector.isPendingWechatReceipt(page).shouldBeTrue()
            PaymentPageDetector.detect(page).shouldBeNull()
        }
    }

    @Test
    fun `BUG-CORE-07 valid outgoing awaiting recipient matches EXPENSE only on outgoing host`() = runBugProperty(
        bugId = "BUG-CORE-07",
        testName = "outgoing_awaiting_recipient_host_isolation",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.syntheticRecipientHandle(),
            SyntheticArbs.realisticBillCents(),
        ) { recipient, cents ->
            val texts = listOf(
                "待${recipient}确认收款",
                "¥${Money.format(cents)}",
                "1天内对方未确认，将退还给你",
                "完成",
            )
            val outgoingPage = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 11,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = texts,
            )
            PaymentPageDetector.isPendingWechatReceipt(outgoingPage).shouldBeFalse()
            val match = PaymentPageDetector.detect(outgoingPage)
            match.shouldNotBeNull()
            match.direction shouldBe Direction.EXPENSE

            // Same texts on RemittanceDetailUI or ChattingMainUI MUST return null.
            val detailPage = outgoingPage.copy(activity = PaymentActivityRegistry.WECHAT_REMITTANCE_DETAIL)
            PaymentPageDetector.detect(detailPage).shouldBeNull()

            val chatPage = outgoingPage.copy(activity = "com.tencent.mm.ui.chatting.ChattingMainUI")
            PaymentPageDetector.detect(chatPage).shouldBeNull()
        }
    }

    @Test
    fun `BUG-CORE-08 two-column timestamps select receive time and enforce 10min recency gate`() = runBugProperty(
        bugId = "BUG-CORE-08",
        testName = "wechat_income_two_column_time_and_10min_recency",
    ) { config ->
        val zone = ZoneId.systemDefault()
        val nowMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()
        val sendAgeArb = Arb.long(15 * 60_000L..12 * 3600_000L)
        val recvAgeArb = Arb.long(0L..12 * 60_000L)
            .withEdgecases(0L, 60_000L, 599_000L, 600_000L, 601_000L, 660_000L)

        checkAll(
            config,
            sendAgeArb,
            recvAgeArb,
            SyntheticArbs.realisticBillCents(),
            Arb.boolean(),
        ) { sendAgeMs, recvAgeMs, cents, recentTransition ->
            // Truncate to whole seconds so formatted OCR timestamp matches exact epoch ms.
            val sendMs = ((nowMs - sendAgeMs) / 1000L) * 1000L
            val recvMs = ((nowMs - recvAgeMs) / 1000L) * 1000L
            val sendText = Instant.ofEpochMilli(sendMs).atZone(zone).format(fmt)
            val recvText = Instant.ofEpochMilli(recvMs).atZone(zone).format(fmt)
            val promoCents = cents + 12_345L

            val texts = listOf(
                "你已收钱",
                "¥${Money.format(cents)}",
                "已存入零钱",
                "零钱通转入最高立享 ${Money.format(promoCents)}元",
                "转账时间",
                "收钱时间",
                sendText,
                recvText,
            )
            PaymentPageDetector.receivedTimeMs(texts) shouldBe recvMs

            val page = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 20,
                activity = PaymentActivityRegistry.WECHAT_REMITTANCE_DETAIL,
                texts = texts,
            )
            val diag = PaymentPageDetector.diagnose(
                page = page,
                nowMs = nowMs,
                recentReceiptTransition = recentTransition,
            )
            val age = kotlin.math.abs(nowMs - recvMs)
            if (age <= PaymentPageDetector.WECHAT_INCOME_RECENCY_WINDOW_MS || recentTransition) {
                diag.reason shouldBe "matched_income"
                diag.match.shouldNotBeNull()
                diag.match!!.direction shouldBe Direction.INCOME
            } else {
                diag.reason shouldBe "stale_income_time"
                diag.match.shouldBeNull()
            }
        }
    }

    @Test
    fun `BUG-CORE-08 WeChat 8_0_79 OCR artifacts parse exact income while sender views are rejected`() = runBugProperty(
        bugId = "BUG-CORE-08",
        testName = "wechat_8079_artifacts_and_sender_view_rejection",
    ) { config ->
        val statusVariant = Arb.element("已收钱", "己收钱", "你已收钱", "你己收钱", "已收款", "己收款")
        val nowMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()

        checkAll(
            config,
            statusVariant,
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 100L, 5410L),
            SyntheticArbs.syntheticRecipientHandle(),
        ) { status, cents, senderPrefix ->
            val amtStr = Money.format(cents)
            // 8.0.79 artifacts: 己收钱, Y0.01, split ["已存入", "零钱"], 账单服务, 零钱通 promo
            val texts = listOf(
                status,
                "Y$amtStr",
                "已存入",
                "零钱",
                "零钱通年化收益1.85%",
                "账单服务",
            )
            val page = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 21,
                activity = PaymentActivityRegistry.WECHAT_REMITTANCE_DETAIL,
                texts = texts,
            )
            val diag = PaymentPageDetector.diagnose(page, nowMs = nowMs)
            diag.reason shouldBe "matched_income"
            diag.match.shouldNotBeNull()
            diag.match!!.direction shouldBe Direction.INCOME

            // Parser also extracts exact cents and INCOME direction from split Y-glyph lines.
            val ocrLines = listOf(
                SyntheticArbs.ocrLine(status, 360, 260, 260, 50),
                SyntheticArbs.ocrLine("Y$amtStr", 320, 340, 320, 88),
                SyntheticArbs.ocrLine("已存入", 340, 460, 120, 40),
                SyntheticArbs.ocrLine("零钱", 470, 460, 90, 40),
                SyntheticArbs.ocrLine("零钱通 1.85%", 260, 620, 300, 40),
                SyntheticArbs.ocrLine("账单服务", 360, 720, 180, 40),
            )
            val parsed = LocalOcrBillParser.parse(
                lines = ocrLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            parsed.shouldNotBeNull()
            parsed.direction shouldBe Direction.INCOME
            parsed.amountCents shouldBe cents
            parsed.reliable.shouldBeTrue()

            // Sender view ("${P}已收钱", P != "你") MUST NEVER match INCOME.
            val senderPage = page.copy(
                texts = listOf("${senderPrefix}已收钱", "¥$amtStr", "已存入零钱"),
            )
            val senderDiag = PaymentPageDetector.diagnose(senderPage, nowMs = nowMs)
            senderDiag.match.shouldBeNull()

            // Non-2-decimal Y-prefixed tokens never match as valid amount.
            val badYPage = page.copy(
                texts = listOf(status, "Y123", "已存入", "零钱"),
            )
            PaymentPageDetector.detect(badYPage, nowMs = nowMs).shouldBeNull()
        }
    }
}
