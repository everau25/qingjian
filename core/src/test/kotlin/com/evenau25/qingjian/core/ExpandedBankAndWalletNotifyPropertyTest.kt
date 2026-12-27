/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * Property-based tests for M3 expanded notification sources (`BUG-BANK-07`):
 * - Newly added banks (CGB/HXB/BOB/BOS/NBCB/JSB/CZB/WeBank) & generic `【XX银行】` SMS fallback.
 * - Alipay payment/receipt notifications (default ON) & noise rejection (Ant Forest/promos).
 * - Opt-in WeChat payment notifications (default OFF) & strict chat-message rejection.
 */
class ExpandedBankAndWalletNotifyPropertyTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val postedAtMs = Instant.parse("2026-12-24T08:30:00Z").toEpochMilli()

    @Test
    fun `BUG-BANK-07 defaultEnabledIds includes Alipay and new banks while keeping WeChat opt-in OFF`() {
        (BankNotificationApp.ALIPAY_NOTIFY.id in BankNotificationApp.defaultEnabledIds).shouldBeTrue()
        (BankNotificationApp.CGB.id in BankNotificationApp.defaultEnabledIds).shouldBeTrue()
        (BankNotificationApp.WECHAT_NOTIFY.id in BankNotificationApp.defaultEnabledIds).shouldBeFalse()
        (BankNotificationApp.WECHAT_NOTIFY.id in BankNotificationApp.v2AddedDefaultIds).shouldBeFalse()
    }

    @Test
    fun `BUG-BANK-07 generic regional bank SMS parses cleanly and still blocks OTP and promo SMS`() = runBugProperty(
        bugId = "BUG-BANK-07",
        testName = "generic_regional_bank_sms_fallback",
    ) { config ->
        val localBankArb = Arb.of("南京银行", "杭州银行", "成都农商银行", "广州农商行", "长沙银行", "苏州银行")
        checkAll(config, localBankArb, Arb.int(1000..9999), SyntheticArbs.realisticBillCents()) { bankName, tailNum, cents ->
            val tail = tailNum.toString()
            val body = "【$bankName】您尾号${tail}的储蓄卡12月24日10:15快捷支付${Money.format(cents)}元，余额12345.67元。"
            val res = BankNotificationParser.parse("com.oplus.mms", "10690000", body, postedAtMs, zone)
            res.reason shouldBe "matched_expense"
            val p = res.parsed.shouldNotBeNull()
            p.bankName shouldBe bankName
            p.amountCents shouldBe cents
            p.cardTail shouldBe tail
            p.direction shouldBe Direction.EXPENSE

            val otp = "【$bankName】验证码519820，切勿泄露，本次支付${Money.format(cents)}元。"
            BankNotificationParser.parse("com.oplus.mms", "10690000", otp, postedAtMs, zone).parsed.shouldBeNull()
        }
    }

    @Test
    fun `BUG-BANK-07 Alipay and WeChat wallet notifications parse real bills and strictly reject chat or Ant Forest`() = runBugProperty(
        bugId = "BUG-BANK-07",
        testName = "alipay_and_wechat_wallet_notification_parsing_and_chat_rejection",
    ) { config ->
        val chatSenderArb = Arb.of("张三", "产品讨论群", "家庭群(5)", "快递小哥", "老板")
        val alipayNoiseArb = Arb.of(
            "你的蚂蚁森林能量成熟了，快来收取50g能量",
            "好友给你浇水了，领10元优惠券即将过期",
            "支付宝登录提醒：如非本人操作请修改密码",
        )

        checkAll(config, SyntheticArbs.realisticBillCents(), chatSenderArb, alipayNoiseArb) { cents, sender, alipayNoise ->
            val amt = Money.format(cents)

            // Alipay expense notification (e.g. subway auto-debit / scan pay / Huabei)
            val alipayExp = BankNotificationParser.parse(
                packageName = PaymentApps.ALIPAY,
                title = "交易提醒",
                body = "你有一笔${amt}元的支出，付款方式：花呗，商户：上海地铁乘车码",
                postedAtMs = postedAtMs,
                zoneId = zone,
            )
            alipayExp.reason shouldBe "matched_expense"
            alipayExp.parsed.shouldNotBeNull().amountCents shouldBe cents
            alipayExp.parsed!!.direction shouldBe Direction.EXPENSE

            // Alipay income notification
            val alipayInc = BankNotificationParser.parse(
                packageName = PaymentApps.ALIPAY,
                title = "收款通知",
                body = "支付宝到账${amt}元，已存入余额",
                postedAtMs = postedAtMs,
                zoneId = zone,
            )
            alipayInc.reason shouldBe "matched_income"
            alipayInc.parsed.shouldNotBeNull().amountCents shouldBe cents
            alipayInc.parsed!!.direction shouldBe Direction.INCOME

            // Alipay noise MUST be rejected
            BankNotificationParser.parse(
                packageName = PaymentApps.ALIPAY,
                title = "支付宝",
                body = alipayNoise,
                postedAtMs = postedAtMs,
                zoneId = zone,
            ).parsed.shouldBeNull()

            // WeChat Pay genuine notification -> parsed cleanly
            val wechatExp = BankNotificationParser.parse(
                packageName = PaymentApps.WECHAT,
                title = "微信支付",
                body = "微信支付：已支付¥$amt，商户：瑞幸咖啡",
                postedAtMs = postedAtMs,
                zoneId = zone,
            )
            wechatExp.reason shouldBe "matched_expense"
            wechatExp.parsed.shouldNotBeNull().amountCents shouldBe cents
            wechatExp.parsed!!.direction shouldBe Direction.EXPENSE

            val wechatInc = BankNotificationParser.parse(
                packageName = PaymentApps.WECHAT,
                title = "微信收款助手",
                body = "微信收款到账${amt}元",
                postedAtMs = postedAtMs,
                zoneId = zone,
            )
            wechatInc.reason shouldBe "matched_income"
            wechatInc.parsed.shouldNotBeNull().amountCents shouldBe cents
            wechatInc.parsed!!.direction shouldBe Direction.INCOME

            // Ordinary WeChat friend/group chat mentioning payment words MUST be rejected!
            val chatFake1 = BankNotificationParser.parse(
                packageName = PaymentApps.WECHAT,
                title = sender,
                body = "我刚刚已支付${amt}元，一会儿转你",
                postedAtMs = postedAtMs,
                zoneId = zone,
            )
            chatFake1.parsed.shouldBeNull()
            chatFake1.reason shouldBe "wechat_not_payment_sender"

            val chatFake2 = BankNotificationParser.parse(
                packageName = PaymentApps.WECHAT,
                title = sender,
                body = "微信支付已支付${amt}元截图发你了",
                postedAtMs = postedAtMs,
                zoneId = zone,
            )
            chatFake2.parsed.shouldBeNull()
            chatFake2.reason shouldBe "wechat_not_payment_sender"
        }
    }

    @Test
    fun `BUG-016 wallet parser rejects Huabei or Yuebao promos and ignores standalone wallet refund arrivals`() =
        runBugProperty(
            bugId = "BUG-016",
            testName = "wallet_huabei_yuebao_noise_and_refund_arrival_handling",
        ) { config ->
            val walletPromoArb = Arb.of(
                "花呗提醒：本月待还500.00元，点击查看花呗账单",
                "余额宝昨日收益+1.25元，累计收益120.50元",
                "余额宝七日年化2.15%，体验金1000.00元已到账",
                "花呗额度已开放申请，免息券等你拿",
            )
            val alipayRefundArb = Arb.of(
                "退款通知" to "退款到账28.50元，已原路退回",
                "交易提醒" to "商家已退款50.00元，退回花呗",
            )
            val wechatRefundArb = Arb.of(
                "微信支付" to "微信支付：退款到账18.80元，已退回零钱",
                "微信支付" to "退款成功：¥36.00已退回银行卡",
            )

            checkAll(config, SyntheticArbs.realisticBillCents(), walletPromoArb, alipayRefundArb, wechatRefundArb) { cents, promo, alipayRefundPair, wechatRefundPair ->
                val amt = Money.format(cents)

                // Promos / bill reminders / yield broadcasts must be rejected
                BankNotificationParser.parse(
                    packageName = PaymentApps.ALIPAY,
                    title = "支付宝",
                    body = promo,
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                ).parsed.shouldBeNull()

                // Alipay explicit refund notices parse as REFUND (never INCOME) for 30-day expense linkage
                val alipayRefundRes = BankNotificationParser.parse(
                    packageName = PaymentApps.ALIPAY,
                    title = alipayRefundPair.first,
                    body = alipayRefundPair.second,
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                alipayRefundRes.reason shouldBe "matched_refund"
                val alipayRefundParsed = alipayRefundRes.parsed.shouldNotBeNull()
                alipayRefundParsed.isRefund.shouldBeTrue()
                alipayRefundParsed.kind shouldBe com.evenau25.qingjian.core.bookkeeping.TransactionKind.REFUND
                alipayRefundParsed.toParsedBill().refund.shouldNotBeNull()

                // Standalone WeChat refund arrivals remain ignored so they never inflate INCOME
                val wechatRefundRes = BankNotificationParser.parse(
                    packageName = PaymentApps.WECHAT,
                    title = wechatRefundPair.first,
                    body = wechatRefundPair.second,
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                wechatRefundRes.parsed.shouldBeNull()
                wechatRefundRes.reason shouldBe "wallet_refund_arrival_ignored"

                // Signed wallet amounts still parse accurately
                val signedAlipay = BankNotificationParser.parse(
                    packageName = PaymentApps.ALIPAY,
                    title = "交易提醒",
                    body = "花呗扣款¥-${amt}，商户：瑞幸咖啡",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                signedAlipay.reason shouldBe "matched_expense"
                signedAlipay.parsed.shouldNotBeNull().amountCents shouldBe cents

                val signedWechatInc = BankNotificationParser.parse(
                    packageName = PaymentApps.WECHAT,
                    title = "微信收款助手",
                    body = "微信收款到账+${amt}元",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                signedWechatInc.reason shouldBe "matched_income"
                signedWechatInc.parsed.shouldNotBeNull().amountCents shouldBe cents
            }
        }

    @Test
    fun `P1-4 WeChat folded notifications and payment-worded group names block chat spoofing while keeping official folded notices`() =
        runBugProperty(
            bugId = "P1-4",
            testName = "wechat_folded_and_group_name_spoof_protection",
        ) { config ->
            val spoofSenderArb = Arb.of("老王", "家庭群", "产品讨论群", "张三")
            val spoofTitleArb = Arb.of("公司收款群", "房租收款(3)", "微信支付交流群", "微信支付 讨论群", "张三(收款)")
            val foldCountArb = Arb.int(2..9)

            checkAll(
                config,
                SyntheticArbs.realisticBillCents(),
                spoofSenderArb,
                spoofTitleArb,
                foldCountArb,
            ) { cents, chatSender, spoofTitle, foldCount ->
                val amt = Money.format(cents)

                // 1. Folded WeChat summary notifications (title = "微信" or blank) containing chat quotes MUST be rejected.
                val foldedSpoofs = listOf(
                    "微信" to "[$foldCount 条]".replace(" ", "") + "$chatSender: 微信支付已扣款${amt}元",
                    "微信" to "[${foldCount}条] $chatSender: 微信收款到账${amt}元",
                    "微信" to "$chatSender: 微信支付：已支付¥$amt",
                    "微信" to "收款到账${amt}元",
                    "微信" to "[${foldCount}条]微信支付(群): 已支付¥$amt",
                    "微信" to "微信支付 群里说已支付${amt}元",
                    "" to "$chatSender: 微信支付成功${amt}元",
                )
                for ((title, body) in foldedSpoofs) {
                    val res = BankNotificationParser.parse(
                        packageName = PaymentApps.WECHAT,
                        title = title,
                        body = body,
                        postedAtMs = postedAtMs,
                        zoneId = zone,
                    )
                    res.parsed.shouldBeNull()
                    res.reason shouldBe "wechat_not_payment_sender"
                }

                // 2. Group chats or contacts whose titles contain "收款" or "微信支付" MUST be rejected.
                val groupSpoofBodies = listOf(
                    "收款到账${amt}元",
                    "微信收款到账${amt}元",
                    "微信支付：已支付¥$amt",
                    "$chatSender: 微信支付已扣款${amt}元",
                )
                for (body in groupSpoofBodies) {
                    val res = BankNotificationParser.parse(
                        packageName = PaymentApps.WECHAT,
                        title = spoofTitle,
                        body = body,
                        postedAtMs = postedAtMs,
                        zoneId = zone,
                    )
                    res.parsed.shouldBeNull()
                    res.reason shouldBe "wechat_not_payment_sender"
                }

                // 3. Genuine folded official WeChat Pay & Collect notifications MUST still parse cleanly.
                val foldedPay = BankNotificationParser.parse(
                    packageName = PaymentApps.WECHAT,
                    title = "微信",
                    body = "[${foldCount}条]微信支付：已支付¥$amt，商户：瑞幸咖啡",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                foldedPay.reason shouldBe "matched_expense"
                foldedPay.parsed.shouldNotBeNull().amountCents shouldBe cents
                foldedPay.parsed!!.direction shouldBe Direction.EXPENSE

                val foldedDirectPay = BankNotificationParser.parse(
                    packageName = PaymentApps.WECHAT,
                    title = "微信",
                    body = "微信支付已扣款${amt}元",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                foldedDirectPay.reason shouldBe "matched_expense"
                foldedDirectPay.parsed.shouldNotBeNull().amountCents shouldBe cents

                val foldedCollect = BankNotificationParser.parse(
                    packageName = PaymentApps.WECHAT,
                    title = "微信",
                    body = "[${foldCount}条]微信收款到账${amt}元",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                foldedCollect.reason shouldBe "matched_income"
                foldedCollect.parsed.shouldNotBeNull().amountCents shouldBe cents
                foldedCollect.parsed!!.direction shouldBe Direction.INCOME

                val foldedTitleCount = BankNotificationParser.parse(
                    packageName = PaymentApps.WECHAT,
                    title = "[${foldCount}条] 微信支付",
                    body = "已支付¥$amt，商户：瑞幸咖啡",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                foldedTitleCount.reason shouldBe "matched_expense"
                foldedTitleCount.parsed.shouldNotBeNull().amountCents shouldBe cents
            }
        }

    @Test
    fun `U-3 Alipay JD and PDD refund notifications parse as REFUND with strict zero-ad and no-amount guards`() =
        runBugProperty(
            bugId = "U-3",
            testName = "alipay_jd_pdd_refund_notification_parsing_and_zero_ad_guards",
        ) { config ->
            // Catalog v3 enables JD & PDD refund sources by default while keeping WeChat opt-in strictly OFF.
            (BankNotificationApp.CATALOG_VERSION >= 3).shouldBeTrue()
            val jdApp = BankNotificationApp.byId("notify_jd").shouldNotBeNull()
            val pddApp = BankNotificationApp.byId("notify_pdd").shouldNotBeNull()
            (jdApp.id in BankNotificationApp.defaultEnabledIds).shouldBeTrue()
            (pddApp.id in BankNotificationApp.defaultEnabledIds).shouldBeTrue()
            (BankNotificationApp.WECHAT_NOTIFY.id in BankNotificationApp.defaultEnabledIds).shouldBeFalse()

            val jdProductArb = Arb.of("示例药品名称...", "无线蓝牙耳机...", "20元话费充值卡...", "纯牛奶250ml*12盒...")
            val adNoiseArb = Arb.of(
                "优惠券提醒" to "您有一张满100减20元优惠券即将过期，立即使用",
                "百亿补贴" to "爆款限时立减50元，免单福利等你来抢",
                "物流提醒" to "您的订单已发货，正在派送中，点击查看物流",
                "退款进度" to "您的19.67元退款申请已提交，退款审核中，请耐心等待",
                "退款提醒" to "您的19.67元退款失败，请联系商家处理",
                "运费险通知" to "运费险理赔10.00元已到账",
            )
            val tailArb = Arb.int(1000..9999)

            checkAll(
                config,
                SyntheticArbs.realisticBillCents(),
                tailArb,
                jdProductArb,
                adNoiseArb,
            ) { cents, tailNum, rawProduct, (noiseTitle, noiseBody) ->
                val amt = Money.format(cents)
                val tail = tailNum.toString()

                // 1. Alipay real-device refund reminder ("退款提醒" / "你收到一笔X元退款，点此查看账单详情！")
                val alipayRefund = BankNotificationParser.parse(
                    packageName = PaymentApps.ALIPAY,
                    title = "退款提醒",
                    body = "你收到一笔${amt}元退款，点此查看账单详情！",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                alipayRefund.reason shouldBe "matched_refund"
                val parsedAlipay = alipayRefund.parsed.shouldNotBeNull()
                parsedAlipay.isRefund.shouldBeTrue()
                parsedAlipay.kind shouldBe com.evenau25.qingjian.core.bookkeeping.TransactionKind.REFUND
                parsedAlipay.amountCents shouldBe cents
                parsedAlipay.discountCents shouldBe 0L
                parsedAlipay.toParsedBill().reliable.shouldBeFalse()
                parsedAlipay.toParsedBill().refund.shouldNotBeNull().refundedCents shouldBe cents

                // 2. JD real-device refund success ("退款成功提醒" / "您的订单【退款-...】已退款X元至农业银行信用卡*8888")
                val jdRefund = BankNotificationParser.parse(
                    packageName = PaymentApps.JD,
                    title = "退款成功提醒",
                    body = "您的订单【退款-${rawProduct}】已退款${amt}元至农业银行信用卡*${tail}",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                jdRefund.reason shouldBe "matched_refund"
                val parsedJd = jdRefund.parsed.shouldNotBeNull()
                parsedJd.isRefund.shouldBeTrue()
                parsedJd.kind shouldBe com.evenau25.qingjian.core.bookkeeping.TransactionKind.REFUND
                parsedJd.bankId shouldBe "notify_jd"
                parsedJd.channelKey shouldBe "jd"
                parsedJd.amountCents shouldBe cents
                parsedJd.cardTail shouldBe tail
                parsedJd.cardKind shouldBe com.evenau25.qingjian.core.bank.BankCardKind.CREDIT
                parsedJd.merchant shouldBe rawProduct.trimEnd('.', '…')
                parsedJd.toParsedBill().reliable.shouldBeFalse()
                parsedJd.toParsedBill().refund.shouldNotBeNull().refundedCents shouldBe cents

                // 3. PDD real-device refund success ("退款成功通知" / "尊敬的用户，您的X元退款已退款成功。钱款已退回至您的微...")
                val pddRefund = BankNotificationParser.parse(
                    packageName = PaymentApps.PINDUODUO,
                    title = "退款成功通知",
                    body = "尊敬的用户，您的${amt}元退款已退款成功。钱款已退回至您的微...",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                pddRefund.reason shouldBe "matched_refund"
                val parsedPdd = pddRefund.parsed.shouldNotBeNull()
                parsedPdd.isRefund.shouldBeTrue()
                parsedPdd.kind shouldBe com.evenau25.qingjian.core.bookkeeping.TransactionKind.REFUND
                parsedPdd.bankId shouldBe "notify_pdd"
                parsedPdd.channelKey shouldBe "pinduoduo"
                parsedPdd.amountCents shouldBe cents
                parsedPdd.toParsedBill().reliable.shouldBeFalse()
                parsedPdd.toParsedBill().refund.shouldNotBeNull().refundedCents shouldBe cents

                // 4. PDD no-amount refund notice ("示例店铺 / 退款成功通知") MUST be skipped cleanly.
                val pddNoAmount = BankNotificationParser.parse(
                    packageName = PaymentApps.PINDUODUO,
                    title = "示例店铺",
                    body = "退款成功通知",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                pddNoAmount.parsed.shouldBeNull()
                pddNoAmount.reason shouldBe "ecommerce_no_refund_amount"

                // 5. JD & PDD promo ads, logistics, and non-completed refund pushes MUST be 100% rejected.
                for (ecomPkg in listOf(PaymentApps.JD, PaymentApps.PINDUODUO)) {
                    BankNotificationParser.parse(
                        packageName = ecomPkg,
                        title = noiseTitle,
                        body = noiseBody,
                        postedAtMs = postedAtMs,
                        zoneId = zone,
                    ).parsed.shouldBeNull()
                }
            }
        }
}
