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
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BackupAccount
import com.evenau25.qingjian.core.bookkeeping.BackupCategory
import com.evenau25.qingjian.core.bookkeeping.BackupLedger
import com.evenau25.qingjian.core.bookkeeping.BackupRecurringRule
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.CsvImportParsers
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

/**
 * `BUG-DOM-08` & `BUG-DOM-09` use-case-level property tests:
 * - `ImportBillsUseCase`: all 5 CSV formats (QingJian, Legacy 逸谱记账 19–21 col, WeChat, Alipay,
 *   Qianji V10) + legacy `逸谱记账` (`simple-ledger`) JSON + column permutation + idempotent re-import
 *   + `undoBatch` restoring exact pre-import balances and transaction rows!
 * - `BackupRestoreUseCase`: config-first restore round-trip preserving all 9 tables, FK links, and
 *   balances; invalid JSON or mid-tx failure leaves existing DB 100% untouched!
 */
class ImportAndBackupPropertyTest {

    private val gb18030: Charset = Charset.forName("GB18030")
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun permuteCsvColumns(header: List<String>, rows: List<List<String>>, order: List<Int>, bom: Boolean): String {
        val sb = StringBuilder()
        if (bom) sb.append(CsvCodecSupport.UTF8_BOM)
        sb.append(CsvCodecSupport.formatCsvRow(order.map { header[it] })).append("\r\n")
        for (row in rows) {
            sb.append(CsvCodecSupport.formatCsvRow(order.map { row[it] })).append("\r\n")
        }
        return sb.toString()
    }

