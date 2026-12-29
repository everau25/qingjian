/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

/**
 * R16 pure-JVM domain regression tests verifying QingJian CSV / JSON incremental import
 * preserves historical `recordedAtMs` (`录入时间ISO` / `录入时间`) on `Transaction.createdAtMs`
 * across all 4 transaction kinds, cross-timezone & DST fall-back boundaries, legacy 21-col CSV,
 * and blank/malformed ISO columns while keeping 3rd-party imports and non-import paths on `clock.nowMillis()`.
 */
class ImportRecordedAtRoundTripR2Test {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val utc: ZoneId = ZoneId.of("UTC")
    private val newYork: ZoneId = ZoneId.of("America/New_York")

    @Test
    fun `R16 QingJian CSV import preserves distinct occurredAtMs and recordedAtMs across all 4 kinds, cross-timezone, and DST fall-back`() =
        runBugProperty(
            bugId = "R16",
            testName = "qingjian_csv_import_preserves_recorded_at_all_kinds_and_dst",
            iterations = 1,
        ) { _ ->
            val importClockMs = 1_760_000_000_000L

            // 1. Export all 4 kinds (+ inline refund expense) in UTC+8 with non-zero ms occurredAtMs & recordedAtMs,
            //    then import into an empty ledger in UTC with a much later fixture clock.
            val expOccurred = ZonedDateTime.of(2025, 1, 1, 0, 15, 30, 123_000_000, shanghai).toInstant().toEpochMilli()
            val expRecorded = expOccurred + 2_333L
            val incOccurred = expOccurred + 3_600_000L + 456L
            val incRecorded = incOccurred + 8_111L
            val trfOccurred = expOccurred + 7_200_000L + 789L
            val trfRecorded = trfOccurred + 4_222L
            val refOccurred = expOccurred + 10_800_000L + 321L
            val refRecorded = refOccurred + 1_654L
            val inlineOccurred = expOccurred + 14_400_000L + 111L
            val inlineRecorded = inlineOccurred + 9_888L

            val expUid = "r16-exp-uid"
            val incUid = "r16-inc-uid"
            val trfUid = "r16-trf-uid"
            val refUid = "r16-ref-uid"
            val inlineUid = "r16-inline-uid"
            val inlineChildUid = UUID.nameUUIDFromBytes("qingjian:import-refund:$inlineUid".toByteArray(Charsets.UTF_8)).toString()

            val originalRows = listOf(
                CsvExportRow(
                    uid = expUid,
                    occurredAtMs = expOccurred,
                    kind = TransactionKind.EXPENSE,
                    amountCents = 8_000L,
                    category = "餐饮美食",
                    accountName = "微信零钱",
                    merchant = "跨时区咖啡",
                    note = "主支出",
                    source = Source.OCR,
                    origin = "payment_auto:com.tencent.mm",
                    recordedAtMs = expRecorded,
                    discountCents = 500L,
                ),
                CsvExportRow(
                    uid = incUid,
                    occurredAtMs = incOccurred,
                    kind = TransactionKind.INCOME,
                    amountCents = 25_000L,
                    category = "工资",
                    accountName = "招商银行",
                    merchant = "报销入账",
                    note = "收入记录",
                    source = Source.MANUAL,
                    recordedAtMs = incRecorded,
                ),
                CsvExportRow(
                    uid = trfUid,
                    occurredAtMs = trfOccurred,
                    kind = TransactionKind.TRANSFER,
                    amountCents = 10_000L,
                    category = "",
                    accountName = "招商银行",
                    toAccountName = "微信零钱",
                    merchant = "",
                    note = "零钱充值",
                    source = Source.MANUAL,
                    recordedAtMs = trfRecorded,
                ),
                CsvExportRow(
                    uid = refUid,
                    occurredAtMs = refOccurred,
                    kind = TransactionKind.REFUND,
                    amountCents = 2_000L,
                    category = "餐饮美食",
                    accountName = "微信零钱",
                    merchant = "跨时区咖啡",
                    note = "部分退款",
                    source = Source.NOTIFICATION,
                    recordedAtMs = refRecorded,
                    refundOfUid = expUid,
                    externalRefundId = "ref-r16-001",
                ),
                CsvExportRow(
                    uid = inlineUid,
                    occurredAtMs = inlineOccurred,
                    kind = TransactionKind.EXPENSE,
                    amountCents = 3_000L,
                    category = "餐饮美食",
                    accountName = "微信零钱",
                    merchant = "内联退款商户",
                    note = "历史内联退款",
                    source = Source.OCR,
                    recordedAtMs = inlineRecorded,
                    refund = RefundInfo(
                        provider = "wechat",
                        originalAmountCents = 5_000L,
                        refundedCents = 2_000L,
                        mode = "single",
                        refundId = "wx-inline-r16",
                    ),
                ),
            )
            val exportedBytes = CsvExporter.exportToBytes(originalRows, zoneId = shanghai)

            val utcDb = FakeDomainDatabase()
            val utcFixture = utcDb.useCases(TestClockPort(initialEpochMs = importClockMs, zone = utc))
            val utcBasics = utcDb.seedBasicLedgerAndCategories()
            utcDb.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 500_000L)
            utcDb.seedAccount("u_cmb", "招商银行", AccountType.ASSET, 500_000L)

