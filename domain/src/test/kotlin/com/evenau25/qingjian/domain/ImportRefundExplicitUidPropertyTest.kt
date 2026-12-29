/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.ImportPreview
import com.evenau25.qingjian.domain.model.ImportPreviewRow
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.checkAll
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * R04 regression & property tests:
 * - Explicit `refundOfUid` MUST match ONLY verified same-batch mapping or exact DB root EXPENSE
 *   in the target ledger — NEVER falling back to `externalTxId` or underscore-prefix matching.
 * - Legacy `refundOfUid == null` fallback enforces scoped-identity priority, cross-source isolation,
 *   unambiguous single-parent resolution, and underscore-prefix collision protection.
 */
class ImportRefundExplicitUidPropertyTest {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    @Test
    fun `R04 explicit missing refundOfUid in 26-col QingJian CSV never falls back to same externalTxId across same or different sources`() =
        runBugProperty(
            bugId = "R04",
            testName = "explicit_missing_refund_of_uid_blocks_external_tx_id_fallback",
            iterations = 20,
        ) { config ->
            val sourcePairs = listOf(
                "csv:test" to "csv:test",
                "com.example.first" to "com.example.second",
                "csv:${PaymentApps.ALIPAY}" to "csv:${PaymentApps.ALIPAY}",
            )
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
            ) { ts, rawAmt, merchant ->
                val expAmt = rawAmt.coerceAtLeast(2_000L)
                val refundAmt = (expAmt / 4L).coerceAtLeast(100L)

                for ((expOrigin, refOrigin) in sourcePairs) {
                    val clock = TestClockPort(ts, shanghai)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    val basics = db.seedBasicLedgerAndCategories()
                    val initialBal = 500_000L
                    val wx = db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, initialBal)

                    val uid1 = UUID.nameUUIDFromBytes("r04-exp-$ts-$expOrigin".toByteArray()).toString()
                    val uid2 = UUID.nameUUIDFromBytes("r04-ref-$ts-$refOrigin".toByteArray()).toString()
                    val missingParentUid = "missing-parent-$ts"
                    val sharedExternalId = "ABC123"

                    // Batch 1: import 26-col QingJian CSV expense uid-1 with externalTxId = ABC123
                    val batch1Csv = CsvExporter.exportToBytes(
                        listOf(
                            CsvExportRow(
                                uid = uid1,
                                occurredAtMs = ts,
                                kind = TransactionKind.EXPENSE,
                                amountCents = expAmt,
                                category = "餐饮美食",
                                accountName = "微信零钱",
                                merchant = merchant,
                                source = Source.MANUAL,
                                origin = expOrigin,
                                transactionId = sharedExternalId,
                                recordedAtMs = ts,
                            ),
                        ),
                        shanghai,
                    )
                    val prev1 = fixture.importer.previewStream(ByteArrayInputStream(batch1Csv), "batch1.csv")
                    prev1.format shouldBe ImportBatchFormat.QINGJIAN_CSV
                    prev1.errorCount shouldBe 0
                    prev1.newRowCount shouldBe 1
                    val commit1 = fixture.importer.commit(prev1, basics.ledgerId, skipDuplicates = true)
                    commit1.batch.importedCount shouldBe 1
                    val persistedExp = db.txRepo.getByUid(uid1).shouldNotBeNull()
                    val balanceAfterBatch1 = initialBal - expAmt
                    db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe balanceAfterBatch1

                    // Batch 2: 26-col QingJian CSV refund uid-2 explicitly specifying missingParentUid + same externalTxId = ABC123
                    val batch2Csv = CsvExporter.exportToBytes(
                        listOf(
                            CsvExportRow(
                                uid = uid2,
                                occurredAtMs = ts + 60_000L,
                                kind = TransactionKind.REFUND,
                                amountCents = refundAmt,
                                category = "餐饮美食",
                                accountName = "微信零钱",
                                merchant = merchant,
                                source = Source.MANUAL,
                                origin = refOrigin,
                                transactionId = sharedExternalId,
                                recordedAtMs = ts + 60_000L,
                                refundOfUid = missingParentUid,
                            ),
                        ),
                        shanghai,
                    )
                    val prev2 = fixture.importer.previewStream(ByteArrayInputStream(batch2Csv), "batch2.csv")
                    prev2.format shouldBe ImportBatchFormat.QINGJIAN_CSV
                    prev2.totalRows shouldBe 1
                    prev2.newRowCount shouldBe 0
                    prev2.duplicateCount shouldBe 0
                    prev2.errorCount shouldBe 1
                    prev2.rows.shouldBeEmpty()
                    prev2.errorMessages.single() shouldContain missingParentUid

                    val commit2 = fixture.importer.commit(prev2, basics.ledgerId, skipDuplicates = true)
                    commit2.batch.importedCount shouldBe 0
                    commit2.batch.errorCount shouldBe 1
                    commit2.linkedRefundCount shouldBe 0
                    db.txRepo.getByUid(uid2) shouldBe null
                    db.txRepo.getLinkedRefunds(persistedExp.id).shouldBeEmpty()
                    db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe balanceAfterBatch1

                    // Defense-in-depth: direct commit() with manually constructed preview row MUST ALSO skip & never attach to uid-1
                    val manualPreview = ImportPreview(
                        format = ImportBatchFormat.QINGJIAN_CSV,
                        fileName = "manual-bypass.csv",
                        fileSha256 = "sha-manual-$ts",
                        totalRows = 1,
                        rows = listOf(
                            ImportPreviewRow(
                                uid = uid2,
                                occurredAtMs = ts + 60_000L,
                                kind = TransactionKind.REFUND,
                                amountCents = refundAmt,
                                categoryName = "餐饮美食",
                                accountName = "微信零钱",
                                merchant = merchant,
                                source = Source.MANUAL,
                                origin = refOrigin,
                                externalTxId = sharedExternalId,
                                refundOfUid = missingParentUid,
                            ),
                        ),
                        duplicateCount = 0,
                        errorMessages = emptyList(),
                    )
                    val directCommit = fixture.importer.commit(manualPreview, basics.ledgerId, skipDuplicates = true)
                    directCommit.batch.importedCount shouldBe 0
                    directCommit.batch.skippedCount shouldBe 1
                    directCommit.linkedRefundCount shouldBe 0
                    db.txRepo.getByUid(uid2) shouldBe null
                    db.txRepo.getLinkedRefunds(persistedExp.id).shouldBeEmpty()
                    db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe balanceAfterBatch1
                }
            }
        }

    @Test
    fun `R04 explicit refundOfUid pointing to non-expense transaction reports preview error and never falls back to externalTxId`() =
        runBugProperty(
            bugId = "R04",
            testName = "explicit_refund_of_uid_non_expense_target_blocked",
            iterations = 20,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
            ) { ts, rawAmt, merchant ->
                val expAmt = rawAmt.coerceAtLeast(1_000L)
                val refundAmt = (expAmt / 2L).coerceAtLeast(100L)
                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val wx = db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 500_000L)
                val card = db.seedAccount("u_card", "招行卡", AccountType.ASSET, 200_000L)

                val expTx = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-real-exp-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = wx.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        origin = "csv:test",
                        externalTxId = "SHARED_TX_999",
                    ),
                )
                val incomeTx = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-income-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.INCOME,
                        amountCents = expAmt,
                        categoryId = basics.fallbackIncomeCategoryId,
                        accountId = wx.id,
                        merchant = "发薪",
                        occurredAtMs = ts + 1_000L,
                    ),
                )
                val transferTx = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-transfer-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.TRANSFER,
                        amountCents = expAmt,
                        accountId = wx.id,
                        toAccountId = card.id,
                        merchant = "转账",
                        occurredAtMs = ts + 2_000L,
                    ),
                )
                val balBefore = db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents

                val csvBytes = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "r04-ref-to-income-$ts",
                            occurredAtMs = ts + 30_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = refundAmt,
                            category = "餐饮美食",
                            accountName = "微信零钱",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "SHARED_TX_999",
                            refundOfUid = incomeTx.uid,
                        ),
                        CsvExportRow(
                            uid = "r04-ref-to-transfer-$ts",
                            occurredAtMs = ts + 40_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = refundAmt,
                            category = "餐饮美食",
                            accountName = "微信零钱",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "SHARED_TX_999",
                            refundOfUid = transferTx.uid,
                        ),
                    ),
                    shanghai,
                )

                val preview = fixture.importer.preview(csvBytes, "non-expense-parent.csv")
                preview.totalRows shouldBe 2
                preview.newRowCount shouldBe 0
                preview.errorCount shouldBe 2
                preview.rows.shouldBeEmpty()
                preview.errorMessages.any { it.contains(incomeTx.uid) }.shouldBeTrue()
                preview.errorMessages.any { it.contains(transferTx.uid) }.shouldBeTrue()

                val commit = fixture.importer.commit(preview, basics.ledgerId, skipDuplicates = true)
                commit.batch.importedCount shouldBe 0
                commit.linkedRefundCount shouldBe 0
                db.txRepo.getLinkedRefunds(expTx.id).shouldBeEmpty()
                db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe balBefore
            }
        }

    @Test
    fun `R04 underscore-prefix collisions are blocked for explicit missing UID, cross-source, unscoped, short, and multi-underscore IDs`() =
        runBugProperty(
            bugId = "R04",
            testName = "underscore_prefix_collision_guards",
            iterations = 20,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawAmt, merchant, numericTxId ->
                val expAmt = rawAmt.coerceAtLeast(2_000L)
                val refundAmt = (expAmt / 4L).coerceAtLeast(100L)
                val tsRefund = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val ali = db.seedAccount("u_ali", "支付宝", AccountType.ASSET, 1_000_000L)

                // Seed 5 distinct expenses that must NEVER be hijacked by underscore-prefix collisions:
                // 1) Alipay expense with ABC123 (target of explicit-UID miss with ABC123_R1)
                val aliExp = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-ali-exp-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        origin = "csv:${PaymentApps.ALIPAY}",
                        externalTxId = "ALI$numericTxId",
                        identities = listOf(TransactionIdentity("alipay", "ALI$numericTxId")),
                    ),
                )
                // 2) WeChat expense (origin = payment_auto:wechat) sharing numericTxId -> Alipay _R1 must NOT cross-match
                val wxExp = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-wx-exp-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts + 1_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        externalTxId = "WX$numericTxId",
                        identities = listOf(TransactionIdentity("wechat", "WX$numericTxId")),
                    ),
                )
                // 3) Blank-origin manual expense carrying persisted ("wechat", ...) identity -> Alipay _R1 must NOT cross-match
                val manualWxIdExp = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-manual-wxid-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts + 2_000L,
                        origin = "",
                        externalTxId = "MWX$numericTxId",
                        identities = listOf(TransactionIdentity("wechat", "MWX$numericTxId")),
                    ),
                )
                // 4) Unscoped custom-origin expense ORDER100 -> legacy QingJian CSV ORDER100_R1 must NOT strip underscore
                val customExp = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-custom-exp-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts + 3_000L,
                        origin = "csv:test",
                        externalTxId = "ORDER100",
                    ),
                )
                // 5) Alipay short-prefix expense ("ORD") and base-prefix expense ("20260615") for multi-underscore test
                val shortPrefixExp = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-short-exp-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts + 4_000L,
                        origin = "csv:${PaymentApps.ALIPAY}",
                        externalTxId = "ORD",
                    ),
                )
                val multiPrefixBaseExp = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-multi-base-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts + 5_000L,
                        origin = "csv:${PaymentApps.ALIPAY}",
                        externalTxId = "20260615",
                        identities = listOf(TransactionIdentity("alipay", "20260615")),
                    ),
                )
                val balanceBefore = db.accountRepo.getById(ali.id).shouldNotBeNull().balanceCents

                // (a) Explicit missing refundOfUid with Alipay underscore-suffixed externalTxId -> preview error & 0 imported
                val explicitPrefixCsv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "r04-ref-explicit-prefix-$ts",
                            occurredAtMs = ts + 60_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = refundAmt,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:${PaymentApps.ALIPAY}",
                            transactionId = "ALI${numericTxId}_R1",
                            refundOfUid = "missing-explicit-uid",
                        ),
                    ),
                    shanghai,
                )
                val explicitPrev = fixture.importer.preview(explicitPrefixCsv, "explicit-prefix.csv")
                explicitPrev.errorCount shouldBe 1
                explicitPrev.newRowCount shouldBe 0
                fixture.importer.commit(explicitPrev, basics.ledgerId, skipDuplicates = true).batch.importedCount shouldBe 0

                // (b) Alipay Official CSV refunds attempting cross-source (WeChat / manual-with-wechat-id),
                //     short prefix ("ORD_202606150001"), and multi-underscore ("20260615_SUB_R1") -> ALL skipped!
                val alipayCollisionsCsv = buildString {
                    append("支付宝交易记录明细查询\r\n----\r\n")
                    append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                    append("$tsRefund,退款,$merchant,,跨源撞微信,不计收支,${Money.format(refundAmt)},支付宝,退款成功,WX${numericTxId}_R1,\r\n")
                    append("$tsRefund,退款,$merchant,,跨源撞手工微信标识,不计收支,${Money.format(refundAmt)},支付宝,退款成功,MWX${numericTxId}_R1,\r\n")
                    append("$tsRefund,退款,$merchant,,短前缀碰撞,不计收支,${Money.format(refundAmt)},支付宝,退款成功,ORD_202606150001,\r\n")
                    append("$tsRefund,退款,$merchant,,多下划线前缀碰撞,不计收支,${Money.format(refundAmt)},支付宝,退款成功,20260615_SUB_R1,\r\n")
                }.toByteArray(Charsets.UTF_8)
                val aliColPrev = fixture.importer.preview(alipayCollisionsCsv, "alipay-collisions.csv")
                val aliColCommit = fixture.importer.commit(aliColPrev, basics.ledgerId, skipDuplicates = true)
                aliColCommit.batch.importedCount shouldBe 0
                aliColCommit.batch.skippedCount shouldBe 4
                aliColCommit.linkedRefundCount shouldBe 0

                // (c) Unscoped legacy QingJian CSV (refundOfUid = null, origin = csv:test) with ORDER100_R1 -> skipped!
                val unscopedPrefixCsv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "r04-ref-unscoped-prefix-$ts",
                            occurredAtMs = ts + 60_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = refundAmt,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "ORDER100_R1",
                            refundOfUid = null,
                        ),
                    ),
                    shanghai,
                )
                val unscopedCommit = fixture.importer.commit(
                    fixture.importer.preview(unscopedPrefixCsv, "unscoped-prefix.csv"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                unscopedCommit.batch.importedCount shouldBe 0
                unscopedCommit.batch.skippedCount shouldBe 1

                for (exp in listOf(aliExp, wxExp, manualWxIdExp, customExp, shortPrefixExp, multiPrefixBaseExp)) {
                    db.txRepo.getLinkedRefunds(exp.id).shouldBeEmpty()
                }
                db.accountRepo.getById(ali.id).shouldNotBeNull().balanceCents shouldBe balanceBefore
            }
        }

    @Test
    fun `R04 late-arriving parent re-import links cleanly to true parent and undoBatch conserves exact balances`() =
        runBugProperty(
            bugId = "R04",
            testName = "late_arriving_parent_reimport_and_undo_balance_conservation",
            iterations = 20,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
            ) { ts, rawAmt1, rawAmt2, merchant ->
                val decoyAmt = rawAmt1.coerceAtLeast(2_000L)
                val realParentAmt = rawAmt2.coerceAtLeast(2_000L)
                val refundAmt = (realParentAmt / 3L).coerceAtLeast(100L)
                val initialBalance = 1_000_000L

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val wx = db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, initialBalance)

                val decoyUid = UUID.nameUUIDFromBytes("r04-decoy-$ts-$decoyAmt".toByteArray()).toString()
                val realParentUid = UUID.nameUUIDFromBytes("r04-real-parent-$ts-$realParentAmt".toByteArray()).toString()
                val refundUid = UUID.nameUUIDFromBytes("r04-late-refund-$ts-$refundAmt".toByteArray()).toString()
                val sharedExternalId = "ABC123"

                // Batch 1: decoy expense uid-1 with externalTxId = ABC123
                val batch1Csv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = decoyUid,
                            occurredAtMs = ts,
                            kind = TransactionKind.EXPENSE,
                            amountCents = decoyAmt,
                            category = "餐饮美食",
                            accountName = "微信零钱",
                            merchant = "$merchant-诱饵单",
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = sharedExternalId,
                            recordedAtMs = ts,
                        ),
                    ),
                    shanghai,
                )
                val commit1 = fixture.importer.commit(
                    fixture.importer.preview(batch1Csv, "batch1-decoy.csv"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                commit1.batch.importedCount shouldBe 1
                val decoyTx = db.txRepo.getByUid(decoyUid).shouldNotBeNull()
                db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe (initialBalance - decoyAmt)

                // Batch 2 (first try, BEFORE realParentUid arrives): refund explicitly references realParentUid
                val batch2Csv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = refundUid,
                            occurredAtMs = ts + 120_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = refundAmt,
                            category = "餐饮美食",
                            accountName = "微信零钱",
                            merchant = "$merchant-真原单",
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = sharedExternalId,
                            recordedAtMs = ts + 120_000L,
                            refundOfUid = realParentUid,
                        ),
                    ),
                    shanghai,
                )
                val earlyPreview = fixture.importer.preview(batch2Csv, "batch2-refund.csv")
                earlyPreview.errorCount shouldBe 1
                earlyPreview.newRowCount shouldBe 0
                val earlyCommit = fixture.importer.commit(earlyPreview, basics.ledgerId, skipDuplicates = true)
                earlyCommit.batch.importedCount shouldBe 0
                db.txRepo.getLinkedRefunds(decoyTx.id).shouldBeEmpty()
                db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe (initialBalance - decoyAmt)

                // Batch 3: real parent arrives later (even with the same externalTxId = ABC123)
                val batch3Csv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = realParentUid,
                            occurredAtMs = ts + 60_000L,
                            kind = TransactionKind.EXPENSE,
                            amountCents = realParentAmt,
                            category = "餐饮美食",
                            accountName = "微信零钱",
                            merchant = "$merchant-真原单",
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = sharedExternalId,
                            recordedAtMs = ts + 60_000L,
                        ),
                    ),
                    shanghai,
                )
                val commit3 = fixture.importer.commit(
                    fixture.importer.preview(batch3Csv, "batch3-real-parent.csv"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                commit3.batch.importedCount shouldBe 1
                val realParentTx = db.txRepo.getByUid(realParentUid).shouldNotBeNull()
                db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe
                    (initialBalance - decoyAmt - realParentAmt)

                // Batch 2 (re-import AFTER real parent arrived): now previews cleanly and links strictly to realParentTx!
                val retryPreview = fixture.importer.preview(batch2Csv, "batch2-refund.csv")
                retryPreview.errorCount shouldBe 0
                retryPreview.duplicateCount shouldBe 0
                retryPreview.newRowCount shouldBe 1
                val commit4 = fixture.importer.commit(retryPreview, basics.ledgerId, skipDuplicates = true)
                commit4.batch.importedCount shouldBe 1
                commit4.linkedRefundCount shouldBe 1

                val linkedRefund = db.txRepo.getByUid(refundUid).shouldNotBeNull()
                linkedRefund.refundOfId shouldBe realParentTx.id
                db.txRepo.getLinkedRefunds(decoyTx.id).shouldBeEmpty()
                db.txRepo.getLinkedRefunds(realParentTx.id).map { it.uid } shouldBe listOf(refundUid)
                db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe
                    (initialBalance - decoyAmt - realParentAmt + refundAmt)

                // Reverse-order undoBatch restores exact cent-level balances at every step
                fixture.importer.undoBatch(commit4.batch.id).deletedTransactionCount shouldBe 1
                db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe
                    (initialBalance - decoyAmt - realParentAmt)
                fixture.importer.undoBatch(commit3.batch.id).deletedTransactionCount shouldBe 1
                db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe (initialBalance - decoyAmt)
                fixture.importer.undoBatch(commit1.batch.id).deletedTransactionCount shouldBe 1
                db.accountRepo.getById(wx.id).shouldNotBeNull().balanceCents shouldBe initialBalance
                db.txRepo.getAll().shouldBeEmpty()
            }
        }

    @Test
    fun `R04 legacy null-refundOfUid fallback prefers scoped identity, isolates cross-source origins, and rejects ambiguous multi-parent`() =
        runBugProperty(
            bugId = "R04",
            testName = "legacy_null_refund_of_uid_scoped_isolation_and_ambiguity",
            iterations = 20,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawAmt, merchant, numericTxId ->
                val expAmt = rawAmt.coerceAtLeast(2_000L)
                val refundAmt = (expAmt / 4L).coerceAtLeast(100L)
                val tsRefund = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val ali = db.seedAccount("u_ali", "支付宝", AccountType.ASSET, 2_000_000L)

                // 1. Same-source legacy QingJian CSV (origin = "csv:test", refundOfUid = null) exact externalTxId STILL links!
                val legacyParent = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-legacy-parent-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        origin = "csv:test",
                        externalTxId = "LEG_$numericTxId",
                    ),
                )
                val sameSourceLegacyCsv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "r04-legacy-ref-ok-$ts",
                            occurredAtMs = ts + 30_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = refundAmt,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "LEG_$numericTxId",
                            refundOfUid = null,
                        ),
                    ),
                    shanghai,
                )
                val sameSourceCommit = fixture.importer.commit(
                    fixture.importer.preview(sameSourceLegacyCsv, "legacy-same.csv"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                sameSourceCommit.batch.importedCount shouldBe 1
                sameSourceCommit.linkedRefundCount shouldBe 1
                db.txRepo.getByUid("r04-legacy-ref-ok-$ts").shouldNotBeNull().refundOfId shouldBe legacyParent.id

                // 2. Cross-source legacy CSV (origin = "com.example.second" vs "com.example.first", refundOfUid = null) -> skipped!
                val firstOriginParent = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-first-origin-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts + 5_000L,
                        origin = "com.example.first",
                        externalTxId = "CROSS_$numericTxId",
                    ),
                )
                val crossOriginLegacyCsv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "r04-cross-origin-ref-$ts",
                            occurredAtMs = ts + 40_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = refundAmt,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "com.example.second",
                            transactionId = "CROSS_$numericTxId",
                            refundOfUid = null,
                        ),
                    ),
                    shanghai,
                )
                val crossOriginCommit = fixture.importer.commit(
                    fixture.importer.preview(crossOriginLegacyCsv, "legacy-cross.csv"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                crossOriginCommit.batch.importedCount shouldBe 0
                crossOriginCommit.batch.skippedCount shouldBe 1
                db.txRepo.getLinkedRefunds(firstOriginParent.id).shouldBeEmpty()

                // 3. Scoped identity priority: Alipay CSV _R1 prefers scoped ("alipay", id) expense over unscoped manual expense
                val unscopedManualExp = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-unscoped-manual-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = "手工无域支出",
                        occurredAtMs = ts + 10_000L,
                        origin = "",
                        externalTxId = "PRIO$numericTxId",
                    ),
                )
                val scopedAlipayExp = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-scoped-alipay-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = "支付宝真实支出",
                        occurredAtMs = ts + 12_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:${PaymentApps.ALIPAY}",
                        externalTxId = "PRIO$numericTxId",
                        identities = listOf(TransactionIdentity("alipay", "PRIO$numericTxId")),
                    ),
                )
                // Insert an even newer unscoped expense AFTER scopedAlipayExp so naive `ORDER BY id DESC` would pick wrong!
                val newerUnscopedExp = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-newer-unscoped-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = "较新手工无域支出",
                        occurredAtMs = ts + 15_000L,
                        origin = "",
                        externalTxId = "PRIO$numericTxId",
                    ),
                )
                val scopedAlipayCsv = buildString {
                    append("支付宝交易记录明细查询\r\n----\r\n")
                    append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                    append("$tsRefund,退款,$merchant,,优先命中带域原单,不计收支,${Money.format(refundAmt)},支付宝,退款成功,PRIO${numericTxId}_R1,\r\n")
                }.toByteArray(Charsets.UTF_8)
                val scopedCommit = fixture.importer.commit(
                    fixture.importer.preview(scopedAlipayCsv, "scoped-priority.csv"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                scopedCommit.batch.importedCount shouldBe 1
                scopedCommit.linkedRefundCount shouldBe 1
                val scopedRefund = db.txRepo.getById(scopedCommit.importedTransactionIds.single()).shouldNotBeNull()
                scopedRefund.refundOfId shouldBe scopedAlipayExp.id
                db.txRepo.getLinkedRefunds(unscopedManualExp.id).shouldBeEmpty()
                db.txRepo.getLinkedRefunds(newerUnscopedExp.id).shouldBeEmpty()

                // 4. Ambiguous multi-parent match (2 compatible expenses in same ledger with identical externalTxId):
                //    BOTH DB-persisted and same-batch multi-parent MUST be skipped cleanly (neither receives refund)!
                val ambigDb1 = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-ambig-db-1-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = "$merchant-1",
                        occurredAtMs = ts + 20_000L,
                        origin = "csv:test",
                        externalTxId = "AMBIG_DB_$numericTxId",
                    ),
                )
                val ambigDb2 = fixture.commit.add(
                    TransactionDraft(
                        uid = "r04-ambig-db-2-$ts",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = "$merchant-2",
                        occurredAtMs = ts + 21_000L,
                        origin = "csv:test",
                        externalTxId = "AMBIG_DB_$numericTxId",
                    ),
                )
                val ambigDbCsv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "r04-ambig-db-ref-$ts",
                            occurredAtMs = ts + 50_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = refundAmt,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "AMBIG_DB_$numericTxId",
                            refundOfUid = null,
                        ),
                    ),
                    shanghai,
                )
                val ambigDbCommit = fixture.importer.commit(
                    fixture.importer.preview(ambigDbCsv, "ambig-db.csv"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                ambigDbCommit.batch.importedCount shouldBe 0
                ambigDbCommit.batch.skippedCount shouldBe 1
                db.txRepo.getLinkedRefunds(ambigDb1.id).shouldBeEmpty()
                db.txRepo.getLinkedRefunds(ambigDb2.id).shouldBeEmpty()

                val ambigBatchCsv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "r04-ambig-batch-1-$ts",
                            occurredAtMs = ts + 25_000L,
                            kind = TransactionKind.EXPENSE,
                            amountCents = expAmt,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = "$merchant-B1",
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "AMBIG_BATCH_$numericTxId",
                        ),
                        CsvExportRow(
                            uid = "r04-ambig-batch-2-$ts",
                            occurredAtMs = ts + 26_000L,
                            kind = TransactionKind.EXPENSE,
                            amountCents = expAmt,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = "$merchant-B2",
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "AMBIG_BATCH_$numericTxId",
                        ),
                        CsvExportRow(
                            uid = "r04-ambig-batch-ref-$ts",
                            occurredAtMs = ts + 55_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = refundAmt,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "AMBIG_BATCH_$numericTxId",
                            refundOfUid = null,
                        ),
                    ),
                    shanghai,
                )
                val ambigBatchCommit = fixture.importer.commit(
                    fixture.importer.preview(ambigBatchCsv, "ambig-batch.csv"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                ambigBatchCommit.batch.importedCount shouldBe 2
                ambigBatchCommit.batch.skippedCount shouldBe 1
                ambigBatchCommit.linkedRefundCount shouldBe 0
                db.txRepo.getLinkedRefunds(db.txRepo.getByUid("r04-ambig-batch-1-$ts").shouldNotBeNull().id).shouldBeEmpty()
                db.txRepo.getLinkedRefunds(db.txRepo.getByUid("r04-ambig-batch-2-$ts").shouldNotBeNull().id).shouldBeEmpty()
            }
        }
}
