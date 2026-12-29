/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.usecase.FullEditCaptureContext
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import java.time.ZoneId

/**
 * R03 regression tests:
 * Explicit non-bank payment method evidence (e.g., `支付方式：零钱` / `付款方式：余额` / `付款方式：花呗`)
 * must survive process kill & restart, Recycle Bin archive/restore, and JSON backup export/restore
 * without polluting A01 incremental import dedup or breaking normal bound-card merging.
 */
class ExplicitNonBankPersistencePropertyTest {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    @Test
    fun `R03 explicit non-bank screenshot survives process restart and blocks same-amount and forward-discount bank merge`() =
        runBugProperty(
            bugId = "R03",
            testName = "explicit_non_bank_survives_process_restart_across_commit_and_full_edit",
            iterations = 1,
        ) { _ ->
            val baseTs = 1_780_500_000_000L
            val variants = listOf(
                Triple("wechat_lingqian", PaymentApps.WECHAT, "支付成功\n瑞幸咖啡\n¥28.50\n支付方式：零钱"),
                Triple("alipay_balance", PaymentApps.ALIPAY, "支付成功\n瑞幸咖啡\n¥28.50\n付款方式：余额"),
                Triple("alipay_huabei_no_sub_acc", PaymentApps.ALIPAY, "支付成功\n瑞幸咖啡\n¥28.50\n付款方式：花呗"),
            )

            // 1. Standard commitCandidate path + process restart -> generic bank notify within 120s must NOT merge
            for ((label, pkg, screenText) in variants) {
                val clock = TestClockPort(baseTs, shanghai)
                val db = FakeDomainDatabase()
                db.seedBasicLedgerAndCategories()
                // Deliberately use neutral wallet account name with no sub-channel alias in name or note.
                val walletAcc = db.seedAccount("a_wallet", "主钱包账户", AccountType.ASSET, 500_000L)
                val abcAcc = db.seedAccount("a_abc", "农行储蓄卡(4321)", AccountType.ASSET, 200_000L)
                db.channelDefaultRepo.setChannelDefault("wechat", walletAcc.id)
                db.channelDefaultRepo.setChannelDefault("alipay", walletAcc.id)

                val fixture1 = db.useCases(clock)
                val screenCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:$pkg",
                    text = screenText,
                    receivedAt = baseTs,
                )
                val screenBill = ParsedBill(
                    amountCents = 2_850L,
                    direction = Direction.EXPENSE,
                    merchant = "瑞幸咖啡",
                    category = "餐饮美食",
                    occurredAt = baseTs,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )
                val ready1 = fixture1.capture
                    .prepareCandidate(screenCap, screenBill, "r03-std-1-$label", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val saved1 = fixture1.capture.commitCandidate(ready1.candidate)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                db.txRepo.getById(saved1.summary.transactionId).shouldNotBeNull().accountId shouldBe walletAcc.id

                // Simulate process death & cold restart: brand-new UseCase graph over same persisted DB.
                val t2 = baseTs + 60_000L
                clock.setNow(t2)
                val fixture2 = db.useCases(clock)

                val bankCap = Capture(
                    source = Source.NOTIFICATION,
                    origin = "bank_notify:com.android.bankabc",
                    text = "您尾号4321的农业银行借记卡于12月29日14:01完成支出28.50元，余额1971.50元。",
                    receivedAt = t2,
                )
                val bankBill = ParsedBill(
                    amountCents = 2_850L,
                    direction = Direction.EXPENSE,
                    merchant = "农业银行消费",
                    category = "其他",
                    occurredAt = t2,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )
                val prep2 = fixture2.capture.prepareCandidate(bankCap, bankBill, "r03-std-2-$label", requireReview = false)
                prep2.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val saved2 = fixture2.capture.commitCandidate(prep2.candidate)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()

                (saved2.summary.transactionId != saved1.summary.transactionId).shouldBeTrue()
                db.txRepo.getAll().size shouldBe 2
                db.txRepo.getById(saved1.summary.transactionId).shouldNotBeNull().accountId shouldBe walletAcc.id
                db.txRepo.getById(saved2.summary.transactionId).shouldNotBeNull().accountId shouldBe abcAcc.id
                db.accountRepo.getById(walletAcc.id).shouldNotBeNull().balanceCents shouldBe (500_000L - 2_850L)
                db.accountRepo.getById(abcAcc.id).shouldNotBeNull().balanceCents shouldBe (200_000L - 2_850L)

                // Also verify forward-discount bank alert (25.50 < 28.50 within 30s) after restart is blocked.
                val tDisc = baseTs + 10_000L
                clock.setNow(tDisc)
                val fixture3 = db.useCases(clock)
                val discBankCap = Capture(
                    source = Source.NOTIFICATION,
                    origin = "bank_notify:com.android.bankabc",
                    text = "您尾号4321的农业银行借记卡于12月29日14:00在瑞幸咖啡消费25.50元。",
                    receivedAt = tDisc,
                )
                val discBankBill = ParsedBill(
                    amountCents = 2_550L,
                    direction = Direction.EXPENSE,
                    merchant = "瑞幸咖啡",
                    category = "餐饮美食",
                    occurredAt = tDisc,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )
                val prepDisc = fixture3.capture.prepareCandidate(
                    discBankCap, discBankBill, "r03-disc-$label", requireReview = false,
                )
                prepDisc.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            }

            // 2. Full-edit commit path + process restart -> generic bank notify within 120s must NOT merge
            run {
                val clock = TestClockPort(baseTs, shanghai)
                val db = FakeDomainDatabase()
                val basics = db.seedBasicLedgerAndCategories()
                val walletAcc = db.seedAccount("a_wallet", "微信", AccountType.ASSET, 500_000L)
                val abcAcc = db.seedAccount("a_abc", "农行储蓄卡(4321)", AccountType.ASSET, 200_000L)
                db.channelDefaultRepo.setChannelDefault("wechat", walletAcc.id)

                val fixture1 = db.useCases(clock)
                val screenCap = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                    text = "支付成功\n瑞幸咖啡\n¥28.50\n支付方式：零钱",
                    receivedAt = baseTs,
                )
                val screenBill = ParsedBill(
                    amountCents = 2_850L,
                    direction = Direction.EXPENSE,
                    merchant = "瑞幸咖啡",
                    category = "餐饮美食",
                    occurredAt = baseTs,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )
                val ready1 = fixture1.capture
                    .prepareCandidate(screenCap, screenBill, "r03-fe-1", requireReview = false)
                    .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val feOutcome = fixture1.capture.commitFullEditHandoff(
                    draft = TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 2_850L,
                        categoryId = basics.foodCategoryId,
                        accountId = walletAcc.id,
                        merchant = "瑞幸咖啡",
                        occurredAtMs = baseTs,
                        source = TransactionSource.OCR,
                        origin = screenCap.origin,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                    context = FullEditCaptureContext(originCandidate = ready1.candidate),
                )
                val tx1Id = feOutcome.transaction.id

                val t2 = baseTs + 45_000L
                clock.setNow(t2)
                val fixture2 = db.useCases(clock)
                val bankCap = Capture(
                    source = Source.NOTIFICATION,
                    origin = "bank_notify:com.android.bankabc",
                    text = "您尾号4321的农业银行借记卡消费28.50元。",
                    receivedAt = t2,
                )
                val bankBill = ParsedBill(
                    amountCents = 2_850L,
                    direction = Direction.EXPENSE,
                    merchant = "农业银行消费",
                    category = "其他",
                    occurredAt = t2,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )
                val prep2 = fixture2.capture.prepareCandidate(bankCap, bankBill, "r03-fe-2", requireReview = false)
                prep2.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                fixture2.capture.commitCandidate(prep2.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()

                db.txRepo.getAll().size shouldBe 2
                db.txRepo.getById(tx1Id).shouldNotBeNull().accountId shouldBe walletAcc.id
                db.accountRepo.getById(abcAcc.id).shouldNotBeNull().balanceCents shouldBe (200_000L - 2_850L)
            }
        }

