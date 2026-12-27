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
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldNotStartWith
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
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

    @Test
    fun `BUG-WX-QR-01 WeChat heads-up banner occluding payment result matches EXPENSE and parses exact merchant`() = runBugProperty(
        bugId = "BUG-WX-QR-01",
        testName = "wechat_headsup_banner_occluded_qr_expense_and_parser",
    ) { config ->
        val nowMs = Instant.parse("2026-12-24T08:02:30Z").toEpochMilli()

        // Pin exact seq 24 / 25 / 28 frames captured from ColorOS heads-up banner occlusion.
        val exactSeqFrames = listOf(
            listOf("微信支付", "耳刚刚", "Ce", "[3条]微信支付：已支付¥4.00", "巴比馒头（**亮）", "¥4.00", "完成"),
            listOf("耳刚刚", "微信支付", "[3条]微信支付：已支付¥4.00", "巴比馒头（**亮）", "¥4.00", "完成"),
        )
        exactSeqFrames.forEachIndexed { idx, frameTexts ->
            listOf(false, true).forEach { recentCashier ->
                val diag = PaymentPageDetector.diagnose(
                    page = PaymentPage(
                        packageName = PaymentApps.WECHAT,
                        windowId = 240 + idx,
                        activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                        texts = frameTexts,
                    ),
                    nowMs = nowMs,
                    recentCashierTransition = recentCashier,
                )
                diag.reason shouldBe "matched_expense"
                diag.match.shouldNotBeNull()
                diag.match!!.direction shouldBe Direction.EXPENSE
                diag.signals?.hasBannerCrossCheck shouldBe true
                diag.signals?.statusKind shouldBe "banner_cross_check"
            }
        }
        val exactSeq25OcrLines = listOf(
            SyntheticArbs.ocrLine("耳刚刚", 760, 120, 140, 38),
            SyntheticArbs.ocrLine("微信支付", 180, 120, 200, 42),
            SyntheticArbs.ocrLine("[3条]微信支付：已支付¥4.00", 180, 180, 620, 44),
            SyntheticArbs.ocrLine("巴比馒头（**亮）", 300, 440, 480, 52),
            SyntheticArbs.ocrLine("¥4.00", 360, 540, 360, 92),
            SyntheticArbs.ocrLine("完成", 440, 1860, 200, 64),
        )
        val exactParsed = LocalOcrBillParser.parse(
            lines = exactSeq25OcrLines,
            width = 1080,
            height = 2400,
            capturedAt = nowMs,
            livePaymentAt = nowMs,
            expenseOnly = true,
            origin = "payment_auto:${PaymentApps.WECHAT}",
        )
        exactParsed.shouldNotBeNull()
        exactParsed.direction shouldBe Direction.EXPENSE
        exactParsed.amountCents shouldBe 400L
        exactParsed.merchant shouldBe "巴比馒头(**亮)"
        exactParsed.reliable.shouldBeTrue()

        val resultHostArb = Arb.of(
            PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
            PaymentActivityRegistry.WECHAT_LITE_RESULT,
            PaymentActivityRegistry.WECHAT_LITE_OPAQUE_RESULT,
            "com.tencent.mm.plugin.remittance.ui.RemittanceResultNewUI",
            "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI",
        )
        val merchantArb = Arb.choice(
            Arb.of("巴比馒头（**亮）", "巴比馒头(**亮)", "青禾早点（**鑫）", "星澜小厨(**鑫)"),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticMerchant().map { "$it（**鑫）" },
            SyntheticArbs.syntheticRecipientHandle().map { "$it（**鑫）" },
            SyntheticArbs.syntheticRecipientHandle().map { "$it(**鑫)" },
        )
        val bannerCountArb = Arb.int(1..9).withEdgecases(1, 3, 9)

        checkAll(
            config,
            resultHostArb,
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 100L, 400L, 5410L, 999_999L),
            bannerCountArb,
            merchantArb,
            Arb.boolean(),
        ) { activity, cents, count, merchant, recentCashier ->
            val amtStr = Money.format(cents)
            val bannerLine = "[${count}条]微信支付：已支付¥$amtStr"
            val page = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 250,
                activity = activity,
                texts = listOf("耳刚刚", "微信支付", bannerLine, merchant, "¥$amtStr", "完成"),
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
                SyntheticArbs.ocrLine("耳刚刚", 760, 120, 140, 38),
                SyntheticArbs.ocrLine("微信支付", 180, 120, 200, 42),
                SyntheticArbs.ocrLine(bannerLine, 180, 180, 660, 44),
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
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            parsed.shouldNotBeNull()
            parsed.direction shouldBe Direction.EXPENSE
            parsed.amountCents shouldBe cents
            parsed.merchant shouldBe normalize(merchant)
            parsed.merchant shouldNotBe "耳刚刚"
            parsed.merchant shouldNotBe "微信支付"
            parsed.merchant shouldNotStartWith "["
            parsed.merchant shouldNotContain "已支付"
            parsed.reliable.shouldBeTrue()

            // Even when banner lines sit directly above the header amount with no merchant row,
            // parser must fall back to "微信支出" and never leak banner chrome as merchant.
            val noMerchantLines = listOf(
                SyntheticArbs.ocrLine("耳刚刚", 440, 340, 200, 38),
                SyntheticArbs.ocrLine("微信支付", 420, 390, 240, 42),
                SyntheticArbs.ocrLine(bannerLine, 220, 445, 640, 44),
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
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            fallbackParsed.shouldNotBeNull()
            fallbackParsed.amountCents shouldBe cents
            fallbackParsed.merchant shouldBe "微信支出"
        }
    }

    @Test
    fun `BUG-WX-QR-01 RemittanceAdapterUI chat-list trap is never auto-probed or detected`() = runBugProperty(
        bugId = "BUG-WX-QR-01",
        testName = "remittance_adapter_chat_list_trap_rejected",
    ) { config ->
        val adapterActivity = "com.tencent.mm.plugin.remittance.ui.RemittanceAdapterUI"
        PaymentActivityRegistry.isAutoProbeActivity(PaymentApps.WECHAT, adapterActivity).shouldBeFalse()

        val exactSeq5Texts = listOf(
            "微信(2)",
            "公众号",
            "服务号",
            "微信支付",
            "昨天",
            "已支付¥1.00",
            "微信运动",
        )
        PaymentPageDetector.detect(
            PaymentPage(PaymentApps.WECHAT, windowId = 5, activity = adapterActivity, texts = exactSeq5Texts),
        ).shouldBeNull()

        val chatHostArb = Arb.of(adapterActivity, PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT)
        val unreadArb = Arb.int(1..99).withEdgecases(2, 99)

        checkAll(
            config,
            chatHostArb,
            SyntheticArbs.realisticBillCents().withEdgecases(100L, 400L),
            unreadArb,
            Arb.boolean(),
            Arb.boolean(),
        ) { host, cents, unread, appendDone, recentCashier ->
            val texts = buildList {
                add("微信($unread)")
                add("公众号")
                add("服务号")
                add("微信支付")
                add("昨天")
                add("已支付¥${Money.format(cents)}")
                add("微信运动")
                if (appendDone) add("完成")
            }
            val page = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 50,
                activity = host,
                texts = texts,
            )
            PaymentPageDetector.detect(page, recentCashierTransition = recentCashier).shouldBeNull()
        }
    }

    @Test
    fun `BUG-WX-QR-01 mismatched stale WeChat banner amount vs body amount is always rejected`() = runBugProperty(
        bugId = "BUG-WX-QR-01",
        testName = "mismatched_wechat_banner_amount_rejected",
    ) { config ->
        // Pin exact stale ¥12.00 banner vs ¥4.00 body.
        val pinnedTexts = listOf(
            "耳刚刚",
            "微信支付",
            "[3条]微信支付：已支付¥12.00",
            "巴比馒头（**亮）",
            "¥4.00",
            "完成",
        )
        listOf(false, true).forEach { recentCashier ->
            PaymentPageDetector.detect(
                PaymentPage(
                    packageName = PaymentApps.WECHAT,
                    windowId = 260,
                    activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                    texts = pinnedTexts,
                ),
                recentCashierTransition = recentCashier,
            ).shouldBeNull()
        }

        val deltaArb = Arb.long(1L..50_000L).withEdgecases(1L, 100L, 800L)
        checkAll(
            config,
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 400L, 1200L),
            deltaArb,
            Arb.boolean(),
            Arb.int(1..9),
            SyntheticArbs.syntheticMerchant(),
            Arb.boolean(),
        ) { bodyCents, delta, addDelta, count, merchant, recentCashier ->
            val bannerCents = if (addDelta || bodyCents <= delta) bodyCents + delta else bodyCents - delta
            val page = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 261,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = listOf(
                    "耳刚刚",
                    "微信支付",
                    "[${count}条]微信支付：已支付¥${Money.format(bannerCents)}",
                    merchant,
                    "¥${Money.format(bodyCents)}",
                    "完成",
                ),
            )
            PaymentPageDetector.detect(page, recentCashierTransition = recentCashier).shouldBeNull()
        }
    }

    @Test
    fun `BUG-WX-QR-01 non-WeChat banner occlusion requires recentCashierTransition and rejects pre-payment or pending markers`() = runBugProperty(
        bugId = "BUG-WX-QR-01",
        testName = "non_wechat_banner_post_auth_gate_and_guardrails",
    ) { config ->
        val nonWechatBannerArb = Arb.of(
            listOf("好友消息", "耳刚刚", "中午一起吃饭吗"),
            listOf("短信通知", "刚刚", "您的快递已放至驿站"),
            listOf("银行动账提醒", "耳刚刚", "账户余额¥8888.88"),
            listOf("系统通知", "刚刚", "日程提醒：10:00 开会"),
        )
        val prePaymentOrPendingMarkerArb = Arb.of(
            "付款给巴比馒头",
            "付款给",
            "金额",
            "正在加..",
            "正在加载",
            "添加备注",
            "转账给",
            "待你收款",
            "待你确认收款",
            "待确认收款",
            "确认收款",
            "待收款",
            "24小时内未确认",
            "已退还",
            "立即退还",
            "已存入零钱",
            "已收钱",
        )

        checkAll(
            config,
            nonWechatBannerArb,
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 400L, 5410L),
            prePaymentOrPendingMarkerArb,
        ) { bannerLines, merchant, cents, guardMarker ->
            val amtStr = Money.format(cents)
            val basePage = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 270,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = bannerLines + listOf(merchant, "¥$amtStr", "完成"),
            )
            // Without recentCashierTransition, non-WeChat occlusion MUST be rejected.
            PaymentPageDetector.detect(basePage, recentCashierTransition = false).shouldBeNull()

            // With recentCashierTransition=true, post-auth occluded completion MUST match EXPENSE.
            val diag = PaymentPageDetector.diagnose(basePage, recentCashierTransition = true)
            diag.reason shouldBe "matched_expense"
            diag.match.shouldNotBeNull()
            diag.match!!.direction shouldBe Direction.EXPENSE
            diag.signals?.statusKind shouldBe "post_auth_occluded"
            diag.signals?.hasBannerCrossCheck shouldBe true

            // Adding ANY pre-payment, loading, or pending/income guard marker MUST reject EXPENSE
            // even when recentCashierTransition=true.
            val guardedPage = basePage.copy(texts = basePage.texts + guardMarker)
            PaymentPageDetector.detect(guardedPage, recentCashierTransition = true).shouldBeNull()

            // Full income markers on UIPageFragmentActivity must never be misclassified as EXPENSE.
            val incomePage = basePage.copy(texts = basePage.texts + listOf("已收钱", "已存入零钱"))
            val incomeMatch = PaymentPageDetector.detect(incomePage, recentCashierTransition = true)
            if (incomeMatch != null) {
                incomeMatch.direction shouldBe Direction.INCOME
            }
        }
    }

    @Test
    fun `P1-7 WeChat Alipay and ABC normalize decorated status lines and bare LQT copy never blocks occluded WeChat expenses`() =
        runBugProperty(
            bugId = "P1-7",
            testName = "decorated_status_lines_and_lqt_deposit_guard",
        ) { config ->
            val leadingDecoArb = Arb.of("✓", "✅", "✔", "·", " ")
            val trailingDecoArb = Arb.of("!", "！", "。", ">", "》")
            val lqtExpenseLineArb = Arb.of("支付方式：零钱通", "零钱通", "零钱通年化收益1.85%", "零钱通转入享好礼")
            val realLqtDepositArb = Arb.of("已存入零钱通", "存入零钱通", "进入零钱通", "已存入零钱")
            val nowMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()

            checkAll(
                config,
                leadingDecoArb,
                trailingDecoArb,
                lqtExpenseLineArb,
                realLqtDepositArb,
                SyntheticArbs.realisticBillCents().withEdgecases(100L, 1890L, 5410L),
            ) { lead, trail, lqtExpenseLine, realDepositLine, cents ->
                val amtStr = Money.format(cents)

                // 1. Decorated status lines in WeChat (expense, transfer income, outgoing transfer).
                val wxExpense = PaymentPageDetector.diagnose(
                    PaymentPage(
                        packageName = PaymentApps.WECHAT,
                        windowId = 301,
                        activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                        texts = listOf("${lead}支付成功${trail}", "星河咖啡", "¥$amtStr", "完成"),
                    ),
                    nowMs = nowMs,
                )
                wxExpense.reason shouldBe "matched_expense"
                wxExpense.match.shouldNotBeNull().amountCents shouldBe cents

                val wxIncome = PaymentPageDetector.diagnose(
                    PaymentPage(
                        packageName = PaymentApps.WECHAT,
                        windowId = 302,
                        activity = PaymentActivityRegistry.WECHAT_REMITTANCE_DETAIL,
                        texts = listOf("${lead}你已收钱${trail}", "¥$amtStr", realDepositLine),
                    ),
                    nowMs = nowMs,
                )
                wxIncome.reason shouldBe "matched_income"
                wxIncome.match.shouldNotBeNull().direction shouldBe Direction.INCOME

                val wxOutgoing = PaymentPageDetector.diagnose(
                    PaymentPage(
                        packageName = PaymentApps.WECHAT,
                        windowId = 303,
                        activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                        texts = listOf("${lead}待小王确认收款${trail}", "¥$amtStr", "完成"),
                    ),
                    nowMs = nowMs,
                )
                wxOutgoing.reason shouldBe "matched_expense"
                wxOutgoing.match.shouldNotBeNull().direction shouldBe Direction.EXPENSE

                // 2. Decorated status lines in Alipay (expense + income).
                val aliExpense = PaymentPageDetector.diagnose(
                    PaymentPage(
                        packageName = PaymentApps.ALIPAY,
                        windowId = 304,
                        activity = "com.alipay.android.msp.ui.views.MspContainerActivity",
                        texts = listOf("${lead}付款成功${trail}", "星河咖啡", "¥$amtStr", "完成"),
                    ),
                    nowMs = nowMs,
                )
                aliExpense.reason shouldBe "matched_expense"
                aliExpense.match.shouldNotBeNull().amountCents shouldBe cents

                val aliIncome = PaymentPageDetector.diagnose(
                    PaymentPage(
                        packageName = PaymentApps.ALIPAY,
                        windowId = 305,
                        activity = "com.alipay.android.msp.ui.views.MspContainerActivity",
                        texts = listOf("${lead}收款成功${trail}", "已存入余额", "¥$amtStr"),
                    ),
                    nowMs = nowMs,
                )
                aliIncome.reason shouldBe "matched_income"
                aliIncome.match.shouldNotBeNull().direction shouldBe Direction.INCOME

                // 3. Decorated status lines in ABC Bank (expense + income).
                val abcExpense = PaymentPageDetector.diagnose(
                    PaymentPage(
                        packageName = PaymentApps.ABC_BANK,
                        windowId = 306,
                        activity = "com.abchina.mbank.activity.WebActivity",
                        texts = listOf("${lead}转账成功${trail}", "交易金额", "¥$amtStr"),
                    ),
                    nowMs = nowMs,
                )
                abcExpense.reason shouldBe "matched_expense"
                abcExpense.match.shouldNotBeNull().amountCents shouldBe cents

                val abcIncome = PaymentPageDetector.diagnose(
                    PaymentPage(
                        packageName = PaymentApps.ABC_BANK,
                        windowId = 307,
                        activity = "com.abchina.mbank.activity.WebActivity",
                        texts = listOf("${lead}收款到账${trail}", "到账金额", "¥$amtStr"),
                    ),
                    nowMs = nowMs,
                )
                abcIncome.reason shouldBe "matched_income"
                abcIncome.match.shouldNotBeNull().direction shouldBe Direction.INCOME

                // 4. Bare 零钱通 (payment method or promo footer) MUST NOT block banner-occluded WeChat expense.
                val occludedLqtPage = PaymentPage(
                    packageName = PaymentApps.WECHAT,
                    windowId = 308,
                    activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                    texts = listOf(
                        "微信支付：已支付¥$amtStr",
                        "星河咖啡",
                        "¥$amtStr",
                        lqtExpenseLine,
                        "完成",
                    ),
                )
                val occludedDiag = PaymentPageDetector.diagnose(occludedLqtPage, nowMs = nowMs)
                occludedDiag.reason shouldBe "matched_expense"
                occludedDiag.match.shouldNotBeNull().amountCents shouldBe cents

                // 5. Bare 零钱通 promo line alone without real deposit phrase must NOT fake deposit marker for income.
                val fakeIncomeDiag = PaymentPageDetector.diagnose(
                    PaymentPage(
                        packageName = PaymentApps.WECHAT,
                        windowId = 309,
                        activity = PaymentActivityRegistry.WECHAT_REMITTANCE_DETAIL,
                        texts = listOf("你已收钱", "¥$amtStr", "零钱通年化收益1.85%"),
                    ),
                    nowMs = nowMs,
                )
                fakeIncomeDiag.reason shouldBe "no_deposit_marker"
                fakeIncomeDiag.match.shouldBeNull()

                // 6. Explicit deposit into 零钱通 STILL blocks occluded expense misclassification.
                val realDepositOccluded = PaymentPage(
                    packageName = PaymentApps.WECHAT,
                    windowId = 310,
                    activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                    texts = listOf("好友消息", "星河咖啡", "¥$amtStr", realDepositLine, "完成"),
                )
                PaymentPageDetector.detect(realDepositOccluded, nowMs = nowMs, recentCashierTransition = true)
                    .shouldBeNull()
            }
        }
}
