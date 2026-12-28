/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.core.platforms.PlatformAmountMatcher
import com.evenau25.qingjian.pbt.SyntheticArbs
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class P24EdgeCasesPropertyTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun `P2-4 consecutive bus taps keep distinct event identities while immediate redelivery still dedups`() {
        val baseMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli() // 14:00:00 +08:00
        val noTimeBody = "您尾号1375的农行信用卡快捷支付2.00元，商户：一卡通公交。"

        // Two consecutive bus taps 20 seconds apart (no body timestamp) MUST NOT collide.
        val tap1 = BankNotificationParser.parse("com.android.bankabc", "中国农业银行", noTimeBody, baseMs, zone).parsed.shouldNotBeNull()
        val tap2 = BankNotificationParser.parse("com.android.bankabc", "中国农业银行", noTimeBody, baseMs + 20_000L, zone).parsed.shouldNotBeNull()
        tap1.eventIdentity shouldNotBe tap2.eventIdentity

        // Immediate notification redelivery within the same 15s bucket STILL deduplicates.
        val redeliver = BankNotificationParser.parse("com.android.bankabc", "中国农业银行", noTimeBody, baseMs + 2_000L, zone).parsed.shouldNotBeNull()
        tap1.eventIdentity shouldBe redeliver.eventIdentity

        // Explicit seconds in body (14:01:10 vs 14:01:20) MUST keep distinct identities even within 1 minute.
        val sec1 = BankNotificationParser.parse(
            "com.android.bankabc",
            "中国农业银行",
            "您尾号1375的农行信用卡于12月17日14:01:10消费2.00元，商户：一卡通公交。",
            baseMs + 70_000L,
            zone,
        ).parsed.shouldNotBeNull()
        val sec2 = BankNotificationParser.parse(
            "com.android.bankabc",
            "中国农业银行",
            "您尾号1375的农行信用卡于12月17日14:01:20消费2.00元，商户：一卡通公交。",
            baseMs + 80_000L,
            zone,
        ).parsed.shouldNotBeNull()
        sec1.eventIdentity shouldNotBe sec2.eventIdentity
    }

    @Test
    fun `P2-4 bank credit card completed repayment SMS parses as INCOME or EXPENSE while reminders stay rejected`() {
        val postedAtMs = Instant.parse("2026-12-17T06:02:00Z").toEpochMilli()

        val creditSamples = listOf(
            "您尾号为1375的农行信用卡于12月17日14:01成功还款1500.00元，当前可用额度50000.00元。",
            "您的招行信用卡尾号5678于12月17日14:01还款入账人民币1,500.00元。",
            "您尾号为8812的信用卡于12月17日14:01还款成功1500.00元。",
            "您尾号为8812的信用卡于12月17日14:01收到还款1500.00元。",
        )
        for (body in creditSamples) {
            val res = BankNotificationParser.parse("com.android.bankabc", "中国农业银行", body, postedAtMs, zone)
            res.reason shouldBe "matched_income"
            val parsed = res.parsed.shouldNotBeNull()
            parsed.direction shouldBe Direction.INCOME
            parsed.amountCents shouldBe 150_000L
        }

        val debitOutflow = BankNotificationParser.parse(
            "com.icbc",
            "中国工商银行",
            "您尾号为4321的工行储蓄卡于12月17日14:01还信用卡1500.00元，当前余额8500.00元。",
            postedAtMs,
            zone,
        )
        debitOutflow.reason shouldBe "matched_expense"
        debitOutflow.parsed.shouldNotBeNull().direction shouldBe Direction.EXPENSE
        debitOutflow.parsed!!.amountCents shouldBe 150_000L

        val reminder = BankNotificationParser.parse(
            "com.android.bankabc",
            "中国农业银行",
            "【中国农业银行】还款提醒：您尾号1375信用卡本期应还1500.00元，最低还款150.00元。",
            postedAtMs,
            zone,
        )
        reminder.parsed.shouldBeNull()
    }

    @Test
    fun `P2-4 salary-card wording does not block internal transfers or trigger false income verb`() {
        val ts = Instant.parse("2026-12-17T06:02:00Z").toEpochMilli()
        val existingDebitLeg = RecentTransferLeg(
            txId = 10L,
            direction = Direction.EXPENSE,
            amountCents = 150_000L,
            accountId = 1L,
            isLiabilityAccount = false,
            occurredAtMs = ts,
            merchant = "工资卡转出",
            note = "工商银行工资卡还信用卡",
            origin = "bank_notify:com.icbc",
        )
        val incomingCreditLeg = IncomingTransferLeg(
            direction = Direction.INCOME,
            amountCents = 150_000L,
            accountId = 2L,
            isLiabilityAccount = true,
            occurredAtMs = ts + 10_000L,
            merchant = "农业银行信用卡还款",
            rawText = "您尾号1375的农行信用卡成功还款1500.00元，来自工资卡转账",
            origin = "bank_notify:com.android.bankabc",
        )
        val decision = InternalTransferMatcher.evaluate(incomingCreditLeg, listOf(existingDebitLeg))
        decision.shouldBeInstanceOf<TransferMatchDecision.MergeIntoTransfer>()

        // Genuine salary ("代发工资" / "工资入账") MUST still block false transfer merge.
        val realSalaryLeg = incomingCreditLeg.copy(
            merchant = "代发工资",
            rawText = "您尾号4321的储蓄卡代发工资1500.00元",
            isLiabilityAccount = false,
        )
        InternalTransferMatcher.evaluate(realSalaryLeg, listOf(existingDebitLeg)) shouldBe TransferMatchDecision.None

        // Non-transaction SMS mentioning only "工资卡" must return no_tx_verb, not no_tx_amount.
        val nonTxSalaryCard = BankNotificationParser.parse(
            "com.icbc",
            "中国工商银行",
            "您尾号4321的工资卡已升级为新版卡片，欢迎使用。",
            ts,
            zone,
        )
        nonTxSalaryCard.parsed.shouldBeNull()
        nonTxSalaryCard.reason shouldBe "no_tx_verb"
    }

    @Test
    fun `P2-4 biometric pay promo banners do not block payment success pages while real auth remains blocked`() {
        val promoPages = listOf(
            PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 1,
                activity = "com.tencent.mm.plugin.wallet.pay.ui.WalletPayUI",
                texts = listOf("支付成功", "瑞幸咖啡", "¥28.00", "立即开通指纹支付，下次支付更便捷"),
                editable = false,
            ),
            PaymentPage(
                packageName = PaymentApps.ALIPAY,
                windowId = 2,
                activity = "com.alipay.android.msp.ui.views.MspContainerActivity",
                texts = listOf("付款成功", "星巴克", "¥35.00", "开启刷脸支付，支付快人一步"),
                editable = false,
            ),
        )
        for (page in promoPages) {
            CapturePrivacy.sensitive(page).shouldBeFalse()
        }

        // Real biometric auth labels and password combos MUST remain strictly blocked.
        val realAuthPages = listOf(
            PaymentPage(PaymentApps.WECHAT, 0, "com.example.PayResult", listOf("指纹支付"), editable = false),
            PaymentPage(PaymentApps.ALIPAY, 0, "com.example.PayResult", listOf("刷脸支付"), editable = false),
            PaymentPage(PaymentApps.WECHAT, 0, "com.example.PayResult", listOf("开通指纹支付，下次免输密码"), editable = false),
            PaymentPage(PaymentApps.WECHAT, 0, "com.tencent.mm.WalletOpenFingerprintPayUI", listOf("开通指纹支付"), editable = false),
        )
        for (page in realAuthPages) {
            CapturePrivacy.sensitive(page).shouldBeTrue()
        }
    }

    @Test
    fun `P2-4 thousands-comma full refunds and standalone partial refund receipts are cleanly rejected`() {
        val capturedAt = Instant.parse("2026-12-17T06:02:00Z").toEpochMilli()

        // 1. Thousands-comma full refund MUST be rejected by TransactionRejection.
        val commaFullRefund = "实付款：¥1,299.00\n退款成功：¥1,299.00"
        TransactionRejection.reason(commaFullRefund).shouldNotBeNull()
        LocalOcrBillParser.parse(
            lines = listOf(
                SyntheticArbs.ocrLine("实付款：¥1,299.00", 120, 300, 500, 48),
                SyntheticArbs.ocrLine("退款成功：¥1,299.00", 120, 380, 500, 48),
            ),
            width = 1080,
            height = 2400,
            capturedAt = capturedAt,
            origin = "shake:${PaymentApps.TAOBAO}",
            automatic = false,
        ).shouldBeNull()

        // 2. Standalone partial-refund arrival receipt (no original payment total or cumulative refund) MUST be rejected.
        val standalonePartial = "已部分退款\n退款成功\n¥20.00\n退款方式：原路退回\n查看原账单"
        StandaloneRefundReceipt.matches(standalonePartial).shouldBeTrue()
        TransactionRejection.reason(standalonePartial).shouldNotBeNull()
        LocalOcrBillParser.parse(
            lines = standalonePartial.lines().mapIndexed { i, t ->
                SyntheticArbs.ocrLine(t, 120, 200 + i * 70, 500, 44)
            },
            width = 1080,
            height = 2400,
            capturedAt = capturedAt,
            origin = "shake:${PaymentApps.WECHAT}",
            automatic = false,
        ).shouldBeNull()

        // 3. Full partial-refund detail WITH 原付款金额 & 累计退款金额 MUST still NOT be rejected.
        val fullDetailPartial = "已部分退款\n原付款金额：¥100.00\n累计退款金额：¥20.00\n退款方式：原路退回\n查看原账单"
        StandaloneRefundReceipt.matches(fullDetailPartial).shouldBeFalse()
        TransactionRejection.reason(fullDetailPartial).shouldBeNull()
    }

    @Test
    fun `P2-4 Pinduoduo hyphenated order IDs extract cleanly via PlatformAmountMatcher and TransactionIdentities`() {
        val pddOrderId = "260101-123456789012345"
        PlatformAmountMatcher.transactionId(listOf("订单编号：$pddOrderId")) shouldBe pddOrderId
        PlatformAmountMatcher.transactionId(listOf("拼多多订单号", pddOrderId)) shouldBe pddOrderId

        val capture = Capture(
            source = Source.OCR,
            origin = "payment_auto:${PaymentApps.PINDUODUO}",
            text = "支付成功\n拼多多订单号：$pddOrderId\n实付款 ¥29.90",
            receivedAt = Instant.parse("2026-12-17T06:02:00Z").toEpochMilli(),
        )
        val bill = ParsedBill(
            amountCents = 2_990L,
            direction = Direction.EXPENSE,
            merchant = "拼多多",
            category = "购物消费",
            occurredAt = capture.receivedAt,
            transactionId = pddOrderId,
            reliable = true,
            reason = "ok",
            timeExplicit = true,
        )
        val ids = TransactionIdentities.from(capture, bill)
        ids shouldContain TransactionIdentity("pinduoduo", pddOrderId)
        TransactionIdentities.canonicalScope("app:${PaymentApps.PINDUODUO}") shouldBe "pinduoduo"
        TransactionIdentities.lookupScopes("pinduoduo") shouldContain "app:${PaymentApps.PINDUODUO}"
    }
}
