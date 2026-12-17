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
}
