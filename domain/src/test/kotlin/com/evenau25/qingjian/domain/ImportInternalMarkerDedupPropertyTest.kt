/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BackupAccount
import com.evenau25.qingjian.core.bookkeeping.BackupLedger
import com.evenau25.qingjian.core.bookkeeping.BackupTransaction
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.property.checkAll
import org.junit.Test
import java.time.ZoneId
import java.util.UUID

/**
 * Regression tests for A01: internal status markers (`bank_confirmed/confirmed`) persisted in
 * `transaction_identities` must remain preserved on import/restore while NEVER polluting JSON
 * incremental import preview dedup, in-batch `seenIdentities`, DB dedup lookup, or duplicate
 * parent resolution (`findExistingExpenseForDuplicate` / `findExistingExpensesForDuplicatePreview`).
 */
class ImportInternalMarkerDedupPropertyTest {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val bankConfirmedMarker = TransactionIdentity(
        scope = TransactionIdentities.BANK_CONFIRMED_SCOPE,
        value = TransactionIdentities.BANK_CONFIRMED_VALUE,
    )

    private fun buildTwoExpensesAndRefundBackup(
        ts: Long,
        uidA: String,
        uidB: String,
        uidR: String,
        amountA: Long,
        amountB: Long,
        refundB: Long,
        merchantA: String,
        merchantB: String,
        identitiesA: List<TransactionIdentity>,
        identitiesB: List<TransactionIdentity>,
        txIdA: String? = null,
        txIdB: String? = null,
    ): ByteArray {
        val snapshot = QingJianBackupSnapshot(
            exportedAtMs = ts + 120_000L,
            ledgers = listOf(BackupLedger(id = "l1", name = "日常账本", isDefault = true)),
            accounts = listOf(
                BackupAccount(
                    id = "a1",
                    name = "示例储蓄卡(1375)",
                    type = AccountType.ASSET,
                    balanceCents = 500_000L - amountA - amountB + refundB,
                ),
            ),
            transactions = listOf(
                BackupTransaction(
                    uid = uidA,
                    ledgerId = "l1",
                    kind = TransactionKind.EXPENSE,
                    amountCents = amountA,
                    occurredAtMs = ts,
                    recordedAtMs = ts,
                    categoryName = "餐饮美食",
                    accountId = "a1",
                    merchant = merchantA,
                    source = Source.OCR,
                    origin = "payment_auto:com.tencent.mm",
                    transactionId = txIdA,
                ),
                BackupTransaction(
                    uid = uidB,
                    ledgerId = "l1",
                    kind = TransactionKind.EXPENSE,
                    amountCents = amountB,
                    occurredAtMs = ts + 30_000L,
                    recordedAtMs = ts + 30_000L,
                    categoryName = "餐饮美食",
                    accountId = "a1",
                    merchant = merchantB,
                    source = Source.OCR,
                    origin = "payment_auto:com.tencent.mm",
                    transactionId = txIdB,
                ),
                BackupTransaction(
                    uid = uidR,
                    ledgerId = "l1",
                    kind = TransactionKind.REFUND,
                    amountCents = refundB,
                    occurredAtMs = ts + 60_000L,
                    recordedAtMs = ts + 60_000L,
                    categoryName = "餐饮美食",
                    accountId = "a1",
                    refundOfUid = uidB,
                    merchant = merchantB,
                    source = Source.OCR,
                    origin = "payment_auto:com.tencent.mm",
                    transactionId = txIdB,
                ),
            ),
            transactionIdentities = mapOf(
                uidA to identitiesA,
                uidB to identitiesB,
            ),
        )
        return PlainBackupCodec.encode(snapshot).toByteArray(Charsets.UTF_8)
    }

