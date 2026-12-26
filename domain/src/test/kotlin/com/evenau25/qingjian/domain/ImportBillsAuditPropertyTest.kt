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
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BackupAccount
import com.evenau25.qingjian.core.bookkeeping.BackupLedger
import com.evenau25.qingjian.core.bookkeeping.BackupTransaction
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.ImportPreview
import com.evenau25.qingjian.domain.model.ImportPreviewRow
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * Audit regression property tests for `BUG-002a` / `BUG-002b` / `BUG-002c` in [ImportBillsUseCase].
 */
class ImportBillsAuditPropertyTest {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    @Test
    fun `BUG-002a WeChat and Alipay CSV transfers keep preview count equal to commit count and never create orphan accounts`() = runBugProperty(
        bugId = "BUG-002a",
        testName = "csv_transfers_preview_commit_parity_and_no_orphan_accounts",
        iterations = 30,
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticNumericTxId(),
        ) { ts, amount, txId ->
            val ts1 = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
            val ts2 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
            val ts3 = Instant.ofEpochMilli(ts + 120_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
            val clock = TestClockPort(ts, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val wx = db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 500_000L)
            val bank = db.seedAccount("u_bank", "示例储蓄卡(1001)", AccountType.ASSET, 800_000L)
            val ali = db.seedAccount("u_ali", "支付宝", AccountType.ASSET, 600_000L)
            val yeb = db.seedAccount("u_yeb", "余额宝", AccountType.ASSET, 200_000L)

            val wxCsv = buildString {
                append("微信支付账单明细\r\n----\r\n")
                append("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\r\n")
                append("$ts1,零钱充值,/,/,/,¥${Money.format(amount)},示例储蓄卡(1001),充值成功,${txId}W1,M1,/\r\n")
                append("$ts2,零钱提现,示例储蓄卡(1001),/,/,¥${Money.format(amount)},零钱,提现已到账,${txId}W2,M2,/\r\n")
                // Ambiguous transfer missing counterparty must be reported in preview errors, never leak into preview rows
                append("$ts3,零钱提现,/,/,/,¥${Money.format(amount)},零钱,提现已到账,${txId}W3,M3,/\r\n")
            }
            val wxPreview = fixture.importer.preview(wxCsv.toByteArray(Charsets.UTF_8), "wechat-transfer.csv")
            wxPreview.format shouldBe ImportBatchFormat.WECHAT_CSV
            wxPreview.newRowCount shouldBe 2
            wxPreview.errorCount shouldBe 1
            val wxCommit = fixture.importer.commit(wxPreview, basics.ledgerId)
            wxCommit.batch.importedCount shouldBe wxPreview.newRowCount
            wxCommit.batch.skippedCount shouldBe 0
            wxCommit.createdAccountCount shouldBe 0
            // Recharge +amt then withdraw -amt nets to 0 on both accounts
            db.accountRepo.getById(wx.id)!!.balanceCents shouldBe 500_000L
            db.accountRepo.getById(bank.id)!!.balanceCents shouldBe 800_000L

            val aliCsv = buildString {
                append("支付宝交易记录明细查询\r\n----\r\n")
                append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                append("$ts1,投资理财,天弘基金,,余额宝-单次转入,不计收支,${Money.format(amount)},账户余额,交易成功,${txId}A1,\r\n")
                // Ambiguous transfer missing target card
                append("$ts2,投资理财,天弘基金,,余额宝-转出到银行卡,不计收支,${Money.format(amount)},,交易成功,${txId}A2,\r\n")
            }
            val aliPreview = fixture.importer.preview(aliCsv.toByteArray(Charsets.UTF_8), "alipay-transfer.csv")
            aliPreview.format shouldBe ImportBatchFormat.ALIPAY_CSV
            aliPreview.newRowCount shouldBe 1
            aliPreview.errorCount shouldBe 1
            val aliCommit = fixture.importer.commit(aliPreview, basics.ledgerId)
            aliCommit.batch.importedCount shouldBe aliPreview.newRowCount
            aliCommit.batch.skippedCount shouldBe 0
            aliCommit.createdAccountCount shouldBe 0
            db.accountRepo.getById(ali.id)!!.balanceCents shouldBe (600_000L - amount)
            db.accountRepo.getById(yeb.id)!!.balanceCents shouldBe (200_000L + amount)

            // Explicitly malformed preview TRANSFER rows (blank target or same-account) must NEVER create orphan accounts
            val accountsBefore = db.accountRepo.getAll(includeArchived = true).map { it.name }.toSet()
            val malformedPreview = ImportPreview(
                format = ImportBatchFormat.QINGJIAN_CSV,
                fileName = "malformed-transfer.csv",
                fileSha256 = "sha256-malformed",
                totalRows = 2,
                rows = listOf(
                    ImportPreviewRow(
                        uid = UUID.nameUUIDFromBytes("orphan-blank-$ts".toByteArray()).toString(),
                        occurredAtMs = ts,
                        kind = TransactionKind.TRANSFER,
                        amountCents = amount,
                        categoryName = "转账",
                        accountName = "绝不应创建的孤儿账户A",
                        toAccountName = "",
                    ),
                    ImportPreviewRow(
                        uid = UUID.nameUUIDFromBytes("orphan-same-$ts".toByteArray()).toString(),
                        occurredAtMs = ts + 1_000L,
                        kind = TransactionKind.TRANSFER,
                        amountCents = amount,
                        categoryName = "转账",
                        accountName = "绝不应创建的孤儿账户B",
                        toAccountName = " 绝不应创建的孤儿账户b ",
                    ),
                ),
                duplicateCount = 0,
                errorMessages = emptyList(),
            )
            val malformedCommit = fixture.importer.commit(malformedPreview, basics.ledgerId)
            malformedCommit.batch.importedCount shouldBe 0
            malformedCommit.batch.skippedCount shouldBe 2
            malformedCommit.createdAccountCount shouldBe 0
            db.accountRepo.getAll(includeArchived = true).map { it.name }.toSet() shouldBe accountsBefore
            (db.accountRepo.getByNormalizedName("绝不应创建的孤儿账户a") == null).shouldBeTrue()
            (db.accountRepo.getByNormalizedName("绝不应创建的孤儿账户b") == null).shouldBeTrue()
        }
    }

    @Test
    fun `BUG-002b JSON import links refunds via refundOfUid without externalTxId and merges backup transactionIdentities identically in preview and commit`() = runBugProperty(
        bugId = "BUG-002b",
        testName = "json_import_refund_by_uid_and_identity_dedup_parity",
        iterations = 30,
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticNumericTxId(),
        ) { ts, amount, merchant, extId ->
            val refundAmt = (amount / 2L).coerceAtLeast(1L).coerceAtMost(amount)
            val clock = TestClockPort(ts, shanghai)

            // 1. Source DB exports a backup containing:
            //    - Expense A (no externalTxId, only uid) + linked Refund A (no externalTxId, only refundOfUid)
            //    - Expense B (manual source/origin, but carries scoped identity ("wechat", extId))
            val srcDb = FakeDomainDatabase()
            val src = srcDb.useCases(clock)
            val srcBasics = srcDb.seedBasicLedgerAndCategories()
            val srcAcc = srcDb.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 500_000L)

