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
import io.kotest.property.arbitrary.withEdgecases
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

        val bankArb = Arb.element(BankNotificationApp.orderedEntries.filter { !it.isSmsCarrier && !it.isWalletNotify && !it.isEcommerceNotify })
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
        val bankArb = Arb.element(BankNotificationApp.orderedEntries.filter { !it.isSmsCarrier && !it.isWalletNotify && !it.isEcommerceNotify })
        val incomeVerbArb = Arb.of("入账", "到账", "转入", "代发工资", "收入", "报销入账")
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
            val billCat = incRes.parsed!!.toParsedBill().category
            if (verb == "代发工资") {
                billCat shouldBe "工资薪酬"
            }

            val noiseRes = BankNotificationParser.parse(pkg, bank.bankName, noise, postedAtMs, zone)
            noiseRes.parsed.shouldBeNull()
        }

        // Verify explicit salary notification maps to seeded "工资薪酬" (never stale "工资" / "其他收入").
        val salaryRes = BankNotificationParser.parse(
            packageName = "com.icbc",
            title = "中国工商银行",
            body = "您尾号为8812的工行储蓄卡于12月17日09:30代发工资12500.00元，对方户名：星河科技工资发放，当前余额22500.00元。",
            postedAtMs = postedAtMs,
            zoneId = zone,
        )
        salaryRes.parsed.shouldNotBeNull().toParsedBill().category shouldBe "工资薪酬"
        val genericInc = BankNotificationParser.parse(
            packageName = "com.icbc",
            title = "中国工商银行",
            body = "您尾号为8812的工行储蓄卡于12月17日09:30入账88.00元，当前余额22588.00元。",
            postedAtMs = postedAtMs,
            zoneId = zone,
        )
        genericInc.reason shouldBe "matched_income"
        genericInc.parsed.shouldNotBeNull().toParsedBill().category shouldBe "其他"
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

    @Test
    fun `BUG-016 bank app carrier beats counterparty bank name and amount regex honors date boundary and signs`() =
        runBugProperty(
            bugId = "BUG-016",
            testName = "bank_carrier_priority_date_boundary_and_signed_amounts",
        ) { config ->
            val centsArb = SyntheticArbs.realisticBillCents()
            val tailArb = Arb.int(1000..9999)
            checkAll(config, centsArb, tailArb) { cents, tailNum ->
                val tail = tailNum.toString()
                val amt = Money.format(cents)

                // 1. CMB App pushing transfer to ICBC must stay attributed to CMB, not ICBC
                val cmbToIcbc = BankNotificationParser.parse(
                    packageName = "cmb.pb",
                    title = "动账通知",
                    body = "您尾号${tail}的储蓄卡向工商银行转出${amt}元，余额5000.00元。",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                cmbToIcbc.reason shouldBe "matched_expense"
                val parsedCmb = cmbToIcbc.parsed.shouldNotBeNull()
                parsedCmb.bankId shouldBe BankNotificationApp.CMB.id
                parsedCmb.channelKey shouldBe "cmb"
                parsedCmb.amountCents shouldBe cents
                parsedCmb.cardTail shouldBe tail

                val hint = BankCardHintExtractor.extract(
                    rawText = "您尾号${tail}的储蓄卡向工商银行转出${amt}元",
                    originPackage = "cmb.pb",
                ).shouldNotBeNull()
                hint.bankId shouldBe BankNotificationApp.CMB.id

                // 2. SMS without explicit bank name in body falls back to sender shortcode 95555 -> CMB
                val smsShortcode = BankNotificationParser.parse(
                    packageName = "com.oplus.mms",
                    title = "95555",
                    body = "您尾号${tail}的储蓄卡消费${amt}元，余额1000.00元。",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                smsShortcode.reason shouldBe "matched_expense"
                smsShortcode.parsed.shouldNotBeNull().bankId shouldBe BankNotificationApp.CMB.id

                // 3. Date token right after verb ("消费 04月01日 12:00 支出 XX元") must NOT extract 04 as ¥4.00
                val dateAfterVerb = BankNotificationParser.parse(
                    packageName = "com.android.bankabc",
                    title = "中国农业银行",
                    body = "您尾号${tail}的储蓄卡消费 04月01日 12:00 支出 ${amt} 元，余额9999.00元。",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                dateAfterVerb.reason shouldBe "matched_expense"
                dateAfterVerb.parsed.shouldNotBeNull().amountCents shouldBe cents

                // 4. Signed amounts: ¥-XX.XX (expense) and +XX.XX元 (income)
                val signedExp = BankNotificationParser.parse(
                    packageName = "cmb.pb",
                    title = "招商银行",
                    body = "您尾号${tail}信用卡消费¥-${amt}，商户：星巴克",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                signedExp.reason shouldBe "matched_expense"
                signedExp.parsed.shouldNotBeNull().amountCents shouldBe cents

                val signedInc = BankNotificationParser.parse(
                    packageName = "cmb.pb",
                    title = "招商银行",
                    body = "您尾号${tail}储蓄卡入账+${amt}元，对方户名：星河科技",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                signedInc.reason shouldBe "matched_income"
                signedInc.parsed.shouldNotBeNull().amountCents shouldBe cents
                signedInc.parsed!!.direction shouldBe Direction.INCOME
            }
        }

    @Test
    fun `SSOT bank notifications delegate category inference to MerchantLexicon without PSBC or salary-card collisions`() =
        runBugProperty(
            bugId = "V12-SSOT-01",
            testName = "bank_notification_merchant_lexicon_ssot_and_collision_guards",
        ) { config ->
            val expenseCases = Arb.of(
                "优衣库官方旗舰店" to "服饰美容",
                "万达影城" to "休闲娱乐",
                "新华书店" to "学习教育",
                "乐刻健身" to "运动健身",
                "美团单车" to "交通出行",
                "美团买菜" to "日用购物",
                "饿了么外卖" to "餐饮美食",
                "星巴克咖啡" to "餐饮美食",
                "抖音电商" to "购物消费",
            )
            val tailArb = Arb.int(1000..9999).withEdgecases(1000, 1711, 7110, 7711)
            val centsArb = SyntheticArbs.realisticBillCents().withEdgecases(71100L, 771100L, 1230600L)

            checkAll(config, expenseCases, tailArb, centsArb) { (merchant, expectedCat), tailNum, cents ->
                val tail = tailNum.toString()
                val amt = Money.format(cents)

                // 1. PSBC SMS header ("中国邮政储蓄银行") must NEVER trigger "通讯网络" via "邮政".
                val psbcSms = BankNotificationParser.parse(
                    packageName = "com.oplus.mms",
                    title = "95580",
                    body = "【中国邮政储蓄银行】您尾号${tail}的储蓄卡在${merchant}消费${amt}元，当前余额5000.00元。",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                psbcSms.reason shouldBe "matched_expense"
                psbcSms.parsed.shouldNotBeNull().toParsedBill().category shouldBe expectedCat

                // 2. Salary debit card ("工资卡") receiving a generic inflow or refund must NOT trigger "工资薪酬".
                val salaryCardInflow = BankNotificationParser.parse(
                    packageName = "com.icbc",
                    title = "中国工商银行",
                    body = "您尾号${tail}的工资卡于12月17日09:30入账${amt}元，当前余额22588.00元。",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                salaryCardInflow.reason shouldBe "matched_income"
                salaryCardInflow.parsed.shouldNotBeNull().toParsedBill().category shouldBe "其他"

                val salaryCardRefund = BankNotificationParser.parse(
                    packageName = "com.icbc",
                    title = "中国工商银行",
                    body = "您尾号${tail}的工资卡于12月17日09:30退款到账${amt}元，当前余额22588.00元。",
                    postedAtMs = postedAtMs,
                    zoneId = zone,
                )
                salaryCardRefund.reason shouldBe "matched_refund"
                salaryCardRefund.parsed.shouldNotBeNull().toParsedBill().category shouldBe "其他"

                // 3. Genuine postal courier still maps cleanly to "通讯网络".
                MerchantLexicon.inferCategory("中国邮政快递寄件", Direction.EXPENSE) shouldBe "通讯网络"
                MerchantLexicon.inferCategory("中国邮政储蓄银行消费", Direction.EXPENSE) shouldBe "其他"

                // 4. Numeric brand tokens (7-11 / 12306) must not collide with amounts, card tails, or dates.
                MerchantLexicon.inferCategory("7-11便利店", Direction.EXPENSE) shouldBe "日用购物"
                MerchantLexicon.inferCategory("广东赛壹便利店(7-11)", Direction.EXPENSE) shouldBe "日用购物"
                MerchantLexicon.inferCategory("北京711", Direction.EXPENSE) shouldBe "日用购物"
                MerchantLexicon.inferCategory("中国铁路12306", Direction.EXPENSE) shouldBe "交通出行"
                MerchantLexicon.inferCategory("12306购票", Direction.EXPENSE) shouldBe "交通出行"
                MerchantLexicon.inferCategory("您尾号7711的储蓄卡于2026-07-11消费711.00元", Direction.EXPENSE) shouldBe "其他"
                MerchantLexicon.inferCategory("您尾号1000的储蓄卡于2026-7-11消费711元", Direction.EXPENSE) shouldBe "其他"
                MerchantLexicon.inferCategory("消费¥711", Direction.EXPENSE) shouldBe "其他"
                MerchantLexicon.inferCategory("您尾号1000的储蓄卡支出12306.00元", Direction.EXPENSE) shouldBe "其他"
            }
        }

    @Test
    fun `P0-3 bank refund notifications parse as REFUND instead of INCOME while salary and transfers remain INCOME`() =
        runBugProperty(
            bugId = "P0-3",
            testName = "bank_notification_refund_separated_from_income",
        ) { config ->
            val bankArb = Arb.element(BankNotificationApp.orderedEntries.filter { !it.isSmsCarrier && !it.isWalletNotify && !it.isEcommerceNotify })
            val refundPhraseArb = Arb.of(
                "消费退款",
                "退款到账",
                "退款入账",
                "退货入账",
                "消费退货",
                "交易撤销退回",
                "原路退回",
            )
            val incomePhraseArb = Arb.of("代发工资", "报销入账", "转入", "收款")
            val tailArb = Arb.int(1000..9999)

            checkAll(
                config,
                bankArb,
                refundPhraseArb,
                incomePhraseArb,
                tailArb,
                SyntheticArbs.realisticBillCents(),
            ) { bank, refundPhrase, incomePhrase, tailNum, cents ->
                val tail = tailNum.toString()
                val amt = Money.format(cents)
                val pkg = bank.packageNames.first()

                // 1. Bank App & SMS refund notifications MUST parse as REFUND (never INCOME).
                val refundBody = "您尾号为${tail}的${bank.label}信用卡于12月17日14:01发生一笔${refundPhrase}${amt}元，当前余额5000.00元。"
                val appRefund = BankNotificationParser.parse(pkg, bank.bankName, refundBody, postedAtMs, zone)
                appRefund.reason shouldBe "matched_refund"
                val parsedRefund = appRefund.parsed.shouldNotBeNull()
                parsedRefund.amountCents shouldBe cents
                parsedRefund.cardTail shouldBe tail
                val refundBill = parsedRefund.toParsedBill()
                refundBill.direction shouldBe Direction.EXPENSE
                refundBill.reliable.shouldBeFalse()
                val refundInfo = refundBill.refund.shouldNotBeNull()
                refundInfo.refundedCents shouldBe cents
                refundInfo.mode shouldBe "single"

                val smsRefund = BankNotificationParser.parse(
                    "com.oplus.mms",
                    "95599",
                    "【${bank.bankName}】$refundBody",
                    postedAtMs,
                    zone,
                )
                smsRefund.reason shouldBe "matched_refund"
                smsRefund.parsed.shouldNotBeNull().toParsedBill().refund.shouldNotBeNull().refundedCents shouldBe cents

                // 2. Comma-separated "退款，入账XX元" MUST also parse as REFUND, never INCOME.
                val splitRefund = BankNotificationParser.parse(
                    pkg,
                    bank.bankName,
                    "您尾号为${tail}的${bank.label}储蓄卡消费退款，入账${amt}元，当前余额5000.00元。",
                    postedAtMs,
                    zone,
                )
                splitRefund.reason shouldBe "matched_refund"
                splitRefund.parsed.shouldNotBeNull().toParsedBill().refund.shouldNotBeNull().refundedCents shouldBe cents

                // 3. Failed or pending refund notices MUST be rejected as noise.
                BankNotificationParser.parse(
                    pkg,
                    bank.bankName,
                    "您尾号为${tail}的${bank.label}信用卡退款失败${amt}元，请联系商户。",
                    postedAtMs,
                    zone,
                ).parsed.shouldBeNull()

                // 4. Genuine salary / reimbursement / transfer inflows MUST remain INCOME without refund metadata.
                val incomeBody = "您尾号为${tail}的${bank.label}储蓄卡于12月17日09:30${incomePhrase}${amt}元，账户余额98000.00元。"
                val incRes = BankNotificationParser.parse(pkg, bank.bankName, incomeBody, postedAtMs, zone)
                incRes.reason shouldBe "matched_income"
                val parsedInc = incRes.parsed.shouldNotBeNull()
                parsedInc.direction shouldBe Direction.INCOME
                parsedInc.amountCents shouldBe cents
                parsedInc.toParsedBill().refund.shouldBeNull()
            }
        }

    @Test
    fun `P1-4 BankCardHintExtractor ignores years dates and amounts after card keywords while keeping genuine 2026 tails`() =
        runBugProperty(
            bugId = "P1-4",
            testName = "card_tail_extractor_rejects_years_dates_and_amounts",
        ) { config ->
            val yearArb = Arb.int(2020..2035)
            val fourDigitAmountArb = Arb.int(1000..9999)
            val tailArb = Arb.int(1000..9999).withEdgecases(2025, 2026, 1375)

            checkAll(config, yearArb, fourDigitAmountArb, tailArb) { year, wholeAmt, tailNum ->
                val tail = tailNum.toString()

                // 1. Years/dates right after card or account keywords MUST NEVER be captured as cardTail.
                val dateTrapSamples = listOf(
                    "您的招行信用卡${year}年12月17日消费16.99元，可用额度50000.00元。",
                    "您的招行信用卡 ${year} 年12月17日消费16.99元。",
                    "您的工行储蓄卡${year}-12-17 14:01消费50.00元，余额1000.00元。",
                    "您的农行借记卡${year}/05/01入账100.00元，余额2000.00元。",
                    "您的银行卡${year}.05.01消费88.00元，余额3000.00元。",
                    "您的招商银行信用卡(${year}年)消费28.00元。",
                )
                for (sample in dateTrapSamples) {
                    BankCardHintExtractor.extract(sample, originPackage = "cmb.pb")?.cardTail.shouldBeNull()
                    BankCardHintExtractor.extract(sample, originPackage = null)?.cardTail.shouldBeNull()
                }

                // 2. Four-digit amounts right after card/account keywords MUST NEVER be captured as cardTail.
                val amountTrapSamples = listOf(
                    "您的招行信用卡${wholeAmt}.00元消费成功，可用额度50000.00元。",
                    "您的工行储蓄卡${wholeAmt}元转出成功，余额1000.00元。",
                    "您的账户 ${wholeAmt} 元入账成功。",
                    "您的账号${wholeAmt}人民币消费成功。",
                    "您的银行卡(${wholeAmt}元)消费成功。",
                )
                for (sample in amountTrapSamples) {
                    BankCardHintExtractor.extract(sample, originPackage = "cmb.pb")?.cardTail.shouldBeNull()
                    BankCardHintExtractor.extract(sample, originPackage = null)?.cardTail.shouldBeNull()
                }

                // 3. When a date trap precedes a real tail later in the same SMS, skip the date and extract the real tail.
                val mixedSms = "您的招商银行信用卡${year}年12月17日消费16.99元，卡号*${tail}。"
                BankCardHintExtractor.extract(mixedSms, originPackage = "cmb.pb").shouldNotBeNull().cardTail shouldBe tail

                // 4. Genuine card tails (including 2025/2026!) inside 尾号 or parentheses MUST still extract accurately.
                val genuineSms = "您尾号为${tail}的农行信用卡于${year}年12月17日消费16.99元。"
                BankCardHintExtractor.extract(genuineSms, originPackage = "com.android.bankabc").shouldNotBeNull().cardTail shouldBe tail

                val genuineScreen = "支付成功 ¥16.99\n支付方式\n中国农业银行信用卡(${tail})\n完成"
                BankCardHintExtractor.extract(genuineScreen).shouldNotBeNull().cardTail shouldBe tail
            }
        }
}