    @Test
    fun `A01 empty DB imports multiple bank_confirmed expenses and links refund to B while preserving markers`() =
        runBugProperty(
            bugId = "A01",
            testName = "json_import_bank_confirmed_empty_db_and_reimport_idempotency",
            iterations = 20,
        ) { config ->
            // 1. Canonical A01 scenario: A=100.00, B=60.00, refund of B=10.00 -> net expense 150.00.
            run {
                val ts = 1_780_000_000_000L
                val initialBalance = 500_000L
                val uidA = "a01-canonical-exp-a"
                val uidB = "a01-canonical-exp-b"
                val uidR = "a01-canonical-ref-b"
                val jsonBytes = buildTwoExpensesAndRefundBackup(
                    ts = ts,
                    uidA = uidA,
                    uidB = uidB,
                    uidR = uidR,
                    amountA = 10_000L,
                    amountB = 6_000L,
                    refundB = 1_000L,
                    merchantA = "测试商户甲",
                    merchantB = "测试商户乙",
                    identitiesA = listOf(bankConfirmedMarker, TransactionIdentity("wechat", "WX_ORDER_A_1001")),
                    identitiesB = listOf(bankConfirmedMarker, TransactionIdentity("wechat", "WX_ORDER_B_2002")),
                    txIdA = "WX_ORDER_A_1001",
                    txIdB = "WX_ORDER_B_2002",
                )

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("a_card", "示例储蓄卡(1375)", AccountType.ASSET, initialBalance)

                val preview = fixture.importer.preview(jsonBytes, "a01-canonical.json")
                preview.format shouldBe ImportBatchFormat.QINGJIAN_BACKUP_JSON
                preview.duplicateCount shouldBe 0
                preview.newRowCount shouldBe 3
                preview.rows.none { it.isDuplicate }.shouldBeTrue()

                val commit = fixture.importer.commit(preview, basics.ledgerId, skipDuplicates = true)
                commit.batch.importedCount shouldBe 3
                commit.batch.duplicateCount shouldBe 0
                commit.batch.skippedCount shouldBe 0
                commit.linkedRefundCount shouldBe 1

                val importedA = db.txRepo.getByUid(uidA)!!
                val importedB = db.txRepo.getByUid(uidB)!!
                val importedR = db.txRepo.getByUid(uidR)!!
                importedR.refundOfId shouldBe importedB.id
                db.txRepo.getLinkedRefunds(importedA.id).isEmpty().shouldBeTrue()
                db.txRepo.getLinkedRefunds(importedB.id).map { it.uid } shouldBe listOf(uidR)
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (initialBalance - 15_000L)

                // Both A and B MUST keep bank_confirmed/confirmed persisted in DB.
                db.identityRepo.getByTransactionId(importedA.id) shouldContain bankConfirmedMarker
                db.identityRepo.getByTransactionId(importedB.id) shouldContain bankConfirmedMarker

                // Re-importing the exact same JSON file adds 0 rows.
                val rePreview = fixture.importer.preview(jsonBytes, "a01-canonical.json")
                rePreview.duplicateCount shouldBe 3
                rePreview.newRowCount shouldBe 0
                val reCommit = fixture.importer.commit(rePreview, basics.ledgerId, skipDuplicates = true)
                reCommit.batch.importedCount shouldBe 0
                reCommit.batch.duplicateCount shouldBe 3
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (initialBalance - 15_000L)
            }

            // 2. Property check: expenses carrying ONLY bank_confirmed/confirmed (no externalTxId) also never collide.
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
            ) { ts, rawA, rawB ->
                val amountA = rawA.coerceAtLeast(100L)
                val amountB = rawB.coerceAtLeast(100L)
                val refundB = (amountB / 3L).coerceAtLeast(1L).coerceAtMost(amountB)
                val initialBalance = 10_000_000L
                val uidA = UUID.nameUUIDFromBytes("a01-prop-a-$ts-$amountA".toByteArray()).toString()
                val uidB = UUID.nameUUIDFromBytes("a01-prop-b-$ts-$amountB".toByteArray()).toString()
                val uidR = UUID.nameUUIDFromBytes("a01-prop-r-$ts-$refundB".toByteArray()).toString()

                val jsonBytes = buildTwoExpensesAndRefundBackup(
                    ts = ts,
                    uidA = uidA,
                    uidB = uidB,
                    uidR = uidR,
                    amountA = amountA,
                    amountB = amountB,
                    refundB = refundB,
                    merchantA = "商户A",
                    merchantB = "商户B",
                    identitiesA = listOf(bankConfirmedMarker),
                    identitiesB = listOf(bankConfirmedMarker),
                )

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("a_card", "示例储蓄卡(1375)", AccountType.ASSET, initialBalance)

                val preview = fixture.importer.preview(jsonBytes, "a01-marker-only.json")
                preview.duplicateCount shouldBe 0
                preview.newRowCount shouldBe 3

                val commit = fixture.importer.commit(preview, basics.ledgerId, skipDuplicates = true)
                commit.batch.importedCount shouldBe 3
                commit.batch.duplicateCount shouldBe 0
                commit.linkedRefundCount shouldBe 1

                val importedA = db.txRepo.getByUid(uidA)!!
                val importedB = db.txRepo.getByUid(uidB)!!
                val importedR = db.txRepo.getByUid(uidR)!!
                importedR.refundOfId shouldBe importedB.id
                db.identityRepo.getByTransactionId(importedA.id) shouldContain bankConfirmedMarker
                db.identityRepo.getByTransactionId(importedB.id) shouldContain bankConfirmedMarker
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (initialBalance - amountA - amountB + refundB)

                val reCommit = fixture.importer.commit(
                    fixture.importer.preview(jsonBytes, "a01-marker-only.json"),
                    basics.ledgerId,
                    skipDuplicates = true,
                )
                reCommit.batch.importedCount shouldBe 0
                reCommit.batch.duplicateCount shouldBe 3
            }
        }

    @Test
    fun `A01 pre-seeded DB with existing bank_confirmed expense still imports new bank_confirmed expenses and links refund to B`() =
        runBugProperty(
            bugId = "A01",
            testName = "json_import_with_preexisting_bank_confirmed_expense",
            iterations = 20,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticNumericTxId(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawA, rawB, id1, rawId2 ->
                val txIdA = "TXA_$id1"
                val txIdB = if ("TXB_$rawId2" == txIdA) "TXB_${rawId2}9" else "TXB_$rawId2"
                val amountA = rawA.coerceAtLeast(100L)
                val amountB = rawB.coerceAtLeast(100L)
                val refundB = (amountB / 4L).coerceAtLeast(1L).coerceAtMost(amountB)
                val initialBalance = 10_000_000L

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("a_card", "示例储蓄卡(1375)", AccountType.ASSET, initialBalance)

                // Pre-existing 3rd bank-confirmed expense C already persisted in target DB.
                val existingC = fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("a01-existing-c-$ts-$id1".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 8_800L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "已存在银行确认商户C",
                        occurredAtMs = ts - 60_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        identities = listOf(bankConfirmedMarker, TransactionIdentity("wechat", "EXISTING_C_$id1")),
                    ),
                )
                val balanceAfterC = db.accountRepo.getById(acc.id)!!.balanceCents

                val uidA = UUID.nameUUIDFromBytes("a01-pre-a-$ts-$txIdA".toByteArray()).toString()
                val uidB = UUID.nameUUIDFromBytes("a01-pre-b-$ts-$txIdB".toByteArray()).toString()
                val uidR = UUID.nameUUIDFromBytes("a01-pre-r-$ts-$txIdB".toByteArray()).toString()
                val jsonBytes = buildTwoExpensesAndRefundBackup(
                    ts = ts,
                    uidA = uidA,
                    uidB = uidB,
                    uidR = uidR,
                    amountA = amountA,
                    amountB = amountB,
                    refundB = refundB,
                    merchantA = "导入商户A",
                    merchantB = "导入商户B",
                    identitiesA = listOf(bankConfirmedMarker, TransactionIdentity("wechat", txIdA)),
                    identitiesB = listOf(bankConfirmedMarker, TransactionIdentity("wechat", txIdB)),
                    txIdA = txIdA,
                    txIdB = txIdB,
                )

                val preview = fixture.importer.preview(jsonBytes, "a01-preseeded.json")
                preview.duplicateCount shouldBe 0
                preview.newRowCount shouldBe 3
                preview.rows.none { it.isDuplicate }.shouldBeTrue()

                val commit = fixture.importer.commit(preview, basics.ledgerId, skipDuplicates = true)
                commit.batch.importedCount shouldBe 3
                commit.batch.duplicateCount shouldBe 0
                commit.linkedRefundCount shouldBe 1

                val importedA = db.txRepo.getByUid(uidA)!!
                val importedB = db.txRepo.getByUid(uidB)!!
                val importedR = db.txRepo.getByUid(uidR)!!
                importedR.refundOfId shouldBe importedB.id
                db.txRepo.getLinkedRefunds(existingC.id).isEmpty().shouldBeTrue()
                db.txRepo.getLinkedRefunds(importedA.id).isEmpty().shouldBeTrue()
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (balanceAfterC - amountA - amountB + refundB)

                // All three expenses preserve bank_confirmed/confirmed in DB.
                db.identityRepo.getByTransactionId(existingC.id) shouldContain bankConfirmedMarker
                db.identityRepo.getByTransactionId(importedA.id) shouldContain bankConfirmedMarker
                db.identityRepo.getByTransactionId(importedB.id) shouldContain bankConfirmedMarker
            }
        }

    @Test
    fun `A01 real duplicate with bank_confirmed marker never pulls earlier unrelated bank_confirmed expense in preview or commit`() =
        runBugProperty(
            bugId = "A01",
            testName = "real_duplicate_lookup_ignores_internal_marker_in_preview_and_commit",
            iterations = 20,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawAmt, txId ->
                val amountB = rawAmt.coerceAtLeast(300L)
                val r1Amt = 100L
                val r2Amt = 100L
                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("a_card", "示例储蓄卡(1375)", AccountType.ASSET, 10_000_000L)

                // 1. Insert unrelated expense C FIRST (lowest txId in DB) carrying bank_confirmed/confirmed.
                val unrelatedC = fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("a01-unrelated-c-$ts-$txId".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amountB + 5_000L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "无关早先银行确认单C",
                        occurredAtMs = ts - 120_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        identities = listOf(bankConfirmedMarker),
                    ),
                )

                // 2. Insert real local expense B_local (higher txId) with wechat/txId + bank_confirmed + persisted refund R1.
                val localB = fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("a01-local-b-$ts-$txId".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amountB,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "真实原单B",
                        occurredAtMs = ts,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        externalTxId = txId,
                        identities = listOf(bankConfirmedMarker, TransactionIdentity("wechat", txId)),
                    ),
                )
                fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("a01-local-r1-$ts-$txId".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = r1Amt,
                        accountId = acc.id,
                        refundOfId = localB.id,
                        merchant = "真实原单B",
                        occurredAtMs = ts + 10_000L,
                        source = TransactionSource.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        externalTxId = txId,
                        externalRefundId = "REF1_$txId",
                    ),
                )

                // 3. JSON backup has B_json (different UID, bank_confirmed listed FIRST before wechat/txId),
                //    duplicate refund R1_json (same externalRefundId), and genuinely new partial refund R2_json.
                val uidBJson = UUID.nameUUIDFromBytes("a01-json-b-$ts-$txId".toByteArray()).toString()
                val uidR1Json = UUID.nameUUIDFromBytes("a01-json-r1-$ts-$txId".toByteArray()).toString()
                val uidR2Json = UUID.nameUUIDFromBytes("a01-json-r2-$ts-$txId".toByteArray()).toString()
                val snapshot = QingJianBackupSnapshot(
                    exportedAtMs = ts + 90_000L,
                    ledgers = listOf(BackupLedger(id = "l1", name = "日常账本", isDefault = true)),
                    accounts = listOf(BackupAccount(id = "a1", name = "示例储蓄卡(1375)", type = AccountType.ASSET, balanceCents = 10_000_000L)),
                    transactions = listOf(
                        BackupTransaction(
                            uid = uidBJson,
                            ledgerId = "l1",
                            kind = TransactionKind.EXPENSE,
                            amountCents = amountB,
                            occurredAtMs = ts,
                            recordedAtMs = ts,
                            categoryName = "餐饮美食",
                            accountId = "a1",
                            merchant = "真实原单B",
                            source = Source.OCR,
                            origin = "payment_auto:com.tencent.mm",
                            transactionId = txId,
                        ),
                        BackupTransaction(
                            uid = uidR1Json,
                            ledgerId = "l1",
                            kind = TransactionKind.REFUND,
                            amountCents = r1Amt,
                            occurredAtMs = ts + 10_000L,
                            recordedAtMs = ts + 10_000L,
                            categoryName = "餐饮美食",
                            accountId = "a1",
                            refundOfUid = uidBJson,
                            merchant = "真实原单B",
                            source = Source.OCR,
                            origin = "payment_auto:com.tencent.mm",
                            externalRefundId = "REF1_$txId",
                        ),
                        BackupTransaction(
                            uid = uidR2Json,
                            ledgerId = "l1",
                            kind = TransactionKind.REFUND,
                            amountCents = r2Amt,
                            occurredAtMs = ts + 20_000L,
                            recordedAtMs = ts + 20_000L,
                            categoryName = "餐饮美食",
                            accountId = "a1",
                            refundOfUid = uidBJson,
                            merchant = "真实原单B",
                            source = Source.OCR,
                            origin = "payment_auto:com.tencent.mm",
                            externalRefundId = "REF2_$txId",
                        ),
                    ),
                    transactionIdentities = mapOf(
                        uidBJson to listOf(bankConfirmedMarker, TransactionIdentity("wechat", txId)),
                    ),
                )
                val jsonBytes = PlainBackupCodec.encode(snapshot).toByteArray(Charsets.UTF_8)

                // Preview: B_json & R1_json MUST be duplicates, R2_json MUST be new.
                // (Proves findExistingExpensesForDuplicatePreview does NOT pull unrelatedC into parents!)
                val preview = fixture.importer.preview(jsonBytes, "a01-real-dup.json")
                preview.duplicateCount shouldBe 2
                preview.newRowCount shouldBe 1
                preview.rows.single { it.uid == uidBJson }.isDuplicate.shouldBeTrue()
                preview.rows.single { it.uid == uidR1Json }.isDuplicate.shouldBeTrue()
                preview.rows.single { it.uid == uidR2Json }.isDuplicate.shouldBeFalse()

                // Commit: skips B_json & R1_json, imports R2_json linked to localB (NEVER unrelatedC!).
                val commit = fixture.importer.commit(preview, basics.ledgerId, skipDuplicates = true)
                commit.batch.importedCount shouldBe 1
                commit.batch.duplicateCount shouldBe 2
                commit.batch.skippedCount shouldBe 0
                commit.linkedRefundCount shouldBe 1

                val importedR2 = db.txRepo.getByUid(uidR2Json)!!
                importedR2.refundOfId shouldBe localB.id
                db.txRepo.getLinkedRefunds(unrelatedC.id).isEmpty().shouldBeTrue()
                db.txRepo.getLinkedRefunds(localB.id).map { it.externalRefundId }.toSet() shouldBe
                    setOf("REF1_$txId", "REF2_$txId")

                // 4. Cross-ledger guard: importing a duplicate UID from Ledger 1 into Ledger 2 must NEVER
                //    fall through bank_confirmed/confirmed to hijack an unrelated expense in Ledger 2.
                val ledger2Id = db.ledgerRepo.upsert(Ledger(uid = "ledger_second", name = "第二账本", isDefault = false))
                val ledger2C = fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("a01-l2-c-$ts-$txId".toByteArray()).toString(),
                        ledgerId = ledger2Id,
                        type = TransactionKind.EXPENSE,
                        amountCents = amountB + 2_000L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "第二账本无关单",
                        occurredAtMs = ts,
                        identities = listOf(bankConfirmedMarker),
                    ),
                )
                val crossRefUid = UUID.nameUUIDFromBytes("a01-cross-ref-$ts-$txId".toByteArray()).toString()
                val crossSnapshot = QingJianBackupSnapshot(
                    exportedAtMs = ts + 100_000L,
                    ledgers = listOf(BackupLedger(id = "l1", name = "日常账本", isDefault = true)),
                    accounts = listOf(BackupAccount(id = "a1", name = "示例储蓄卡(1375)", type = AccountType.ASSET, balanceCents = 10_000_000L)),
                    transactions = listOf(
                        BackupTransaction(
                            uid = localB.uid,
                            ledgerId = "l1",
                            kind = TransactionKind.EXPENSE,
                            amountCents = amountB,
                            occurredAtMs = ts,
                            recordedAtMs = ts,
                            categoryName = "餐饮美食",
                            accountId = "a1",
                            merchant = "真实原单B",
                        ),
                        BackupTransaction(
                            uid = crossRefUid,
                            ledgerId = "l1",
                            kind = TransactionKind.REFUND,
                            amountCents = 50L,
                            occurredAtMs = ts + 30_000L,
                            recordedAtMs = ts + 30_000L,
                            categoryName = "餐饮美食",
                            accountId = "a1",
                            refundOfUid = localB.uid,
                            merchant = "真实原单B",
                        ),
                    ),
                    transactionIdentities = mapOf(localB.uid to listOf(bankConfirmedMarker)),
                )
                val crossBytes = PlainBackupCodec.encode(crossSnapshot).toByteArray(Charsets.UTF_8)
                val crossCommit = fixture.importer.commit(
                    fixture.importer.preview(crossBytes, "a01-cross-ledger.json"),
                    ledger2Id,
                    skipDuplicates = true,
                )
                crossCommit.batch.importedCount shouldBe 0
                crossCommit.batch.duplicateCount shouldBe 1
                crossCommit.batch.skippedCount shouldBe 1
                db.txRepo.getLinkedRefunds(ledger2C.id).isEmpty().shouldBeTrue()
            }
        }
}