            val expA = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("src-exp-a-$ts-$amount".toByteArray()).toString(),
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = amount,
                    categoryId = srcBasics.foodCategoryId,
                    accountId = srcAcc.id,
                    merchant = merchant,
                    occurredAtMs = ts,
                    externalTxId = null,
                ),
            )
            val refA = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("src-ref-a-$ts-$refundAmt".toByteArray()).toString(),
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = refundAmt,
                    accountId = srcAcc.id,
                    refundOfId = expA.id,
                    occurredAtMs = ts + 10_000L,
                    externalTxId = null,
                ),
            )
            val expB = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("src-exp-b-$ts-$amount".toByteArray()).toString(),
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = amount,
                    categoryId = srcBasics.foodCategoryId,
                    accountId = srcAcc.id,
                    merchant = "$merchant-B",
                    occurredAtMs = ts + 20_000L,
                    source = TransactionSource.MANUAL,
                    origin = "manual:test",
                    externalTxId = null,
                    identities = listOf(TransactionIdentity("wechat", extId)),
                ),
            )
            val backupBytes = src.backup.exportJson(appVersion = "1.1.0").toByteArray(Charsets.UTF_8)

            // 2. Destination DB already has a different-UID tx holding ("wechat", extId)
            val dstDb = FakeDomainDatabase()
            val dst = dstDb.useCases(clock)
            val dstBasics = dstDb.seedBasicLedgerAndCategories()
            val dstAcc = dstDb.seedAccount("d_wx", "微信零钱", AccountType.ASSET, 500_000L)
            dst.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("dst-existing-$ts-$extId".toByteArray()).toString(),
                    ledgerId = dstBasics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = amount,
                    categoryId = dstBasics.foodCategoryId,
                    accountId = dstAcc.id,
                    merchant = "已存在账单",
                    occurredAtMs = ts + 20_000L,
                    identities = listOf(TransactionIdentity("wechat", extId)),
                ),
            )

            // Preview must detect expB as duplicate via snapshot.transactionIdentities, leaving expA + refA as new
            val preview = dst.importer.preview(backupBytes, "backup.json")
            preview.format shouldBe ImportBatchFormat.QINGJIAN_BACKUP_JSON
            preview.duplicateCount shouldBe 1
            preview.newRowCount shouldBe 2
            preview.rows.single { it.uid == expB.uid }.isDuplicate shouldBe true
            preview.rows.single { it.uid == refA.uid }.refundOfUid shouldBe expA.uid

            // Commit MUST match preview 1:1 (expB skipped as duplicate, expA + refA imported & linked by refundOfUid!)
            val commit = dst.importer.commit(preview, dstBasics.ledgerId, skipDuplicates = true)
            commit.batch.duplicateCount shouldBe preview.duplicateCount
            commit.batch.importedCount shouldBe preview.newRowCount
            commit.batch.skippedCount shouldBe 0
            commit.linkedRefundCount shouldBe 1

            val importedExpA = dstDb.txRepo.getByUid(expA.uid)!!
            val importedRefA = dstDb.txRepo.getByUid(refA.uid)!!
            importedRefA.refundOfId shouldBe importedExpA.id
            dstDb.txRepo.getByUid(expB.uid) shouldBe null

            // 3. Also verify importing into a clean DB persists snapshot.transactionIdentities so a second
            //    different-UID import with the same identity is detected as duplicate!
            val cleanDb = FakeDomainDatabase()
            val clean = cleanDb.useCases(clock)
            val cleanBasics = cleanDb.seedBasicLedgerAndCategories()
            cleanDb.seedAccount("c_wx", "微信零钱", AccountType.ASSET, 500_000L)
            val cleanPreview = clean.importer.preview(backupBytes, "backup.json")
            cleanPreview.newRowCount shouldBe 3
            val cleanCommit = clean.importer.commit(cleanPreview, cleanBasics.ledgerId)
            cleanCommit.batch.importedCount shouldBe 3
            val importedExpB = cleanDb.txRepo.getByUid(expB.uid)!!
            cleanDb.identityRepo.getByTransactionId(importedExpB.id) shouldBe listOf(TransactionIdentity("wechat", extId))
        }
    }

    @Test
    fun `BUG-002c undoBatch safely rejects when external linked refunds exist and succeeds cleanly once removed`() = runBugProperty(
        bugId = "BUG-002c",
        testName = "undo_batch_protects_external_linked_refunds",
        iterations = 30,
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticNumericTxId(),
        ) { ts, rawAmt, merchant, txId ->
            val expenseAmt = rawAmt.coerceAtLeast(3L)
            val batchRefundAmt = 1L
            val externalRefundAmt = 1L
            val ts1 = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
            val ts2 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)

            val clock = TestClockPort(ts, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val ali = db.seedAccount("u_ali", "支付宝", AccountType.ASSET, 500_000L)
            val preImportBalance = ali.balanceCents

            // Import a batch with an Alipay expense + same-batch partial refund
            val alipayCsv = buildString {
                append("支付宝交易记录明细查询\r\n----\r\n")
                append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                append("$ts1,餐饮美食,$merchant,,主消费,支出,${Money.format(expenseAmt)},支付宝,交易成功,${txId}P,\r\n")
                append("$ts2,退款,$merchant,,批次内退款,不计收支,${Money.format(batchRefundAmt)},支付宝,退款成功,${txId}P_R1,\r\n")
            }
            val preview = fixture.importer.preview(alipayCsv.toByteArray(Charsets.UTF_8), "alipay-refund.csv")
            val committed = fixture.importer.commit(preview, basics.ledgerId)
            committed.batch.importedCount shouldBe 2
            val importedExpense = db.txRepo.getByImportBatch(committed.batch.id)
                .single { it.type == TransactionKind.EXPENSE }

            // User later records an external manual refund (importBatchId == null) linked to the imported expense
            val externalRefund = fixture.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("manual-ext-ref-$ts-$txId".toByteArray()).toString(),
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = externalRefundAmt,
                    accountId = ali.id,
                    refundOfId = importedExpense.id,
                    occurredAtMs = ts + 120_000L,
                    source = TransactionSource.MANUAL,
                    origin = "manual:test",
                ),
            )
            val snapshotBeforeBlockedUndo = db.snapshot()

            // Undoing the batch MUST be blocked cleanly without deleting externalRefund or batch rows
            val ex = shouldThrow<DomainValidationException> {
                fixture.importer.undoBatch(committed.batch.id)
            }
            ex.message.orEmpty().contains("非本批次关联退款").shouldBeTrue()
            db.snapshot() shouldBe snapshotBeforeBlockedUndo
            (db.txRepo.getById(externalRefund.id) != null).shouldBeTrue()
            (db.importBatchRepo.getById(committed.batch.id) != null).shouldBeTrue()

            // Once the user deletes the external refund first, undoBatch deletes the batch expense + same-batch refund
            fixture.commit.delete(externalRefund.id) shouldBe true
            val undone = fixture.importer.undoBatch(committed.batch.id)
            undone.found.shouldBeTrue()
            undone.deletedTransactionCount shouldBe 2
            db.txRepo.getAll().isEmpty().shouldBeTrue()
            db.accountRepo.getById(ali.id)!!.balanceCents shouldBe preImportBalance
            db.importBatchRepo.getById(committed.batch.id) shouldBe null
        }
    }

    @Test
    fun `REG-05 cross-ledger refund import skips unmatched refund cleanly without rolling back target ledger batch`() = runBugProperty(
        bugId = "REG-05",
        testName = "import_cross_ledger_refund_skips_without_rollback",
        iterations = 30,
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticNumericTxId(),
        ) { ts, rawOrigAmt, otherAmt, merchant, txId ->
            val origAmt = rawOrigAmt.coerceAtLeast(2L)
            val refundAmt = (origAmt / 2L).coerceAtLeast(1L).coerceAtMost(origAmt)
            val ts1 = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
            val ts2 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)

            val clock = TestClockPort(ts, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val ledgerA = basics.ledgerId
            val ledgerB = db.ledgerRepo.upsert(Ledger(uid = "ledger_b", name = "旅行账本", isDefault = false, sortOrder = 1))
            val ali = db.seedAccount("u_ali", "支付宝", AccountType.ASSET, 1_000_000L)

            // Ledger A owns the original expense E
            val origUid = UUID.nameUUIDFromBytes("reg05-orig-$ts-$txId".toByteArray()).toString()
            val origExpense = fixture.commit.add(
                TransactionDraft(
                    uid = origUid,
                    ledgerId = ledgerA,
                    type = TransactionKind.EXPENSE,
                    amountCents = origAmt,
                    categoryId = basics.foodCategoryId,
                    accountId = ali.id,
                    merchant = merchant,
                    occurredAtMs = ts,
                    externalTxId = "${txId}A",
                    identities = listOf(TransactionIdentity("alipay", "${txId}A")),
                ),
            )
            val balanceAfterOrig = db.accountRepo.getById(ali.id)!!.balanceCents

            // 1. Switch to Ledger B and import an Alipay CSV containing a valid expense E2 + E's refund R_csv.
            //    R_csv must be skipped (no BUG-003 rollback, no orphan account), while E2 commits cleanly into Ledger B.
            val alipayCsv = buildString {
                append("支付宝交易记录明细查询\r\n----\r\n")
                append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                append("$ts1,餐饮美食,$merchant,,账本B新消费,支出,${Money.format(otherAmt)},支付宝,交易成功,${txId}B,\r\n")
                append("$ts2,退款,$merchant,,跨账本退款,不计收支,${Money.format(refundAmt)},绝不应创建的跨账本退款账户,退款成功,${txId}A_R1,\r\n")
            }
            val csvPreview = fixture.importer.preview(alipayCsv.toByteArray(Charsets.UTF_8), "cross-ledger-alipay.csv")
            csvPreview.newRowCount shouldBe 2
            csvPreview.errorCount shouldBe 0

            val csvCommit = fixture.importer.commit(csvPreview, ledgerB, skipDuplicates = true)
            csvCommit.batch.importedCount shouldBe 1
            csvCommit.batch.skippedCount shouldBe 1
            csvCommit.batch.duplicateCount shouldBe 0
            csvCommit.linkedRefundCount shouldBe 0
            csvCommit.createdAccountCount shouldBe 0
            (db.accountRepo.getByNormalizedName("绝不应创建的跨账本退款账户") == null).shouldBeTrue()
            db.txRepo.getLinkedRefunds(origExpense.id).isEmpty().shouldBeTrue()
            val csvImportedTx = db.txRepo.getById(csvCommit.importedTransactionIds.single())!!
            csvImportedTx.ledgerId shouldBe ledgerB
            csvImportedTx.amountCents shouldBe otherAmt
            db.accountRepo.getById(ali.id)!!.balanceCents shouldBe (balanceAfterOrig - otherAmt)

            // 2. Also verify JSON backup containing duplicate E (from Ledger A) + linked refund R_json (refundOfUid = origUid)
            //    + valid new expense E3, imported into Ledger B with skipDuplicates = true.
            val srcDb = FakeDomainDatabase()
            val src = srcDb.useCases(clock)
            val srcBasics = srcDb.seedBasicLedgerAndCategories()
            val srcAli = srcDb.seedAccount("src_ali", "支付宝", AccountType.ASSET, 1_000_000L)
            val srcOrig = src.commit.add(
                TransactionDraft(
                    uid = origUid,
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = origAmt,
                    categoryId = srcBasics.foodCategoryId,
                    accountId = srcAli.id,
                    merchant = merchant,
                    occurredAtMs = ts,
                    externalTxId = "${txId}A",
                    identities = listOf(TransactionIdentity("alipay", "${txId}A")),
                ),
            )
            val srcRefund = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("reg05-json-ref-$ts-$txId".toByteArray()).toString(),
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = refundAmt,
                    accountId = srcAli.id,
                    refundOfId = srcOrig.id,
                    occurredAtMs = ts + 120_000L,
                    externalTxId = null,
                ),
            )
            val srcNewExp = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("reg05-json-new-$ts-$txId".toByteArray()).toString(),
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = otherAmt,
                    categoryId = srcBasics.foodCategoryId,
                    accountId = srcAli.id,
                    merchant = "$merchant-B",
                    occurredAtMs = ts + 180_000L,
                ),
            )
            val jsonBytes = src.backup.exportJson(appVersion = "1.1.0").toByteArray(Charsets.UTF_8)
            val jsonPreview = fixture.importer.preview(jsonBytes, "cross-ledger-backup.json")
            jsonPreview.duplicateCount shouldBe 1
            jsonPreview.newRowCount shouldBe 2

            val jsonCommit = fixture.importer.commit(jsonPreview, ledgerB, skipDuplicates = true)
            jsonCommit.batch.duplicateCount shouldBe 1
            jsonCommit.batch.importedCount shouldBe 1
            jsonCommit.batch.skippedCount shouldBe 1
            jsonCommit.linkedRefundCount shouldBe 0
            db.txRepo.getByUid(srcNewExp.uid)!!.ledgerId shouldBe ledgerB
            db.txRepo.getByUid(srcRefund.uid) shouldBe null
            db.txRepo.getLinkedRefunds(origExpense.id).isEmpty().shouldBeTrue()

            // Exact balance conservation across all accounts
            val allTxs = db.txRepo.getAll()
            for (acc in db.accountRepo.getAll(includeArchived = true)) {
                val effSum = allTxs.sumOf { tx ->
                    (if (tx.accountId == acc.id) tx.accountEffectCents else 0L) +
                        (if (tx.toAccountId == acc.id) tx.toAccountEffectCents else 0L)
                }
                (acc.initialBalanceCents + effSum) shouldBe acc.balanceCents
            }
        }
    }

    @Test
    fun `REG-05 same-ledger REVIEW parent expense inherits REVIEW state for imported refund with conserved balance`() = runBugProperty(
        bugId = "REG-05",
        testName = "import_refund_inherits_same_ledger_review_state",
        iterations = 30,
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticNumericTxId(),
        ) { ts, rawOrigAmt, merchant, txId ->
            val origAmt = rawOrigAmt.coerceAtLeast(2L)
            val refundAmt = (origAmt / 2L).coerceAtLeast(1L).coerceAtMost(origAmt)
            val ts1 = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
            val ts2 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)

            val clock = TestClockPort(ts, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val ali = db.seedAccount("u_ali", "支付宝", AccountType.ASSET, 500_000L)
            val card = db.seedAccount("u_card", "信用花销", AccountType.LIABILITY, 100_000L)

            // 1. Same-ledger REVIEW parent on ASSET account + Alipay CSV importing duplicate E and linked refund R
            val reviewCsvParent = fixture.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("reg05-rev-csv-$ts-$txId".toByteArray()).toString(),
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = origAmt,
                    categoryId = basics.foodCategoryId,
                    accountId = ali.id,
                    merchant = merchant,
                    occurredAtMs = ts,
                    externalTxId = "${txId}R",
                    reviewState = TransactionReviewState.REVIEW,
                    identities = listOf(TransactionIdentity("alipay", "${txId}R")),
                ),
            )
            reviewCsvParent.accountEffectCents shouldBe 0L
            db.accountRepo.getById(ali.id)!!.balanceCents shouldBe 500_000L

            val alipayCsv = buildString {
                append("支付宝交易记录明细查询\r\n----\r\n")
                append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                append("$ts1,餐饮美食,$merchant,,待核对消费,支出,${Money.format(origAmt)},支付宝,交易成功,${txId}R,\r\n")
                append("$ts2,退款,$merchant,,关联退款,不计收支,${Money.format(refundAmt)},支付宝,退款成功,${txId}R_R1,\r\n")
            }
            val csvPreview = fixture.importer.preview(alipayCsv.toByteArray(Charsets.UTF_8), "review-parent-alipay.csv")
            csvPreview.duplicateCount shouldBe 1
            csvPreview.newRowCount shouldBe 1

            val csvCommit = fixture.importer.commit(csvPreview, basics.ledgerId, skipDuplicates = true)
            csvCommit.batch.importedCount shouldBe csvPreview.newRowCount
            csvCommit.batch.duplicateCount shouldBe csvPreview.duplicateCount
            csvCommit.batch.skippedCount shouldBe 0
            csvCommit.linkedRefundCount shouldBe 1

            val importedCsvRefund = db.txRepo.getById(csvCommit.importedTransactionIds.single())!!
            importedCsvRefund.type shouldBe TransactionKind.REFUND
            importedCsvRefund.ledgerId shouldBe basics.ledgerId
            importedCsvRefund.refundOfId shouldBe reviewCsvParent.id
            importedCsvRefund.reviewState shouldBe TransactionReviewState.REVIEW
            importedCsvRefund.accountEffectCents shouldBe 0L
            db.accountRepo.getById(ali.id)!!.balanceCents shouldBe 500_000L

            // Undoing the CSV batch removes the REVIEW refund without drifting balance
            val csvUndo = fixture.importer.undoBatch(csvCommit.batch.id)
            csvUndo.found.shouldBeTrue()
            csvUndo.deletedTransactionCount shouldBe 1
            db.txRepo.getById(reviewCsvParent.id)!!.reviewState shouldBe TransactionReviewState.REVIEW
            db.txRepo.getLinkedRefunds(reviewCsvParent.id).isEmpty().shouldBeTrue()
            db.accountRepo.getById(ali.id)!!.balanceCents shouldBe 500_000L

            // 2. Same-ledger REVIEW parent on LIABILITY account (no externalTxId) + JSON backup importing refund via refundOfUid
            val reviewJsonParentUid = UUID.nameUUIDFromBytes("reg05-rev-json-$ts-$txId".toByteArray()).toString()
            val reviewJsonParent = fixture.commit.add(
                TransactionDraft(
                    uid = reviewJsonParentUid,
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = origAmt,
                    categoryId = basics.foodCategoryId,
                    accountId = card.id,
                    merchant = "$merchant-card",
                    occurredAtMs = ts + 10_000L,
                    externalTxId = null,
                    reviewState = TransactionReviewState.REVIEW,
                ),
            )
            reviewJsonParent.accountEffectCents shouldBe 0L
            db.accountRepo.getById(card.id)!!.balanceCents shouldBe 100_000L

            val srcDb = FakeDomainDatabase()
            val src = srcDb.useCases(clock)
            val srcBasics = srcDb.seedBasicLedgerAndCategories()
            val srcCard = srcDb.seedAccount("src_card", "信用花销", AccountType.LIABILITY, 100_000L)
            val srcParent = src.commit.add(
                TransactionDraft(
                    uid = reviewJsonParentUid,
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = origAmt,
                    categoryId = srcBasics.foodCategoryId,
                    accountId = srcCard.id,
                    merchant = "$merchant-card",
                    occurredAtMs = ts + 10_000L,
                    externalTxId = null,
                    reviewState = TransactionReviewState.REVIEW,
                ),
            )
            val srcRefund = src.commit.add(
                TransactionDraft(
                    uid = UUID.nameUUIDFromBytes("reg05-rev-json-ref-$ts-$txId".toByteArray()).toString(),
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = refundAmt,
                    accountId = srcCard.id,
                    refundOfId = srcParent.id,
                    occurredAtMs = ts + 70_000L,
                    externalTxId = null,
                    reviewState = TransactionReviewState.REVIEW,
                ),
            )
            val jsonBytes = src.backup.exportJson(appVersion = "1.1.0").toByteArray(Charsets.UTF_8)
            val jsonPreview = fixture.importer.preview(jsonBytes, "review-parent-backup.json")
            jsonPreview.duplicateCount shouldBe 1
            jsonPreview.newRowCount shouldBe 1

            val jsonCommit = fixture.importer.commit(jsonPreview, basics.ledgerId, skipDuplicates = true)
            jsonCommit.batch.importedCount shouldBe jsonPreview.newRowCount
            jsonCommit.batch.duplicateCount shouldBe jsonPreview.duplicateCount
            jsonCommit.batch.skippedCount shouldBe 0
            jsonCommit.linkedRefundCount shouldBe 1

            val importedJsonRefund = db.txRepo.getByUid(srcRefund.uid)!!
            importedJsonRefund.ledgerId shouldBe basics.ledgerId
            importedJsonRefund.refundOfId shouldBe reviewJsonParent.id
            importedJsonRefund.reviewState shouldBe TransactionReviewState.REVIEW
            importedJsonRefund.accountEffectCents shouldBe 0L
            db.accountRepo.getById(card.id)!!.balanceCents shouldBe 100_000L

            // Exact balance conservation across all accounts
            val allTxs = db.txRepo.getAll()
            for (acc in db.accountRepo.getAll(includeArchived = true)) {
                val effSum = allTxs.sumOf { tx ->
                    (if (tx.accountId == acc.id) tx.accountEffectCents else 0L) +
                        (if (tx.toAccountId == acc.id) tx.toAccountEffectCents else 0L)
                }
                (acc.initialBalanceCents + effSum) shouldBe acc.balanceCents
            }
        }
    }

    @Test
    fun `REG-07 JSON fresh and incremental import preserves auto-captured expense and refund sharing externalTxId in DESC export order`() =
        runBugProperty(
            bugId = "REG-07",
            testName = "json_import_refund_shared_external_tx_id_desc_order",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawOrigAmt, merchant, extTxId ->
                val origAmt = rawOrigAmt.coerceAtLeast(2L)
                val refundAmt = (origAmt / 2L).coerceAtLeast(1L).coerceAtMost(origAmt)
                val clock = TestClockPort(ts, shanghai)

                // Source DB contains auto-captured expense E + linked refund R sharing the exact same externalTxId
                val srcDb = FakeDomainDatabase()
                val src = srcDb.useCases(clock)
                val srcBasics = srcDb.seedBasicLedgerAndCategories()
                val srcWx = srcDb.seedAccount("src_wx", "微信零钱", AccountType.ASSET, 500_000L)

                val expUid = UUID.nameUUIDFromBytes("reg07-json-exp-$ts-$extTxId".toByteArray()).toString()
                val refUid = UUID.nameUUIDFromBytes("reg07-json-ref-$ts-$extTxId".toByteArray()).toString()
                val srcExp = src.commit.add(
                    TransactionDraft(
                        uid = expUid,
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        categoryId = srcBasics.foodCategoryId,
                        accountId = srcWx.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        externalTxId = extTxId,
                        identities = listOf(TransactionIdentity("wechat", extTxId)),
                    ),
                )
                src.commit.add(
                    TransactionDraft(
                        uid = refUid,
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundAmt,
                        accountId = srcWx.id,
                        refundOfId = srcExp.id,
                        merchant = merchant,
                        occurredAtMs = ts + 60_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        externalTxId = extTxId,
                        externalRefundId = "REF_$extTxId",
                        identities = emptyList(),
                    ),
                )

                // Room TransactionDao.getAll() exports ORDER BY occurred_at_ms DESC, id DESC -> R precedes E!
                val rawSnapshot = src.backup.exportSnapshot(appVersion = "1.1.0")
                val descSnapshot = rawSnapshot.copy(
                    transactions = rawSnapshot.transactions.sortedByDescending { it.occurredAtMs },
                )
                descSnapshot.transactions.first().kind shouldBe TransactionKind.REFUND
                descSnapshot.transactions.last().kind shouldBe TransactionKind.EXPENSE
                val descJsonBytes = PlainBackupCodec.encode(descSnapshot).toByteArray(Charsets.UTF_8)

                // 1. Fresh JSON import into empty DB: preview must NOT mis-flag E as duplicate; commit preserves both E and R
                val freshDb = FakeDomainDatabase()
                val fresh = freshDb.useCases(clock)
                val freshBasics = freshDb.seedBasicLedgerAndCategories()
                val freshWx = freshDb.seedAccount("fresh_wx", "微信零钱", AccountType.ASSET, 500_000L)

                val freshPreview = fresh.importer.preview(descJsonBytes, "auto-capture-backup.json")
                freshPreview.format shouldBe ImportBatchFormat.QINGJIAN_BACKUP_JSON
                freshPreview.duplicateCount shouldBe 0
                freshPreview.newRowCount shouldBe 2
                freshPreview.rows.single { it.uid == expUid }.isDuplicate shouldBe false
                freshPreview.rows.single { it.uid == refUid }.isDuplicate shouldBe false
                freshPreview.rows.single { it.uid == refUid }.externalRefundId shouldBe "REF_$extTxId"

                val freshCommit = fresh.importer.commit(freshPreview, freshBasics.ledgerId, skipDuplicates = true)
                freshCommit.batch.importedCount shouldBe 2
                freshCommit.batch.duplicateCount shouldBe 0
                freshCommit.batch.skippedCount shouldBe 0
                freshCommit.linkedRefundCount shouldBe 1

                val importedExp = freshDb.txRepo.getByUid(expUid)!!
                val importedRef = freshDb.txRepo.getByUid(refUid)!!
                importedRef.refundOfId shouldBe importedExp.id
                importedRef.externalRefundId shouldBe "REF_$extTxId"
                freshDb.identityRepo.getByTransactionId(importedExp.id) shouldBe listOf(TransactionIdentity("wechat", extTxId))
                freshDb.identityRepo.getByTransactionId(importedRef.id) shouldBe emptyList()
                freshDb.accountRepo.getById(freshWx.id)!!.balanceCents shouldBe (500_000L - origAmt + refundAmt)

                // Re-importing the exact same backup must cleanly detect both E and R as duplicates
                val reimportPreview = fresh.importer.preview(descJsonBytes, "auto-capture-backup.json")
                reimportPreview.duplicateCount shouldBe 2
                reimportPreview.newRowCount shouldBe 0
                val reimportCommit = fresh.importer.commit(reimportPreview, freshBasics.ledgerId, skipDuplicates = true)
                reimportCommit.batch.importedCount shouldBe 0
                reimportCommit.batch.duplicateCount shouldBe 2
                reimportCommit.linkedRefundCount shouldBe 0

                // 2. Incremental JSON import where destination DB already has E (different local UID, same scoped identity),
                //    even if a legacy backup mistakenly attached parent's scoped identity to R in transactionIdentities
                val incDb = FakeDomainDatabase()
                val inc = incDb.useCases(clock)
                val incBasics = incDb.seedBasicLedgerAndCategories()
                val incWx = incDb.seedAccount("inc_wx", "微信零钱", AccountType.ASSET, 500_000L)
                val existingLocalExp = inc.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("reg07-local-exp-$ts-$extTxId".toByteArray()).toString(),
                        ledgerId = incBasics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        categoryId = incBasics.foodCategoryId,
                        accountId = incWx.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        externalTxId = extTxId,
                        identities = listOf(TransactionIdentity("wechat", extTxId)),
                    ),
                )
                val pollutedSnapshot = descSnapshot.copy(
                    transactionIdentities = descSnapshot.transactionIdentities +
                        (refUid to listOf(TransactionIdentity("wechat", extTxId))),
                )
                val pollutedJsonBytes = PlainBackupCodec.encode(pollutedSnapshot).toByteArray(Charsets.UTF_8)

                val incPreview = inc.importer.preview(pollutedJsonBytes, "incremental-backup.json")
                incPreview.duplicateCount shouldBe 1
                incPreview.newRowCount shouldBe 1
                incPreview.rows.single { it.uid == expUid }.isDuplicate shouldBe true
                incPreview.rows.single { it.uid == refUid }.isDuplicate shouldBe false
                incPreview.rows.single { it.uid == refUid }.externalRefundId shouldBe "REF_$extTxId"

                val incCommit = inc.importer.commit(incPreview, incBasics.ledgerId, skipDuplicates = true)
                incCommit.batch.importedCount shouldBe 1
                incCommit.batch.duplicateCount shouldBe 1
                incCommit.batch.skippedCount shouldBe 0
                incCommit.linkedRefundCount shouldBe 1

                val importedIncRef = incDb.txRepo.getByUid(refUid)!!
                importedIncRef.refundOfId shouldBe existingLocalExp.id
                importedIncRef.externalRefundId shouldBe "REF_$extTxId"
                incDb.identityRepo.getByTransactionId(importedIncRef.id) shouldBe emptyList()
                incDb.accountRepo.getById(incWx.id)!!.balanceCents shouldBe (500_000L - origAmt + refundAmt)

                val secondIncPreview = inc.importer.preview(descJsonBytes, "incremental-backup.json")
                secondIncPreview.duplicateCount shouldBe 2
                secondIncPreview.newRowCount shouldBe 0
                val secondIncCommit = inc.importer.commit(secondIncPreview, incBasics.ledgerId, skipDuplicates = true)
                secondIncCommit.batch.importedCount shouldBe 0
                secondIncCommit.batch.duplicateCount shouldBe 2
                secondIncCommit.linkedRefundCount shouldBe 0
            }
        }

    @Test
    fun `REG-07 Alipay CSV refund sharing exact externalTxId with original expense is preserved across fresh and incremental import`() =
        runBugProperty(
            bugId = "REG-07",
            testName = "alipay_csv_refund_shared_external_tx_id",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawOrigAmt, merchant, sharedTxId ->
                val origAmt = rawOrigAmt.coerceAtLeast(2L)
                val refundAmt = (origAmt / 2L).coerceAtLeast(1L).coerceAtMost(origAmt)
                val ts1 = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val ts2 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)

                // Real Alipay CSVs export reverse-chronologically (refund row before original expense) and often reuse the same 交易订单号
                val alipayCsv = buildString {
                    append("支付宝交易记录明细查询\r\n----\r\n")
                    append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                    append("$ts2,退款,$merchant,,部分退款,不计收支,${Money.format(refundAmt)},支付宝,退款成功,$sharedTxId,\r\n")
                    append("$ts1,餐饮美食,$merchant,,主消费,支出,${Money.format(origAmt)},支付宝,交易成功,$sharedTxId,\r\n")
                }.toByteArray(Charsets.UTF_8)

                val clock = TestClockPort(ts, shanghai)

                // 1. Fresh import preserves both E and R without mis-flagging E or swallowing R
                val freshDb = FakeDomainDatabase()
                val fresh = freshDb.useCases(clock)
                val freshBasics = freshDb.seedBasicLedgerAndCategories()
                val freshAli = freshDb.seedAccount("fresh_ali", "支付宝", AccountType.ASSET, 500_000L)

                val freshPreview = fresh.importer.preview(alipayCsv, "alipay-shared-txid.csv")
                freshPreview.format shouldBe ImportBatchFormat.ALIPAY_CSV
                freshPreview.errorCount shouldBe 0
                freshPreview.duplicateCount shouldBe 0
                freshPreview.newRowCount shouldBe 2
                freshPreview.rows.none { it.isDuplicate }.shouldBeTrue()

                val freshCommit = fresh.importer.commit(freshPreview, freshBasics.ledgerId, skipDuplicates = true)
                freshCommit.batch.importedCount shouldBe 2
                freshCommit.batch.duplicateCount shouldBe 0
                freshCommit.batch.skippedCount shouldBe 0
                freshCommit.linkedRefundCount shouldBe 1

                val freshTxs = freshDb.txRepo.getByImportBatch(freshCommit.batch.id)
                val importedExp = freshTxs.single { it.type == TransactionKind.EXPENSE }
                val importedRef = freshTxs.single { it.type == TransactionKind.REFUND }
                importedRef.refundOfId shouldBe importedExp.id
                freshDb.identityRepo.getByTransactionId(importedExp.id) shouldBe listOf(TransactionIdentity("alipay", sharedTxId))
                freshDb.identityRepo.getByTransactionId(importedRef.id) shouldBe emptyList()
                freshDb.accountRepo.getById(freshAli.id)!!.balanceCents shouldBe (500_000L - origAmt + refundAmt)

                // Re-importing the exact same CSV detects both E and R as duplicates via deterministic UIDs
                val dupPreview = fresh.importer.preview(alipayCsv, "alipay-shared-txid.csv")
                dupPreview.duplicateCount shouldBe 2
                dupPreview.newRowCount shouldBe 0
                val dupCommit = fresh.importer.commit(dupPreview, freshBasics.ledgerId, skipDuplicates = true)
                dupCommit.batch.importedCount shouldBe 0
                dupCommit.batch.duplicateCount shouldBe 2
                dupCommit.linkedRefundCount shouldBe 0

                // 2. Incremental import when E was already auto-captured with ("alipay", sharedTxId)
                val incDb = FakeDomainDatabase()
                val inc = incDb.useCases(clock)
                val incBasics = incDb.seedBasicLedgerAndCategories()
                val incAli = incDb.seedAccount("inc_ali", "支付宝", AccountType.ASSET, 500_000L)
                val existingExp = inc.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("reg07-ali-existing-$ts-$sharedTxId".toByteArray()).toString(),
                        ledgerId = incBasics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        categoryId = incBasics.foodCategoryId,
                        accountId = incAli.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.eg.android.AlipayGphone",
                        externalTxId = sharedTxId,
                        identities = listOf(TransactionIdentity("alipay", sharedTxId)),
                    ),
                )

                val incPreview = inc.importer.preview(alipayCsv, "alipay-shared-txid.csv")
                incPreview.duplicateCount shouldBe 1
                incPreview.newRowCount shouldBe 1
                incPreview.rows.single { it.kind == TransactionKind.EXPENSE }.isDuplicate shouldBe true
                incPreview.rows.single { it.kind == TransactionKind.REFUND }.isDuplicate shouldBe false

                val incCommit = inc.importer.commit(incPreview, incBasics.ledgerId, skipDuplicates = true)
                incCommit.batch.importedCount shouldBe 1
                incCommit.batch.duplicateCount shouldBe 1
                incCommit.batch.skippedCount shouldBe 0
                incCommit.linkedRefundCount shouldBe 1

                val linkedRef = incDb.txRepo.getById(incCommit.importedTransactionIds.single())!!
                linkedRef.type shouldBe TransactionKind.REFUND
                linkedRef.refundOfId shouldBe existingExp.id
                incDb.identityRepo.getByTransactionId(linkedRef.id) shouldBe emptyList()
                incDb.accountRepo.getById(incAli.id)!!.balanceCents shouldBe (500_000L - origAmt + refundAmt)

                val secondIncPreview = inc.importer.preview(alipayCsv, "alipay-shared-txid.csv")
                secondIncPreview.duplicateCount shouldBe 2
                secondIncPreview.newRowCount shouldBe 0
                val secondIncCommit = inc.importer.commit(secondIncPreview, incBasics.ledgerId, skipDuplicates = true)
                secondIncCommit.batch.importedCount shouldBe 0
                secondIncCommit.batch.duplicateCount shouldBe 2
                secondIncCommit.linkedRefundCount shouldBe 0
            }
        }

    @Test
    fun `REG-17 JSON import preserves standalone refund externalRefundId for auto-capture dedup and stays compatible with old backups`() =
        runBugProperty(
            bugId = "REG-17",
            testName = "json_import_preserves_external_refund_id_and_old_backup_compat",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawOrigAmt, merchant, extTxId ->
                val origAmt = rawOrigAmt.coerceAtLeast(3L)
                // Keep refund <= 50% of parent so downstream auto-capture dedup MUST rely on externalRefundId, not over-refund cap.
                val refundAmt = (origAmt / 3L).coerceAtLeast(1L)
                val refundId = "REF_SINGLE_$extTxId"
                val clock = TestClockPort(ts, shanghai)

                // 1. Export JSON backup containing expense E + standalone refund R with distinct externalRefundId
                val srcDb = FakeDomainDatabase()
                val src = srcDb.useCases(clock)
                val srcBasics = srcDb.seedBasicLedgerAndCategories()
                val srcWx = srcDb.seedAccount("src_wx", "微信零钱", AccountType.ASSET, 500_000L)

                val expUid = UUID.nameUUIDFromBytes("reg17-exp-$ts-$extTxId".toByteArray()).toString()
                val refUid = UUID.nameUUIDFromBytes("reg17-ref-$ts-$extTxId".toByteArray()).toString()
                val srcExp = src.commit.add(
                    TransactionDraft(
                        uid = expUid,
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        categoryId = srcBasics.foodCategoryId,
                        accountId = srcWx.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        externalTxId = extTxId,
                        identities = listOf(TransactionIdentity("wechat", extTxId)),
                    ),
                )
                src.commit.add(
                    TransactionDraft(
                        uid = refUid,
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundAmt,
                        accountId = srcWx.id,
                        refundOfId = srcExp.id,
                        merchant = merchant,
                        occurredAtMs = ts + 60_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        externalTxId = extTxId,
                        externalRefundId = refundId,
                    ),
                )
                val backupBytes = src.backup.exportJson(appVersion = "1.1.0").toByteArray(Charsets.UTF_8)

                // Import JSON into destination DB and verify externalRefundId is preserved (NOT overwritten by extTxId)
                val dstDb = FakeDomainDatabase()
                val dst = dstDb.useCases(clock)
                val dstBasics = dstDb.seedBasicLedgerAndCategories()
                dstDb.seedAccount("dst_wx", "微信零钱", AccountType.ASSET, 500_000L)

                val preview = dst.importer.preview(backupBytes, "reg17-backup.json")
                preview.duplicateCount shouldBe 0
                preview.newRowCount shouldBe 2
                preview.rows.single { it.uid == refUid }.externalRefundId shouldBe refundId

                val commit = dst.importer.commit(preview, dstBasics.ledgerId, skipDuplicates = true)
                commit.batch.importedCount shouldBe 2
                commit.linkedRefundCount shouldBe 1

                val importedExp = dstDb.txRepo.getByUid(expUid)!!
                val importedRef = dstDb.txRepo.getByUid(refUid)!!
                importedRef.refundOfId shouldBe importedExp.id
                importedRef.externalTxId shouldBe extTxId
                importedRef.externalRefundId shouldBe refundId

                // Downstream auto-capture seeing the same single-mode refundId MUST deduplicate cleanly
                val captureOutcome = dst.capture.prepareCandidate(
                    capture = Capture(
                        source = Source.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        text = "退款成功 交易单号：$extTxId 退款单号：$refundId",
                        receivedAt = ts + 120_000L,
                    ),
                    bill = ParsedBill(
                        amountCents = origAmt - refundAmt,
                        direction = Direction.EXPENSE,
                        merchant = merchant,
                        category = "餐饮美食",
                        occurredAt = ts + 120_000L,
                        transactionId = extTxId,
                        reliable = true,
                        reason = "退款识别",
                        timeExplicit = true,
                        refund = RefundInfo(
                            provider = "wechat",
                            originalAmountCents = origAmt,
                            refundedCents = refundAmt,
                            mode = "single",
                            refundId = refundId,
                        ),
                    ),
                    eventKey = "ev-reg17-$ts-$extTxId",
                    requireReview = false,
                )
                (captureOutcome is CapturePrepOutcome.DuplicateSkipped).shouldBeTrue()
                dstDb.txRepo.getLinkedRefunds(importedExp.id).size shouldBe 1

                // 2. Old backup compatibility: JSON missing externalRefundId or carrying blank externalRefundId
                val oldExpAUid = UUID.nameUUIDFromBytes("reg17-old-exp-a-$ts-$extTxId".toByteArray()).toString()
                val oldRefAUid = UUID.nameUUIDFromBytes("reg17-old-ref-a-$ts-$extTxId".toByteArray()).toString()
                val oldExpBUid = UUID.nameUUIDFromBytes("reg17-old-exp-b-$ts-$extTxId".toByteArray()).toString()
                val oldRefBUid = UUID.nameUUIDFromBytes("reg17-old-ref-b-$ts-$extTxId".toByteArray()).toString()
                val oldExpCUid = UUID.nameUUIDFromBytes("reg17-old-exp-c-$ts-$extTxId".toByteArray()).toString()
                val oldRefCUid = UUID.nameUUIDFromBytes("reg17-old-ref-c-$ts-$extTxId".toByteArray()).toString()
                val oldBackupJson = """
                    {
                      "format": "qingjian-ledger",
                      "schemaVersion": 1,
                      "exportedAtMs": $ts,
                      "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
                      "accounts": [{"id": "a1", "name": "微信零钱", "type": "ASSET", "balanceCents": 500000}],
                      "transactions": [
                        {
                          "uid": "$oldExpAUid",
                          "ledgerId": "l1",
                          "kind": "EXPENSE",
                          "amountCents": $origAmt,
                          "occurredAtMs": $ts,
                          "recordedAtMs": $ts,
                          "categoryName": "餐饮美食",
                          "accountId": "a1",
                          "merchant": "$merchant",
                          "source": "OCR",
                          "origin": "payment_auto:com.tencent.mm",
                          "transactionId": "${extTxId}A"
                        },
                        {
                          "uid": "$oldRefAUid",
                          "ledgerId": "l1",
                          "kind": "REFUND",
                          "amountCents": $refundAmt,
                          "occurredAtMs": ${ts + 10_000L},
                          "recordedAtMs": ${ts + 10_000L},
                          "accountId": "a1",
                          "refundOfUid": "$oldExpAUid",
                          "merchant": "$merchant",
                          "source": "OCR",
                          "origin": "payment_auto:com.tencent.mm",
                          "transactionId": "${extTxId}A"
                        },
                        {
                          "uid": "$oldExpBUid",
                          "ledgerId": "l1",
                          "kind": "EXPENSE",
                          "amountCents": $origAmt,
                          "occurredAtMs": ${ts + 20_000L},
                          "recordedAtMs": ${ts + 20_000L},
                          "categoryName": "餐饮美食",
                          "accountId": "a1",
                          "merchant": "$merchant",
                          "source": "MANUAL",
                          "origin": "csv:com.eg.android.AlipayGphone",
                          "transactionId": "${extTxId}B"
                        },
                        {
                          "uid": "$oldRefBUid",
                          "ledgerId": "l1",
                          "kind": "REFUND",
                          "amountCents": $refundAmt,
                          "occurredAtMs": ${ts + 30_000L},
                          "recordedAtMs": ${ts + 30_000L},
                          "accountId": "a1",
                          "refundOfUid": "$oldExpBUid",
                          "merchant": "$merchant",
                          "source": "MANUAL",
                          "origin": "csv:com.eg.android.AlipayGphone",
                          "transactionId": "${extTxId}B_R1",
                          "externalRefundId": "   "
                        },
                        {
                          "uid": "$oldExpCUid",
                          "ledgerId": "l1",
                          "kind": "EXPENSE",
                          "amountCents": $origAmt,
                          "occurredAtMs": ${ts + 40_000L},
                          "recordedAtMs": ${ts + 40_000L},
                          "categoryName": "餐饮美食",
                          "accountId": "a1",
                          "merchant": "$merchant"
                        },
                        {
                          "uid": "$oldRefCUid",
                          "ledgerId": "l1",
                          "kind": "REFUND",
                          "amountCents": $refundAmt,
                          "occurredAtMs": ${ts + 50_000L},
                          "recordedAtMs": ${ts + 50_000L},
                          "accountId": "a1",
                          "refundOfUid": "$oldExpCUid",
                          "merchant": "$merchant"
                        }
                      ]
                    }
                """.trimIndent().toByteArray(Charsets.UTF_8)

                val legacyDb = FakeDomainDatabase()
                val legacy = legacyDb.useCases(clock)
                val legacyBasics = legacyDb.seedBasicLedgerAndCategories()
                legacyDb.seedAccount("leg_wx", "微信零钱", AccountType.ASSET, 500_000L)

                val legacyPreview = legacy.importer.preview(oldBackupJson, "legacy-backup.json")
                legacyPreview.duplicateCount shouldBe 0
                legacyPreview.newRowCount shouldBe 6
                legacyPreview.rows.single { it.uid == oldRefAUid }.externalRefundId shouldBe null
                legacyPreview.rows.single { it.uid == oldRefBUid }.externalRefundId shouldBe null
                legacyPreview.rows.single { it.uid == oldRefCUid }.externalRefundId shouldBe null

                val legacyCommit = legacy.importer.commit(legacyPreview, legacyBasics.ledgerId, skipDuplicates = true)
                legacyCommit.batch.importedCount shouldBe 6
                legacyCommit.batch.skippedCount shouldBe 0
                legacyCommit.linkedRefundCount shouldBe 3

                // A: missing externalRefundId & shared parent txId -> remains null (not overwritten with parent txId)
                legacyDb.txRepo.getByUid(oldRefAUid)!!.externalRefundId shouldBe null
                // B: blank externalRefundId & distinct Alipay-style txId -> preserves distinct fallback "${extTxId}B_R1"
                legacyDb.txRepo.getByUid(oldRefBUid)!!.externalRefundId shouldBe "${extTxId}B_R1"
                // C: missing externalRefundId & null txId -> remains null
                legacyDb.txRepo.getByUid(oldRefCUid)!!.externalRefundId shouldBe null
            }
        }

    @Test
    fun `REG-18 overlapping Alipay CSV partial refunds under 50 percent deduplicate by distinct refund ID in preview and commit`() =
        runBugProperty(
            bugId = "REG-18",
            testName = "overlapping_alipay_csv_partial_refund_dedup",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawOrigAmt, merchant, txId ->
                val origAmt = rawOrigAmt.coerceAtLeast(4L)
                // Strictly <= 25% of parent so even 3 copies fit under parent.amountCents (over-refund cap cannot mask dupes).
                val partAmt = (origAmt / 4L).coerceAtLeast(1L)
                val tsExp = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val tsR1 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val tsR2 = Instant.ofEpochMilli(ts + 120_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val ali = db.seedAccount("u_ali", "支付宝", AccountType.ASSET, 1_000_000L)

                // 1. Fresh import with DESC order AND same-batch duplicate distinct refund ID (occ=0 and occ=1 produce different UIDs!)
                val csvBatch1 = buildString {
                    append("支付宝交易记录明细查询\r\n----\r\n")
                    append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                    append("$tsR1,退款,$merchant,,部分退款1,不计收支,${Money.format(partAmt)},支付宝,退款成功,${txId}_R1,\r\n")
                    append("$tsR1,退款,$merchant,,部分退款1重复行,不计收支,${Money.format(partAmt)},支付宝,退款成功,${txId}_R1,\r\n")
                    append("$tsExp,餐饮美食,$merchant,,主消费,支出,${Money.format(origAmt)},支付宝,交易成功,$txId,\r\n")
                }.toByteArray(Charsets.UTF_8)

                val preview1 = fixture.importer.preview(csvBatch1, "alipay-batch1.csv")
                preview1.format shouldBe ImportBatchFormat.ALIPAY_CSV
                preview1.errorCount shouldBe 0
                preview1.duplicateCount shouldBe 1
                preview1.newRowCount shouldBe 2
                preview1.rows[0].isDuplicate shouldBe false
                preview1.rows[1].isDuplicate shouldBe true
                preview1.rows[2].isDuplicate shouldBe false

                val commit1 = fixture.importer.commit(preview1, basics.ledgerId, skipDuplicates = true)
                commit1.batch.importedCount shouldBe preview1.newRowCount
                commit1.batch.duplicateCount shouldBe preview1.duplicateCount
                commit1.batch.skippedCount shouldBe 0
                commit1.linkedRefundCount shouldBe 1

                val parentExp = db.txRepo.findByExternalTxId(txId).single { it.type == TransactionKind.EXPENSE }
                db.txRepo.getLinkedRefunds(parentExp.id).map { it.externalRefundId } shouldBe listOf("${txId}_R1")
                db.accountRepo.getById(ali.id)!!.balanceCents shouldBe (1_000_000L - origAmt + partAmt)

                // 2. Overlapping second Alipay CSV repeating E + R1 (including different-UID occ=1 row) + adding new partial refund R2
                val csvBatch2 = buildString {
                    append("支付宝交易记录明细查询\r\n----\r\n")
                    append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                    append("$tsR2,退款,$merchant,,部分退款2,不计收支,${Money.format(partAmt)},支付宝,退款成功,${txId}_R2,\r\n")
                    append("$tsR1,退款,$merchant,,部分退款1,不计收支,${Money.format(partAmt)},支付宝,退款成功,${txId}_R1,\r\n")
                    append("$tsR1,退款,$merchant,,部分退款1二次出现,不计收支,${Money.format(partAmt)},支付宝,退款成功,${txId}_R1,\r\n")
                    append("$tsExp,餐饮美食,$merchant,,主消费,支出,${Money.format(origAmt)},支付宝,交易成功,$txId,\r\n")
                }.toByteArray(Charsets.UTF_8)

                val preview2 = fixture.importer.preview(csvBatch2, "alipay-batch2.csv")
                preview2.duplicateCount shouldBe 3
                preview2.newRowCount shouldBe 1
                preview2.rows[0].isDuplicate shouldBe false
                preview2.rows[1].isDuplicate shouldBe true
                preview2.rows[2].isDuplicate shouldBe true
                preview2.rows[3].isDuplicate shouldBe true

                val commit2 = fixture.importer.commit(preview2, basics.ledgerId, skipDuplicates = true)
                commit2.batch.importedCount shouldBe 1
                commit2.batch.duplicateCount shouldBe 3
                commit2.batch.skippedCount shouldBe 0
                commit2.linkedRefundCount shouldBe 1

                db.txRepo.getLinkedRefunds(parentExp.id).map { it.externalRefundId }.toSet() shouldBe
                    setOf("${txId}_R1", "${txId}_R2")
                db.accountRepo.getById(ali.id)!!.balanceCents shouldBe (1_000_000L - origAmt + partAmt * 2L)

                // 3. Respects skipDuplicates = false when caller explicitly forces duplicate import
                val forceCsv = buildString {
                    append("支付宝交易记录明细查询\r\n----\r\n")
                    append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                    append("$tsR1,退款,$merchant,,强制重复退款,不计收支,${Money.format(partAmt)},支付宝,退款成功,${txId}_R1,\r\n")
                }.toByteArray(Charsets.UTF_8)
                val forcePreview = fixture.importer.preview(forceCsv, "alipay-force.csv")
                forcePreview.duplicateCount shouldBe 1
                forcePreview.newRowCount shouldBe 0
                val forceCommit = fixture.importer.commit(forcePreview, basics.ledgerId, skipDuplicates = false)
                forceCommit.batch.importedCount shouldBe 1
                forceCommit.batch.duplicateCount shouldBe 0
                forceCommit.linkedRefundCount shouldBe 1
            }
        }

    @Test
    fun `REG-18 auto-captured refunds deduplicate against month-end Alipay CSV, QingJian CSV refundId, and null-txId JSON parents`() =
        runBugProperty(
            bugId = "REG-18",
            testName = "auto_capture_and_csv_json_distinct_refund_id_dedup",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawOrigAmt, merchant, txId ->
                val origAmt = rawOrigAmt.coerceAtLeast(4L)
                val smallRefund = (origAmt / 4L).coerceAtLeast(1L)
                val largeRefund = ((origAmt * 3L) / 4L).coerceAtLeast(origAmt / 2L + 1L).coerceAtMost(origAmt)
                val tsExp = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val tsR1 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val tsR2 = Instant.ofEpochMilli(ts + 120_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val ali = db.seedAccount("u_ali", "支付宝", AccountType.ASSET, 1_000_000L)

                // 1. Auto-captured Alipay expenses + refunds:
                //    - E1 + R1 (<=50%, full refundId "${txId}1_202606160001")
                //    - E2 + R2 (>50%, suffix-only refundId "202606160002" matching Alipay CSV "${txId}2_202606160002")
                val e1 = fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("reg18-auto-e1-$ts-$txId".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.eg.android.AlipayGphone",
                        externalTxId = "${txId}1",
                        identities = listOf(TransactionIdentity("alipay", "${txId}1")),
                    ),
                )
                fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("reg18-auto-r1-$ts-$txId".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = smallRefund,
                        accountId = ali.id,
                        refundOfId = e1.id,
                        merchant = merchant,
                        occurredAtMs = ts + 60_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.eg.android.AlipayGphone",
                        externalTxId = "${txId}1",
                        externalRefundId = "${txId}1_202606160001",
                    ),
                )
                val e2 = fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("reg18-auto-e2-$ts-$txId".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.eg.android.AlipayGphone",
                        externalTxId = "${txId}2",
                        identities = listOf(TransactionIdentity("alipay", "${txId}2")),
                    ),
                )
                fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("reg18-auto-r2-$ts-$txId".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = largeRefund,
                        accountId = ali.id,
                        refundOfId = e2.id,
                        merchant = merchant,
                        occurredAtMs = ts + 60_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.eg.android.AlipayGphone",
                        externalTxId = "${txId}2",
                        externalRefundId = "202606160002",
                    ),
                )
                val balanceBeforeCsv = db.accountRepo.getById(ali.id)!!.balanceCents

                // Month-end Alipay CSV in reverse-chronological order:
                // includes duplicate E1/E2/R1/R2 (R2 > 50% with orphan account name!) + brand-new partial refund R1_new
                val monthEndCsv = buildString {
                    append("支付宝交易记录明细查询\r\n----\r\n")
                    append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                    append("$tsR2,退款,$merchant,,大额重复退款,不计收支,${Money.format(largeRefund)},绝不应创建的重复退款账户,退款成功,${txId}2_202606160002,\r\n")
                    append("$tsR2,退款,$merchant,,新增部分退款,不计收支,${Money.format(smallRefund)},支付宝,退款成功,${txId}1_202606160099,\r\n")
                    append("$tsR1,退款,$merchant,,小额重复退款,不计收支,${Money.format(smallRefund)},支付宝,退款成功,${txId}1_202606160001,\r\n")
                    append("$tsExp,餐饮美食,$merchant,,主消费2,支出,${Money.format(origAmt)},支付宝,交易成功,${txId}2,\r\n")
                    append("$tsExp,餐饮美食,$merchant,,主消费1,支出,${Money.format(origAmt)},支付宝,交易成功,${txId}1,\r\n")
                }.toByteArray(Charsets.UTF_8)

                val csvPreview = fixture.importer.preview(monthEndCsv, "month-end-alipay.csv")
                csvPreview.duplicateCount shouldBe 4
                csvPreview.newRowCount shouldBe 1
                csvPreview.rows[0].isDuplicate shouldBe true
                csvPreview.rows[1].isDuplicate shouldBe false
                csvPreview.rows[2].isDuplicate shouldBe true
                csvPreview.rows[3].isDuplicate shouldBe true
                csvPreview.rows[4].isDuplicate shouldBe true

                val csvCommit = fixture.importer.commit(csvPreview, basics.ledgerId, skipDuplicates = true)
                csvCommit.batch.importedCount shouldBe 1
                csvCommit.batch.duplicateCount shouldBe 4
                csvCommit.batch.skippedCount shouldBe 0
                csvCommit.linkedRefundCount shouldBe 1
                csvCommit.createdAccountCount shouldBe 0
                (db.accountRepo.getByNormalizedName("绝不应创建的重复退款账户") == null).shouldBeTrue()
                db.txRepo.getLinkedRefunds(e1.id).map { it.externalRefundId }.toSet() shouldBe
                    setOf("${txId}1_202606160001", "${txId}1_202606160099")
                db.txRepo.getLinkedRefunds(e2.id).size shouldBe 1
                db.accountRepo.getById(ali.id)!!.balanceCents shouldBe (balanceBeforeCsv + smallRefund)

                // 2. QingJian CSV standalone REFUND preserves 退款单号 and deduplicates across different UIDs
                val qjExpUid = UUID.nameUUIDFromBytes("reg18-qj-exp-$ts-$txId".toByteArray()).toString()
                val qjRefUid1 = UUID.nameUUIDFromBytes("reg18-qj-ref1-$ts-$txId".toByteArray()).toString()
                val qjRefUid2 = UUID.nameUUIDFromBytes("reg18-qj-ref2-$ts-$txId".toByteArray()).toString()
                val qjCsv1 = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = qjExpUid,
                            occurredAtMs = ts,
                            kind = TransactionKind.EXPENSE,
                            amountCents = origAmt,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "${txId}Q",
                        ),
                        CsvExportRow(
                            uid = qjRefUid1,
                            occurredAtMs = ts + 60_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = smallRefund,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "${txId}Q",
                            externalRefundId = "QJ_REF_$txId",
                        ),
                    ),
                    shanghai,
                )
                val qjPrev1 = fixture.importer.preview(qjCsv1, "qj1.csv")
                qjPrev1.duplicateCount shouldBe 0
                qjPrev1.newRowCount shouldBe 2
                qjPrev1.rows.single { it.uid == qjRefUid1 }.externalRefundId shouldBe "QJ_REF_$txId"
                val qjCommit1 = fixture.importer.commit(qjPrev1, basics.ledgerId, skipDuplicates = true)
                qjCommit1.batch.importedCount shouldBe 2
                db.txRepo.getByUid(qjRefUid1)!!.externalRefundId shouldBe "QJ_REF_$txId"

                // Second QingJian CSV has a DIFFERENT refund UID but the SAME 退款单号
                val qjCsv2 = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = qjRefUid2,
                            occurredAtMs = ts + 60_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = smallRefund,
                            category = "餐饮美食",
                            accountName = "支付宝",
                            merchant = merchant,
                            source = Source.MANUAL,
                            origin = "csv:test",
                            transactionId = "${txId}Q",
                            externalRefundId = "QJ_REF_$txId",
                        ),
                    ),
                    shanghai,
                )
                val qjPrev2 = fixture.importer.preview(qjCsv2, "qj2.csv")
                qjPrev2.duplicateCount shouldBe 1
                qjPrev2.newRowCount shouldBe 0
                val qjCommit2 = fixture.importer.commit(qjPrev2, basics.ledgerId, skipDuplicates = true)
                qjCommit2.batch.importedCount shouldBe 0
                qjCommit2.batch.duplicateCount shouldBe 1
                qjCommit2.batch.skippedCount shouldBe 0

                // 3. Parent with null externalTxId: any non-blank externalRefundId deduplicates against persisted & same-batch refunds
                val nullParentUid = UUID.nameUUIDFromBytes("reg18-null-parent-$ts-$txId".toByteArray()).toString()
                val nullParent = fixture.commit.add(
                    TransactionDraft(
                        uid = nullParentUid,
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        categoryId = basics.foodCategoryId,
                        accountId = ali.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        externalTxId = null,
                    ),
                )
                fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("reg18-null-ref-existing-$ts-$txId".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = smallRefund,
                        accountId = ali.id,
                        refundOfId = nullParent.id,
                        merchant = merchant,
                        occurredAtMs = ts + 30_000L,
                        externalTxId = null,
                        externalRefundId = "MANUAL_REF_A_$txId",
                    ),
                )
                val nullSnapshot = QingJianBackupSnapshot(
                    exportedAtMs = ts + 180_000L,
                    ledgers = listOf(BackupLedger(id = "l1", name = "日常账本", isDefault = true)),
                    accounts = listOf(BackupAccount(id = "a1", name = "支付宝", type = AccountType.ASSET, balanceCents = 1_000_000L)),
                    transactions = listOf(
                        // Duplicate of persisted MANUAL_REF_A (different UID)
                        BackupTransaction(
                            uid = UUID.nameUUIDFromBytes("reg18-null-ref-dupA-$ts-$txId".toByteArray()).toString(),
                            ledgerId = "l1",
                            kind = TransactionKind.REFUND,
                            amountCents = smallRefund,
                            occurredAtMs = ts + 30_000L,
                            recordedAtMs = ts + 30_000L,
                            accountId = "a1",
                            refundOfUid = nullParentUid,
                            merchant = merchant,
                            externalRefundId = "MANUAL_REF_A_$txId",
                        ),
                        // New distinct refund MANUAL_REF_B
                        BackupTransaction(
                            uid = UUID.nameUUIDFromBytes("reg18-null-ref-newB1-$ts-$txId".toByteArray()).toString(),
                            ledgerId = "l1",
                            kind = TransactionKind.REFUND,
                            amountCents = smallRefund,
                            occurredAtMs = ts + 90_000L,
                            recordedAtMs = ts + 90_000L,
                            accountId = "a1",
                            refundOfUid = nullParentUid,
                            merchant = merchant,
                            externalRefundId = "MANUAL_REF_B_$txId",
                        ),
                        // Same-batch duplicate of MANUAL_REF_B (different UID)
                        BackupTransaction(
                            uid = UUID.nameUUIDFromBytes("reg18-null-ref-newB2-$ts-$txId".toByteArray()).toString(),
                            ledgerId = "l1",
                            kind = TransactionKind.REFUND,
                            amountCents = smallRefund,
                            occurredAtMs = ts + 95_000L,
                            recordedAtMs = ts + 95_000L,
                            accountId = "a1",
                            refundOfUid = nullParentUid,
                            merchant = merchant,
                            externalRefundId = "MANUAL_REF_B_$txId",
                        ),
                        // Duplicate parent expense (placed last to test DESC order)
                        BackupTransaction(
                            uid = nullParentUid,
                            ledgerId = "l1",
                            kind = TransactionKind.EXPENSE,
                            amountCents = origAmt,
                            occurredAtMs = ts,
                            recordedAtMs = ts,
                            categoryName = "餐饮美食",
                            accountId = "a1",
                            merchant = merchant,
                        ),
                    ),
                )
                val nullJsonBytes = PlainBackupCodec.encode(nullSnapshot).toByteArray(Charsets.UTF_8)
                val nullPreview = fixture.importer.preview(nullJsonBytes, "null-parent-refunds.json")
                nullPreview.duplicateCount shouldBe 3
                nullPreview.newRowCount shouldBe 1
                nullPreview.rows[0].isDuplicate shouldBe true
                nullPreview.rows[1].isDuplicate shouldBe false
                nullPreview.rows[2].isDuplicate shouldBe true
                nullPreview.rows[3].isDuplicate shouldBe true

                val nullCommit = fixture.importer.commit(nullPreview, basics.ledgerId, skipDuplicates = true)
                nullCommit.batch.importedCount shouldBe 1
                nullCommit.batch.duplicateCount shouldBe 3
                nullCommit.batch.skippedCount shouldBe 0
                nullCommit.linkedRefundCount shouldBe 1
                db.txRepo.getLinkedRefunds(nullParent.id).map { it.externalRefundId }.toSet() shouldBe
                    setOf("MANUAL_REF_A_$txId", "MANUAL_REF_B_$txId")
            }
        }

    @Test
    fun `REG-18 WeChat and shared-txId multi partial refunds without distinct refund ID still all import cleanly`() =
        runBugProperty(
            bugId = "REG-18",
            testName = "wechat_multi_partial_refunds_shared_parent_txid_import_cleanly",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawOrigAmt, merchant, wxTxId ->
                val origAmt = rawOrigAmt.coerceAtLeast(6L)
                val r1Amt = (origAmt / 6L).coerceAtLeast(1L)
                val r2Amt = (origAmt / 6L).coerceAtLeast(1L)
                val r3Amt = (origAmt / 6L).coerceAtLeast(1L)
                val clock = TestClockPort(ts, shanghai)

                val expUid = UUID.nameUUIDFromBytes("reg18-wx-exp-$ts-$wxTxId".toByteArray()).toString()
                val r1Uid = UUID.nameUUIDFromBytes("reg18-wx-r1-$ts-$wxTxId".toByteArray()).toString()
                val r2Uid = UUID.nameUUIDFromBytes("reg18-wx-r2-$ts-$wxTxId".toByteArray()).toString()
                val r3Uid = UUID.nameUUIDFromBytes("reg18-wx-r3-$ts-$wxTxId".toByteArray()).toString()

                // DESC-ordered WeChat JSON backup with 3 partial refunds sharing ONLY parent's externalTxId
                // (including legacy dirty externalRefundId == wxTxId on R1 and null externalRefundId on R2/R3)
                val wxSnapshot = QingJianBackupSnapshot(
                    exportedAtMs = ts + 240_000L,
                    ledgers = listOf(BackupLedger(id = "l1", name = "日常账本", isDefault = true)),
                    accounts = listOf(BackupAccount(id = "a1", name = "微信零钱", type = AccountType.ASSET, balanceCents = 500_000L)),
                    transactions = listOf(
                        BackupTransaction(
                            uid = r3Uid,
                            ledgerId = "l1",
                            kind = TransactionKind.REFUND,
                            amountCents = r3Amt,
                            occurredAtMs = ts + 180_000L,
                            recordedAtMs = ts + 180_000L,
                            accountId = "a1",
                            refundOfUid = expUid,
                            merchant = merchant,
                            source = Source.OCR,
                            origin = "payment_auto:com.tencent.mm",
                            transactionId = wxTxId,
                            externalRefundId = null,
                        ),
                        BackupTransaction(
                            uid = r2Uid,
                            ledgerId = "l1",
                            kind = TransactionKind.REFUND,
                            amountCents = r2Amt,
                            occurredAtMs = ts + 120_000L,
                            recordedAtMs = ts + 120_000L,
                            accountId = "a1",
                            refundOfUid = expUid,
                            merchant = merchant,
                            source = Source.OCR,
                            origin = "payment_auto:com.tencent.mm",
                            transactionId = wxTxId,
                            externalRefundId = null,
                        ),
                        BackupTransaction(
                            uid = r1Uid,
                            ledgerId = "l1",
                            kind = TransactionKind.REFUND,
                            amountCents = r1Amt,
                            occurredAtMs = ts + 60_000L,
                            recordedAtMs = ts + 60_000L,
                            accountId = "a1",
                            refundOfUid = expUid,
                            merchant = merchant,
                            source = Source.OCR,
                            origin = "payment_auto:com.tencent.mm",
                            transactionId = wxTxId,
                            externalRefundId = wxTxId,
                        ),
                        BackupTransaction(
                            uid = expUid,
                            ledgerId = "l1",
                            kind = TransactionKind.EXPENSE,
                            amountCents = origAmt,
                            occurredAtMs = ts,
                            recordedAtMs = ts,
                            categoryName = "餐饮美食",
                            accountId = "a1",
                            merchant = merchant,
                            source = Source.OCR,
                            origin = "payment_auto:com.tencent.mm",
                            transactionId = wxTxId,
                        ),
                    ),
                    transactionIdentities = mapOf(expUid to listOf(TransactionIdentity("wechat", wxTxId))),
                )
                val wxJsonBytes = PlainBackupCodec.encode(wxSnapshot).toByteArray(Charsets.UTF_8)

                // 1. Fresh import: all 4 rows (E + 3 partial refunds) MUST import with 0 false-positive duplicates
                val freshDb = FakeDomainDatabase()
                val fresh = freshDb.useCases(clock)
                val freshBasics = freshDb.seedBasicLedgerAndCategories()
                val freshWx = freshDb.seedAccount("fresh_wx", "微信零钱", AccountType.ASSET, 500_000L)

                val freshPreview = fresh.importer.preview(wxJsonBytes, "wechat-multi-refunds.json")
                freshPreview.duplicateCount shouldBe 0
                freshPreview.newRowCount shouldBe 4
                freshPreview.rows.none { it.isDuplicate }.shouldBeTrue()

                val freshCommit = fresh.importer.commit(freshPreview, freshBasics.ledgerId, skipDuplicates = true)
                freshCommit.batch.importedCount shouldBe 4
                freshCommit.batch.duplicateCount shouldBe 0
                freshCommit.batch.skippedCount shouldBe 0
                freshCommit.linkedRefundCount shouldBe 3

                val freshExp = freshDb.txRepo.getByUid(expUid)!!
                freshDb.txRepo.getLinkedRefunds(freshExp.id).size shouldBe 3
                freshDb.accountRepo.getById(freshWx.id)!!.balanceCents shouldBe (500_000L - origAmt + r1Amt + r2Amt + r3Amt)

                // 2. Incremental import: DB already has E + R1 (even with legacy externalRefundId == wxTxId);
                //    importing backup with E + R2 + R3 (new UIDs, shared wxTxId) MUST import both R2 and R3 cleanly!
                val incDb = FakeDomainDatabase()
                val inc = incDb.useCases(clock)
                val incBasics = incDb.seedBasicLedgerAndCategories()
                val incWx = incDb.seedAccount("inc_wx", "微信零钱", AccountType.ASSET, 500_000L)
                val existingExp = inc.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("reg18-wx-local-exp-$ts-$wxTxId".toByteArray()).toString(),
                        ledgerId = incBasics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        categoryId = incBasics.foodCategoryId,
                        accountId = incWx.id,
                        merchant = merchant,
                        occurredAtMs = ts,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        externalTxId = wxTxId,
                        identities = listOf(TransactionIdentity("wechat", wxTxId)),
                    ),
                )
                inc.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("reg18-wx-local-r1-$ts-$wxTxId".toByteArray()).toString(),
                        ledgerId = incBasics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = r1Amt,
                        accountId = incWx.id,
                        refundOfId = existingExp.id,
                        merchant = merchant,
                        occurredAtMs = ts + 60_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        externalTxId = wxTxId,
                        externalRefundId = wxTxId,
                    ),
                )

                val incSnapshot = wxSnapshot.copy(
                    transactions = wxSnapshot.transactions.filterNot { it.uid == r1Uid },
                )
                val incJsonBytes = PlainBackupCodec.encode(incSnapshot).toByteArray(Charsets.UTF_8)
                val incPreview = inc.importer.preview(incJsonBytes, "wechat-inc-refunds.json")
                incPreview.duplicateCount shouldBe 1
                incPreview.newRowCount shouldBe 2
                incPreview.rows.single { it.uid == expUid }.isDuplicate shouldBe true
                incPreview.rows.single { it.uid == r2Uid }.isDuplicate shouldBe false
                incPreview.rows.single { it.uid == r3Uid }.isDuplicate shouldBe false

                val incCommit = inc.importer.commit(incPreview, incBasics.ledgerId, skipDuplicates = true)
                incCommit.batch.importedCount shouldBe 2
                incCommit.batch.duplicateCount shouldBe 1
                incCommit.batch.skippedCount shouldBe 0
                incCommit.linkedRefundCount shouldBe 2
                incDb.txRepo.getLinkedRefunds(existingExp.id).size shouldBe 3
                incDb.accountRepo.getById(incWx.id)!!.balanceCents shouldBe (500_000L - origAmt + r1Amt + r2Amt + r3Amt)

                // 3. Also verify two Alipay CSV partial refunds sharing exact parent txId (no distinct suffix) both import cleanly
                val ts1 = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val ts2 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val ts3 = Instant.ofEpochMilli(ts + 120_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val aliSharedCsv = buildString {
                    append("支付宝交易记录明细查询\r\n----\r\n")
                    append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注\r\n")
                    append("$ts3,退款,$merchant,,部分退款B,不计收支,${Money.format(r2Amt)},支付宝,退款成功,${wxTxId}S,\r\n")
                    append("$ts2,退款,$merchant,,部分退款A,不计收支,${Money.format(r1Amt)},支付宝,退款成功,${wxTxId}S,\r\n")
                    append("$ts1,餐饮美食,$merchant,,主消费,支出,${Money.format(origAmt)},支付宝,交易成功,${wxTxId}S,\r\n")
                }.toByteArray(Charsets.UTF_8)
                val aliDb = FakeDomainDatabase()
                val aliFixture = aliDb.useCases(clock)
                val aliBasics = aliDb.seedBasicLedgerAndCategories()
                val aliAcc = aliDb.seedAccount("u_ali_s", "支付宝", AccountType.ASSET, 500_000L)
                val aliPreview = aliFixture.importer.preview(aliSharedCsv, "alipay-multi-shared.csv")
                aliPreview.duplicateCount shouldBe 0
                aliPreview.newRowCount shouldBe 3
                val aliCommit = aliFixture.importer.commit(aliPreview, aliBasics.ledgerId, skipDuplicates = true)
                aliCommit.batch.importedCount shouldBe 3
                aliCommit.batch.duplicateCount shouldBe 0
                aliCommit.linkedRefundCount shouldBe 2
                aliDb.accountRepo.getById(aliAcc.id)!!.balanceCents shouldBe (500_000L - origAmt + r1Amt + r2Amt)
            }
        }

    @Test
    fun `P0-3 WeChat CSV import conserves net spend and balances for full and partial refunds without inflating income`() =
        runBugProperty(
            bugId = "P0-3",
            testName = "wechat_csv_full_and_partial_refunds_balance_and_stats_conservation",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawAmt, txId ->
                val origAmt = rawAmt.coerceAtLeast(300L)
                val partialRefundAmt = (origAmt / 3L).coerceAtLeast(1L)
                val fullRefundAmt = origAmt + 100L
                val ts1 = Instant.ofEpochMilli(ts).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val ts2 = Instant.ofEpochMilli(ts + 60_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val ts3 = Instant.ofEpochMilli(ts + 120_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val ts4 = Instant.ofEpochMilli(ts + 180_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)
                val ts5 = Instant.ofEpochMilli(ts + 240_000L).atZone(shanghai).format(CsvCodecSupport.exportTimestampFormatter)

                // 1. Fresh DB import with:
                //    - Full refund pair (45.00 skipped original + paired 商户消费-退款) -> net effect 0!
                //    - Unrelated valid expense at the SAME merchant & amount as the full refund -> must NOT be hit by full refund!
                //    - Partial refund pair (DESC order: refund row above expense row, payment method "/" on refund) -> net = origAmt - partialRefundAmt!
                val wxCsv = buildString {
                    append("微信支付账单明细\r\n----\r\n")
                    append("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\r\n")
                    append("$ts5,商户消费-退款,示例书店,精装书,收入,¥${Money.format(fullRefundAmt)},零钱,已存入零钱,${txId}FR1,M_FULL_$txId,/\r\n")
                    append("$ts4,商户消费,示例书店,精装书,支出,¥${Money.format(fullRefundAmt)},零钱,已全额退款,${txId}FE1,M_FULL_$txId,/\r\n")
                    append("$ts3,商户消费,示例书店,精装书,支出,¥${Money.format(fullRefundAmt)},零钱,支付成功,${txId}VALID1,M_VALID_$txId,/\r\n")
                    append("$ts2,商户消费-退款,美团外卖,牛肉面,收入,¥${Money.format(partialRefundAmt)},/,已存入零钱,${txId}PR1,M_PART_$txId,/\r\n")
                    append("$ts1,商户消费,美团外卖,牛肉面,支出,¥${Money.format(origAmt)},农业银行信用卡(1375),已退款￥${Money.format(partialRefundAmt)},${txId}PE1,M_PART_$txId,/\r\n")
                }.toByteArray(Charsets.UTF_8)

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val wxAcc = db.seedAccount("u_wx_cash", "零钱", AccountType.ASSET, 500_000L)
                val abcCc = db.seedAccount("u_abc_1375", "农业银行信用卡(1375)", AccountType.LIABILITY, 0L)

                val preview = fixture.importer.preview(wxCsv, "wechat-refunds.csv")
                preview.format shouldBe ImportBatchFormat.WECHAT_CSV
                val commit = fixture.importer.commit(preview, basics.ledgerId, skipDuplicates = true)

                // Full refund pair skips orphan refund cleanly; partial refund links to PE1; VALID1 stays intact.
                commit.batch.importedCount shouldBe 3
                commit.batch.skippedCount shouldBe 1
                commit.linkedRefundCount shouldBe 1
                db.txRepo.getAll().none { it.type == TransactionKind.INCOME }.shouldBeTrue()

                val expectedNetSpend = (origAmt - partialRefundAmt) + fullRefundAmt
                db.accountRepo.getById(wxAcc.id)!!.balanceCents shouldBe (500_000L - fullRefundAmt)
                db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe (origAmt - partialRefundAmt)

                val stats = fixture.stats.loadForPeriod(
                    basics.ledgerId,
                    com.evenau25.qingjian.domain.model.StatsPeriodType.MONTH,
                    Instant.ofEpochMilli(ts).atZone(shanghai).toLocalDate(),
                )
                stats.totalIncomeCents shouldBe 0L
                stats.netExpenseCents shouldBe expectedNetSpend

                // Re-importing the same CSV must produce 0 new rows and keep exact balances!
                val reimportPreview = fixture.importer.preview(wxCsv, "wechat-refunds.csv")
                val reimportCommit = fixture.importer.commit(reimportPreview, basics.ledgerId, skipDuplicates = true)
                reimportCommit.batch.importedCount shouldBe 0
                db.accountRepo.getById(wxAcc.id)!!.balanceCents shouldBe (500_000L - fullRefundAmt)
                db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe (origAmt - partialRefundAmt)

                // Undoing the import batch restores exact pre-import balances!
                fixture.importer.undoBatch(commit.batch.id).deletedTransactionCount shouldBe 3
                db.accountRepo.getById(wxAcc.id)!!.balanceCents shouldBe 500_000L
                db.accountRepo.getById(abcCc.id)!!.balanceCents shouldBe 0L

                // 2. Full-refund-only CSV imported into fresh DB -> 0 balance delta, 0 INCOME!
                val fullOnlyCsv = buildString {
                    append("微信支付账单明细\r\n----\r\n")
                    append("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\r\n")
                    append("$ts2,商户消费-退款,示例书店,精装书,收入,¥${Money.format(fullRefundAmt)},零钱,已存入零钱,${txId}OF_R,M_OF_$txId,/\r\n")
                    append("$ts1,商户消费,示例书店,精装书,支出,¥${Money.format(fullRefundAmt)},零钱,已全额退款,${txId}OF_E,M_OF_$txId,/\r\n")
                }.toByteArray(Charsets.UTF_8)
                val fullOnlyCommit = fixture.importer.commit(
                    fixture.importer.preview(fullOnlyCsv, "wechat-full-only.csv"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                fullOnlyCommit.batch.importedCount shouldBe 0
                db.txRepo.getAll().size shouldBe 0
                db.accountRepo.getById(wxAcc.id)!!.balanceCents shouldBe 500_000L
            }
        }

    @Test
    fun `P0-6 QingJian CSV end-to-end import preserves refundOfUid without externalTxId and reviewState with exact balance conservation`() =
        runBugProperty(
            bugId = "P0-6",
            testName = "qingjian_csv_round_trip_preserves_refund_of_uid_and_review_state",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
            ) { ts, rawOrigAmt, reviewExpAmt, transferAmt, merchant ->
                val origAmt = rawOrigAmt.coerceAtLeast(400L)
                val postedRefundAmt = (origAmt / 4L).coerceAtLeast(1L)
                val reviewRefundAmt = (origAmt / 4L).coerceAtLeast(1L)
                val reviewParentRefundAmt = (reviewExpAmt / 2L).coerceAtLeast(1L).coerceAtMost(reviewExpAmt)

                val clock = TestClockPort(ts, shanghai)
                val srcDb = FakeDomainDatabase()
                val src = srcDb.useCases(clock)
                val srcBasics = srcDb.seedBasicLedgerAndCategories()
                val srcWx = srcDb.seedAccount("src_wx", "微信零钱", AccountType.ASSET, 1_000_000L)
                val srcCard = srcDb.seedAccount("src_card", "信用花销", AccountType.LIABILITY, 200_000L)

                // 1. Populate source ledger: POSTED expense + POSTED refund (no externalTxId) + REVIEW refund on POSTED expense
                //    + REVIEW expense + REVIEW refund on REVIEW expense + POSTED transfer + REVIEW transfer.
                val expPosted = src.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("p06-exp-posted-$ts-$origAmt".toByteArray()).toString(),
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        categoryId = srcBasics.foodCategoryId,
                        accountId = srcWx.id,
                        merchant = merchant,
                        note = "手动支出无单号",
                        occurredAtMs = ts,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val refPosted = src.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("p06-ref-posted-$ts-$postedRefundAmt".toByteArray()).toString(),
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = postedRefundAmt,
                        categoryId = srcBasics.foodCategoryId,
                        accountId = srcWx.id,
                        refundOfId = expPosted.id,
                        merchant = merchant,
                        note = "手动关联退款无单号",
                        occurredAtMs = ts + 10_000L,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val refReviewOnPosted = src.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("p06-ref-review-on-posted-$ts-$reviewRefundAmt".toByteArray()).toString(),
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = reviewRefundAmt,
                        categoryId = srcBasics.foodCategoryId,
                        accountId = srcWx.id,
                        refundOfId = expPosted.id,
                        merchant = merchant,
                        note = "已入账支出上的待核对退款",
                        occurredAtMs = ts + 20_000L,
                        source = TransactionSource.NOTIFICATION,
                        origin = "bank:cmb",
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                )
                val expReview = src.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("p06-exp-review-$ts-$reviewExpAmt".toByteArray()).toString(),
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = reviewExpAmt,
                        categoryId = srcBasics.foodCategoryId,
                        accountId = srcWx.id,
                        merchant = "$merchant-待核对",
                        note = "待核对消费",
                        occurredAtMs = ts + 30_000L,
                        source = TransactionSource.OCR,
                        origin = "ocr:wechat",
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                )
                val refOnReview = src.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("p06-ref-on-review-$ts-$reviewParentRefundAmt".toByteArray()).toString(),
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = reviewParentRefundAmt,
                        categoryId = srcBasics.foodCategoryId,
                        accountId = srcWx.id,
                        refundOfId = expReview.id,
                        merchant = "$merchant-待核对",
                        note = "待核对支出上的退款",
                        occurredAtMs = ts + 40_000L,
                        source = TransactionSource.NOTIFICATION,
                        origin = "bank:cmb",
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                )
                val transferPosted = src.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("p06-tr-posted-$ts-$transferAmt".toByteArray()).toString(),
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.TRANSFER,
                        amountCents = transferAmt,
                        accountId = srcWx.id,
                        toAccountId = srcCard.id,
                        merchant = "已入账还款",
                        occurredAtMs = ts + 50_000L,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val transferReview = src.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("p06-tr-review-$ts-$transferAmt".toByteArray()).toString(),
                        ledgerId = srcBasics.ledgerId,
                        type = TransactionKind.TRANSFER,
                        amountCents = transferAmt,
                        accountId = srcWx.id,
                        toAccountId = srcCard.id,
                        merchant = "待核对还款",
                        occurredAtMs = ts + 60_000L,
                        source = TransactionSource.NOTIFICATION,
                        origin = "bank:cmb",
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                )

                val expectedWxBalance = srcDb.accountRepo.getById(srcWx.id)!!.balanceCents
                val expectedCardBalance = srcDb.accountRepo.getById(srcCard.id)!!.balanceCents
                expectedWxBalance shouldBe (1_000_000L - origAmt + postedRefundAmt - transferAmt)
                expectedCardBalance shouldBe (200_000L - transferAmt)

                // 2. Export via CsvExporter in Room's DESC order (refunds appear BEFORE their parent expenses).
                val srcLedgers = srcDb.ledgerRepo.getAll().associateBy { it.id }
                val srcAccounts = srcDb.accountRepo.getAll(includeArchived = true).associateBy { it.id }
                val srcCategories = srcDb.categoryRepo.getAll(includeArchived = true).associateBy { it.id }
                val srcTxsDesc = srcDb.txRepo.getAll().sortedByDescending { it.occurredAtMs }
                val srcUidById = srcTxsDesc.associate { it.id to it.uid }
                val exportRows = srcTxsDesc.map { tx ->
                    CsvExportRow(
                        uid = tx.uid,
                        occurredAtMs = tx.occurredAtMs,
                        kind = tx.type,
                        amountCents = tx.amountCents,
                        category = tx.categoryId?.let { srcCategories[it]?.name } ?: "其他",
                        accountName = tx.accountId?.let { srcAccounts[it]?.name }.orEmpty(),
                        toAccountName = tx.toAccountId?.let { srcAccounts[it]?.name }.orEmpty(),
                        merchant = tx.merchant,
                        note = tx.note,
                        source = tx.source.toCoreSource(),
                        origin = tx.origin,
                        transactionId = tx.externalTxId,
                        recordedAtMs = tx.createdAtMs,
                        timeExplicit = tx.timeExplicit,
                        ledgerName = srcLedgers[tx.ledgerId]?.name ?: "日常账本",
                        externalRefundId = if (tx.type == TransactionKind.REFUND) tx.externalRefundId else null,
                        discountCents = tx.discountCents,
                        refundOfUid = if (tx.type == TransactionKind.REFUND) tx.refundOfId?.let(srcUidById::get) else null,
                        reviewState = tx.reviewState.name,
                    )
                }
                val csvBytes = CsvExporter.exportToBytes(exportRows, shanghai)

                // 3. Import into a fresh empty DB: verify exact count, reviewState, refundOfId, and balances!
                val dstDb = FakeDomainDatabase()
                val dst = dstDb.useCases(clock)
                val dstBasics = dstDb.seedBasicLedgerAndCategories()
                val dstWx = dstDb.seedAccount("dst_wx", "微信零钱", AccountType.ASSET, 1_000_000L)
                val dstCard = dstDb.seedAccount("dst_card", "信用花销", AccountType.LIABILITY, 200_000L)

                val preview = dst.importer.preview(csvBytes, "qingjian-v24.csv")
                preview.format shouldBe ImportBatchFormat.QINGJIAN_CSV
                preview.errorCount shouldBe 0
                preview.duplicateCount shouldBe 0
                preview.newRowCount shouldBe 7

                val commit = dst.importer.commit(preview, dstBasics.ledgerId, skipDuplicates = true)
                commit.batch.importedCount shouldBe 7
                commit.batch.skippedCount shouldBe 0
                commit.linkedRefundCount shouldBe 3

                val impExpPosted = dstDb.txRepo.getByUid(expPosted.uid)!!
                val impRefPosted = dstDb.txRepo.getByUid(refPosted.uid)!!
                val impRefReviewOnPosted = dstDb.txRepo.getByUid(refReviewOnPosted.uid)!!
                val impExpReview = dstDb.txRepo.getByUid(expReview.uid)!!
                val impRefOnReview = dstDb.txRepo.getByUid(refOnReview.uid)!!
                val impTrPosted = dstDb.txRepo.getByUid(transferPosted.uid)!!
                val impTrReview = dstDb.txRepo.getByUid(transferReview.uid)!!

                impExpPosted.reviewState shouldBe TransactionReviewState.POSTED
                impRefPosted.reviewState shouldBe TransactionReviewState.POSTED
                impRefPosted.refundOfId shouldBe impExpPosted.id

                impRefReviewOnPosted.reviewState shouldBe TransactionReviewState.REVIEW
                impRefReviewOnPosted.refundOfId shouldBe impExpPosted.id
                impRefReviewOnPosted.accountEffectCents shouldBe 0L

                impExpReview.reviewState shouldBe TransactionReviewState.REVIEW
                impExpReview.accountEffectCents shouldBe 0L
                impRefOnReview.reviewState shouldBe TransactionReviewState.REVIEW
                impRefOnReview.refundOfId shouldBe impExpReview.id
                impRefOnReview.accountEffectCents shouldBe 0L

                impTrPosted.reviewState shouldBe TransactionReviewState.POSTED
                impTrReview.reviewState shouldBe TransactionReviewState.REVIEW
                impTrReview.accountEffectCents shouldBe 0L
                impTrReview.toAccountEffectCents shouldBe 0L

                dstDb.accountRepo.getById(dstWx.id)!!.balanceCents shouldBe expectedWxBalance
                dstDb.accountRepo.getById(dstCard.id)!!.balanceCents shouldBe expectedCardBalance

                // 4. Re-importing the exact same CSV detects all 7 as duplicates; undo restores initial balances.
                val dupPreview = dst.importer.preview(csvBytes, "qingjian-v24.csv")
                dupPreview.duplicateCount shouldBe 7
                dupPreview.newRowCount shouldBe 0
                val dupCommit = dst.importer.commit(dupPreview, dstBasics.ledgerId, skipDuplicates = true)
                dupCommit.batch.importedCount shouldBe 0
                dupCommit.batch.duplicateCount shouldBe 7

                val undo = dst.importer.undoBatch(commit.batch.id)
                undo.found.shouldBeTrue()
                undo.deletedTransactionCount shouldBe 7
                dstDb.txRepo.getAll().isEmpty().shouldBeTrue()
                dstDb.accountRepo.getById(dstWx.id)!!.balanceCents shouldBe 1_000_000L
                dstDb.accountRepo.getById(dstCard.id)!!.balanceCents shouldBe 200_000L

                // 5. Invariant guardrail: REVIEW parent + POSTED refund in CSV downgrades refund to REVIEW (never throws).
                val guardCsv = CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "p06-guard-ref-$ts",
                            occurredAtMs = ts + 5_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = reviewParentRefundAmt,
                            category = "餐饮美食",
                            accountName = "微信零钱",
                            merchant = merchant,
                            recordedAtMs = ts + 5_000L,
                            refundOfUid = "p06-guard-exp-$ts",
                            reviewState = CsvCodecSupport.REVIEW_STATE_POSTED,
                        ),
                        CsvExportRow(
                            uid = "p06-guard-exp-$ts",
                            occurredAtMs = ts,
                            kind = TransactionKind.EXPENSE,
                            amountCents = reviewExpAmt,
                            category = "餐饮美食",
                            accountName = "微信零钱",
                            merchant = merchant,
                            recordedAtMs = ts,
                            reviewState = CsvCodecSupport.REVIEW_STATE_REVIEW,
                        ),
                    ),
                    shanghai,
                )
                val guardCommit = dst.importer.commit(
                    dst.importer.preview(guardCsv, "guard.csv"),
                    dstBasics.ledgerId,
                    skipDuplicates = true,
                )
                guardCommit.batch.importedCount shouldBe 2
                dstDb.txRepo.getByUid("p06-guard-exp-$ts")!!.reviewState shouldBe TransactionReviewState.REVIEW
                dstDb.txRepo.getByUid("p06-guard-ref-$ts")!!.reviewState shouldBe TransactionReviewState.REVIEW
                dstDb.accountRepo.getById(dstWx.id)!!.balanceCents shouldBe 1_000_000L

                // 6. JSON backup imported via ImportBillsUseCase also preserves REVIEW state without altering balance.
                val jsonBytes = src.backup.exportJson(appVersion = "1.2.1").toByteArray(Charsets.UTF_8)
                val jsonDb = FakeDomainDatabase()
                val jsonFixture = jsonDb.useCases(clock)
                val jsonBasics = jsonDb.seedBasicLedgerAndCategories()
                val jsonWx = jsonDb.seedAccount("json_wx", "微信零钱", AccountType.ASSET, 1_000_000L)
                val jsonCard = jsonDb.seedAccount("json_card", "信用花销", AccountType.LIABILITY, 200_000L)
                val jsonCommit = jsonFixture.importer.commit(
                    jsonFixture.importer.preview(jsonBytes, "backup.json"),
                    jsonBasics.ledgerId,
                    skipDuplicates = true,
                )
                jsonCommit.batch.importedCount shouldBe 7
                jsonDb.txRepo.getByUid(expReview.uid)!!.reviewState shouldBe TransactionReviewState.REVIEW
                jsonDb.txRepo.getByUid(refReviewOnPosted.uid)!!.reviewState shouldBe TransactionReviewState.REVIEW
                jsonDb.txRepo.getByUid(transferReview.uid)!!.reviewState shouldBe TransactionReviewState.REVIEW
                jsonDb.accountRepo.getById(jsonWx.id)!!.balanceCents shouldBe expectedWxBalance
                jsonDb.accountRepo.getById(jsonCard.id)!!.balanceCents shouldBe expectedCardBalance
            }

            // 7. Legacy 21-col & 22-col QingJian CSV (without 关联原单UID / 复核状态) still imports cleanly as POSTED.
            val legacyClock = TestClockPort(1_750_000_000_000L, shanghai)
            val legacyDb = FakeDomainDatabase()
            val legacyFixture = legacyDb.useCases(legacyClock)
            val legacyBasics = legacyDb.seedBasicLedgerAndCategories()
            val legacyWx = legacyDb.seedAccount("leg_wx", "微信零钱", AccountType.ASSET, 100_000L)
            val legacy22Header = CsvCodecSupport.QINGJIAN_REQUIRED_HEADER + "优惠金额"
            val legacy22Bytes = buildString {
                append(CsvCodecSupport.UTF8_BOM)
                append(CsvCodecSupport.formatCsvRow(legacy22Header)).append("\r\n")
                append(
                    CsvCodecSupport.formatCsvRow(
                        listOf(
                            "2026-06-15 12:00:00", "日常账本", "支出", "餐饮美食", "35.00", "CNY",
                            "微信零钱", "", "旧版22列商户", "", "p06-legacy-22-uid", "",
                            "手动记账", "manual", "2026-06-15 12:00:00", "交易时间",
                            "", "", "", "", "", "5.00",
                        ),
                    ),
                ).append("\r\n")
            }.toByteArray(Charsets.UTF_8)
            val legacyPreview = legacyFixture.importer.preview(legacy22Bytes, "legacy-22.csv")
            legacyPreview.errorCount shouldBe 0
            val legacyCommit = legacyFixture.importer.commit(legacyPreview, legacyBasics.ledgerId)
            legacyCommit.batch.importedCount shouldBe 1
            val legacyTx = legacyDb.txRepo.getByUid("p06-legacy-22-uid")!!
            legacyTx.reviewState shouldBe TransactionReviewState.POSTED
            legacyTx.discountCents shouldBe 500L
            legacyDb.accountRepo.getById(legacyWx.id)!!.balanceCents shouldBe (100_000L - 3_500L)
        }
}