    @Test
    fun `BUG-DOM-08 ImportBillsUseCase QingJian CSV with permuted columns and undoBatch restores exact pre-import balances`() = runBugProperty(
        bugId = "BUG-DOM-08",
        testName = "import_qingjian_csv_permuted_and_undo",
    ) { config ->
        val header = CsvCodecSupport.QINGJIAN_HEADER
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.shuffled(header.indices.toList()),
            Arb.boolean(),
        ) { ts, expAmt, incAmt, trAmt, merchant, perm, prependBom ->
            val clock = TestClockPort(ts, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val wx = db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 500_000L)
            val card = db.seedAccount("u_card", "信用花销", AccountType.LIABILITY, 100_000L)

            // Pre-existing transaction that must survive import + undo untouched.
            val existing = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 5_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = wx.id,
                    occurredAtMs = ts,
                ),
            )
            val preImportBalances = db.accountRepo.getAll(true).associate { it.id to it.balanceCents }

            val rows = listOf(
                CsvExportRow(UUID.nameUUIDFromBytes("e-$ts-$expAmt".toByteArray()).toString(), ts, TransactionKind.EXPENSE, expAmt, "餐饮美食", "微信零钱", "", merchant, "备注A", Source.MANUAL, "csv:test", null, ts, true),
                CsvExportRow(UUID.nameUUIDFromBytes("i-$ts-$incAmt".toByteArray()).toString(), ts + 1_000L, TransactionKind.INCOME, incAmt, "工资", "微信零钱", "", "发薪", "", Source.MANUAL, "csv:test", null, ts + 1_000L, true),
                CsvExportRow(UUID.nameUUIDFromBytes("t-$ts-$trAmt".toByteArray()).toString(), ts + 2_000L, TransactionKind.TRANSFER, trAmt, "转账", "微信零钱", "信用花销", "还款", "", Source.MANUAL, "csv:test", null, ts + 2_000L, true),
            )
            val canonicalText = CsvExporter.exportToBytes(rows, shanghai).toString(Charsets.UTF_8).removePrefix(CsvCodecSupport.UTF8_BOM)
            val parsedGrid = CsvCodecSupport.parseRfc4180Rows(canonicalText)
            val permutedBytes = permuteCsvColumns(parsedGrid.first(), parsedGrid.drop(1), perm, prependBom).toByteArray(Charsets.UTF_8)

            val preview = fixture.importer.preview(permutedBytes, "qingjian.csv")
            preview.format shouldBe ImportBatchFormat.QINGJIAN_CSV
            preview.errorCount shouldBe 0
            preview.rows.size shouldBe 3
            preview.duplicateCount shouldBe 0

            val committed = fixture.importer.commit(preview, basics.ledgerId)
            committed.batch.importedCount shouldBe 3
            committed.batch.duplicateCount shouldBe 0
            db.accountRepo.getById(wx.id)!!.balanceCents shouldBe (preImportBalances.getValue(wx.id) - expAmt + incAmt - trAmt)
            db.accountRepo.getById(card.id)!!.balanceCents shouldBe (preImportBalances.getValue(card.id) - trAmt)

            // Re-importing same CSV detects 3 duplicates and writes 0 new rows.
            val dupPreview = fixture.importer.preview(permutedBytes, "qingjian.csv")
            dupPreview.duplicateCount shouldBe 3
            val dupCommit = fixture.importer.commit(dupPreview, basics.ledgerId, skipDuplicates = true)
            dupCommit.batch.importedCount shouldBe 0
            dupCommit.batch.duplicateCount shouldBe 3
            fixture.importer.undoBatch(dupCommit.batch.id)

            // Undo original batch restores exact pre-import balances and only leaves pre-existing tx.
            val undone = fixture.importer.undoBatch(committed.batch.id)
            undone.found.shouldBeTrue()
            undone.deletedTransactionCount shouldBe 3
            db.accountRepo.getById(wx.id)!!.balanceCents shouldBe preImportBalances.getValue(wx.id)
            db.accountRepo.getById(card.id)!!.balanceCents shouldBe preImportBalances.getValue(card.id)
            db.txRepo.getAll().map { it.id } shouldBe listOf(existing.id)
            db.importBatchRepo.getById(committed.batch.id) shouldBe null
        }
    }

    @Test
    fun `BUG-DOM-08 ImportBillsUseCase handles WeChat, Alipay (GB18030), Qianji V10 CSVs and undoBatch`() = runBugProperty(
        bugId = "BUG-DOM-08",
        testName = "import_all_four_csv_formats_and_undo",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticNumericTxId(),
        ) { ts, amt1, amt2, merchant, txId ->
            val tsText = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
            val tsText2 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
            val clock = TestClockPort(ts, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 1_000_000L)
            db.seedAccount("u_ali", "支付宝", AccountType.ASSET, 1_000_000L)

            suspend fun runAndUndo(bytes: ByteArray, fileName: String, expectedFormat: ImportBatchFormat, expectedImported: Int) {
                val preBalances = db.accountRepo.getAll(true).associate { it.id to it.balanceCents }
                val preTxCount = db.txRepo.getAll().size
                val preview = fixture.importer.preview(bytes, fileName)
                preview.format shouldBe expectedFormat
                preview.errorCount shouldBe 0
                val commit = fixture.importer.commit(preview, basics.ledgerId)
                commit.batch.importedCount shouldBe expectedImported
                val undo = fixture.importer.undoBatch(commit.batch.id)
                undo.found.shouldBeTrue()
                undo.deletedTransactionCount shouldBe expectedImported
                db.txRepo.getAll().size shouldBe preTxCount
                for ((id, bal) in preBalances) {
                    db.accountRepo.getById(id)!!.balanceCents shouldBe bal
                }
            }

            // 1. WeChat Official CSV with preamble lines
            val wechatCsv = buildString {
                append("微信支付账单明细\r\n")
                append("----------------------微信支付账单明细列表--------------------\r\n")
                append("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\r\n")
                append("$tsText,商户消费,$merchant,午餐,支出,¥${Money.format(amt1)},微信零钱,支付成功,$txId,M1,/\r\n")
            }
            runAndUndo(wechatCsv.toByteArray(Charsets.UTF_8), "wechat.csv", ImportBatchFormat.WECHAT_CSV, 1)

            // 2. Alipay Official CSV encoded in GB18030 with preamble + expense + linked partial refund
            val refundAmt = (amt2 / 2L).coerceAtLeast(1L).coerceAtMost(amt2)
            val alipayCsv = buildString {
                append("支付宝交易记录明细查询\r\n")
                append("--------------------------------------------------------------------\r\n")
                append("交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                append("$tsText,餐饮美食,$merchant,晚餐,支出,${Money.format(amt2)},支付宝,交易成功,${txId}A,\r\n")
                append("$tsText2,退款,$merchant,部分退款,不计收支,${Money.format(refundAmt)},支付宝,退款成功,${txId}A_R1,\r\n")
            }
            runAndUndo(alipayCsv.toByteArray(gb18030), "alipay.csv", ImportBatchFormat.ALIPAY_CSV, 2)

            // 3. Qianji V10 CSV with shuffled order
            val qianjiHeader = listOf("时间", "分类", "二级分类", "类型", "金额", "账户1", "账户2", "备注", "账单标记", "手续费", "优惠券", "标签", "账单图片")
            val qianjiRow = listOf(tsText, "餐饮", "午饭", "支出", Money.format(amt1), "微信零钱", "", "商户：$merchant", "", "", "", "餐饮", "")
            val qianjiCsv = CsvCodecSupport.formatCsvRow(qianjiHeader.reversed()) + "\r\n" +
                CsvCodecSupport.formatCsvRow(qianjiRow.reversed()) + "\r\n"
            runAndUndo(qianjiCsv.toByteArray(Charsets.UTF_8), "qianji.csv", ImportBatchFormat.QIANJI_CSV, 1)
        }
    }

    @Test
    fun `BUG-DOM-09 BackupRestoreUseCase config-first round-trip preserves all 8 tables, FK links, and balances`() = runBugProperty(
        bugId = "BUG-DOM-09",
        testName = "backup_restore_config_first_8_tables_round_trip",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticTxId(),
        ) { ts, expAmt, trAmt, merchant, extTxId ->
            val refundAmt = (expAmt / 3L).coerceAtLeast(1L).coerceAtMost(expAmt)
            val clock = TestClockPort(ts, shanghai)
            val srcDb = FakeDomainDatabase()
            val src = srcDb.useCases(clock)

            // 1. Ledgers
            val l1 = srcDb.ledgerRepo.upsert(Ledger(uid = "l_main", name = "日常账本", isDefault = true, sortOrder = 0))
            val l2 = srcDb.ledgerRepo.upsert(Ledger(uid = "l_trip", name = "旅行账本", isDefault = false, sortOrder = 1))
            // 2. Accounts
            val aWx = srcDb.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 1_000_000L, iconKey = "wechat")
            val aCard = srcDb.seedAccount("a_card", "信用花销", AccountType.LIABILITY, 200_000L, iconKey = "card")
            // 3. Categories
            val cFood = srcDb.categoryRepo.upsert(Category(uid = "c_food", name = "餐饮美食", direction = Direction.EXPENSE, isSystem = true, sortOrder = 0))
            val cSal = srcDb.categoryRepo.upsert(Category(uid = "c_sal", name = "工资收入", direction = Direction.INCOME, isSystem = true, sortOrder = 1))
            // 4. Channel defaults
            srcDb.channelDefaultRepo.setChannelDefault("default", aWx.id)
            srcDb.channelDefaultRepo.setChannelDefault("wechat", aWx.id)
            srcDb.channelDefaultRepo.setChannelDefault("meituan", aCard.id)
            // 5. Budgets
            srcDb.budgetRepo.upsert(Budget(ledgerId = l1, categoryId = cFood, periodType = BudgetPeriodType.MONTHLY, limitCents = 300_000L))
            // 7. Recurring rules
            val due = LocalDate.of(2026, 7, 31)
            srcDb.recurringRepo.upsert(RecurringRule(uid = "rr_1", name = "房租", ledgerId = l1, type = TransactionKind.EXPENSE, amountCents = 250_000L, categoryId = cFood, accountId = aWx.id, merchant = "房租", frequency = RecurrenceFrequency.MONTHLY, intervalCount = 1, dayOfMonth = 31, startEpochDay = due.toEpochDay(), nextDueEpochDay = due.toEpochDay()))
            // 8. Transactions (expense + linked refund + transfer) & 9. Identities
            val expTx = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("bexp-$ts-$expAmt".toByteArray()).toString(),
                    ledgerId = l1,
                    type = TransactionKind.EXPENSE,
                    amountCents = expAmt,
                    categoryId = cFood,
                    accountId = aWx.id,
                    merchant = merchant,
                    occurredAtMs = ts,
                    source = TransactionSource.OCR,
                    origin = "payment_auto:com.tencent.mm",
                    externalTxId = extTxId,
                    reviewState = TransactionReviewState.POSTED,
                    identities = listOf(TransactionIdentity("wechat", extTxId)),
                ),
            )
            val refTx = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("bref-$ts-$refundAmt".toByteArray()).toString(),
                    ledgerId = l1,
                    type = TransactionKind.REFUND,
                    amountCents = refundAmt,
                    refundOfId = expTx.id,
                    occurredAtMs = ts + 1_000L,
                ),
            )
            val trTx = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("btr-$ts-$trAmt".toByteArray()).toString(),
                    ledgerId = l2,
                    type = TransactionKind.TRANSFER,
                    amountCents = trAmt,
                    accountId = aWx.id,
                    toAccountId = aCard.id,
                    occurredAtMs = ts + 2_000L,
                ),
            )

            val expectedWxBalance = srcDb.accountRepo.getById(aWx.id)!!.balanceCents
            val expectedCardBalance = srcDb.accountRepo.getById(aCard.id)!!.balanceCents
            val exportedJson = src.backup.exportJson(appVersion = "1.0.3")

            // Restore into a brand-new DB whose numeric IDs start at a different offset (1000) to prove UID remapping.
            val dstDb = FakeDomainDatabase().apply { nextId = 1_000L }
            dstDb.recordWriteLog = true
            val dst = dstDb.useCases(clock)
            val summary = dst.backup.restoreFromJson(exportedJson)

            summary.ledgerCount shouldBe 2
            summary.accountCount shouldBe 2
            summary.categoryCount shouldBe 2
            summary.channelDefaultCount shouldBe 3
            summary.budgetCount shouldBe 1
            summary.recurringRuleCount shouldBe 1
            summary.transactionCount shouldBe 3
            summary.identityCount shouldBe 1

            // Verify config-first write ordering: every config table insert precedes transactions & identities!
            val firstTxIdx = dstDb.writeLog.indexOf("transactions")
            val firstIdIdx = dstDb.writeLog.indexOf("identities")
            firstTxIdx shouldBeLessThan firstIdIdx
            for (cfgTable in listOf("ledgers", "accounts", "categories", "channel_defaults", "budgets", "recurring_rules")) {
                dstDb.writeLog.lastIndexOf(cfgTable) shouldBeLessThan firstTxIdx
            }

            // Verify exact account balances & balance conservation (`initial + sum(effects) == balance`).
            val dstWx = dstDb.accountRepo.getByUid("a_wx")!!
            val dstCard = dstDb.accountRepo.getByUid("a_card")!!
            dstWx.balanceCents shouldBe expectedWxBalance
            dstCard.balanceCents shouldBe expectedCardBalance
            val dstTxs = dstDb.txRepo.getAll()
            for (acc in listOf(dstWx, dstCard)) {
                val effSum = dstTxs.sumOf { tx ->
                    (if (tx.accountId == acc.id) tx.accountEffectCents else 0L) +
                        (if (tx.toAccountId == acc.id) tx.toAccountEffectCents else 0L)
                }
                (acc.initialBalanceCents + effSum) shouldBe acc.balanceCents
            }

            // Verify remapped FK integrity across transactions, refunds, templates, budgets, recurring, and identities.
            val dstExp = dstDb.txRepo.getByUid(expTx.uid)!!
            val dstRef = dstDb.txRepo.getByUid(refTx.uid)!!
            val dstTr = dstDb.txRepo.getByUid(trTx.uid)!!
            dstRef.refundOfId shouldBe dstExp.id
            dstExp.categoryId shouldBe dstDb.categoryRepo.getByUid("c_food")!!.id
            dstExp.ledgerId shouldBe dstDb.ledgerRepo.getByUid("l_main")!!.id
            dstTr.ledgerId shouldBe dstDb.ledgerRepo.getByUid("l_trip")!!.id
            dstTr.accountId shouldBe dstWx.id
            dstTr.toAccountId shouldBe dstCard.id
            dstDb.channelDefaultRepo.getAccountId("wechat") shouldBe dstWx.id
            dstDb.channelDefaultRepo.getAccountId("meituan") shouldBe dstCard.id
            dstDb.channelDefaultRepo.getAccountId("default") shouldBe dstWx.id
            dstDb.identityRepo.getByTransactionId(dstExp.id) shouldBe listOf(TransactionIdentity("wechat", extTxId))
            dstDb.categoryRepo.getByUid("c_sal")!!.direction shouldBe Direction.INCOME
        }
    }

    @Test
    fun `BUG-DOM-09 invalid backup JSON or mid-transaction fault leaves existing DB 100 percent untouched`() = runBugProperty(
        bugId = "BUG-DOM-09",
        testName = "invalid_backup_leaves_db_untouched",
    ) { config ->
        val badJsonArb = Arb.choice(
            Arb.of(
                "",
                "   ",
                "{",
                "[]",
                "\"hello\"",
                "{}",
                """{"format":"unknown","schemaVersion":1,"exportedAtMs":1000}""",
                """{"format":"qingjian-ledger","schemaVersion":999,"exportedAtMs":1000}""",
                """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":0}""",
                """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":1000,"defaultAccountId":"missing"}""",
                """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":1000,"accounts":[{"id":"a1","name":"A","type":"ASSET","balanceCents":0}],"transactions":[{"uid":"u1","ledgerId":"l1","kind":"EXPENSE","amountCents":0,"occurredAtMs":1000,"recordedAtMs":1000}]}""",
                """{"format":"simple-ledger","version":99,"records":[]}""",
            ),
            Arb.string(0..40).let { s -> Arb.bind(s, Arb.int(1..5)) { raw, _ -> "{bad:$raw" } },
        )
        checkAll(config, badJsonArb, Arb.int(0..12)) { badJson, failStep ->
            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("keep", "保留账户", AccountType.ASSET, 77_777L)
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 7_777L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = clock.nowMillis(),
                ),
            )
            val validJson = fixture.backup.exportJson()
            val before = db.snapshot()

            // Invalid JSON fails outside transaction -> DB 100% untouched.
            shouldThrow<IllegalArgumentException> { fixture.backup.restoreFromJson(badJson) }
            db.snapshot() shouldBe before

            // Valid JSON interrupted mid-transaction by simulated DB failure -> rolled back 100% untouched.
            db.failAfterWrites = failStep
            val err = runCatching { fixture.backup.restoreFromJson(validJson) }.exceptionOrNull()
            if (err != null) {
                db.snapshot() shouldBe before
            }
            db.failAfterWrites = null
        }
    }

    @Test
    fun `BUG-DOM-09 refund referencing missing parent uid in backup fails cleanly without wiping existing DB`() = runBugProperty(
        bugId = "BUG-DOM-09",
        testName = "orphan_refund_in_backup_rolls_back_cleanly",
    ) { config ->
        checkAll(config, SyntheticArbs.realisticBillCents()) { amt ->
            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            db.seedAccount("keep", "保留账户", AccountType.ASSET, 12_345L)
            val before = db.snapshot()

            val orphanRefundJson = """
                {
                  "format": "qingjian-ledger",
                  "schemaVersion": 1,
                  "exportedAtMs": ${clock.nowMillis()},
                  "ledgers": [{"id": "l1", "name": "日常", "isDefault": true}],
                  "accounts": [{"id": "a1", "name": "钱包", "type": "ASSET", "balanceCents": 0}],
                  "transactions": [{
                    "uid": "${UUID.nameUUIDFromBytes("orphan-$amt".toByteArray())}",
                    "ledgerId": "l1",
                    "kind": "REFUND",
                    "amountCents": $amt,
                    "occurredAtMs": ${clock.nowMillis()},
                    "recordedAtMs": ${clock.nowMillis()},
                    "accountId": "a1",
                    "refundOfUid": "non-existent-parent"
                  }]
                }
            """.trimIndent()

            shouldThrow<IllegalArgumentException> { fixture.backup.restoreFromJson(orphanRefundJson) }
            db.snapshot() shouldBe before
        }
    }

    @Test
    fun `BUG-001a export restore export preserves REVIEW state, archived flags, credit card, budget, recurring, and refund fields`() = runBugProperty(
        bugId = "BUG-001a",
        testName = "backup_full_field_round_trip_and_review_balance_stability",
        iterations = 40,
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
        ) { ts, postedAmt, reviewAmt, merchant ->
            val refundAmt = (postedAmt / 2L).coerceAtLeast(1L).coerceAtMost(postedAmt)
            val clock = TestClockPort(ts, shanghai)
            val srcDb = FakeDomainDatabase()
            val src = srcDb.useCases(clock)

            val l1 = srcDb.ledgerRepo.upsert(Ledger(uid = "l_main", name = "日常账本", colorHex = "#224466", isDefault = true))
            val activeCardId = srcDb.accountRepo.upsert(
                com.evenau25.qingjian.domain.model.Account(
                    uid = "a_credit",
                    name = "测试信用卡",
                    nameNormalized = "测试信用卡",
                    accountType = AccountType.LIABILITY,
                    kind = "credit_card",
                    iconKey = "card",
                    colorHex = "#AA3344",
                    initialBalanceCents = 10_000L,
                    balanceCents = 10_000L,
                    creditLimitCents = 500_000L,
                    billDay = 5,
                    repayDay = 25,
                    includeInNetWorth = true,
                    isArchived = false,
                ),
            )
            val archivedAccId = srcDb.accountRepo.upsert(
                com.evenau25.qingjian.domain.model.Account(
                    uid = "a_old",
                    name = "旧归档卡",
                    nameNormalized = "旧归档卡",
                    accountType = AccountType.ASSET,
                    kind = "debit_card",
                    iconKey = "bank",
                    colorHex = "#778899",
                    initialBalanceCents = 5_000L,
                    balanceCents = 5_000L,
                    includeInNetWorth = false,
                    isArchived = true,
                ),
            )
            val parentCatId = srcDb.categoryRepo.upsert(
                Category(uid = "c_parent", name = "餐饮", direction = Direction.EXPENSE, colorHex = "#112233", isSystem = true, isArchived = false, sortOrder = 1),
            )
            val childCatId = srcDb.categoryRepo.upsert(
                Category(uid = "c_child", name = "咖啡茶饮", direction = Direction.EXPENSE, colorHex = "#445566", parentId = parentCatId, isSystem = false, isArchived = true, sortOrder = 2),
            )
            srcDb.budgetRepo.upsert(
                Budget(ledgerId = l1, categoryId = parentCatId, periodType = BudgetPeriodType.MONTHLY, yearMonth = 202607, limitCents = 180_000L, alertThresholdPct = 75),
            )
            val startDay = LocalDate.of(2026, 7, 1).toEpochDay()
            val endDay = LocalDate.of(2026, 12, 31).toEpochDay()
            val dueDay = LocalDate.of(2026, 8, 1).toEpochDay()
            val rrId = srcDb.recurringRepo.upsert(
                RecurringRule(
                    uid = "rr_full",
                    name = "月度宽带",
                    ledgerId = l1,
                    type = TransactionKind.EXPENSE,
                    amountCents = 9_900L,
                    categoryId = parentCatId,
                    accountId = activeCardId,
                    merchant = "宽带服务",
                    note = "自动扣款",
                    frequency = RecurrenceFrequency.MONTHLY,
                    intervalCount = 2,
                    dayOfWeek = null,
                    dayOfMonth = 1,
                    monthOfYear = null,
                    timeOfDayMinutes = 630,
                    startEpochDay = startDay,
                    endEpochDay = endDay,
                    nextDueEpochDay = dueDay,
                    lastExecutedEpochDay = startDay,
                    autoPost = false,
                    isEnabled = true,
                ),
            )

            val postedTx = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("posted-$ts-$postedAmt".toByteArray()).toString(),
                    ledgerId = l1,
                    type = TransactionKind.EXPENSE,
                    amountCents = postedAmt,
                    categoryId = childCatId,
                    accountId = activeCardId,
                    merchant = merchant,
                    occurredAtMs = ts,
                    reviewState = TransactionReviewState.POSTED,
                    recurringRuleId = rrId,
                    recurringDueDay = startDay,
                ),
            )
            val refundTx = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("ref-$ts-$refundAmt".toByteArray()).toString(),
                    ledgerId = l1,
                    type = TransactionKind.REFUND,
                    amountCents = refundAmt,
                    accountId = activeCardId,
                    refundOfId = postedTx.id,
                    occurredAtMs = ts + 1_000L,
                    externalRefundId = "EXT_REF_$ts",
                ),
            )
            val reviewTx = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("review-$ts-$reviewAmt".toByteArray()).toString(),
                    ledgerId = l1,
                    type = TransactionKind.EXPENSE,
                    amountCents = reviewAmt,
                    categoryId = parentCatId,
                    accountId = activeCardId,
                    merchant = "待核对商户",
                    occurredAtMs = ts + 2_000L,
                    reviewState = TransactionReviewState.REVIEW,
                ),
            )

            val snap1 = src.backup.exportSnapshot(appVersion = "1.1.0")
            val json1 = src.backup.exportJson(appVersion = "1.1.0")

            val dstDb = FakeDomainDatabase().apply { nextId = 2_000L }
            val dst = dstDb.useCases(clock)
            dst.backup.restoreFromJson(json1)

            // Verify every restored field before second export
            val dstCard = dstDb.accountRepo.getByUid("a_credit")!!
            dstCard.kind shouldBe "credit_card"
            dstCard.colorHex shouldBe "#AA3344"
            dstCard.creditLimitCents shouldBe 500_000L
            dstCard.billDay shouldBe 5
            dstCard.repayDay shouldBe 25
            dstCard.isArchived shouldBe false

            val dstOld = dstDb.accountRepo.getByUid("a_old")!!
            dstOld.isArchived shouldBe true
            dstOld.kind shouldBe "debit_card"
            dstOld.colorHex shouldBe "#778899"
            dstOld.id shouldBe dstDb.accountRepo.getByUid("a_old")!!.id
            (archivedAccId > 0L).shouldBeTrue()

            val dstParentCat = dstDb.categoryRepo.getByUid("c_parent")!!
            val dstChildCat = dstDb.categoryRepo.getByUid("c_child")!!
            dstChildCat.parentId shouldBe dstParentCat.id
            dstChildCat.isArchived shouldBe true
            dstChildCat.colorHex shouldBe "#445566"

            val dstBudget = dstDb.budgetRepo.getAll().single()
            dstBudget.yearMonth shouldBe 202607
            dstBudget.alertThresholdPct shouldBe 75

            val dstRule = dstDb.recurringRepo.getAll().single()
            dstRule.name shouldBe "月度宽带"
            dstRule.timeOfDayMinutes shouldBe 630
            dstRule.startEpochDay shouldBe startDay
            dstRule.endEpochDay shouldBe endDay
            dstRule.lastExecutedEpochDay shouldBe startDay
            dstRule.autoPost shouldBe false

            val dstPosted = dstDb.txRepo.getByUid(postedTx.uid)!!
            dstPosted.reviewState shouldBe TransactionReviewState.POSTED
            dstPosted.recurringRuleId shouldBe dstRule.id
            dstPosted.recurringDueDay shouldBe startDay

            val dstRefund = dstDb.txRepo.getByUid(refundTx.uid)!!
            dstRefund.externalRefundId shouldBe "EXT_REF_$ts"

            val dstReview = dstDb.txRepo.getByUid(reviewTx.uid)!!
            dstReview.reviewState shouldBe TransactionReviewState.REVIEW
            dstReview.accountEffectCents shouldBe 0L

            // export -> restore -> export full-field round-trip fidelity (order-invariant across parent-first restore)
            val snap2 = dst.backup.exportSnapshot(appVersion = "1.1.0")
            snap2.copy(
                budgets = snap2.budgets.map { it.copy(id = "norm") },
                transactions = snap2.transactions.sortedBy { it.uid },
            ) shouldBe snap1.copy(
                budgets = snap1.budgets.map { it.copy(id = "norm") },
                transactions = snap1.transactions.sortedBy { it.uid },
            )

            // Deleting the restored REVIEW tx MUST NOT drift the credit card balance!
            val balBeforeDeleteReview = dstDb.accountRepo.getByUid("a_credit")!!.balanceCents
            dst.commit.delete(dstReview.id) shouldBe true
            dstDb.accountRepo.getByUid("a_credit")!!.balanceCents shouldBe balBeforeDeleteReview
        }
    }

    @Test
    fun `BUG-001b malformed backup constraints are rejected BEFORE opening transaction leaving DB writes at zero`() = runBugProperty(
        bugId = "BUG-001b",
        testName = "malformed_backup_rejected_before_db_transaction",
        iterations = 1,
    ) { _ ->
        val clock = TestClockPort(1_750_000_000_000L, shanghai)
        val db = FakeDomainDatabase()
        val fixture = db.useCases(clock)
        db.seedBasicLedgerAndCategories()
        db.seedAccount("keep", "保留账户", AccountType.ASSET, 55_555L)
        val before = db.snapshot()
        db.recordWriteLog = true

        val badSnapshots = listOf(
            """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":1750000000000,"accounts":[{"id":"a1","name":"Cash","type":"ASSET","balanceCents":0},{"id":"a2","name":" cash ","type":"ASSET","balanceCents":0}]}""",
            """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":1750000000000,"accounts":[{"id":"a1","name":"Cash","type":"ASSET","balanceCents":0}],"transactions":[{"uid":"t1","ledgerId":"l1","kind":"TRANSFER","amountCents":100,"occurredAtMs":1750000000000,"recordedAtMs":1750000000000,"accountId":"a1","toAccountId":"a1"}]}""",
            """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":1750000000000,"accounts":[{"id":"a1","name":"Cash","type":"ASSET","balanceCents":0}],"recurringRules":[{"id":"r1","ledgerId":"l1","kind":"EXPENSE","amountCents":100,"accountId":"a1","frequency":"MONTHLY","interval":999,"anchorDay":10,"nextDueDateIso":"2026-08-10"}]}""",
            """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":1750000000000,"accounts":[{"id":"a1","name":"Cash","type":"ASSET","balanceCents":0}],"recurringRules":[{"id":"r1","ledgerId":"l1","kind":"EXPENSE","amountCents":100,"accountId":"a1","frequency":"MONTHLY","interval":1,"anchorDay":10,"nextDueDateIso":"2026-02-31"}]}""",
        )
        for (raw in badSnapshots) {
            shouldThrow<IllegalArgumentException> { fixture.backup.restoreFromJson(raw) }
            db.writeLog.isEmpty().shouldBeTrue()
            db.snapshot() shouldBe before
        }
    }

    @Test
    fun `BUG-034a ImportBillsUseCase previewStream matches preview bytes for JSON and CSV and rejects over-limit streams early`() =
        runBugProperty(
            bugId = "BUG-034a",
            testName = "import_preview_stream_parity_and_caps",
            iterations = 20,
        ) { config ->
            checkAll(config, SyntheticArbs.realisticBillCents(), Arb.boolean()) { amount, prependBom ->
                val clock = TestClockPort(1_750_000_000_000L, shanghai)
                val srcDb = FakeDomainDatabase()
                val src = srcDb.useCases(clock)
                val basics = srcDb.seedBasicLedgerAndCategories()
                val acc = srcDb.seedAccount("a1", "微信零钱", AccountType.ASSET, 100_000L)
                src.commit.add(
                    TransactionDraft(
                        uid = "stream-tx-$amount-$prependBom",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "测试流式导入商户",
                        occurredAtMs = clock.nowMillis(),
                    ),
                )
                val jsonText = (if (prependBom) CsvCodecSupport.UTF8_BOM else "") + src.backup.exportJson("1.1.0")
                val jsonBytes = jsonText.toByteArray(Charsets.UTF_8)

                val dstDb = FakeDomainDatabase()
                val dst = dstDb.useCases(clock)
                var jsonClosed = false
                val jsonStream = object : ByteArrayInputStream(jsonBytes) {
                    override fun close() {
                        jsonClosed = true
                        super.close()
                    }
                }
                val expectedJson = dst.importer.preview(jsonBytes, "backup.json")
                val streamedJson = dst.importer.previewStream(jsonStream, "backup.json")
                jsonClosed.shouldBeFalse()
                streamedJson shouldBe expectedJson

                // Also test JSON without .json extension (content sniffed via 64-byte prefix).
                val sniffedJson = dst.importer.previewStream(ByteArrayInputStream(jsonBytes), "export.txt")
                sniffedJson.fileSha256 shouldBe expectedJson.fileSha256
                sniffedJson.rows shouldBe expectedJson.rows
                sniffedJson.format shouldBe ImportBatchFormat.QINGJIAN_BACKUP_JSON

                // CSV parity check (GB18030 Alipay-style or UTF-8 QingJian CSV).
                val csvRows = listOf(
                    CsvExportRow(
                        uid = "csv-stream-$amount",
                        occurredAtMs = clock.nowMillis(),
                        kind = TransactionKind.EXPENSE,
                        amountCents = amount,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = "流式CSV商户",
                        recordedAtMs = clock.nowMillis(),
                    ),
                )
                val csvBytes = java.io.ByteArrayOutputStream().also { CsvExporter.export(csvRows, it, shanghai) }.toByteArray()
                val expectedCsv = dst.importer.preview(csvBytes, "bills.csv")
                val streamedCsv = dst.importer.previewStream(ByteArrayInputStream(csvBytes), "bills.csv")
                streamedCsv shouldBe expectedCsv
            }

            // Over-limit streams (>32MB JSON and >16MB CSV) must fail immediately without reading past cap.
            val clock = TestClockPort(1_750_000_000_000L, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)

            class RepeatingPrefixStream(private val prefix: ByteArray, private val repeatByte: Byte, private val totalLen: Long) : InputStream() {
                var bytesEmitted: Long = 0L
                    private set

                override fun read(): Int {
                    if (bytesEmitted >= totalLen) return -1
                    val b = if (bytesEmitted < prefix.size) prefix[bytesEmitted.toInt()].toInt() and 0xFF else repeatByte.toInt() and 0xFF
                    bytesEmitted += 1L
                    return b
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    if (bytesEmitted >= totalLen) return -1
                    val avail = minOf(len.toLong(), totalLen - bytesEmitted).toInt()
                    var written = 0
                    while (written < avail && bytesEmitted < prefix.size) {
                        b[off + written] = prefix[bytesEmitted.toInt()]
                        bytesEmitted += 1L
                        written += 1
                    }
                    if (written < avail) {
                        val fillCount = avail - written
                        b.fill(repeatByte, off + written, off + avail)
                        bytesEmitted += fillCount.toLong()
                        written += fillCount
                    }
                    return written
                }
            }

            val hugeJson = RepeatingPrefixStream(
                prefix = """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":1750000000000}""".toByteArray(Charsets.UTF_8),
                repeatByte = ' '.code.toByte(),
                totalLen = PlainBackupCodec.MAX_BYTES.toLong() + 4L * 1024L * 1024L,
            )
            val jsonErr = shouldThrow<IllegalArgumentException> { fixture.importer.previewStream(hugeJson, "huge.json") }
            jsonErr.message.orEmpty() shouldContain "32 MB"
            hugeJson.bytesEmitted shouldBeLessThanOrEqual (PlainBackupCodec.MAX_BYTES.toLong() + 16_384L)

            val hugeCsv = RepeatingPrefixStream(
                prefix = "时间,分类,类型,金额\n".toByteArray(Charsets.UTF_8),
                repeatByte = 'a'.code.toByte(),
                totalLen = CsvImportParsers.MAX_BYTES.toLong() + 4L * 1024L * 1024L,
            )
            val csvErr = shouldThrow<IllegalArgumentException> { fixture.importer.previewStream(hugeCsv, "huge.csv") }
            csvErr.message.orEmpty() shouldContain "16 MB"
            hugeCsv.bytesEmitted shouldBeLessThanOrEqual (CsvImportParsers.MAX_BYTES.toLong() + 65_536L)
        }

    @Test
    fun `P0-4 restore clears stale capture_events, import_batches, and recognition_tasks so post-restore captures are not falsely rejected`() =
        runBugProperty(
            bugId = "P0-4",
            testName = "backup_restore_clears_auxiliary_runtime_tables",
            iterations = 20,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
            ) { ts, amt, merchant ->
                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val wx = db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 100_000L)
                db.channelDefaultRepo.setChannelDefault("default", wx.id)
                db.channelDefaultRepo.setChannelDefault("wechat", wx.id)

                // Export an earlier clean snapshot BEFORE later runtime events accumulate.
                val earlierSnapshotJson = fixture.backup.exportJson(appVersion = "1.1.0")

                // Simulate subsequent runtime activity: capture_events, import_batches, recognition_tasks.
                val eventKey = "evt-$ts-$amt"
                db.captureEventRepo.remember(eventKey, ts)
                val batchId = db.importBatchRepo.insert(
                    ImportBatch(
                        format = ImportBatchFormat.QINGJIAN_CSV,
                        fileName = "later-import.csv",
                        fileSha256 = "sha-$ts",
                        totalRows = 1,
                        importedCount = 1,
                        duplicateCount = 0,
                        skippedCount = 0,
                        errorCount = 0,
                        createdAtMs = ts,
                    ),
                )
                val taskId = db.recognitionTaskRepo.create(
                    source = Source.OCR,
                    origin = "payment_auto:com.tencent.mm",
                    allowIncome = false,
                    paymentIdentity = "pay-$ts",
                    livePaymentAtMs = ts,
                )
                db.recognitionTaskRepo.markQueued(taskId, byteArrayOf(1, 2, 3))

                // Before restore: capture_events causes CapturePipelineUseCase to ignore the eventKey.
                val capture = Capture(
                    source = Source.OCR,
                    origin = "payment_auto:com.tencent.mm",
                    text = "微信支付成功 ¥${Money.format(amt)} $merchant",
                    receivedAt = ts + 1_000L,
                )
                val bill = ParsedBill(
                    amountCents = amt,
                    direction = Direction.EXPENSE,
                    merchant = merchant,
                    category = "餐饮美食",
                    occurredAt = ts + 1_000L,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                )
                fixture.capture.prepareCandidate(capture, bill, eventKey = eventKey, requireReview = false) shouldBe
                    CapturePrepOutcome.Ignored
                db.importBatchRepo.getById(batchId)!!.fileName shouldBe "later-import.csv"
                db.recognitionTasks.containsKey(taskId).shouldBeTrue()
                (basics.ledgerId > 0L).shouldBeTrue()

                // Restore the earlier snapshot: all 3 auxiliary tables MUST be cleared.
                fixture.backup.restoreFromJson(earlierSnapshotJson)

                db.captureEventRepo.exists(eventKey).shouldBeFalse()
                db.importBatchRepo.getById(batchId) shouldBe null
                db.importBatches.isEmpty().shouldBeTrue()
                db.recognitionTasks.isEmpty().shouldBeTrue()

                // Subsequent capture with the previously recorded eventKey MUST NOT be rejected as duplicate.
                val afterRestore = fixture.capture.prepareCandidate(
                    capture = capture,
                    bill = bill,
                    eventKey = eventKey,
                    requireReview = false,
                )
                val ready = afterRestore.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                ready.candidate.amountCents shouldBe amt
            }
        }

    @Test
    fun `P0-4 invalid snapshot rejected before transaction leaves capture_events, import_batches, and recognition_tasks untouched`() =
        runBugProperty(
            bugId = "P0-4",
            testName = "invalid_backup_preserves_auxiliary_runtime_tables",
            iterations = 1,
        ) { _ ->
            val ts = 1_750_000_000_000L
            val clock = TestClockPort(ts, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            db.seedAccount("keep", "保留账户", AccountType.ASSET, 50_000L)

            db.captureEventRepo.remember("evt-keep-1", ts)
            val batchId = db.importBatchRepo.insert(
                ImportBatch(
                    format = ImportBatchFormat.WECHAT_CSV,
                    fileName = "keep.csv",
                    fileSha256 = "sha-keep",
                    totalRows = 2,
                    importedCount = 2,
                    duplicateCount = 0,
                    skippedCount = 0,
                    errorCount = 0,
                    createdAtMs = ts,
                ),
            )
            val taskId = db.recognitionTaskRepo.create(
                source = Source.OCR,
                origin = "payment_auto:com.tencent.mm",
                allowIncome = false,
                paymentIdentity = "pay-keep",
                livePaymentAtMs = ts,
            )
            db.recognitionTaskRepo.markQueued(taskId, byteArrayOf(9, 8, 7))
            val before = db.snapshot()

            val invalidSnapshots = listOf(
                """{"format":"qingjian-ledger","schemaVersion":999,"exportedAtMs":$ts}""",
                """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":$ts,"defaultAccountId":"non-existent"}""",
                """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":$ts,"accounts":[{"id":"a1","name":"A","type":"ASSET","balanceCents":0}],"transactions":[{"uid":"u1","ledgerId":"l1","kind":"EXPENSE","amountCents":0,"occurredAtMs":$ts,"recordedAtMs":$ts}]}""",
            )
            for (bad in invalidSnapshots) {
                shouldThrow<IllegalArgumentException> { fixture.backup.restoreFromJson(bad) }
                db.captureEventRepo.exists("evt-keep-1").shouldBeTrue()
                db.importBatchRepo.getById(batchId)!!.fileName shouldBe "keep.csv"
                db.recognitionTasks.containsKey(taskId).shouldBeTrue()
                db.snapshot() shouldBe before
            }

            // Also verify mid-transaction rollback restores all 3 auxiliary tables cleanly.
            val validJson = fixture.backup.exportJson(appVersion = "1.1.0")
            db.failAfterWrites = 4
            shouldThrow<SimulatedDbFailureException> { fixture.backup.restoreFromJson(validJson) }
            db.failAfterWrites = null
            db.captureEventRepo.exists("evt-keep-1").shouldBeTrue()
            db.importBatchRepo.getById(batchId)!!.fileName shouldBe "keep.csv"
            db.recognitionTasks.containsKey(taskId).shouldBeTrue()
            db.snapshot() shouldBe before
        }

    @Test
    fun `T4-BACKUP-WEEKLY BackupRestoreUseCase losslessly round-trips WEEKLY MONTHLY and YEARLY budgets`() =
        runBugProperty(
            bugId = "T4-BACKUP-WEEKLY",
            testName = "backup_restore_weekly_budget_lossless_round_trip",
            iterations = 60,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
                Arb.int(1..100),
            ) { ts, weeklyTotalLimit, weeklyCatLimit, monthlyLimit, threshold ->
                val clock = TestClockPort(ts, shanghai)
                val srcDb = FakeDomainDatabase()
                val src = srcDb.useCases(clock)
                val basics = srcDb.seedBasicLedgerAndCategories()
                srcDb.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 100_000L)

                srcDb.budgetRepo.upsert(
                    Budget(
                        ledgerId = basics.ledgerId,
                        categoryId = null,
                        periodType = BudgetPeriodType.WEEKLY,
                        yearMonth = 0,
                        limitCents = weeklyTotalLimit,
                        alertThresholdPct = threshold,
                    ),
                )
                srcDb.budgetRepo.upsert(
                    Budget(
                        ledgerId = basics.ledgerId,
                        categoryId = basics.foodCategoryId,
                        periodType = BudgetPeriodType.WEEKLY,
                        yearMonth = 0,
                        limitCents = weeklyCatLimit,
                        alertThresholdPct = 85,
                    ),
                )
                srcDb.budgetRepo.upsert(
                    Budget(
                        ledgerId = basics.ledgerId,
                        categoryId = basics.foodCategoryId,
                        periodType = BudgetPeriodType.MONTHLY,
                        yearMonth = 202612,
                        limitCents = monthlyLimit,
                        alertThresholdPct = 80,
                    ),
                )
                srcDb.budgetRepo.upsert(
                    Budget(
                        ledgerId = basics.ledgerId,
                        categoryId = null,
                        periodType = BudgetPeriodType.YEARLY,
                        yearMonth = 2026,
                        limitCents = monthlyLimit * 12L,
                        alertThresholdPct = 90,
                    ),
                )

                val snap1 = src.backup.exportSnapshot(appVersion = "1.2.0")
                val exportedJson = src.backup.exportJson(appVersion = "1.2.0")
                exportedJson shouldContain "\"WEEKLY\""

                val dstDb = FakeDomainDatabase().apply { nextId = 3_000L }
                val dst = dstDb.useCases(clock)
                val summary = dst.backup.restoreFromJson(exportedJson)
                summary.budgetCount shouldBe 4

                val dstLedgerId = dstDb.ledgerRepo.getByUid("ledger_default")!!.id
                val dstFoodId = dstDb.categoryRepo.getByUid("cat_exp_food")!!.id
                val restoredBudgets = dstDb.budgetRepo.getAll()
                restoredBudgets.size shouldBe 4

                val weeklyTotal = restoredBudgets.single {
                    it.periodType == BudgetPeriodType.WEEKLY && it.categoryId == null
                }
                weeklyTotal.ledgerId shouldBe dstLedgerId
                weeklyTotal.yearMonth shouldBe 0
                weeklyTotal.limitCents shouldBe weeklyTotalLimit
                weeklyTotal.alertThresholdPct shouldBe threshold

                val weeklyFood = restoredBudgets.single {
                    it.periodType == BudgetPeriodType.WEEKLY && it.categoryId == dstFoodId
                }
                weeklyFood.ledgerId shouldBe dstLedgerId
                weeklyFood.limitCents shouldBe weeklyCatLimit
                weeklyFood.alertThresholdPct shouldBe 85

                val monthlyFood = restoredBudgets.single {
                    it.periodType == BudgetPeriodType.MONTHLY && it.categoryId == dstFoodId
                }
                monthlyFood.yearMonth shouldBe 202612
                monthlyFood.limitCents shouldBe monthlyLimit

                val yearlyTotal = restoredBudgets.single {
                    it.periodType == BudgetPeriodType.YEARLY && it.categoryId == null
                }
                yearlyTotal.yearMonth shouldBe 2026
                yearlyTotal.limitCents shouldBe (monthlyLimit * 12L)

                val snap2 = dst.backup.exportSnapshot(appVersion = "1.2.0")
                snap2.budgets.map { it.copy(id = "norm") } shouldBe snap1.budgets.map { it.copy(id = "norm") }
            }
        }

    @Test
    fun `P1-9 legacy JSON backup without accountEffectCents restores canonical effects and conserves balances across post-restore deletes`() =
        runBugProperty(
            bugId = "P1-9",
            testName = "legacy_backup_recomputes_canonical_effects_and_conserves_balances",
            iterations = 60,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents().withEdgecases(1_200L, 5_000L),
                SyntheticArbs.realisticBillCents().withEdgecases(800L, 3_000L),
                SyntheticArbs.realisticBillCents().withEdgecases(2_000L, 10_000L),
            ) { ts, expAmt, incAmt, transferAmt ->
                val refundAmt = (expAmt / 2L).coerceAtLeast(1L)
                val embedOrig = expAmt + 300L
                val embedRefund = 100L
                // Expected net effects on Asset a1 (initial = 500_000):
                // -expAmt (EXPENSE) + incAmt (INCOME) - transferAmt (TRANSFER out) + refundAmt (REFUND)
                // -embedOrig + embedRefund (legacy embedded refund), REVIEW expense contributes 0.
                val assetInitial = 500_000L
                val assetFinal = assetInitial - expAmt + incAmt - transferAmt + refundAmt - embedOrig + embedRefund
                // Expected net effects on Liability a2 (initial = 200_000):
                // +expAmt (LIABILITY EXPENSE) - transferAmt (TRANSFER into LIABILITY)
                val liabInitial = 200_000L
                val liabFinal = liabInitial + expAmt - transferAmt

                // Legacy v1.0 JSON intentionally omits accountEffectCents / toAccountEffectCents everywhere.
                val legacyJson = """
                    {
                      "format": "qingjian-ledger",
                      "schemaVersion": 1,
                      "exportedAtMs": $ts,
                      "appVersion": "1.0.0",
                      "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
                      "accounts": [
                        {"id": "a1", "name": "微信零钱", "type": "ASSET", "balanceCents": $assetFinal},
                        {"id": "a2", "name": "招行信用卡", "type": "LIABILITY", "balanceCents": $liabFinal}
                      ],
                      "categories": [
                        {"id": "c_exp", "name": "餐饮美食", "direction": "EXPENSE"},
                        {"id": "c_inc", "name": "工资薪酬", "direction": "INCOME"}
                      ],
                      "transactions": [
                        {"uid": "tx_exp_asset", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": $expAmt, "occurredAtMs": $ts, "recordedAtMs": $ts, "categoryId": "c_exp", "accountId": "a1", "reviewState": "POSTED"},
                        {"uid": "tx_inc_asset", "ledgerId": "l1", "kind": "INCOME", "amountCents": $incAmt, "occurredAtMs": ${ts + 1000L}, "recordedAtMs": ${ts + 1000L}, "categoryId": "c_inc", "accountId": "a1", "reviewState": "POSTED"},
                        {"uid": "tx_exp_liab", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": $expAmt, "occurredAtMs": ${ts + 2000L}, "recordedAtMs": ${ts + 2000L}, "categoryId": "c_exp", "accountId": "a2", "reviewState": "POSTED"},
                        {"uid": "tx_transfer", "ledgerId": "l1", "kind": "TRANSFER", "amountCents": $transferAmt, "occurredAtMs": ${ts + 3000L}, "recordedAtMs": ${ts + 3000L}, "accountId": "a1", "toAccountId": "a2", "reviewState": "POSTED"},
                        {"uid": "tx_refund", "ledgerId": "l1", "kind": "REFUND", "amountCents": $refundAmt, "occurredAtMs": ${ts + 4000L}, "recordedAtMs": ${ts + 4000L}, "categoryId": "c_exp", "accountId": "a1", "refundOfUid": "tx_exp_asset", "reviewState": "POSTED"},
                        {"uid": "tx_review", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": 777, "occurredAtMs": ${ts + 5000L}, "recordedAtMs": ${ts + 5000L}, "categoryId": "c_exp", "accountId": "a1", "reviewState": "REVIEW"},
                        {"uid": "tx_embed", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": ${embedOrig - embedRefund}, "occurredAtMs": ${ts + 6000L}, "recordedAtMs": ${ts + 6000L}, "categoryId": "c_exp", "accountId": "a1", "reviewState": "POSTED", "refund": {"provider": "wechat", "originalAmountCents": $embedOrig, "refundedCents": $embedRefund}}
                      ]
                    }
                """.trimIndent()

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                fixture.backup.restoreFromJson(legacyJson)

                val a1 = db.accountRepo.getAll(includeArchived = true).single { it.uid == "a1" }
                val a2 = db.accountRepo.getAll(includeArchived = true).single { it.uid == "a2" }
                a1.balanceCents shouldBe assetFinal
                a1.initialBalanceCents shouldBe assetInitial
                a2.balanceCents shouldBe liabFinal
                a2.initialBalanceCents shouldBe liabInitial

                val allTxs = db.txRepo.getAll()
                val restoredTransfer = allTxs.single { it.uid == "tx_transfer" }
                restoredTransfer.accountEffectCents shouldBe -transferAmt
                restoredTransfer.toAccountEffectCents shouldBe -transferAmt
                allTxs.single { it.uid == "tx_review" }.accountEffectCents shouldBe 0L

                // Deleting the restored legacy TRANSFER MUST reverse both legs accurately!
                fixture.commit.delete(restoredTransfer.id)
                db.accountRepo.getById(a1.id)!!.balanceCents shouldBe (assetFinal + transferAmt)
                db.accountRepo.getById(a2.id)!!.balanceCents shouldBe (liabFinal + transferAmt)
            }
        }

    @Test
    fun `P0-1 JSON import with renamed starter account UID never overwrites or zeroes existing local account balance`() =
        runBugProperty(
            bugId = "P0-1",
            testName = "json_import_renamed_starter_account_uid_preserves_local_balance",
            iterations = 60,
        ) { config ->
            val starterPairs = listOf(
                Triple("acc_wechat", "微信零钱", "微信主号"),
                Triple("acc_alipay", "支付宝", "支付宝小号"),
                Triple("acc_cash", "现金", "钱包现金"),
            )
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                Arb.of(starterPairs),
                SyntheticArbs.realisticBillCents().withEdgecases(500_000L, 123_456L),
                SyntheticArbs.realisticBillCents().withEdgecases(2_850L, 10_000L),
                SyntheticArbs.realisticBillCents().withEdgecases(1_500L, 5_000L),
            ) { ts, (starterUid, localName, renamedName), localOpeningCents, localSpendCents, importSpendCents ->
                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val basics = db.seedBasicLedgerAndCategories()
                val localAcc = db.seedAccount(starterUid, localName, AccountType.ASSET, localOpeningCents)

                // Mirror RoomAccountRepository.upsert(): id == 0L + existing uid overwrites that row in place!
                val roomSemanticsAccountRepo = object : com.evenau25.qingjian.domain.port.AccountRepositoryPort by db.accountRepo {
                    override suspend fun upsert(account: com.evenau25.qingjian.domain.model.Account): Long {
                        if (account.id == 0L) {
                            val existing = db.accountRepo.getByUid(account.uid)
                            if (existing != null) {
                                return db.accountRepo.upsert(account.copy(id = existing.id))
                            }
                        }
                        return db.accountRepo.upsert(account)
                    }
                }
                val commitUseCase = com.evenau25.qingjian.domain.usecase.CommitTransactionUseCase(
                    txRunner = db.txRunner,
                    ledgerRepo = db.ledgerRepo,
                    accountRepo = roomSemanticsAccountRepo,
                    categoryRepo = db.categoryRepo,
                    txRepo = db.txRepo,
                    identityRepo = db.identityRepo,
                    clock = clock,
                )
                val importUseCase = com.evenau25.qingjian.domain.usecase.ImportBillsUseCase(
                    txRunner = db.txRunner,
                    ledgerRepo = db.ledgerRepo,
                    accountRepo = roomSemanticsAccountRepo,
                    categoryRepo = db.categoryRepo,
                    txRepo = db.txRepo,
                    identityRepo = db.identityRepo,
                    importBatchRepo = db.importBatchRepo,
                    commitTransaction = commitUseCase,
                    clock = clock,
                )

                // Pre-existing local expense so local account has real history and balance != opening.
                commitUseCase.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = localSpendCents,
                        categoryId = basics.foodCategoryId,
                        accountId = localAcc.id,
                        merchant = "本机历史消费",
                        occurredAtMs = ts - 10_000L,
                    ),
                )
                val expectedLocalBalance = localOpeningCents - localSpendCents
                db.accountRepo.getById(localAcc.id)!!.balanceCents shouldBe expectedLocalBalance

                // Also seed a second archived local account with a fixed UID to ensure archived UID collisions are guarded too.
                val archivedLocal = db.seedAccount("acc_archived_old", "旧卡已归档", AccountType.ASSET, 88_800L)
                db.accountRepo.upsert(archivedLocal.copy(isArchived = true))

                // Source device renamed starterUid -> renamedName, reused acc_archived_old under a new name,
                // and has a third custom account with a non-colliding UID.
                val jsonBytes = """
                    {
                      "format": "qingjian-ledger",
                      "schemaVersion": 1,
                      "exportedAtMs": $ts,
                      "appVersion": "1.3.0",
                      "ledgers": [{"id": "l_src", "name": "日常账本", "isDefault": true}],
                      "accounts": [
                        {"id": "$starterUid", "name": "$renamedName", "type": "ASSET", "balanceCents": 999900},
                        {"id": "acc_archived_old", "name": "新机同名撞号卡", "type": "ASSET", "balanceCents": 0},
                        {"id": "acc_custom_keep", "name": "招行储蓄卡", "type": "ASSET", "balanceCents": 0}
                      ],
                      "categories": [{"id": "c_food", "name": "餐饮美食", "direction": "EXPENSE"}],
                      "transactions": [
                        {"uid": "imp_tx_1_$ts", "ledgerId": "l_src", "kind": "EXPENSE", "amountCents": $importSpendCents, "occurredAtMs": $ts, "recordedAtMs": $ts, "categoryId": "c_food", "accountId": "$starterUid", "merchant": "异机消费", "reviewState": "POSTED"},
                        {"uid": "imp_tx_2_$ts", "ledgerId": "l_src", "kind": "EXPENSE", "amountCents": 100, "occurredAtMs": ${ts + 1000L}, "recordedAtMs": ${ts + 1000L}, "categoryId": "c_food", "accountId": "acc_archived_old", "merchant": "撞号卡消费", "reviewState": "POSTED"},
                        {"uid": "imp_tx_3_$ts", "ledgerId": "l_src", "kind": "EXPENSE", "amountCents": 200, "occurredAtMs": ${ts + 2000L}, "recordedAtMs": ${ts + 2000L}, "categoryId": "c_food", "accountId": "acc_custom_keep", "merchant": "招行消费", "reviewState": "POSTED"}
                      ]
                    }
                """.trimIndent().toByteArray(Charsets.UTF_8)

                val preview = importUseCase.preview(jsonBytes, "renamed-starter.json")
                val committed = importUseCase.commit(preview, basics.ledgerId)
                committed.batch.importedCount shouldBe 3

                // Local starter account MUST remain 100% untouched (name, uid, opening, and current balance)!
                val localAfter = db.accountRepo.getById(localAcc.id)!!
                localAfter.uid shouldBe starterUid
                localAfter.name shouldBe localName
                localAfter.initialBalanceCents shouldBe localOpeningCents
                localAfter.balanceCents shouldBe expectedLocalBalance

                // Archived local account MUST also remain untouched!
                val archivedAfter = db.accountRepo.getById(archivedLocal.id)!!
                archivedAfter.uid shouldBe "acc_archived_old"
                archivedAfter.name shouldBe "旧卡已归档"
                archivedAfter.isArchived.shouldBeTrue()
                archivedAfter.balanceCents shouldBe 88_800L

                // Imported renamed account MUST exist separately with a fresh UID != starterUid and exact delta!
                val importedRenamedAcc = db.accountRepo.getAll(includeArchived = true).single { it.name == renamedName }
                (importedRenamedAcc.uid != starterUid).shouldBeTrue()
                (importedRenamedAcc.id != localAcc.id).shouldBeTrue()
                importedRenamedAcc.balanceCents shouldBe -importSpendCents

                val importedArchivedCollision = db.accountRepo.getAll(includeArchived = true).single { it.name == "新机同名撞号卡" }
                (importedArchivedCollision.uid != "acc_archived_old").shouldBeTrue()
                importedArchivedCollision.balanceCents shouldBe -100L

                // Non-colliding custom UID is preserved cleanly.
                val customAcc = db.accountRepo.getAll(includeArchived = true).single { it.name == "招行储蓄卡" }
                customAcc.uid shouldBe "acc_custom_keep"
                customAcc.balanceCents shouldBe -200L

                // Undoing the import restores imported accounts to 0 while local accounts stay intact.
                importUseCase.undoBatch(committed.batch.id).deletedTransactionCount shouldBe 3
                db.accountRepo.getById(localAcc.id)!!.balanceCents shouldBe expectedLocalBalance
                db.accountRepo.getById(archivedLocal.id)!!.balanceCents shouldBe 88_800L
                db.accountRepo.getById(importedRenamedAcc.id)!!.balanceCents shouldBe 0L
            }
        }

    @Test
    fun `B07 full restore blocks nextDue before startEpochDay pre-tx and preserves start-today month-end and completed historical rules`() =
        runBugProperty(
            bugId = "B07",
            testName = "backup_restore_recurring_start_lower_bound_and_completed_rules",
            iterations = 1,
        ) { _ ->
            val today = LocalDate.of(2026, 6, 15)
            val tomorrow = today.plusDays(1)
            val at0800Ms = today.atTime(8, 0).atZone(shanghai).toInstant().toEpochMilli()
            val clock = TestClockPort(at0800Ms, shanghai)

            // 1. Mandatory scenario 1: start = tomorrow, nextDue = today (time already passed at 06:00), enabled + autoPost.
            val db1 = FakeDomainDatabase()
            val fix1 = db1.useCases(clock)
            db1.seedBasicLedgerAndCategories()
            db1.seedAccount("keep_acc", "保留账户", AccountType.ASSET, 50_000L)
            val before1 = db1.snapshot()
            db1.recordWriteLog = true

            val badBackupJson = """
                {
                  "format": "qingjian-ledger",
                  "schemaVersion": 1,
                  "exportedAtMs": $at0800Ms,
                  "appVersion": "1.3.0",
                  "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
                  "accounts": [{"id": "a1", "name": "微信零钱", "type": "ASSET", "balanceCents": 100000}],
                  "categories": [{"id": "c_exp", "name": "餐饮美食", "direction": "EXPENSE"}],
                  "recurringRules": [{
                    "id": "rr_premature",
                    "ledgerId": "l1",
                    "kind": "EXPENSE",
                    "amountCents": 8800,
                    "categoryId": "c_exp",
                    "accountId": "a1",
                    "merchant": "提前扣款规则",
                    "name": "提前扣款规则",
                    "frequency": "DAILY",
                    "interval": 1,
                    "anchorDay": 15,
                    "nextDueDateIso": "$today",
                    "enabled": true,
                    "autoPost": true,
                    "timeOfDayMinutes": 360,
                    "startEpochDay": ${tomorrow.toEpochDay()}
                  }]
                }
            """.trimIndent()

            shouldThrow<IllegalArgumentException> { fix1.backup.restoreFromJson(badBackupJson) }
            db1.writeLog.isEmpty().shouldBeTrue()
            db1.snapshot() shouldBe before1
            fix1.recurring.runDue().createdCount shouldBe 0

            // 2. Mandatory scenario 2: start = today, nextDue = today, timeOfDay = 22:00 (not yet reached at 08:00).
            val db2 = FakeDomainDatabase()
            val fix2 = db2.useCases(clock)
            val startTodayJson = """
                {
                  "format": "qingjian-ledger",
                  "schemaVersion": 1,
                  "exportedAtMs": $at0800Ms,
                  "appVersion": "1.3.0",
                  "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
                  "accounts": [{"id": "a1", "name": "微信零钱", "type": "ASSET", "balanceCents": 100000}],
                  "categories": [{"id": "c_exp", "name": "餐饮美食", "direction": "EXPENSE"}],
                  "recurringRules": [{
                    "id": "rr_start_today",
                    "ledgerId": "l1",
                    "kind": "EXPENSE",
                    "amountCents": 3500,
                    "categoryId": "c_exp",
                    "accountId": "a1",
                    "merchant": "晚间扣费",
                    "name": "晚间扣费",
                    "frequency": "DAILY",
                    "interval": 1,
                    "anchorDay": 15,
                    "nextDueDateIso": "$today",
                    "enabled": true,
                    "autoPost": true,
                    "timeOfDayMinutes": 1320,
                    "startEpochDay": ${today.toEpochDay()}
                  }]
                }
            """.trimIndent()
            fix2.backup.restoreFromJson(startTodayJson).recurringRuleCount shouldBe 1
            fix2.recurring.runDue().createdCount shouldBe 0
            clock.setNow(today.atTime(22, 0).atZone(shanghai).toInstant().toEpochMilli())
            fix2.recurring.runDue().createdCount shouldBe 1

            // 3. Mandatory scenario 3 & 4: Month-end anchor rules (Jan 31 / Feb 28-29) AND completed historical rules
            //    (nextDue > endEpochDay, both with startEpochDay and legacy startEpochDay == null) restore cleanly!
            val jan31Leap = LocalDate.of(2024, 1, 31)
            val jan31NonLeap = LocalDate.of(2026, 1, 31)
            val histStart = LocalDate.of(2025, 1, 1)
            val histEnd = LocalDate.of(2025, 12, 31)
            val validRulesJson = """
                {
                  "format": "qingjian-ledger",
                  "schemaVersion": 1,
                  "exportedAtMs": $at0800Ms,
                  "appVersion": "1.3.0",
                  "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
                  "accounts": [{"id": "a1", "name": "微信零钱", "type": "ASSET", "balanceCents": 500000}],
                  "categories": [{"id": "c_exp", "name": "餐饮美食", "direction": "EXPENSE"}],
                  "recurringRules": [
                    {
                      "id": "rr_anchor31_leap", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": 1000,
                      "categoryId": "c_exp", "accountId": "a1", "merchant": "闰年月底", "name": "闰年月底",
                      "frequency": "MONTHLY", "interval": 1, "anchorDay": 31,
                      "nextDueDateIso": "2024-02-29", "enabled": true, "autoPost": true,
                      "timeOfDayMinutes": 540, "startEpochDay": ${jan31Leap.toEpochDay()}
                    },
                    {
                      "id": "rr_anchor31_nonleap", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": 2000,
                      "categoryId": "c_exp", "accountId": "a1", "merchant": "平年月底", "name": "平年月底",
                      "frequency": "MONTHLY", "interval": 1, "anchorDay": 31,
                      "nextDueDateIso": "2026-02-28", "enabled": true, "autoPost": true,
                      "timeOfDayMinutes": 540, "startEpochDay": ${jan31NonLeap.toEpochDay()}
                    },
                    {
                      "id": "rr_completed_enabled", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": 3000,
                      "categoryId": "c_exp", "accountId": "a1", "merchant": "已结束规则", "name": "已结束规则",
                      "frequency": "MONTHLY", "interval": 1, "anchorDay": 1,
                      "nextDueDateIso": "2026-01-01", "enabled": true, "autoPost": true,
                      "timeOfDayMinutes": 540,
                      "startEpochDay": ${histStart.toEpochDay()},
                      "endEpochDay": ${histEnd.toEpochDay()},
                      "lastExecutedEpochDay": ${histEnd.toEpochDay()}
                    },
                    {
                      "id": "rr_completed_legacy_null_start", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": 4000,
                      "categoryId": "c_exp", "accountId": "a1", "merchant": "旧版已结束", "name": "旧版已结束",
                      "frequency": "MONTHLY", "interval": 1, "anchorDay": 1,
                      "nextDueDateIso": "2026-01-01", "enabled": false, "autoPost": true,
                      "timeOfDayMinutes": 540,
                      "endEpochDay": ${histEnd.toEpochDay()}
                    }
                  ]
                }
            """.trimIndent()
            val db3 = FakeDomainDatabase()
            val fix3 = db3.useCases(clock)
            fix3.backup.restoreFromJson(validRulesJson).recurringRuleCount shouldBe 4

            // Leap Feb 29 advances to Mar 31; non-leap Feb 28 advances to Mar 31; completed rules produce 0 tx!
            val runFeb29 = fix3.recurring.runDue(LocalDate.of(2024, 2, 29))
            runFeb29.createdCount shouldBe 1
            db3.recurringRepo.getAll().single { it.uid == "rr_anchor31_leap" }.nextDueEpochDay shouldBe
                LocalDate.of(2024, 3, 31).toEpochDay()

            val runFeb28 = fix3.recurring.runDue(LocalDate.of(2026, 2, 28))
            runFeb28.createdCount shouldBe 25 // 24 leap-rule months (2024-03..2026-02) + 1 non-leap 2026-02-28
            db3.recurringRepo.getAll().single { it.uid == "rr_anchor31_nonleap" }.nextDueEpochDay shouldBe
                LocalDate.of(2026, 3, 31).toEpochDay()

            val completedEnabledId = db3.recurringRepo.getAll().single { it.uid == "rr_completed_enabled" }.id
            val completedLegacyId = db3.recurringRepo.getAll().single { it.uid == "rr_completed_legacy_null_start" }.id
            db3.txRepo.getAll().none { it.recurringRuleId == completedEnabledId || it.recurringRuleId == completedLegacyId }
                .shouldBeTrue()

            // Re-export -> restore round-trip succeeds cleanly even with completed & legacy-null-start rules.
            val roundTripJson = fix3.backup.exportJson("1.3.0")
            val db3b = FakeDomainDatabase()
            db3b.useCases(clock).backup.restoreFromJson(roundTripJson).recurringRuleCount shouldBe 4

            // 4. Legacy on-disk DB containing a corrupt rule (nextDue < start) MUST NOT be locked out of exporting a backup!
            val dbLegacy = FakeDomainDatabase()
            val fixLegacy = dbLegacy.useCases(clock)
            val basics = dbLegacy.seedBasicLedgerAndCategories()
            val acc = dbLegacy.seedAccount("acc_leg", "旧库卡", AccountType.ASSET, 50_000L)
            dbLegacy.recurringRepo.upsert(
                RecurringRule(
                    uid = "rr_legacy_corrupt",
                    name = "旧库矛盾规则",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 5_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.DAILY,
                    startEpochDay = tomorrow.toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                ),
            )
            val exportedLegacy = fixLegacy.backup.exportSnapshot("1.3.0")
            exportedLegacy.recurringRules.single().nextDueDateIso shouldBe tomorrow.toString()
        }

    @Test
    fun `B11 ImportBillsUseCase previewStream and commit preserve UTC+8 cross-day and DST fall-back timestamps`() =
        runBugProperty(
            bugId = "B11",
            testName = "import_bills_use_case_cross_timezone_and_dst_round_trip",
            iterations = 1,
        ) { _ ->
            val utc = ZoneId.of("UTC")
            val newYork = ZoneId.of("America/New_York")

            // 1. Export in UTC+8 (2026-01-01 00:30:00.456+08:00 == 2025-12-31T16:30:00.456Z), re-import in UTC.
            val expAtMs = ZonedDateTime.of(2026, 1, 1, 0, 30, 0, 456_000_000, shanghai)
                .toInstant()
                .toEpochMilli()
            val expRecordedMs = expAtMs + 15_250L
            val refAtMs = expAtMs + 300_000L
            val expUid = "b11-domain-exp-utc8"
            val refUid = "b11-domain-ref-utc8"
            val crossTzBytes = CsvExporter.exportToBytes(
                rows = listOf(
                    CsvExportRow(
                        uid = refUid,
                        occurredAtMs = refAtMs,
                        kind = TransactionKind.REFUND,
                        amountCents = 1_500L,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = "跨时区餐馆",
                        recordedAtMs = refAtMs + 500L,
                        refundOfUid = expUid,
                    ),
                    CsvExportRow(
                        uid = expUid,
                        occurredAtMs = expAtMs,
                        kind = TransactionKind.EXPENSE,
                        amountCents = 5_000L,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = "跨时区餐馆",
                        recordedAtMs = expRecordedMs,
                    ),
                ),
                zoneId = shanghai,
            )

            val utcDb = FakeDomainDatabase()
            val utcFixture = utcDb.useCases(TestClockPort(expAtMs, utc))
            val utcBasics = utcDb.seedBasicLedgerAndCategories()
            utcDb.seedAccount("u_wx_utc", "微信零钱", AccountType.ASSET, 500_000L)

            val utcPreview = utcFixture.importer.previewStream(
                ByteArrayInputStream(crossTzBytes),
                "qingjian-utc8.csv",
            )
            utcPreview.format shouldBe ImportBatchFormat.QINGJIAN_CSV
            utcPreview.errorCount shouldBe 0
            utcPreview.rows.size shouldBe 2
            utcPreview.rows.single { it.uid == expUid }.recordedAtMs shouldBe expRecordedMs

            val utcCommit = utcFixture.importer.commit(utcPreview, utcBasics.ledgerId, skipDuplicates = true)
            utcCommit.batch.importedCount shouldBe 2
            utcCommit.linkedRefundCount shouldBe 1
            requireNotNull(utcDb.txRepo.getByUid(expUid)).occurredAtMs shouldBe expAtMs
            requireNotNull(utcDb.txRepo.getByUid(refUid)).occurredAtMs shouldBe refAtMs

            // 2. DST fall-back in America/New_York (2026-11-01 01:30 EDT vs EST) survives previewStream + commit.
            val edtMs = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 123_000_000, ZoneOffset.ofHours(-4))
                .toInstant()
                .toEpochMilli()
            val estMs = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 123_000_000, ZoneOffset.ofHours(-5))
                .toInstant()
                .toEpochMilli()
            val dstBytes = CsvExporter.exportToBytes(
                rows = listOf(
                    CsvExportRow(
                        uid = "b11-domain-dst-edt",
                        occurredAtMs = edtMs,
                        kind = TransactionKind.EXPENSE,
                        amountCents = 1_100L,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = "DST-EDT",
                        recordedAtMs = edtMs,
                    ),
                    CsvExportRow(
                        uid = "b11-domain-dst-est",
                        occurredAtMs = estMs,
                        kind = TransactionKind.EXPENSE,
                        amountCents = 2_200L,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = "DST-EST",
                        recordedAtMs = estMs,
                    ),
                ),
                zoneId = newYork,
            )

            val nyDb = FakeDomainDatabase()
            val nyFixture = nyDb.useCases(TestClockPort(estMs, newYork))
            val nyBasics = nyDb.seedBasicLedgerAndCategories()
            nyDb.seedAccount("u_wx_ny", "微信零钱", AccountType.ASSET, 500_000L)

            val dstPreview = nyFixture.importer.previewStream(
                ByteArrayInputStream(dstBytes),
                "qingjian-dst.csv",
            )
            dstPreview.errorCount shouldBe 0
            val dstCommit = nyFixture.importer.commit(dstPreview, nyBasics.ledgerId, skipDuplicates = true)
            dstCommit.batch.importedCount shouldBe 2
            val savedEdt = requireNotNull(nyDb.txRepo.getByUid("b11-domain-dst-edt"))
            val savedEst = requireNotNull(nyDb.txRepo.getByUid("b11-domain-dst-est"))
            savedEdt.occurredAtMs shouldBe edtMs
            savedEst.occurredAtMs shouldBe estMs
            (savedEst.occurredAtMs - savedEdt.occurredAtMs) shouldBe 3_600_000L
        }

    @Test
    fun `R09 restoreFromJson and restoreSnapshot reject recurring rules missing valid accountId pre-tx leaving DB untouched`() =
        runBugProperty(
            bugId = "R09",
            testName = "backup_restore_rejects_recurring_rules_without_valid_account_pre_tx",
            iterations = 1,
        ) { _ ->
            val ts = 1_750_000_000_000L
            val clock = TestClockPort(ts, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val keepAcc = db.seedAccount("keep_r09", "保留账户", AccountType.ASSET, 88_888L)
            fixture.commit.add(
                TransactionDraft(
                    uid = "keep-tx-r09",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 1_234L,
                    categoryId = basics.foodCategoryId,
                    accountId = keepAcc.id,
                    merchant = "保留商户",
                    occurredAtMs = ts,
                ),
            )
            val keepStart = LocalDate.of(2026, 6, 1).toEpochDay()
            db.recurringRepo.upsert(
                RecurringRule(
                    uid = "keep-rr-r09",
                    name = "保留周期",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = keepAcc.id,
                    frequency = RecurrenceFrequency.MONTHLY,
                    intervalCount = 1,
                    dayOfMonth = 1,
                    startEpochDay = keepStart,
                    nextDueEpochDay = keepStart,
                ),
            )
            db.captureEventRepo.remember("evt-r09-keep", ts)
            db.importBatchRepo.insert(
                ImportBatch(
                    format = ImportBatchFormat.QINGJIAN_CSV,
                    fileName = "keep-r09.csv",
                    fileSha256 = "sha-r09-keep",
                    totalRows = 1,
                    importedCount = 1,
                    duplicateCount = 0,
                    skippedCount = 0,
                    errorCount = 0,
                    createdAtMs = ts,
                ),
            )
            db.recognitionTaskRepo.create(
                source = Source.OCR,
                origin = "payment_auto:com.tencent.mm",
                allowIncome = false,
                paymentIdentity = "pay-r09-keep",
                livePaymentAtMs = ts,
            )

            val before = db.snapshot()
            db.recordWriteLog = true

            val ledgers = listOf(BackupLedger("l1", "日常账本", isDefault = true))
            val accounts = listOf(
                BackupAccount("a1", "微信零钱", AccountType.ASSET, 100_000L, isArchived = false),
                BackupAccount("a2", "招行信用卡", AccountType.LIABILITY, 20_000L, isArchived = false),
                BackupAccount("a3", "旧归档卡", AccountType.ASSET, 5_000L, isArchived = true),
            )
            val categories = listOf(
                BackupCategory("c_exp", "餐饮美食", Direction.EXPENSE),
                BackupCategory("c_inc", "工资薪酬", Direction.INCOME),
            )
            val accountsJson = """[
                {"id":"a1","name":"微信零钱","type":"ASSET","balanceCents":100000,"isArchived":false},
                {"id":"a2","name":"招行信用卡","type":"LIABILITY","balanceCents":20000,"isArchived":false},
                {"id":"a3","name":"旧归档卡","type":"ASSET","balanceCents":5000,"isArchived":true}
            ]"""

            fun jsonWith(accountsArrayJson: String, ruleJson: String): String = """
                {
                  "format": "qingjian-ledger",
                  "schemaVersion": 1,
                  "exportedAtMs": $ts,
                  "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
                  "accounts": $accountsArrayJson,
                  "categories": [
                    {"id": "c_exp", "name": "餐饮美食", "direction": "EXPENSE"},
                    {"id": "c_inc", "name": "工资薪酬", "direction": "INCOME"}
                  ],
                  "recurringRules": [$ruleJson]
                }
            """.trimIndent()

            suspend fun assertRejectedZeroMutation(rawJson: String, snap: QingJianBackupSnapshot) {
                shouldThrow<IllegalArgumentException> { fixture.backup.restoreFromJson(rawJson) }
                db.writeLog.isEmpty().shouldBeTrue()
                db.snapshot() shouldBe before

                shouldThrow<IllegalArgumentException> { fixture.backup.restoreSnapshot(snap) }
                db.writeLog.isEmpty().shouldBeTrue()
                db.snapshot() shouldBe before
            }

            // 1. Exact R09 repro: schemaVersion=1, EXPENSE 500c, nextDueDateIso=2027-01-01, omitted accountId.
            val exactReproJson = jsonWith(
                accountsJson,
                """{"id":"r_repro","ledgerId":"l1","kind":"EXPENSE","amountCents":500,"categoryId":"c_exp","merchant":"月度订阅","frequency":"MONTHLY","interval":1,"anchorDay":1,"nextDueDateIso":"2027-01-01"}""",
            )
            val exactReproSnap = QingJianBackupSnapshot(
                schemaVersion = 1,
                exportedAtMs = ts,
                ledgers = ledgers,
                accounts = accounts,
                categories = categories,
                recurringRules = listOf(
                    BackupRecurringRule(
                        id = "r_repro",
                        ledgerId = "l1",
                        kind = TransactionKind.EXPENSE,
                        amountCents = 500L,
                        categoryId = "c_exp",
                        accountId = null,
                        merchant = "月度订阅",
                        frequency = RecurrenceFrequency.MONTHLY,
                        interval = 1,
                        anchorDay = 1,
                        nextDueDateIso = "2027-01-01",
                    ),
                ),
            )
            assertRejectedZeroMutation(exactReproJson, exactReproSnap)

            // 2. Non-TRANSFER (EXPENSE & INCOME) with null / "" / whitespace / unknown / empty accounts.
            for (kind in listOf(TransactionKind.EXPENSE, TransactionKind.INCOME)) {
                val catId = if (kind == TransactionKind.EXPENSE) "c_exp" else "c_inc"
                val cases = listOf(
                    accounts to null,
                    accounts to "",
                    accounts to "   ",
                    accounts to "unknown-acc",
                    emptyList<BackupAccount>() to "a1",
                    emptyList<BackupAccount>() to null,
                    emptyList<BackupAccount>() to "",
                )
                cases.forEachIndexed { idx, (accs, accId) ->
                    val rule = BackupRecurringRule(
                        id = "r_${kind.name}_$idx",
                        ledgerId = "l1",
                        kind = kind,
                        amountCents = 500L,
                        categoryId = catId,
                        accountId = accId,
                        merchant = "异常规则",
                        frequency = RecurrenceFrequency.MONTHLY,
                        interval = 1,
                        anchorDay = 1,
                        nextDueDateIso = "2027-01-01",
                    )
                    val accField = if (accId == null) "null" else "\"$accId\""
                    val raw = jsonWith(
                        if (accs.isEmpty()) "[]" else accountsJson,
                        """{"id":"${rule.id}","ledgerId":"l1","kind":"${kind.name}","amountCents":500,"categoryId":"$catId","accountId":$accField,"merchant":"异常规则","frequency":"MONTHLY","interval":1,"anchorDay":1,"nextDueDateIso":"2027-01-01"}""",
                    )
                    val snap = exactReproSnap.copy(accounts = accs, recurringRules = listOf(rule))
                    assertRejectedZeroMutation(raw, snap)
                }
            }

            // 3. TRANSFER with missing/blank/unknown from/to accountId or empty accounts.
            val badTransfers = listOf(
                Triple(accounts, null, "a2"),
                Triple(accounts, "a1", null),
                Triple(accounts, "a1", ""),
                Triple(accounts, "a1", "unknown-to"),
                Triple(emptyList(), "a1", "a2"),
            )
            badTransfers.forEachIndexed { idx, (accs, fromId, toId) ->
                val rule = BackupRecurringRule(
                    id = "r_tr_bad_$idx",
                    ledgerId = "l1",
                    kind = TransactionKind.TRANSFER,
                    amountCents = 10_000L,
                    categoryId = null,
                    accountId = fromId,
                    toAccountId = toId,
                    merchant = "定投转账",
                    frequency = RecurrenceFrequency.MONTHLY,
                    interval = 1,
                    anchorDay = 5,
                    nextDueDateIso = "2027-01-05",
                )
                val fromField = if (fromId == null) "null" else "\"$fromId\""
                val toField = if (toId == null) "null" else "\"$toId\""
                val raw = jsonWith(
                    if (accs.isEmpty()) "[]" else accountsJson,
                    """{"id":"${rule.id}","ledgerId":"l1","kind":"TRANSFER","amountCents":10000,"accountId":$fromField,"toAccountId":$toField,"merchant":"定投转账","frequency":"MONTHLY","interval":1,"anchorDay":5,"nextDueDateIso":"2027-01-05"}""",
                )
                val snap = exactReproSnap.copy(accounts = accs, recurringRules = listOf(rule))
                assertRejectedZeroMutation(raw, snap)
            }

            // 4. Positive control: valid EXPENSE, INCOME (archived account), and TRANSFER restore cleanly and round-trip.
            val validSnap = exactReproSnap.copy(
                recurringRules = listOf(
                    BackupRecurringRule(
                        id = "r_ok_exp",
                        ledgerId = "l1",
                        kind = TransactionKind.EXPENSE,
                        amountCents = 500L,
                        categoryId = "c_exp",
                        accountId = "a1",
                        merchant = "有效支出周期",
                        frequency = RecurrenceFrequency.MONTHLY,
                        interval = 1,
                        anchorDay = 1,
                        nextDueDateIso = "2027-01-01",
                    ),
                    BackupRecurringRule(
                        id = "r_ok_inc",
                        ledgerId = "l1",
                        kind = TransactionKind.INCOME,
                        amountCents = 80_000L,
                        categoryId = "c_inc",
                        accountId = "a3",
                        merchant = "归档户收入周期",
                        frequency = RecurrenceFrequency.MONTHLY,
                        interval = 1,
                        anchorDay = 10,
                        nextDueDateIso = "2027-01-10",
                        enabled = false,
                    ),
                    BackupRecurringRule(
                        id = "r_ok_tr",
                        ledgerId = "l1",
                        kind = TransactionKind.TRANSFER,
                        amountCents = 20_000L,
                        categoryId = null,
                        accountId = "a1",
                        toAccountId = "a2",
                        merchant = "有效转账周期",
                        frequency = RecurrenceFrequency.MONTHLY,
                        interval = 1,
                        anchorDay = 15,
                        nextDueDateIso = "2027-01-15",
                    ),
                ),
            )
            val dstDb = FakeDomainDatabase().apply { nextId = 4_000L }
            val dst = dstDb.useCases(clock)
            val summary = dst.backup.restoreSnapshot(validSnap)
            summary.recurringRuleCount shouldBe 3
            val dstA1 = requireNotNull(dstDb.accountRepo.getByUid("a1"))
            val dstA2 = requireNotNull(dstDb.accountRepo.getByUid("a2"))
            val dstA3 = requireNotNull(dstDb.accountRepo.getByUid("a3"))
            val restoredRules = dstDb.recurringRepo.getAll().associateBy { it.uid }
            restoredRules.size shouldBe 3
            requireNotNull(restoredRules["r_ok_exp"]).accountId shouldBe dstA1.id
            requireNotNull(restoredRules["r_ok_inc"]).accountId shouldBe dstA3.id
            val restoredTr = requireNotNull(restoredRules["r_ok_tr"])
            restoredTr.accountId shouldBe dstA1.id
            restoredTr.toAccountId shouldBe dstA2.id

            // Export -> restore round-trip preserves all 3 rules with valid accounts.
            val reExportedJson = dst.backup.exportJson("1.3.0")
            val dstDb2 = FakeDomainDatabase().apply { nextId = 8_000L }
            dstDb2.useCases(clock).backup.restoreFromJson(reExportedJson).recurringRuleCount shouldBe 3
        }
}