            val preview = utcFixture.importer.previewStream(ByteArrayInputStream(exportedBytes), "qingjian-r16.csv")
            preview.format shouldBe ImportBatchFormat.QINGJIAN_CSV
            preview.errorCount shouldBe 0
            preview.rows shouldHaveSize 5

            val summary = utcFixture.importer.commit(preview, utcBasics.ledgerId, skipDuplicates = true)
            summary.batch.importedCount shouldBe 6
            summary.linkedRefundCount shouldBe 2

            val expectedTimesByUid = mapOf(
                expUid to (expOccurred to expRecorded),
                incUid to (incOccurred to incRecorded),
                trfUid to (trfOccurred to trfRecorded),
                refUid to (refOccurred to refRecorded),
                inlineUid to (inlineOccurred to inlineRecorded),
                inlineChildUid to (inlineOccurred to inlineRecorded),
            )
            for ((uid, expectedPair) in expectedTimesByUid) {
                val tx = utcDb.txRepo.getByUid(uid).shouldNotBeNull()
                tx.occurredAtMs shouldBe expectedPair.first
                tx.createdAtMs shouldBe expectedPair.second
                tx.updatedAtMs shouldBe importClockMs
            }

            // Re-export from committed DB rows and compare both ISO columns against original epoch ms.
            val accountsById = utcDb.accountRepo.getAll(includeArchived = true).associateBy { it.id }
            val catsById = utcDb.categoryRepo.getAll(includeArchived = true).associateBy { it.id }
            val allPersisted = utcDb.txRepo.getAll()
            val uidById = allPersisted.associate { it.id to it.uid }
            val reExportBytes = CsvExporter.exportToBytes(
                rows = allPersisted.map { tx ->
                    CsvExportRow(
                        uid = tx.uid,
                        occurredAtMs = tx.occurredAtMs,
                        kind = tx.type,
                        amountCents = tx.amountCents,
                        category = tx.categoryId?.let { catsById[it]?.name } ?: "其他",
                        accountName = tx.accountId?.let { accountsById[it]?.name }.orEmpty(),
                        toAccountName = tx.toAccountId?.let { accountsById[it]?.name }.orEmpty(),
                        merchant = tx.merchant,
                        note = tx.note,
                        source = tx.source.toCoreSource(),
                        origin = tx.origin,
                        transactionId = tx.externalTxId,
                        recordedAtMs = tx.createdAtMs,
                        timeExplicit = tx.timeExplicit,
                        externalRefundId = tx.externalRefundId,
                        discountCents = tx.discountCents,
                        refundOfUid = tx.refundOfId?.let(uidById::get),
                        reviewState = tx.reviewState.name,
                    )
                },
                zoneId = utc,
            )
            val reExportIso = parseIsoColumnsByUid(reExportBytes)
            for ((uid, expectedPair) in expectedTimesByUid) {
                reExportIso[uid] shouldBe expectedPair
            }

