/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.TransactionTemplate
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.nio.charset.Charset
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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
                CsvExportRow(UUID.nameUUIDFromBytes("e-$ts-$expAmt".toByteArray()).toString(), ts, TransactionKind.EXPENSE, expAmt, "餐饮美食", "微信零钱", "", merchant, "备注A", listOf("餐饮"), false, Source.MANUAL, "csv:test", null, ts, true),
                CsvExportRow(UUID.nameUUIDFromBytes("i-$ts-$incAmt".toByteArray()).toString(), ts + 1_000L, TransactionKind.INCOME, incAmt, "工资", "微信零钱", "", "发薪", "", emptyList(), false, Source.MANUAL, "csv:test", null, ts + 1_000L, true),
                CsvExportRow(UUID.nameUUIDFromBytes("t-$ts-$trAmt".toByteArray()).toString(), ts + 2_000L, TransactionKind.TRANSFER, trAmt, "转账", "微信零钱", "信用花销", "还款", "", emptyList(), false, Source.MANUAL, "csv:test", null, ts + 2_000L, true),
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
    fun `BUG-DOM-08 ImportBillsUseCase handles Legacy Yipu, WeChat, Alipay (GB18030), Qianji V10 CSVs and undoBatch`() = runBugProperty(
        bugId = "BUG-DOM-08",
        testName = "import_all_five_csv_formats_and_undo",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticNumericTxId(),
            Arb.element(19, 20, 21),
        ) { ts, amt1, amt2, merchant, txId, yipuColCount ->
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

            // 1. Legacy 逸谱记账 19/20/21-col CSV (reversed column order to prove column-order independence)
            val yipuUid = UUID.nameUUIDFromBytes("yipu-$ts-$amt1".toByteArray()).toString()
            val yipuCols = buildList {
                add("时间" to tsText); add("分类" to "餐饮"); add("类型" to "支出"); add("金额" to Money.format(amt1))
                add("币种" to "CNY"); add("商户" to merchant); add("备注" to "旧导出"); add("账单UID" to yipuUid)
                add("交易订单号" to ""); add("识别来源" to "手动记账"); add("来源应用" to ""); add("录入时间" to tsText)
                add("时间来源" to "交易时间"); add("原付款金额" to ""); add("已退款金额" to ""); add("退款渠道" to "")
                add("退款模式" to ""); add("退款单号" to ""); add("账单状态" to "已入账")
                if (yipuColCount >= 20) add("标签" to "[]")
                if (yipuColCount >= 21) add("需要报销" to "否")
            }.reversed()
            val yipuCsv = CsvCodecSupport.UTF8_BOM +
                CsvCodecSupport.formatCsvRow(yipuCols.map { it.first }) + "\r\n" +
                CsvCodecSupport.formatCsvRow(yipuCols.map { it.second }) + "\r\n"
            runAndUndo(yipuCsv.toByteArray(Charsets.UTF_8), "yipu.csv", ImportBatchFormat.YIPU_CSV, 1)

            // 2. WeChat Official CSV with preamble lines
            val wechatCsv = buildString {
                append("微信支付账单明细\r\n")
                append("----------------------微信支付账单明细列表--------------------\r\n")
                append("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\r\n")
                append("$tsText,商户消费,$merchant,午餐,支出,¥${Money.format(amt1)},微信零钱,支付成功,$txId,M1,/\r\n")
            }
            runAndUndo(wechatCsv.toByteArray(Charsets.UTF_8), "wechat.csv", ImportBatchFormat.WECHAT_CSV, 1)

            // 3. Alipay Official CSV encoded in GB18030 with preamble + expense + linked partial refund
            val refundAmt = (amt2 / 2L).coerceAtLeast(1L).coerceAtMost(amt2)
            val alipayCsv = buildString {
                append("支付宝交易记录明细查询\r\n")
                append("--------------------------------------------------------------------\r\n")
                append("交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                append("$tsText,餐饮美食,$merchant,晚餐,支出,${Money.format(amt2)},支付宝,交易成功,${txId}A,\r\n")
                append("$tsText2,退款,$merchant,部分退款,不计收支,${Money.format(refundAmt)},支付宝,退款成功,${txId}A_R1,\r\n")
            }
            runAndUndo(alipayCsv.toByteArray(gb18030), "alipay.csv", ImportBatchFormat.ALIPAY_CSV, 2)

            // 4. Qianji V10 CSV with transfer & shuffled order
            val qianjiHeader = listOf("时间", "分类", "二级分类", "类型", "金额", "账户1", "账户2", "备注", "账单标记", "手续费", "优惠券", "标签", "账单图片")
            val qianjiRow = listOf(tsText, "餐饮", "午饭", "支出", Money.format(amt1), "微信零钱", "", "商户：$merchant", "", "", "", "餐饮", "")
            val qianjiCsv = CsvCodecSupport.formatCsvRow(qianjiHeader.reversed()) + "\r\n" +
                CsvCodecSupport.formatCsvRow(qianjiRow.reversed()) + "\r\n"
            runAndUndo(qianjiCsv.toByteArray(Charsets.UTF_8), "qianji.csv", ImportBatchFormat.QIANJI_CSV, 1)
        }
    }

    @Test
    fun `BUG-DOM-08 ImportBillsUseCase imports legacy simple-ledger v8 JSON and undoBatch restores balances`() = runBugProperty(
        bugId = "BUG-DOM-08",
        testName = "import_legacy_yipu_json_and_undo",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
        ) { ts, amt, merchant ->
            val accUid = UUID.nameUUIDFromBytes("acc-$ts".toByteArray()).toString()
            val recUid = UUID.nameUUIDFromBytes("rec-$ts-$amt".toByteArray()).toString()
            val effect = BookkeepingMath.computeAccountEffect(TransactionKind.EXPENSE, amt, AccountType.ASSET).fromAccountDeltaCents
            val legacyJson = buildJsonObject {
                put("format", "simple-ledger")
                put("version", 8)
                put("accounts", buildJsonArray {
                    add(buildJsonObject {
                        put("uid", accUid)
                        put("name", "微信零钱")
                        put("description", "旧版钱包")
                        put("amountCents", 100_000L)
                        put("kind", "wechat")
                        put("type", "ASSET")
                        put("includedInAssets", true)
                    })
                })
                put("customCategories", buildJsonObject {
                    put("expense", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("餐饮美食")) })
                    put("income", buildJsonArray {})
                })
                put("defaultAccountUid", accUid)
                put("channelDefaultAccounts", buildJsonObject { put("wechat", accUid) })
                put("transfers", buildJsonArray {})
                put("records", buildJsonArray {
                    add(buildJsonObject {
                        put("uid", recUid)
                        put("source", "MANUAL")
                        put("origin", "manual")
                        put("text", "")
                        put("receivedAt", ts)
                        put("amount", amt)
                        put("direction", "EXPENSE")
                        put("merchant", merchant)
                        put("category", "餐饮美食")
                        put("occurredAt", ts)
                        put("reliable", true)
                        put("reason", "")
                        put("timeExplicit", true)
                        put("state", "POSTED")
                        put("note", "旧版JSON")
                        put("tags", buildJsonArray {})
                        put("requiresReimbursement", false)
                        put("accountUid", accUid)
                        put("accountEffect", effect)
                    })
                })
            }.toString()

            val clock = TestClockPort(ts, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val wx = db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 500_000L)

            val preview = fixture.importer.preview(legacyJson.toByteArray(Charsets.UTF_8), "yipu-backup.json")
            preview.format shouldBe ImportBatchFormat.YIPU_BACKUP_JSON
            preview.rows.size shouldBe 1
            val committed = fixture.importer.commit(preview, basics.ledgerId)
            committed.batch.importedCount shouldBe 1
            db.accountRepo.getById(wx.id)!!.balanceCents shouldBe (500_000L - amt)

            val undone = fixture.importer.undoBatch(committed.batch.id)
            undone.found.shouldBeTrue()
            undone.deletedTransactionCount shouldBe 1
            db.accountRepo.getById(wx.id)!!.balanceCents shouldBe 500_000L
        }
    }

    @Test
    fun `BUG-DOM-09 BackupRestoreUseCase config-first round-trip preserves all 9 tables, FK links, and balances`() = runBugProperty(
        bugId = "BUG-DOM-09",
        testName = "backup_restore_config_first_9_tables_round_trip",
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
            // 5. Templates
            srcDb.templateRepo.upsert(TransactionTemplate(uid = "tpl_1", name = "午饭", ledgerId = l1, type = TransactionKind.EXPENSE, amountCents = 2_500L, categoryId = cFood, accountId = aWx.id, merchant = merchant))
            // 6. Budgets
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
            val exportedJson = src.backup.exportJson(appVersion = "1.0.0", platformSwitches = mapOf("wechat" to true))

            // Restore into a brand-new DB whose numeric IDs start at a different offset (1000) to prove UID remapping.
            val dstDb = FakeDomainDatabase().apply { nextId = 1_000L }
            dstDb.recordWriteLog = true
            val dst = dstDb.useCases(clock)
            val summary = dst.backup.restoreFromJson(exportedJson)

            summary.isLegacyYipu.shouldBeFalse()
            summary.ledgerCount shouldBe 2
            summary.accountCount shouldBe 2
            summary.categoryCount shouldBe 2
            summary.channelDefaultCount shouldBe 3
            summary.templateCount shouldBe 1
            summary.budgetCount shouldBe 1
            summary.recurringRuleCount shouldBe 1
            summary.transactionCount shouldBe 3
            summary.identityCount shouldBe 1

            // Verify config-first write ordering: every config table insert precedes transactions & identities!
            val firstTxIdx = dstDb.writeLog.indexOf("transactions")
            val firstIdIdx = dstDb.writeLog.indexOf("identities")
            firstTxIdx shouldBeLessThan firstIdIdx
            for (cfgTable in listOf("ledgers", "accounts", "categories", "channel_defaults", "templates", "budgets", "recurring_rules")) {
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
                """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":1000,"unknownField":true}""",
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
}