    @Test
    fun `R03 survives trash restore and full JSON backup restore while bound-card still merges after restart`() =
        runBugProperty(
            bugId = "R03",
            testName = "trash_restore_backup_restore_and_bound_card_regression",
            iterations = 1,
        ) { _ ->
            val baseTs = 1_780_600_000_000L
            val clock = TestClockPort(baseTs, shanghai)
            val db = FakeDomainDatabase()
            db.seedBasicLedgerAndCategories()
            val walletAcc = db.seedAccount("a_wallet", "微信", AccountType.ASSET, 500_000L)
            val abcAcc = db.seedAccount("a_abc", "农行储蓄卡(4321)", AccountType.ASSET, 200_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", walletAcc.id)

            val fixture1 = db.useCases(clock)
            val lingqianCap = Capture(
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.WECHAT}",
                text = "支付成功\n便利店\n¥18.00\n支付方式：零钱",
                receivedAt = baseTs,
            )
            val lingqianBill = ParsedBill(
                amountCents = 1_800L,
                direction = Direction.EXPENSE,
                merchant = "便利店",
                category = "餐饮美食",
                occurredAt = baseTs,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            val ready1 = fixture1.capture.prepareCandidate(lingqianCap, lingqianBill, "r03-trash-1", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val saved1 = fixture1.capture.commitCandidate(ready1.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()

            // 1. Archive to Recycle Bin -> restore -> restart -> bank notify within 120s must NOT swallow tx
            fixture1.manage.deleteTransactionWithSnapshot(saved1.summary.transactionId)
            val trashRow = db.trashRepo.getAll().single()
            val restored = fixture1.manage.restoreFromTrash(trashRow.id)
            restored.transaction.accountId shouldBe walletAcc.id

            val t2 = baseTs + 50_000L
            clock.setNow(t2)
            val fixtureAfterTrash = db.useCases(clock)
            val bankCap = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:com.android.bankabc",
                text = "您尾号4321的农业银行借记卡消费18.00元。",
                receivedAt = t2,
            )
            val bankBill = ParsedBill(
                amountCents = 1_800L,
                direction = Direction.EXPENSE,
                merchant = "农业银行消费",
                category = "其他",
                occurredAt = t2,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            val prepAfterTrash = fixtureAfterTrash.capture.prepareCandidate(
                bankCap, bankBill, "r03-trash-bank", requireReview = false,
            )
            prepAfterTrash.shouldBeInstanceOf<CapturePrepOutcome.Ready>()

            // 2. Full JSON backup export -> restore into fresh DB -> bank notify within 120s must NOT swallow tx
            val backupJson = fixtureAfterTrash.backup.exportJson()
            val db2 = FakeDomainDatabase()
            val fixtureRestored = db2.useCases(clock)
            fixtureRestored.backup.restoreFromJson(backupJson)
            val prepAfterBackup = fixtureRestored.capture.prepareCandidate(
                bankCap, bankBill, "r03-backup-bank", requireReview = false,
            )
            prepAfterBackup.shouldBeInstanceOf<CapturePrepOutcome.Ready>()

            // 3. Normal bound-card payment (no explicit non-bank method) MUST STILL merge after process restart
            val tBound = baseTs + 300_000L
            clock.setNow(tBound)
            val fixtureBound1 = db.useCases(clock)
            val boundCap = Capture(
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.WECHAT}",
                text = "支付成功\n星巴克\n¥36.00",
                receivedAt = tBound,
            )
            val boundBill = ParsedBill(
                amountCents = 3_600L,
                direction = Direction.EXPENSE,
                merchant = "星巴克",
                category = "餐饮美食",
                occurredAt = tBound,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            val boundReady = fixtureBound1.capture.prepareCandidate(boundCap, boundBill, "r03-bound-1", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val boundSaved = fixtureBound1.capture.commitCandidate(boundReady.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()

            val tBoundBank = tBound + 40_000L
            clock.setNow(tBoundBank)
            val fixtureBound2 = db.useCases(clock)
            val boundBankCap = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:com.android.bankabc",
                text = "您尾号4321的农业银行借记卡消费36.00元。",
                receivedAt = tBoundBank,
            )
            val boundBankBill = ParsedBill(
                amountCents = 3_600L,
                direction = Direction.EXPENSE,
                merchant = "农业银行消费",
                category = "其他",
                occurredAt = tBoundBank,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            val boundMerged = fixtureBound2.capture.prepareCandidate(
                boundBankCap, boundBankBill, "r03-bound-2", requireReview = false,
            )
            boundMerged.shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()
            boundMerged.existing.transactionId shouldBe boundSaved.summary.transactionId
            db.txRepo.getById(boundSaved.summary.transactionId).shouldNotBeNull().accountId shouldBe abcAcc.id
        }

    @Test
    fun `R03 A01 incremental JSON import with two explicit-non-bank expenses and refund never collides on internal marker`() =
        runBugProperty(
            bugId = "R03",
            testName = "a01_incremental_import_preserves_explicit_non_bank_without_false_dup",
            iterations = 1,
        ) { _ ->
            val baseTs = 1_780_700_000_000L
            val clock = TestClockPort(baseTs, shanghai)
            val srcDb = FakeDomainDatabase()
            val srcBasics = srcDb.seedBasicLedgerAndCategories()
            val srcWallet = srcDb.seedAccount("a_wx", "微信", AccountType.ASSET, 500_000L)
            srcDb.channelDefaultRepo.setChannelDefault("wechat", srcWallet.id)
            val srcFixture = srcDb.useCases(clock)

            // Book 2 independent explicit-non-bank expenses (NO externalTxId so internal marker is the ONLY identity)
            val exp1Ready = srcFixture.capture.prepareCandidate(
                capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "支付成功\n商户甲\n¥100.00\n支付方式：零钱", baseTs),
                bill = ParsedBill(10_000L, Direction.EXPENSE, "商户甲", "餐饮美食", baseTs, null, true, "ok", timeExplicit = true),
                eventKey = "r03-a01-exp1",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val exp1 = srcFixture.capture.commitCandidate(exp1Ready.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()

            val t2 = baseTs + 300_000L
            clock.setNow(t2)
            val exp2Ready = srcFixture.capture.prepareCandidate(
                capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "支付成功\n商户乙\n¥60.00\n支付方式：零钱", t2),
                bill = ParsedBill(6_000L, Direction.EXPENSE, "商户乙", "餐饮美食", t2, null, true, "ok", timeExplicit = true),
                eventKey = "r03-a01-exp2",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val exp2 = srcFixture.capture.commitCandidate(exp2Ready.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()

            // Add 1 linked refund of ¥10.00 to exp2
            val t3 = t2 + 60_000L
            clock.setNow(t3)
            val ref2 = srcFixture.commit.add(
                TransactionDraft(
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 1_000L,
                    categoryId = srcBasics.foodCategoryId,
                    accountId = srcWallet.id,
                    refundOfId = exp2.summary.transactionId,
                    merchant = "商户乙",
                    occurredAtMs = t3,
                ),
            )

            val snapshot = srcFixture.backup.exportSnapshot()
            // Verify source backup actually exported persisted identities for both explicit-non-bank expenses.
            snapshot.transactionIdentities[exp1.summary.uid].shouldNotBeNull().isNotEmpty().shouldBeTrue()
            snapshot.transactionIdentities[exp2.summary.uid].shouldNotBeNull().isNotEmpty().shouldBeTrue()
            val backupBytes = PlainBackupCodec.encode(snapshot).toByteArray(Charsets.UTF_8)

            // Import into a target DB that ALREADY contains an unrelated explicit-non-bank expense!
            val dstDb = FakeDomainDatabase()
            val dstBasics = dstDb.seedBasicLedgerAndCategories()
            val dstWallet = dstDb.seedAccount("a_wx", "微信", AccountType.ASSET, 500_000L)
            val dstAbc = dstDb.seedAccount("a_abc", "农行储蓄卡(4321)", AccountType.ASSET, 200_000L)
            dstDb.channelDefaultRepo.setChannelDefault("wechat", dstWallet.id)
            val dstFixture = dstDb.useCases(clock)

            val preExistingReady = dstFixture.capture.prepareCandidate(
                capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "支付成功\n老商户\n¥25.00\n支付方式：零钱", baseTs - 600_000L),
                bill = ParsedBill(2_500L, Direction.EXPENSE, "老商户", "餐饮美食", baseTs - 600_000L, null, true, "ok", timeExplicit = true),
                eventKey = "r03-a01-pre",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            dstFixture.capture.commitCandidate(preExistingReady.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()

            val preview = dstFixture.importer.preview(backupBytes, "r03-a01.json")
            preview.duplicateCount shouldBe 0
            preview.newRowCount shouldBe 3
            val commit = dstFixture.importer.commit(preview, dstBasics.ledgerId, skipDuplicates = true)
            commit.batch.importedCount shouldBe 3
            commit.batch.duplicateCount shouldBe 0
            commit.linkedRefundCount shouldBe 1

            val importedExp2 = dstDb.txRepo.getByUid(exp2.summary.uid).shouldNotBeNull()
            val importedRef2 = dstDb.txRepo.getByUid(ref2.uid).shouldNotBeNull()
            importedRef2.refundOfId shouldBe importedExp2.id
            // Balance = 500000 - 2500 (pre) - 10000 (exp1) - 6000 (exp2) + 1000 (ref2) = 482500
            dstDb.accountRepo.getById(dstWallet.id).shouldNotBeNull().balanceCents shouldBe (500_000L - 17_500L)

            // Re-import must be 100% idempotent
            val rePreview = dstFixture.importer.preview(backupBytes, "r03-a01.json")
            rePreview.duplicateCount shouldBe 3
            rePreview.newRowCount shouldBe 0

            // And imported exp2 STILL carries explicit-non-bank protection against a 120s bank notify!
            val dstRestarted = dstDb.useCases(TestClockPort(t2 + 30_000L, shanghai))
            val bankAfterImport = dstRestarted.capture.prepareCandidate(
                capture = Capture(Source.NOTIFICATION, "bank_notify:com.android.bankabc", "您尾号4321的农业银行借记卡消费60.00元。", t2 + 30_000L),
                bill = ParsedBill(6_000L, Direction.EXPENSE, "农业银行消费", "其他", t2 + 30_000L, null, true, "ok", timeExplicit = true),
                eventKey = "r03-a01-bank",
                requireReview = false,
            )
            bankAfterImport.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            dstDb.accountRepo.getById(dstAbc.id).shouldNotBeNull().balanceCents shouldBe 200_000L
        }
}
