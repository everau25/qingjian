/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankCardKind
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
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class BankNotificationPropertyTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val postedAtMs = Instant.parse("2026-12-17T06:02:00Z").toEpochMilli()

    @Test
    fun `BUG-BANK-01 ABC Bank credit card and multi-bank expense notifications parse exact amount and card tail`() = runBugProperty(
        bugId = "BUG-BANK-01",
        testName = "bank_notification_expense_and_tail_extraction",
    ) { config ->
        // Pin the exact real OnePlus 15T Screenshot 2 ABC Bank notification first.
        val realAbc = BankNotificationParser.parse(
            packageName = "com.android.bankabc",
            title = "中国农业银行",
            body = "您尾号为1375的农行信用卡于12月17日14:01发生一笔消费16.99元，详情请...",
            postedAtMs = postedAtMs,
            zoneId = zone,
        )
        realAbc.reason shouldBe "matched_expense"
        val parsedReal = realAbc.parsed.shouldNotBeNull()
        parsedReal.amountCents shouldBe 1699L
        parsedReal.direction shouldBe Direction.EXPENSE
        parsedReal.cardTail shouldBe "1375"
        parsedReal.cardKind shouldBe BankCardKind.CREDIT
        parsedReal.bankId shouldBe BankNotificationApp.ABC.id
        parsedReal.channelKey shouldBe "abc"
        parsedReal.timeExplicit.shouldBeTrue()

        val bankArb = Arb.element(BankNotificationApp.orderedEntries.filter { !it.isSmsCarrier })
        val verbArb = Arb.of("消费", "快捷支付", "支出", "扣款", "刷卡消费", "扫码支付")
        val tailArb = Arb.int(1000..9999)

        checkAll(
            config,
            bankArb,
            verbArb,
            tailArb,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
        ) { bank, verb, tailNum, txCents, rawBalCents ->
            val tail = tailNum.toString()
            val balCents = if (rawBalCents == txCents) txCents + 99_900L else rawBalCents
            val pkg = bank.packageNames.first()
            val body = "您尾号为${tail}的${bank.label}储蓄卡于12月17日14:01${verb}${Money.format(txCents)}元，当前余额${Money.format(balCents)}元。"

            val res = BankNotificationParser.parse(pkg, bank.bankName, body, postedAtMs, zone)
            res.reason shouldBe "matched_expense"
            val p = res.parsed.shouldNotBeNull()
            p.amountCents shouldBe txCents
            p.direction shouldBe Direction.EXPENSE
            p.cardTail shouldBe tail
            p.cardKind shouldBe BankCardKind.DEBIT
            p.channelKey shouldBe bank.channelKey

            // Same text delivered via ColorOS SMS package must ALSO parse cleanly!
            val smsBody = "【${bank.bankName}】$body"
            val smsRes = BankNotificationParser.parse("com.android.mms", "95599", smsBody, postedAtMs, zone)
            smsRes.reason shouldBe "matched_expense"
            smsRes.parsed.shouldNotBeNull().amountCents shouldBe txCents
            smsRes.parsed!!.cardTail shouldBe tail
        }
    }

    @Test
    fun `BUG-BANK-02 bank notifications parse clear inflows and strictly reject OTP bills limits and promos`() = runBugProperty(
        bugId = "BUG-BANK-02",
        testName = "bank_notification_income_and_noise_rejection",
    ) { config ->
        val bankArb = Arb.element(BankNotificationApp.orderedEntries.filter { !it.isSmsCarrier })
        val incomeVerbArb = Arb.of("入账", "到账", "转入", "代发工资", "收入", "退款到账")
        val noiseArb = Arb.of(
            "【中国农业银行】您的验证码为847291，切勿告知他人，支付16.99元验证。",
            "您的农行信用卡12月账单已出，本期账单应还金额1699.00元，最后还款日1月10日。",
            "您的信用卡固定额度已提升至50000.00元，点击查看。",
            "您尾号1375的卡片余额不足，消费16.99元交易失败。",
            "农行信用卡福利活动：消费满100元免费领5元立减金，回T退订。",
            "您正在登录掌上银行，如非本人操作请修改密码。",
        )

        checkAll(config, bankArb, incomeVerbArb, SyntheticArbs.realisticBillCents(), noiseArb) { bank, verb, cents, noise ->
            val pkg = bank.packageNames.first()
            val incomeBody = "您尾号为5678的${bank.label}储蓄卡于12月17日09:30${verb}${Money.format(cents)}元，账户余额98000.00元。"
            val incRes = BankNotificationParser.parse(pkg, bank.bankName, incomeBody, postedAtMs, zone)
            incRes.reason shouldBe "matched_income"
            incRes.parsed.shouldNotBeNull().direction shouldBe Direction.INCOME
            incRes.parsed!!.amountCents shouldBe cents
            incRes.parsed!!.cardTail shouldBe "5678"

            val noiseRes = BankNotificationParser.parse(pkg, bank.bankName, noise, postedAtMs, zone)
            noiseRes.parsed.shouldBeNull()
        }
    }

    @Test
    fun `BUG-BANK-03 BankCardHintExtractor extracts tail from Meituan payment method row without merchant false positives`() = runBugProperty(
        bugId = "BUG-BANK-03",
        testName = "screen_ocr_card_tail_extraction_and_safety",
    ) { config ->
        val tailArb = Arb.int(1000..9999)
        checkAll(config, tailArb) { tailNum ->
            val tail = tailNum.toString()
            val meituanScreen = "支付成功 ¥16.99\n支付方式\n中国农业银行信用卡($tail)\n完成"
            val hint = BankCardHintExtractor.extract(meituanScreen)
            hint.shouldNotBeNull()
            hint.channelKey shouldBe "abc"
            hint.cardTail shouldBe tail
            hint.cardKind shouldBe BankCardKind.CREDIT

            // A merchant name containing a random 4-digit store number must NOT trigger a card hint.
            val nonBankScreen = "支付成功\n老北京涮肉(8866号店)\n实付 ¥88.00\n完成"
            BankCardHintExtractor.extract(nonBankScreen).shouldBeNull()
        }
    }

    @Test
    fun `BUG-BANK-04 CrossAppDedupCoordinator merges bank notification and screen capture bidirectionally within 120s`() = runBugProperty(
        bugId = "BUG-BANK-04",
        testName = "bank_notification_bidirectional_cross_source_dedup",
    ) { config ->
        val deltaArb = Arb.long(-120_000L..120_000L)
        val screenProviderArb = Arb.of(
            "payment_auto:${PaymentApps.MEITUAN_WAIMAI}",
            "payment_auto:${PaymentApps.MEITUAN}",
            "payment_auto:${PaymentApps.WECHAT}",
            "payment_auto:${PaymentApps.ALIPAY}",
            "payment_auto:${PaymentApps.PINDUODUO}",
        )

        checkAll(
            config,
            screenProviderArb,
            SyntheticArbs.realisticBillCents(),
            deltaArb,
            SyntheticArbs.syntheticBranchStore(),
        ) { screenOrigin, cents, deltaMs, store ->
            val baseTime = postedAtMs
            // Case 1: Screen booked first, bank notification arrives within 120s -> silent merge + upgrade account!
            val screenExisting = ConfirmedExternalPayment(
                txId = 101L,
                provider = screenOrigin,
                amountCents = cents,
                occurredAtMs = baseTime,
                merchant = store,
                direction = Direction.EXPENSE,
            )
            val bankAfterScreen = CrossAppDedupCoordinator.evaluateBankCrossSource(
                incomingIsBankNotification = true,
                incomingOrigin = "bank_notify:com.android.bankabc",
                incomingDirection = Direction.EXPENSE,
                incomingAmountCents = cents,
                incomingOccurredAtMs = baseTime + deltaMs,
                incomingMerchant = "农业银行信用卡消费",
                recentTransactions = listOf(screenExisting),
            )
            val merge1 = (bankAfterScreen as? BankCrossSourceDecision.MergeIntoExisting).shouldNotBeNull()
            merge1.existingTxId shouldBe 101L
            merge1.upgradeAccountFromIncoming.shouldBeTrue()
            merge1.silent.shouldBeTrue()
            merge1.enrichedMerchantIfBetter.shouldBeNull() // never overwrite real store with generic bank merchant!

            // Case 2: Bank notification arrived first, screen arrives within 120s -> merge + enrich merchant!
            val bankExisting = ConfirmedExternalPayment(
                txId = 202L,
                provider = "bank_notify:com.android.bankabc",
                amountCents = cents,
                occurredAtMs = baseTime,
                merchant = "农业银行信用卡消费",
                direction = Direction.EXPENSE,
            )
            val screenAfterBank = CrossAppDedupCoordinator.evaluateBankCrossSource(
                incomingIsBankNotification = false,
                incomingOrigin = screenOrigin,
                incomingDirection = Direction.EXPENSE,
                incomingAmountCents = cents,
                incomingOccurredAtMs = baseTime + deltaMs,
                incomingMerchant = store,
                recentTransactions = listOf(bankExisting),
            )
            val merge2 = (screenAfterBank as? BankCrossSourceDecision.MergeIntoExisting).shouldNotBeNull()
            merge2.existingTxId shouldBe 202L
            merge2.upgradeAccountFromIncoming.shouldBeFalse()
            merge2.silent.shouldBeFalse()
            merge2.enrichedMerchantIfBetter.shouldNotBeNull()

            // Case 3: Beyond 120s window -> AllowNew!
            val outsideWindow = CrossAppDedupCoordinator.evaluateBankCrossSource(
                incomingIsBankNotification = true,
                incomingOrigin = "bank_notify:com.android.bankabc",
                incomingDirection = Direction.EXPENSE,
                incomingAmountCents = cents,
                incomingOccurredAtMs = baseTime + 125_000L,
                incomingMerchant = "农业银行信用卡消费",
                recentTransactions = listOf(screenExisting),
            )
            outsideWindow shouldBe BankCrossSourceDecision.AllowNew

            // Case 4: Two separate bank notifications do NOT falsely cross-source merge with each other!
            val bankVsBank = CrossAppDedupCoordinator.evaluateBankCrossSource(
                incomingIsBankNotification = true,
                incomingOrigin = "bank_notify:com.android.bankabc",
                incomingDirection = Direction.EXPENSE,
                incomingAmountCents = cents,
                incomingOccurredAtMs = baseTime + deltaMs,
                incomingMerchant = "农业银行信用卡消费",
                recentTransactions = listOf(bankExisting),
            )
            bankVsBank shouldBe BankCrossSourceDecision.AllowNew
        }
    }
}