            // 2. DST fall-back in America/New_York (EDT -04:00 vs EST -05:00) for both occurredAtMs and recordedAtMs.
            val edtOccurred = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 123_000_000, ZoneOffset.ofHours(-4)).toInstant().toEpochMilli()
            val edtRecorded = ZonedDateTime.of(2026, 11, 1, 1, 31, 5, 456_000_000, ZoneOffset.ofHours(-4)).toInstant().toEpochMilli()
            val estOccurred = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 123_000_000, ZoneOffset.ofHours(-5)).toInstant().toEpochMilli()
            val estRecorded = ZonedDateTime.of(2026, 11, 1, 1, 31, 5, 456_000_000, ZoneOffset.ofHours(-5)).toInstant().toEpochMilli()

            val dstCsv = CsvExporter.exportToBytes(
                rows = listOf(
                    CsvExportRow(
                        uid = "r16-dst-edt",
                        occurredAtMs = edtOccurred,
                        kind = TransactionKind.EXPENSE,
                        amountCents = 1_500L,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = "DST-EDT",
                        recordedAtMs = edtRecorded,
                    ),
                    CsvExportRow(
                        uid = "r16-dst-est",
                        occurredAtMs = estOccurred,
                        kind = TransactionKind.EXPENSE,
                        amountCents = 2_500L,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = "DST-EST",
                        recordedAtMs = estRecorded,
                    ),
                ),
                zoneId = newYork,
            )

            val nyDb = FakeDomainDatabase()
            val nyFixture = nyDb.useCases(TestClockPort(initialEpochMs = importClockMs, zone = newYork))
            val nyBasics = nyDb.seedBasicLedgerAndCategories()
            nyDb.seedAccount("u_ny_wx", "微信零钱", AccountType.ASSET, 500_000L)

            val dstPreview = nyFixture.importer.previewStream(ByteArrayInputStream(dstCsv), "qingjian-dst.csv")
            dstPreview.errorCount shouldBe 0
            nyFixture.importer.commit(dstPreview, nyBasics.ledgerId, skipDuplicates = true).batch.importedCount shouldBe 2

            val savedEdt = nyDb.txRepo.getByUid("r16-dst-edt").shouldNotBeNull()
            val savedEst = nyDb.txRepo.getByUid("r16-dst-est").shouldNotBeNull()
            savedEdt.occurredAtMs shouldBe edtOccurred
            savedEdt.createdAtMs shouldBe edtRecorded
            savedEst.occurredAtMs shouldBe estOccurred
            savedEst.createdAtMs shouldBe estRecorded
            (savedEst.createdAtMs - savedEdt.createdAtMs) shouldBe 3_600_000L
        }

    @Test
    fun `R16 QingJian JSON incremental import preserves historical recordedAtMs across all 4 kinds`() =
        runBugProperty(
            bugId = "R16",
            testName = "qingjian_json_incremental_import_preserves_recorded_at",
            iterations = 1,
        ) { _ ->
            val srcClock = TestClockPort(initialEpochMs = 1_735_700_000_111L, zone = shanghai)
            val srcDb = FakeDomainDatabase()
            val srcFixture = srcDb.useCases(srcClock)
            val srcBasics = srcDb.seedBasicLedgerAndCategories()
            val wx = srcDb.seedAccount("u_src_wx", "微信零钱", AccountType.ASSET, 500_000L)
            val card = srcDb.seedAccount("u_src_card", "招商银行", AccountType.ASSET, 500_000L)

            val expRecMs = 1_735_704_002_456L
            srcClock.setNow(expRecMs)
            val expTx = srcFixture.commit.add(
                TransactionDraft(
                    uid = "r16-json-exp",
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 6_000L,
                    categoryId = srcBasics.foodCategoryId,
                    accountId = wx.id,
                    merchant = "JSON支出",
                    occurredAtMs = 1_735_704_000_123L,
                ),
            )

            val incRecMs = 1_735_708_005_789L
            srcClock.setNow(incRecMs)
            srcFixture.commit.add(
                TransactionDraft(
                    uid = "r16-json-inc",
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.INCOME,
                    amountCents = 12_000L,
                    categoryId = srcBasics.fallbackIncomeCategoryId,
                    accountId = card.id,
                    merchant = "JSON收入",
                    occurredAtMs = 1_735_708_001_234L,
                ),
            )

            val trfRecMs = 1_735_712_009_321L
            srcClock.setNow(trfRecMs)
            srcFixture.commit.add(
                TransactionDraft(
                    uid = "r16-json-trf",
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.TRANSFER,
                    amountCents = 4_000L,
                    accountId = card.id,
                    toAccountId = wx.id,
                    occurredAtMs = 1_735_712_003_456L,
                ),
            )

            val refRecMs = 1_735_716_012_654L
            srcClock.setNow(refRecMs)
            srcFixture.commit.add(
                TransactionDraft(
                    uid = "r16-json-ref",
                    ledgerId = srcBasics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 1_500L,
                    categoryId = srcBasics.foodCategoryId,
                    accountId = wx.id,
                    refundOfId = expTx.id,
                    merchant = "JSON支出",
                    occurredAtMs = 1_735_716_007_890L,
                ),
            )

            val jsonBytes = srcFixture.backup.exportJson("1.3.0").toByteArray(Charsets.UTF_8)

            val importClockMs = 1_770_000_000_000L
            val dstDb = FakeDomainDatabase()
            val dstFixture = dstDb.useCases(TestClockPort(initialEpochMs = importClockMs, zone = utc))
            val dstBasics = dstDb.seedBasicLedgerAndCategories()

            val preview = dstFixture.importer.previewStream(ByteArrayInputStream(jsonBytes), "backup-r16.json")
            preview.format shouldBe ImportBatchFormat.QINGJIAN_BACKUP_JSON
            preview.errorCount shouldBe 0
            preview.rows shouldHaveSize 4

            val commit = dstFixture.importer.commit(preview, dstBasics.ledgerId, skipDuplicates = true)
            commit.batch.importedCount shouldBe 4
            commit.linkedRefundCount shouldBe 1

            dstDb.txRepo.getByUid("r16-json-exp").shouldNotBeNull().createdAtMs shouldBe expRecMs
            dstDb.txRepo.getByUid("r16-json-inc").shouldNotBeNull().createdAtMs shouldBe incRecMs
            dstDb.txRepo.getByUid("r16-json-trf").shouldNotBeNull().createdAtMs shouldBe trfRecMs
            dstDb.txRepo.getByUid("r16-json-ref").shouldNotBeNull().createdAtMs shouldBe refRecMs
            dstDb.txRepo.getByUid("r16-json-exp").shouldNotBeNull().updatedAtMs shouldBe importClockMs
        }

    @Test
    fun `R16 blank ISO falls back to wall-clock, malformed ISO rejects row, legacy 21-col preserves recordedAt, and 3rd-party CSV keeps import clock`() =
        runBugProperty(
            bugId = "R16",
            testName = "recorded_at_edge_cases_blank_malformed_legacy_and_third_party",
            iterations = 1,
        ) { _ ->
            val importClockMs = 1_765_000_000_000L

            // 1. Blank 录入时间ISO falls back to local wall-clock 录入时间 column.
            val blankIsoCsv = buildString {
                append(CsvCodecSupport.UTF8_BOM)
                append(CsvCodecSupport.formatCsvRow(CsvCodecSupport.QINGJIAN_HEADER)).append("\r\n")
                append(
                    CsvCodecSupport.formatCsvRow(
                        listOf(
                            "2025-05-06 07:00:00", "日常账本", "支出", "餐饮美食", "18.50", "CNY",
                            "微信零钱", "", "早餐铺", "豆浆油条", "r16-blank-iso", "",
                            "手动记账", "", "2025-05-06 07:08:09", "交易时间",
                            "", "", "", "", "", "", "", "已入账",
                            "2025-05-06T07:00:00.250+08:00", "",
                        ),
                    ),
                ).append("\r\n")
            }.toByteArray(Charsets.UTF_8)

            val db1 = FakeDomainDatabase()
            val fix1 = db1.useCases(TestClockPort(initialEpochMs = importClockMs, zone = shanghai))
            val basics1 = db1.seedBasicLedgerAndCategories()
            db1.seedAccount("u_wx1", "微信零钱", AccountType.ASSET, 500_000L)

            val prevBlank = fix1.importer.previewStream(ByteArrayInputStream(blankIsoCsv), "blank-iso.csv")
            prevBlank.errorCount shouldBe 0
            fix1.importer.commit(prevBlank, basics1.ledgerId, skipDuplicates = true).batch.importedCount shouldBe 1
            val savedBlank = db1.txRepo.getByUid("r16-blank-iso").shouldNotBeNull()
            val expectedWallRecorded = LocalDateTime.of(2025, 5, 6, 7, 8, 9).atZone(shanghai).toInstant().toEpochMilli()
            savedBlank.createdAtMs shouldBe expectedWallRecorded
            savedBlank.occurredAtMs shouldBe ZonedDateTime.of(2025, 5, 6, 7, 0, 0, 250_000_000, shanghai).toInstant().toEpochMilli()
            savedBlank.updatedAtMs shouldBe importClockMs

            // 2. Malformed 录入时间ISO (missing UTC offset or garbage text) is rejected cleanly as row errors.
            val badIsoCsv = buildString {
                append(CsvCodecSupport.UTF8_BOM)
                append(CsvCodecSupport.formatCsvRow(CsvCodecSupport.QINGJIAN_HEADER)).append("\r\n")
                append(
                    CsvCodecSupport.formatCsvRow(
                        listOf(
                            "2025-05-06 07:00:00", "日常账本", "支出", "餐饮美食", "18.50", "CNY",
                            "微信零钱", "", "错ISO1", "", "r16-bad-iso-1", "",
                            "手动记账", "", "2025-05-06 07:08:09", "交易时间",
                            "", "", "", "", "", "", "", "已入账",
                            "2025-05-06T07:00:00+08:00", "2025-05-06 07:08:09",
                        ),
                    ),
                ).append("\r\n")
                append(
                    CsvCodecSupport.formatCsvRow(
                        listOf(
                            "2025-05-06 07:00:00", "日常账本", "支出", "餐饮美食", "18.50", "CNY",
                            "微信零钱", "", "错ISO2", "", "r16-bad-iso-2", "",
                            "手动记账", "", "2025-05-06 07:08:09", "交易时间",
                            "", "", "", "", "", "", "", "已入账",
                            "2025-05-06T07:00:00+08:00", "not-a-valid-iso",
                        ),
                    ),
                ).append("\r\n")
            }.toByteArray(Charsets.UTF_8)

            val prevBad = fix1.importer.previewStream(ByteArrayInputStream(badIsoCsv), "bad-iso.csv")
            prevBad.errorCount shouldBe 2
            prevBad.rows.shouldBeEmpty()

            // 3. Legacy 21-column QingJian CSV (without 时间ISO / 录入时间ISO) preserves 录入时间 wall-clock on createdAtMs.
            val legacy21Csv = buildString {
                append(CsvCodecSupport.UTF8_BOM)
                append(CsvCodecSupport.formatCsvRow(CsvCodecSupport.QINGJIAN_REQUIRED_HEADER)).append("\r\n")
                append(
                    CsvCodecSupport.formatCsvRow(
                        listOf(
                            "2025-04-05 11:20:00", "日常账本", "支出", "餐饮美食", "29.90", "CNY",
                            "微信零钱", "", "旧版21列", "兼容测试", "r16-legacy-21", "",
                            "手动记账", "", "2025-04-05 11:22:33", "交易时间",
                            "", "", "", "", "",
                        ),
                    ),
                ).append("\r\n")
            }.toByteArray(Charsets.UTF_8)

            val prevLegacy = fix1.importer.previewStream(ByteArrayInputStream(legacy21Csv), "legacy-21.csv")
            prevLegacy.format shouldBe ImportBatchFormat.QINGJIAN_CSV
            prevLegacy.errorCount shouldBe 0
            fix1.importer.commit(prevLegacy, basics1.ledgerId, skipDuplicates = true).batch.importedCount shouldBe 1
            val savedLegacy = db1.txRepo.getByUid("r16-legacy-21").shouldNotBeNull()
            savedLegacy.createdAtMs shouldBe LocalDateTime.of(2025, 4, 5, 11, 22, 33).atZone(shanghai).toInstant().toEpochMilli()
            savedLegacy.occurredAtMs shouldBe LocalDateTime.of(2025, 4, 5, 11, 20, 0).atZone(shanghai).toInstant().toEpochMilli()
            savedLegacy.updatedAtMs shouldBe importClockMs

            // 4. 3rd-party CSV formats (Qianji V10 & WeChat official) MUST continue stamping clock.nowMillis() on createdAtMs.
            val qianjiCsv = buildString {
                append("时间,分类,二级分类,类型,金额,账户1,账户2,备注,账单标记,手续费,优惠券,标签,账单图片\r\n")
                append("2025-03-01 12:00:00,餐饮,,支出,35.00,微信零钱,,商户：钱迹测试,,,,,\r\n")
            }.toByteArray(Charsets.UTF_8)
            val prevQianji = fix1.importer.previewStream(ByteArrayInputStream(qianjiCsv), "qianji.csv")
            prevQianji.format shouldBe ImportBatchFormat.QIANJI_CSV
            prevQianji.errorCount shouldBe 0
            val commitQianji = fix1.importer.commit(prevQianji, basics1.ledgerId, skipDuplicates = true)
            commitQianji.batch.importedCount shouldBe 1
            val qianjiTx = db1.txRepo.getById(commitQianji.importedTransactionIds.single()).shouldNotBeNull()
            qianjiTx.createdAtMs shouldBe importClockMs
            qianjiTx.occurredAtMs shouldBe LocalDateTime.of(2025, 3, 1, 12, 0, 0).atZone(shanghai).toInstant().toEpochMilli()

            val wechatCsv = buildString {
                append("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\r\n")
                append("2025-03-02 18:30:00,商户消费,微信测试店,奶茶,支出,¥16.00,零钱,支付成功,420000123456789012345678,M001,/\r\n")
            }.toByteArray(Charsets.UTF_8)
            val prevWechat = fix1.importer.previewStream(ByteArrayInputStream(wechatCsv), "wechat.csv")
            prevWechat.format shouldBe ImportBatchFormat.WECHAT_CSV
            prevWechat.errorCount shouldBe 0
            val commitWechat = fix1.importer.commit(prevWechat, basics1.ledgerId, skipDuplicates = true)
            commitWechat.batch.importedCount shouldBe 1
            val wechatTx = db1.txRepo.getById(commitWechat.importedTransactionIds.single()).shouldNotBeNull()
            wechatTx.createdAtMs shouldBe importClockMs
            wechatTx.occurredAtMs shouldBe LocalDateTime.of(2025, 3, 2, 18, 30, 0).atZone(shanghai).toInstant().toEpochMilli()

            // 5. Manual non-import commit still uses clock.nowMillis() and update preserves createdAtMs.
            val manualAdded = fix1.commit.add(
                TransactionDraft(
                    uid = "r16-manual-tx",
                    ledgerId = basics1.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 1_000L,
                    categoryId = basics1.foodCategoryId,
                    accountId = db1.accountRepo.getAll().first().id,
                    merchant = "手动单",
                    occurredAtMs = 1_735_000_000_000L,
                    reviewState = TransactionReviewState.POSTED,
                ),
            )
            manualAdded.createdAtMs shouldBe importClockMs
        }

    @Test
    fun `R16 CommitTransactionUseCase rejects importedCreatedAtMs on non-import drafts and out-of-range timestamps`() =
        runBugProperty(
            bugId = "R16",
            testName = "commit_rejects_imported_created_at_on_non_import_and_invalid_bounds",
            iterations = 1,
        ) { _ ->
            val clockMs = 1_765_000_000_000L
            val db = FakeDomainDatabase()
            val fixture = db.useCases(TestClockPort(initialEpochMs = clockMs, zone = shanghai))
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("u_guard", "微信零钱", AccountType.ASSET, 100_000L)

            val nonImportSources = TransactionSource.entries.filter { it != TransactionSource.IMPORT }
            for (src in nonImportSources) {
                shouldThrow<DomainValidationException> {
                    fixture.commit.add(
                        TransactionDraft(
                            uid = "guard-non-import-${src.name}",
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.EXPENSE,
                            amountCents = 1_000L,
                            categoryId = basics.foodCategoryId,
                            accountId = acc.id,
                            merchant = "非法历史录入时间",
                            occurredAtMs = 1_735_000_000_000L,
                            source = src,
                            importedCreatedAtMs = 1_735_000_005_000L,
                        ),
                    )
                }
            }

            for (badTs in listOf(0L, -1L, CsvCodecSupport.MAX_EPOCH_MS + 1L)) {
                shouldThrow<DomainValidationException> {
                    fixture.commit.add(
                        TransactionDraft(
                            uid = "guard-bad-ts-$badTs",
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.EXPENSE,
                            amountCents = 1_000L,
                            categoryId = basics.foodCategoryId,
                            accountId = acc.id,
                            merchant = "越界历史时间",
                            occurredAtMs = 1_735_000_000_000L,
                            source = TransactionSource.IMPORT,
                            importedCreatedAtMs = badTs,
                        ),
                    )
                }
            }

            // Failed validations must leave transactions and account balance completely untouched.
            db.txRepo.getAll().shouldBeEmpty()
            db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe 100_000L

            // Exact valid bounds (1L and MAX_EPOCH_MS) are accepted for TransactionSource.IMPORT.
            val minBound = fixture.commit.add(
                TransactionDraft(
                    uid = "guard-min-bound",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 100L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = 1_735_000_000_000L,
                    source = TransactionSource.IMPORT,
                    importedCreatedAtMs = 1L,
                ),
            )
            minBound.createdAtMs shouldBe 1L
            minBound.updatedAtMs shouldBe clockMs

            val maxBound = fixture.commit.add(
                TransactionDraft(
                    uid = "guard-max-bound",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 100L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = 1_735_000_000_000L,
                    source = TransactionSource.IMPORT,
                    importedCreatedAtMs = CsvCodecSupport.MAX_EPOCH_MS,
                ),
            )
            maxBound.createdAtMs shouldBe CsvCodecSupport.MAX_EPOCH_MS
            maxBound.updatedAtMs shouldBe clockMs
        }

    private fun parseIsoColumnsByUid(csvBytes: ByteArray): Map<String, Pair<Long, Long>> {
        val text = csvBytes.toString(Charsets.UTF_8).removePrefix(CsvCodecSupport.UTF8_BOM)
        val rows = CsvCodecSupport.parseRfc4180Rows(text)
        val header = rows.first()
        val uidIdx = header.indexOf("账单UID")
        val occurredIsoIdx = header.indexOf("时间ISO")
        val recordedIsoIdx = header.indexOf("录入时间ISO")
        return rows.drop(1).associate { row ->
            val uid = CsvCodecSupport.unescapeCell(row[uidIdx])
            val occ = CsvCodecSupport.parseIsoOffsetTimestamp(CsvCodecSupport.unescapeCell(row[occurredIsoIdx]))
            val rec = CsvCodecSupport.parseIsoOffsetTimestamp(CsvCodecSupport.unescapeCell(row[recordedIsoIdx]))
            uid to (occ to rec)
        }
    }
}
