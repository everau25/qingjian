/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.usecase.AccountChannelResolver
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * Property tests for bank notification card-tail account routing, unmatched-tail note fallback
 * (zero unsolicited account creation), and atomic balance-conserving cross-source merge between
 * screen captures (Meituan/WeChat/Alipay) and UID-0 bank notifications.
 */
class BankNotificationCapturePropertyTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun `BUG-BANK-05 card tail matches user account or falls back to bank default with tail note without creating accounts`() = runBugProperty(
        bugId = "BUG-BANK-05",
        testName = "card_tail_account_matching_and_no_auto_create",
    ) { config ->
        checkAll(
            config,
            Arb.int(1000..9999),
            SyntheticArbs.realisticBillCents(),
            Arb.boolean(),
        ) { tailNum, cents, hasTailLabeledAccount ->
            val tail = tailNum.toString()
            val db = FakeDomainDatabase()
            val clock = TestClockPort(Instant.parse("2026-12-17T06:02:00Z").toEpochMilli())
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()

            val abcDefault = db.seedAccount("a_abc", "农行卡", AccountType.ASSET, 100_000L)
            db.channelDefaultRepo.setChannelDefault("abc", abcDefault.id)
            val tailCard = if (hasTailLabeledAccount) {
                db.seedAccount("a_abc_cc", "农行信用卡 $tail", AccountType.LIABILITY, 0L)
            } else {
                null
            }
            val initialAccountCount = db.accountRepo.getAll(includeArchived = true).size

            val parsed = BankNotificationParser.parse(
                packageName = "com.android.bankabc",
                title = "中国农业银行",
                body = "您尾号为${tail}的农行信用卡于12月17日14:01发生一笔消费${Money.format(cents)}元，详情请...",
                postedAtMs = clock.nowMillis(),
                zoneId = zone,
            ).parsed!!

            val prep = fixture.capture.prepareCandidate(
                capture = parsed.toCapture(clock.nowMillis()),
                bill = parsed.toParsedBill(),
                eventKey = parsed.eventIdentity,
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()

            if (hasTailLabeledAccount) {
                prep.candidate.accountId shouldBe tailCard!!.id
                prep.candidate.note shouldBe ""
            } else {
                prep.candidate.accountId shouldBe abcDefault.id
                prep.candidate.note shouldBe "尾号$tail"
            }
            // NEVER auto-create unsolicited duplicate accounts!
            db.accountRepo.getAll(includeArchived = true).size shouldBe initialAccountCount
        }
    }

    @Test
    fun `BUG-BANK-06 screen capture then bank notification within 120s merges silently and conserves exact balances`() = runBugProperty(
        bugId = "BUG-BANK-06",
        testName = "screen_then_bank_silent_merge_balance_conservation",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            Arb.long(0L..90_000L),
            SyntheticArbs.syntheticBranchStore(),
        ) { cents, delayMs, store ->
            val baseMs = Instant.parse("2026-12-17T06:01:00Z").toEpochMilli()
            val clock = TestClockPort(baseMs)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()

            val defaultAccInit = 200_000L
            val defaultAcc = db.seedAccount("a_def", "默认钱包", AccountType.ASSET, defaultAccInit)
            val ccInit = 0L
            val abcCc = db.seedAccount("a_cc_1375", "农行信用卡 1375", AccountType.LIABILITY, ccInit)
            db.channelDefaultRepo.setChannelDefault(AccountChannelResolver.CHANNEL_DEFAULT, defaultAcc.id)

            // Step 1: Meituan screen books first (no card tail visible on that screen -> lands on default wallet).
            val screenCapture = Capture(
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.MEITUAN_WAIMAI}",
                text = "支付成功\n$store\n实付 ¥${Money.format(cents)}\n完成",
                receivedAt = baseMs,
            )
            val screenBill = ParsedBill(
                amountCents = cents,
                direction = Direction.EXPENSE,
                merchant = store,
                category = "餐饮美食",
                occurredAt = baseMs,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = false,
            )
            val prepScreen = fixture.capture.prepareCandidate(screenCapture, screenBill, "screen:$baseMs:$cents", false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            fixture.capture.commitCandidate(prepScreen.candidate, null)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()

            db.txRepo.getAll().size shouldBe 1
            db.accountRepo.getById(defaultAcc.id)!!.balanceCents shouldBe (defaultAccInit - cents)
            db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe ccInit

            // Step 2: ABC Bank notification arrives delayMs later -> MUST merge silently, keep store name,
            // move balance atomically from defaultAcc to abcCc, and write ZERO duplicate rows!
            val bankNow = baseMs + delayMs
            val parsedBank = BankNotificationParser.parse(
                packageName = "com.android.bankabc",
                title = "中国农业银行",
                body = "您尾号为1375的农行信用卡于12月17日14:01发生一笔消费${Money.format(cents)}元，详情请...",
                postedAtMs = bankNow,
                zoneId = zone,
            ).parsed!!
            val prepBank = fixture.capture.prepareCandidate(
                capture = parsedBank.toCapture(bankNow),
                bill = parsedBank.toParsedBill(),
                eventKey = parsedBank.eventIdentity,
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()

            prepBank.silentMerge.shouldBeTrue()
            prepBank.upgradedAccountName shouldBe "农行信用卡 1375"
            db.txRepo.getAll().size shouldBe 1
            val finalTx = db.txRepo.getAll().single()
            finalTx.merchant shouldBe store
            finalTx.accountId shouldBe abcCc.id
            // Exact balance conservation across account switch!
            db.accountRepo.getById(defaultAcc.id)!!.balanceCents shouldBe defaultAccInit
            // Credit card liability increases by +cents on expense (BookkeepingMath convention).
            db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe (ccInit + cents)
        }
    }

    @Test
    fun `BUG-NFC-DISCOUNT-01 alipay NFC pre-discount then ABC bank actual debit reconciles atomically and conserves balances`() =
        runBugProperty(
            bugId = "BUG-NFC-DISCOUNT-01",
            testName = "alipay_nfc_discount_reconcile_phase1_and_phase2_overlay_race",
        ) { config ->
            checkAll(
                config,
                Arb.long(500L..50_000L),
                Arb.long(1L..400L),
                Arb.long(1_000L..25_000L),
                Arb.boolean(),
            ) { origCents, discountCents, delayMs, overlayRacePhase2 ->
                val actualCents = origCents - discountCents
                // Real lunch timestamp: 2026-12-26 12:26:37.723 CST; ABC bank push body carries minute-only "12月26日12:26".
                val captureMs = Instant.parse("2026-12-26T04:26:37.723Z").toEpochMilli()
                val clock = TestClockPort(captureMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                db.seedBasicLedgerAndCategories()

                val alipayInit = 100_000L
                val alipayAcc = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, alipayInit)
                val ccInit = 0L
                val abcCc = db.seedAccount("a_cc_1375", "农行1375", AccountType.LIABILITY, ccInit)
                db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)

                val screenCapture = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.ALIPAY}",
                    text = "支付成功\n美味午餐\n¥${Money.format(origCents)}\n完成",
                    receivedAt = captureMs,
                )
                val screenBill = ParsedBill(
                    amountCents = origCents,
                    direction = Direction.EXPENSE,
                    merchant = "美味午餐",
                    category = "餐饮美食",
                    occurredAt = captureMs,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = false,
                )
                val prepScreen = fixture.capture.prepareCandidate(
                    capture = screenCapture,
                    bill = screenBill,
                    eventKey = "nfc:$captureMs:$origCents",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()

                val bankNow = captureMs + delayMs
                val parsedBank = BankNotificationParser.parse(
                    packageName = "com.android.bankabc",
                    title = "中国农业银行",
                    body = "您尾号为1375的农行信用卡于12月26日12:26发生一笔消费${Money.format(actualCents)}元（立减${Money.format(discountCents)}元），详情请点击查看",
                    postedAtMs = bankNow,
                    zoneId = zone,
                ).parsed!!

                if (!overlayRacePhase2) {
                    // Normal order: Alipay commits first, then ABC bank arrives -> Phase 1 reconciles immediately.
                    fixture.capture.commitCandidate(prepScreen.candidate, null)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    clock.advanceMillis(delayMs)
                    val prepBank = fixture.capture.prepareCandidate(
                        capture = parsedBank.toCapture(bankNow),
                        bill = parsedBank.toParsedBill(),
                        eventKey = parsedBank.eventIdentity,
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                    prepBank.silentMerge shouldBe false
                    prepBank.correctedAmountCents shouldBe actualCents
                    prepBank.upgradedAccountName shouldBe "农行1375"
                } else {
                    // 5s overlay countdown race: Bank arrives BEFORE Alipay commits, triggers Alipay flush, then commits in Phase 2.
                    clock.advanceMillis(delayMs)
                    val prepBank = fixture.capture.prepareCandidate(
                        capture = parsedBank.toCapture(bankNow),
                        bill = parsedBank.toParsedBill(),
                        eventKey = parsedBank.eventIdentity,
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(prepScreen.candidate, null)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    val bankCommit = fixture.capture.commitCandidate(prepBank.candidate, null)
                        .shouldBeInstanceOf<CaptureIngestResult.DuplicateSkipped>()
                    bankCommit.silentMerge shouldBe false
                    bankCommit.correctedAmountCents shouldBe actualCents
                    bankCommit.upgradedAccountName shouldBe "农行1375"
                }

                // Exactly 1 transaction survives with actual discounted amount, ABC card account, structured discountCents, and clean note!
                db.txRepo.getAll().size shouldBe 1
                val finalTx = db.txRepo.getAll().single()
                finalTx.amountCents shouldBe actualCents
                finalTx.discountCents shouldBe discountCents
                finalTx.originalAmountCents shouldBe origCents
                finalTx.accountId shouldBe abcCc.id
                finalTx.merchant shouldBe "美味午餐"
                finalTx.note.contains("·立减¥").shouldBeFalse()
                // Exact balance conservation: Alipay default restored, ABC credit card debited actualCents only!
                db.accountRepo.getById(alipayAcc.id)!!.balanceCents shouldBe alipayInit
                db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe (ccInit + actualCents)
            }
        }

    @Test
    fun `BUG-NFC-DISCOUNT-01 same-wallet notify reconciles while huabei and second bank push stay strictly separate`() =
        runBugProperty(
            bugId = "BUG-NFC-DISCOUNT-01",
            testName = "wallet_notify_reconcile_and_domain_anti_false_merge_guards",
            iterations = 40,
        ) { config ->
            checkAll(config, Arb.long(1000L..20_000L), Arb.long(10L..300L)) { origCents, discountCents ->
                val actualCents = origCents - discountCents
                val baseMs = Instant.parse("2026-12-26T04:26:37Z").toEpochMilli()

                // Part A: Alipay balance (no bank notify) -> Alipay wallet push with discounted amount reconciles cleanly.
                run {
                    val clock = TestClockPort(baseMs)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val alipayInit = 50_000L
                    val alipayAcc = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, alipayInit)
                    db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)

                    val screenPrep = fixture.capture.prepareCandidate(
                        capture = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n¥${Money.format(origCents)}\n完成", baseMs),
                        bill = ParsedBill(origCents, Direction.EXPENSE, "支付宝支出", "其他", baseMs, null, true, "ok", false),
                        eventKey = "nfc:wallet:$baseMs",
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(screenPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val notifyMs = baseMs + 4_000L
                    val walletNotify = BankNotificationParser.parse(
                        packageName = PaymentApps.ALIPAY,
                        title = "交易提醒",
                        body = "你有一笔${Money.format(actualCents)}元的支出",
                        postedAtMs = notifyMs,
                        zoneId = zone,
                    ).parsed!!
                    val walletPrep = fixture.capture.prepareCandidate(
                        capture = walletNotify.toCapture(notifyMs),
                        bill = walletNotify.toParsedBill(),
                        eventKey = walletNotify.eventIdentity,
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                    walletPrep.correctedAmountCents shouldBe actualCents
                    walletPrep.silentMerge shouldBe false
                    db.txRepo.getAll().size shouldBe 1
                    db.txRepo.getAll().single().amountCents shouldBe actualCents
                    db.accountRepo.getById(alipayAcc.id)!!.balanceCents shouldBe (alipayInit - actualCents)
                }

                // Part B: Explicit 花呗 purchase + unrelated smaller ABC bank auto-debit 10s later MUST stay 2 separate bills!
                run {
                    val clock = TestClockPort(baseMs)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val huabei = db.seedAccount("a_huabei", "花呗", AccountType.LIABILITY, 0L)
                    val abcCc = db.seedAccount("a_cc_1375", "农行1375", AccountType.LIABILITY, 0L)
                    db.channelDefaultRepo.setChannelDefault("huabei", huabei.id)

                    val screenPrep = fixture.capture.prepareCandidate(
                        capture = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n付款方式：花呗\n¥${Money.format(origCents)}", baseMs),
                        bill = ParsedBill(origCents, Direction.EXPENSE, "奶茶店", "餐饮美食", baseMs, null, true, "ok", false),
                        eventKey = "nfc:huabei:$baseMs",
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(screenPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val bankMs = baseMs + 10_000L
                    val bankPush = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为1375的农行信用卡于12月26日12:26发生一笔消费${Money.format(actualCents)}元",
                        postedAtMs = bankMs,
                        zoneId = zone,
                    ).parsed!!
                    val bankPrep = fixture.capture.prepareCandidate(
                        capture = bankPush.toCapture(bankMs),
                        bill = bankPush.toParsedBill(),
                        eventKey = bankPush.eventIdentity,
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(bankPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    db.txRepo.getAll().size shouldBe 2
                    db.accountRepo.getById(huabei.id)!!.balanceCents shouldBe origCents
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe actualCents
                }

                // Part C: Exact-amount bank merge locks the tx so a second smaller bank push 10s later MUST stay separate!
                run {
                    val clock = TestClockPort(baseMs)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val alipayAcc = db.seedAccount("a_alipay", "支付宝", AccountType.ASSET, 50_000L)
                    val abcCc = db.seedAccount("a_cc_1375", "农行1375", AccountType.LIABILITY, 0L)
                    db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)

                    val screenPrep = fixture.capture.prepareCandidate(
                        capture = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n¥${Money.format(origCents)}", baseMs),
                        bill = ParsedBill(origCents, Direction.EXPENSE, "便利店", "日用百货", baseMs, null, true, "ok", false),
                        eventKey = "nfc:lock:$baseMs",
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(screenPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val exactBankMs = baseMs + 2_000L
                    val exactPush = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为1375的农行信用卡于12月26日12:26发生一笔消费${Money.format(origCents)}元",
                        postedAtMs = exactBankMs,
                        zoneId = zone,
                    ).parsed!!
                    fixture.capture.prepareCandidate(
                        exactPush.toCapture(exactBankMs),
                        exactPush.toParsedBill(),
                        exactPush.eventIdentity,
                        false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()

                    val secondBankMs = baseMs + 12_000L
                    val secondPush = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为1375的农行信用卡于12月26日12:26发生一笔消费${Money.format(actualCents)}元",
                        postedAtMs = secondBankMs,
                        zoneId = zone,
                    ).parsed!!
                    val secondPrep = fixture.capture.prepareCandidate(
                        secondPush.toCapture(secondBankMs),
                        secondPush.toParsedBill(),
                        secondPush.eventIdentity,
                        false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    fixture.capture.commitCandidate(secondPrep.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    db.txRepo.getAll().size shouldBe 2
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe (origCents + actualCents)
                }
            }
        }

    @Test
    fun `P0-3 bank refund notification links matching card expense as REVIEW refund and skips orphan refund without inflating income`() =
        runBugProperty(
            bugId = "P0-3",
            testName = "bank_refund_notification_domain_linkage_and_no_fake_income",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                Arb.int(1000..9999),
                SyntheticArbs.realisticBillCents(),
            ) { tailNum, cents ->
                val tail = tailNum.toString()
                val baseMs = Instant.parse("2026-12-17T06:01:00Z").toEpochMilli()

                // 1. Matching original expense on the same bank card -> links as REVIEW REFUND, never INCOME!
                run {
                    val clock = TestClockPort(baseMs, zone)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    val basics = db.seedBasicLedgerAndCategories()
                    val abcCc = db.seedAccount("a_abc_cc", "农行信用卡 $tail", AccountType.LIABILITY, 0L)

                    val origBank = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为${tail}的农行信用卡于12月17日14:01发生一笔消费${Money.format(cents)}元",
                        postedAtMs = baseMs,
                        zoneId = zone,
                    ).parsed!!
                    val origPrep = fixture.capture.prepareCandidate(
                        origBank.toCapture(baseMs), origBank.toParsedBill(), origBank.eventIdentity, false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val origSaved = fixture.capture.commitCandidate(origPrep.candidate, null)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe cents

                    val refundMs = baseMs + 3_600_000L
                    clock.advanceMillis(3_600_000L)
                    val refundBank = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为${tail}的农行信用卡于12月17日15:01消费退款${Money.format(cents)}元",
                        postedAtMs = refundMs,
                        zoneId = zone,
                    ).parsed!!
                    val refundPrep = fixture.capture.prepareCandidate(
                        refundBank.toCapture(refundMs), refundBank.toParsedBill(), refundBank.eventIdentity, false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    refundPrep.candidate.type shouldBe com.evenau25.qingjian.core.bookkeeping.TransactionKind.REFUND
                    refundPrep.candidate.refundOfId shouldBe origSaved.summary.transactionId
                    refundPrep.candidate.reviewState shouldBe com.evenau25.qingjian.domain.model.TransactionReviewState.REVIEW

                    // Confirming the refund posts it cleanly, restores card balance to 0, and keeps income == 0!
                    val refundSaved = fixture.capture.commitCandidate(
                        refundPrep.candidate,
                        com.evenau25.qingjian.domain.port.CaptureUserOverrides(confirmPosted = true),
                    ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    refundSaved.isRefundDelta.shouldBeTrue()
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe 0L

                    val stats = fixture.stats.loadForPeriod(
                        basics.ledgerId,
                        com.evenau25.qingjian.domain.model.StatsPeriodType.MONTH,
                        Instant.ofEpochMilli(refundMs).atZone(zone).toLocalDate(),
                    )
                    stats.totalIncomeCents shouldBe 0L
                    stats.netExpenseCents shouldBe 0L
                }

                // 2. Orphan bank refund with NO matching original expense -> safely skipped, ZERO INCOME created!
                run {
                    val clock = TestClockPort(baseMs, zone)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val abcDebit = db.seedAccount("a_abc_db", "农行储蓄卡 $tail", AccountType.ASSET, 50_000L)

                    val orphanRefund = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为${tail}的农行储蓄卡于12月17日15:01退货入账${Money.format(cents)}元，当前余额50000.00元。",
                        postedAtMs = baseMs,
                        zoneId = zone,
                    ).parsed!!
                    fixture.capture.prepareCandidate(
                        orphanRefund.toCapture(baseMs), orphanRefund.toParsedBill(), orphanRefund.eventIdentity, false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Skipped>()
                    db.txRepo.getAll().size shouldBe 0
                    db.accountRepo.getById(abcDebit.id)!!.balanceCents shouldBe 50_000L
                }
            }
        }

    @Test
    fun `U-3 Alipay JD PDD refund notifications link 30-day expenses and silently deduplicate dual-path bank refunds`() =
        runBugProperty(
            bugId = "U-3",
            testName = "multichannel_refund_linkage_and_dual_path_silent_dedup",
            iterations = 24,
        ) { config ->
            checkAll(
                config,
                Arb.int(1000..9999),
                SyntheticArbs.realisticBillCents(),
                Arb.long(3_000L..600_000L),
                Arb.boolean(),
            ) { tailNum, cents, dualDelayMs, bankArrivesFirst ->
                val tail = tailNum.toString()
                val amt = Money.format(cents)
                val baseMs = Instant.parse("2026-12-20T04:00:00Z").toEpochMilli()

                // 1. JD expense paid by ABC credit card -> JD refund & ABC bank refund in either order (3s..10min)
                //    MUST record exactly 1 REFUND and silently suppress the second path without error!
                run {
                    val clock = TestClockPort(baseMs, zone)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    val basics = db.seedBasicLedgerAndCategories()
                    val abcCc = db.seedAccount("a_abc_cc", "农业银行信用卡 $tail", AccountType.LIABILITY, 0L)

                    val jdOrigCapture = Capture(
                        source = Source.OCR,
                        origin = "payment_auto:${PaymentApps.JD}",
                        text = "支付成功\n京东支付¥$amt\n农业银行信用卡($tail)",
                        receivedAt = baseMs,
                    )
                    val jdOrigBill = ParsedBill(cents, Direction.EXPENSE, "示例药品名称", "日用购物", baseMs, null, true, "ok", false)
                    val jdOrigPrep = fixture.capture.prepareCandidate(jdOrigCapture, jdOrigBill, "jd-orig:$baseMs:$cents", false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val jdOrigSaved = fixture.capture.commitCandidate(jdOrigPrep.candidate, null)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe cents

                    val refundStartMs = baseMs + 2 * 3_600_000L
                    clock.advanceMillis(2 * 3_600_000L)
                    val jdRefund = BankNotificationParser.parse(
                        packageName = PaymentApps.JD,
                        title = "退款成功提醒",
                        body = "您的订单【退款-示例药品名称...】已退款${amt}元至农业银行信用卡*${tail}",
                        postedAtMs = refundStartMs,
                        zoneId = zone,
                    ).parsed!!
                    val bankRefund = BankNotificationParser.parse(
                        packageName = "com.android.bankabc",
                        title = "中国农业银行",
                        body = "您尾号为${tail}的农行信用卡消费退款${amt}元",
                        postedAtMs = refundStartMs + dualDelayMs,
                        zoneId = zone,
                    ).parsed!!

                    val (first, firstMs, second, secondMs) = if (bankArrivesFirst) {
                        listOf(bankRefund, refundStartMs, jdRefund, refundStartMs + dualDelayMs)
                    } else {
                        listOf(jdRefund, refundStartMs, bankRefund, refundStartMs + dualDelayMs)
                    }
                    val firstParsed = first as com.evenau25.qingjian.core.bank.ParsedBankNotification
                    val secondParsed = second as com.evenau25.qingjian.core.bank.ParsedBankNotification

                    val firstPrep = fixture.capture.prepareCandidate(
                        firstParsed.toCapture(firstMs as Long), firstParsed.toParsedBill(), firstParsed.eventIdentity, false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    firstPrep.candidate.type shouldBe com.evenau25.qingjian.core.bookkeeping.TransactionKind.REFUND
                    firstPrep.candidate.refundOfId shouldBe jdOrigSaved.summary.transactionId
                    firstPrep.candidate.reviewState shouldBe com.evenau25.qingjian.domain.model.TransactionReviewState.REVIEW
                    fixture.capture.commitCandidate(
                        firstPrep.candidate,
                        com.evenau25.qingjian.domain.port.CaptureUserOverrides(confirmPosted = true),
                    ).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    clock.advanceMillis(dualDelayMs)
                    val secondPrep = fixture.capture.prepareCandidate(
                        secondParsed.toCapture(secondMs as Long), secondParsed.toParsedBill(), secondParsed.eventIdentity, false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                    secondPrep.silentMerge.shouldBeTrue()

                    // Exactly 1 root expense + 1 linked refund; card balance back to 0; income == 0!
                    db.txRepo.getAll().size shouldBe 2
                    db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe 0L
                    val stats = fixture.stats.loadForPeriod(
                        basics.ledgerId,
                        com.evenau25.qingjian.domain.model.StatsPeriodType.MONTH,
                        Instant.ofEpochMilli(secondMs).atZone(zone).toLocalDate(),
                    )
                    stats.totalIncomeCents shouldBe 0L
                    stats.netExpenseCents shouldBe 0L
                }

                // 2. Two identical-amount JD orders on the same card: refund #1 + bank dual-path 2min later
                //    MUST silently suppress without touching order #2; second JD refund then links order #2!
                run {
                    val clock = TestClockPort(baseMs, zone)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    db.seedAccount("a_abc_cc", "农业银行信用卡 $tail", AccountType.LIABILITY, 0L)

                    val orig1 = fixture.capture.prepareCandidate(
                        Capture(Source.OCR, "payment_auto:${PaymentApps.JD}", "支付成功\n京东支付¥$amt\n农业银行信用卡($tail)", baseMs),
                        ParsedBill(cents, Direction.EXPENSE, "京东商品一", "日用购物", baseMs, null, true, "ok", false),
                        "jd-pair-1:$baseMs",
                        false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val saved1 = fixture.capture.commitCandidate(orig1.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val secondOrderMs = baseMs + 300_000L
                    clock.advanceMillis(300_000L)
                    val orig2 = fixture.capture.prepareCandidate(
                        Capture(Source.OCR, "payment_auto:${PaymentApps.JD}", "支付成功\n京东支付¥$amt\n农业银行信用卡($tail)", secondOrderMs),
                        ParsedBill(cents, Direction.EXPENSE, "京东商品二", "日用购物", secondOrderMs, null, true, "ok", false),
                        "jd-pair-2:$secondOrderMs",
                        false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val saved2 = fixture.capture.commitCandidate(orig2.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val r1Ms = secondOrderMs + 3_600_000L
                    clock.advanceMillis(3_600_000L)
                    val jdR1 = BankNotificationParser.parse(
                        PaymentApps.JD, "退款成功提醒", "您的订单【退款-京东商品二...】已退款${amt}元至农业银行信用卡*${tail}", r1Ms, zone,
                    ).parsed!!
                    val r1Prep = fixture.capture.prepareCandidate(jdR1.toCapture(r1Ms), jdR1.toParsedBill(), jdR1.eventIdentity, false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    r1Prep.candidate.refundOfId shouldBe saved2.summary.transactionId
                    fixture.capture.commitCandidate(r1Prep.candidate, com.evenau25.qingjian.domain.port.CaptureUserOverrides(confirmPosted = true))
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    // Bank dual-path arrives 2 minutes later -> MUST silently suppress, NOT link to saved1!
                    val bankR1Ms = r1Ms + 120_000L
                    clock.advanceMillis(120_000L)
                    val bankR1 = BankNotificationParser.parse(
                        "com.android.bankabc", "中国农业银行", "您尾号为${tail}的农行信用卡消费退款${amt}元", bankR1Ms, zone,
                    ).parsed!!
                    val bankR1Prep = fixture.capture.prepareCandidate(bankR1.toCapture(bankR1Ms), bankR1.toParsedBill(), bankR1.eventIdentity, false)
                        .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                    bankR1Prep.silentMerge.shouldBeTrue()
                    db.txRepo.getLinkedRefunds(saved1.summary.transactionId).size shouldBe 0

                    // Genuine second JD refund 4 minutes later -> MUST link to saved1!
                    val r2Ms = r1Ms + 240_000L
                    clock.advanceMillis(120_000L)
                    val jdR2 = BankNotificationParser.parse(
                        PaymentApps.JD, "退款成功提醒", "您的订单【退款-京东商品一...】已退款${amt}元至农业银行信用卡*${tail}", r2Ms, zone,
                    ).parsed!!
                    val r2Prep = fixture.capture.prepareCandidate(jdR2.toCapture(r2Ms), jdR2.toParsedBill(), jdR2.eventIdentity, false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    r2Prep.candidate.refundOfId shouldBe saved1.summary.transactionId
                }

                // 3. Taobao purchase -> Alipay "退款提醒" links + T+1 delayed bank refund (>10min) silently deduplicates;
                //    plus 5s overlay countdown race (both pass Phase 1, second deduplicates silently in Phase 2).
                run {
                    val clock = TestClockPort(baseMs, zone)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val abcCc = db.seedAccount("a_abc_cc", "农业银行信用卡 $tail", AccountType.LIABILITY, 0L)

                    val tbOrig = fixture.capture.prepareCandidate(
                        Capture(Source.OCR, "payment_auto:${PaymentApps.TAOBAO}", "已下单\n示例商品名\n农业银行信用卡($tail)\n¥$amt", baseMs),
                        ParsedBill(cents, Direction.EXPENSE, "示例商品名", "购物消费", baseMs, null, true, "ok", false),
                        "tb-orig:$baseMs",
                        false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val tbSaved = fixture.capture.commitCandidate(tbOrig.candidate, null).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    tbSaved.summary.accountName shouldBe abcCc.name

                    val refundMs = baseMs + 3_600_000L
                    clock.advanceMillis(3_600_000L)
                    val alipayRef = BankNotificationParser.parse(
                        PaymentApps.ALIPAY, "退款提醒", "你收到一笔${amt}元退款，点此查看账单详情！", refundMs, zone,
                    ).parsed!!
                    val raceBankRef = BankNotificationParser.parse(
                        "com.android.bankabc", "中国农业银行", "您尾号为${tail}的农行信用卡消费退款${amt}元", refundMs + 3_000L, zone,
                    ).parsed!!

                    // Phase-1 race: both prepare before either commits.
                    val prepAli = fixture.capture.prepareCandidate(alipayRef.toCapture(refundMs), alipayRef.toParsedBill(), alipayRef.eventIdentity, false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val prepBankRace = fixture.capture.prepareCandidate(raceBankRef.toCapture(refundMs + 3_000L), raceBankRef.toParsedBill(), raceBankRef.eventIdentity, false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    prepAli.candidate.refundOfId shouldBe tbSaved.summary.transactionId
                    prepBankRace.candidate.refundOfId shouldBe tbSaved.summary.transactionId

                    fixture.capture.commitCandidate(prepAli.candidate, com.evenau25.qingjian.domain.port.CaptureUserOverrides(confirmPosted = true))
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                    val bankRaceCommit = fixture.capture.commitCandidate(prepBankRace.candidate, null)
                        .shouldBeInstanceOf<CaptureIngestResult.DuplicateSkipped>()
                    bankRaceCommit.silentMerge.shouldBeTrue()

                    // Next-day T+1 delayed bank refund (> 10 min) on already-full order -> silent dedup, NOT error!
                    val nextDayMs = refundMs + 24 * 3_600_000L
                    clock.advanceMillis(24 * 3_600_000L)
                    val tPlusOneBank = BankNotificationParser.parse(
                        "com.android.bankabc", "中国农业银行", "您尾号为${tail}的农行信用卡于12月21日13:00消费退款${amt}元", nextDayMs, zone,
                    ).parsed!!
                    val tPlusOnePrep = fixture.capture.prepareCandidate(tPlusOneBank.toCapture(nextDayMs), tPlusOneBank.toParsedBill(), tPlusOneBank.eventIdentity, false)
                        .shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
                    tPlusOnePrep.silentMerge.shouldBeTrue()
                }

                // 4. PDD WeChat-pay purchase -> PDD "退款成功通知" links cleanly; orphan PDD/Alipay refund safely skips.
                run {
                    val clock = TestClockPort(baseMs, zone)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    db.seedBasicLedgerAndCategories()
                    val wechatAcc = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 100_000L)

                    val pddOrig = fixture.capture.prepareCandidate(
                        Capture(Source.OCR, "payment_auto:${PaymentApps.PINDUODUO}", "微信支付\n已扣费¥$amt\n本单已省1.00元", baseMs),
                        ParsedBill(cents, Direction.EXPENSE, "拼多多", "购物消费", baseMs, null, true, "ok", false),
                        "pdd-orig:$baseMs",
                        false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    val pddSaved = fixture.capture.commitCandidate(
                        pddOrig.candidate,
                        com.evenau25.qingjian.domain.port.CaptureUserOverrides(accountId = wechatAcc.id, confirmPosted = true),
                    ).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                    val pddRefMs = baseMs + 1_800_000L
                    clock.advanceMillis(1_800_000L)
                    val pddRef = BankNotificationParser.parse(
                        PaymentApps.PINDUODUO,
                        "退款成功通知",
                        "尊敬的用户，您的${amt}元退款已退款成功。钱款已退回至您的微...",
                        pddRefMs,
                        zone,
                    ).parsed!!
                    val pddRefPrep = fixture.capture.prepareCandidate(pddRef.toCapture(pddRefMs), pddRef.toParsedBill(), pddRef.eventIdentity, false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    pddRefPrep.candidate.refundOfId shouldBe pddSaved.summary.transactionId
                    pddRefPrep.candidate.accountId shouldBe wechatAcc.id

                    // Orphan refund with an unmatched amount -> safely Skipped, ZERO INCOME created!
                    val orphanAmt = Money.format(cents + 777L)
                    val orphanAli = BankNotificationParser.parse(
                        PaymentApps.ALIPAY, "退款提醒", "你收到一笔${orphanAmt}元退款，点此查看账单详情！", pddRefMs, zone,
                    ).parsed!!
                    fixture.capture.prepareCandidate(orphanAli.toCapture(pddRefMs), orphanAli.toParsedBill(), orphanAli.eventIdentity, false)
                        .shouldBeInstanceOf<CapturePrepOutcome.Skipped>()
                }
            }
        }
}
