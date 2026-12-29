/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.ZoneId
import java.util.UUID

/**
 * Property & regression tests for `:core` discount SSOT invariants, PlainBackup JSON backward
 * compatibility + round-trip, and QingJian CSV 21-col legacy compatibility + 22-col round-trip.
 */
class DiscountInvariantsPropertyTest {

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    @Test
    fun `BookkeepingMath discount SSOT allows heavy EXPENSE coupons and blocks negative non-EXPENSE and overflow`() =
        runBugProperty(
            bugId = "DISCOUNT-CORE-01",
            testName = "bookkeeping_math_discount_ssot_invariants",
            iterations = 80,
        ) { config ->
            val amtArb = Arb.long(1L..10_000_000L).withEdgecases(1L, 500L, 2_334L, Money.MAX_CENTS)
            val discArb = Arb.long(0L..10_000_000L).withEdgecases(0L, 1L, 26L, 2_500L, 50_000L)

            checkAll(config, amtArb, discArb) { amount, rawDiscount ->
                val cappedDiscount = rawDiscount.coerceAtMost(Money.MAX_CENTS - amount)
                BookkeepingMath.validateDiscountCents(TransactionKind.EXPENSE, amount, cappedDiscount)
                BookkeepingMath.originalAmountCents(amount, cappedDiscount) shouldBe (amount + cappedDiscount)

                // Negative discount always rejected.
                shouldThrow<IllegalArgumentException> {
                    BookkeepingMath.validateDiscountCents(TransactionKind.EXPENSE, amount, -1L)
                }

                // Non-EXPENSE kinds reject any positive discount, accept 0L.
                for (nonExp in listOf(TransactionKind.INCOME, TransactionKind.TRANSFER, TransactionKind.REFUND)) {
                    BookkeepingMath.validateDiscountCents(nonExp, amount, 0L)
                    shouldThrow<IllegalArgumentException> {
                        BookkeepingMath.validateDiscountCents(nonExp, amount, rawDiscount.coerceAtLeast(1L))
                    }
                }
            }

            // Explicit heavy coupon case: actual ¥0.01, discount ¥10.00 -> original ¥10.01.
            BookkeepingMath.validateDiscountCents(TransactionKind.EXPENSE, 1L, 1_000L)
            BookkeepingMath.originalAmountCents(1L, 1_000L) shouldBe 1_001L

            // Exact boundary MAX_CENTS passes; MAX_CENTS + 1 fails.
            BookkeepingMath.validateDiscountCents(TransactionKind.EXPENSE, Money.MAX_CENTS - 500L, 500L)
            shouldThrow<IllegalArgumentException> {
                BookkeepingMath.validateDiscountCents(TransactionKind.EXPENSE, Money.MAX_CENTS - 500L, 501L)
            }
            shouldThrow<IllegalArgumentException> {
                BookkeepingMath.validateDiscountCents(TransactionKind.EXPENSE, Money.MAX_CENTS, 1L)
            }
            shouldThrow<ArithmeticException> {
                BookkeepingMath.originalAmountCents(Long.MAX_VALUE, 1L)
            }
        }

    @Test
    fun `PlainBackup JSON keeps schemaVersion 1, defaults missing discountCents to 0, round-trips discounts, and rejects invalid discounts`() =
        runBugProperty(
            bugId = "DISCOUNT-CORE-02",
            testName = "plain_backup_discount_compat_and_round_trip",
            iterations = 50,
        ) { config ->
            val amtArb = Arb.long(1L..1_000_000L).withEdgecases(1L, 500L, 2_334L)
            val discArb = Arb.long(0L..1_000_000L).withEdgecases(0L, 26L, 2_500L)

            checkAll(config, SyntheticArbs.wholeSecondEpochMs(), amtArb, discArb) { ts, amount, discount ->
                val uid = UUID.nameUUIDFromBytes("disc-$ts-$amount-$discount".toByteArray()).toString()
                val snapshot = QingJianBackupSnapshot(
                    exportedAtMs = ts,
                    appVersion = "1.2.0",
                    ledgers = listOf(BackupLedger("l1", "日常账本", isDefault = true)),
                    accounts = listOf(BackupAccount("a1", "微信零钱", AccountType.ASSET, 50_000L)),
                    categories = listOf(BackupCategory("c1", "餐饮美食", Direction.EXPENSE)),
                    transactions = listOf(
                        BackupTransaction(
                            uid = uid,
                            ledgerId = "l1",
                            kind = TransactionKind.EXPENSE,
                            amountCents = amount,
                            occurredAtMs = ts,
                            recordedAtMs = ts,
                            categoryId = "c1",
                            categoryName = "餐饮美食",
                            accountId = "a1",
                            accountEffectCents = -amount,
                            merchant = "瑞幸咖啡",
                            discountCents = discount,
                        ),
                    ),
                )
                snapshot.schemaVersion shouldBe PlainBackupCodec.CURRENT_SCHEMA_VERSION
                PlainBackupCodec.CURRENT_SCHEMA_VERSION shouldBe 1

                val encoded = PlainBackupCodec.encode(snapshot)
                val decoded = PlainBackupCodec.decode(encoded).shouldBeInstanceOf<DecodedBackup.QingJian>().snapshot
                decoded shouldBe snapshot
                decoded.transactions.single().discountCents shouldBe discount
            }

            // Legacy JSON missing discountCents decodes cleanly to 0L.
            val legacyJson = """
                {
                  "format": "qingjian-ledger",
                  "schemaVersion": 1,
                  "exportedAtMs": 1750000000000,
                  "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
                  "accounts": [{"id": "a1", "name": "微信零钱", "type": "ASSET", "balanceCents": 10000}],
                  "transactions": [{
                    "uid": "legacy-no-discount",
                    "ledgerId": "l1",
                    "kind": "EXPENSE",
                    "amountCents": 2334,
                    "occurredAtMs": 1750000000000,
                    "recordedAtMs": 1750000000000,
                    "accountId": "a1",
                    "accountEffectCents": -2334
                  }]
                }
            """.trimIndent()
            val legacyDecoded = PlainBackupCodec.decode(legacyJson).shouldBeInstanceOf<DecodedBackup.QingJian>().snapshot
            legacyDecoded.transactions.single().discountCents shouldBe 0L

            // Invalid discountCents in backup JSON rejected by validator.
            val badCases = listOf(
                BackupTransaction("bad-neg", "l1", TransactionKind.EXPENSE, 1000L, 1_750_000_000_000L, 1_750_000_000_000L, accountId = "a1", discountCents = -1L),
                BackupTransaction("bad-inc", "l1", TransactionKind.INCOME, 1000L, 1_750_000_000_000L, 1_750_000_000_000L, accountId = "a1", discountCents = 100L),
                BackupTransaction("bad-cap", "l1", TransactionKind.EXPENSE, Money.MAX_CENTS, 1_750_000_000_000L, 1_750_000_000_000L, accountId = "a1", discountCents = 1L),
            )
            for (badTx in badCases) {
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        QingJianBackupSnapshot(
                            exportedAtMs = 1_750_000_000_000L,
                            ledgers = listOf(BackupLedger("l1", "日常账本", isDefault = true)),
                            accounts = listOf(BackupAccount("a1", "微信零钱", AccountType.ASSET, 0L)),
                            transactions = listOf(badTx),
                        ),
                    )
                }
            }
        }

    @Test
    fun `QingJian CSV keeps 21-col legacy compatibility, round-trips 22-col discountCents, and counts invalid discounts as row errors`() =
        runBugProperty(
            bugId = "DISCOUNT-CORE-03",
            testName = "qingjian_csv_discount_compat_and_round_trip",
            iterations = 50,
        ) { config ->
            val amtArb = Arb.long(1L..500_000L).withEdgecases(1L, 500L, 2_334L)
            val discArb = Arb.long(0L..500_000L).withEdgecases(0L, 26L, 2_500L)

            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                amtArb,
                discArb,
                Arb.element(TransactionKind.EXPENSE, TransactionKind.INCOME),
            ) { ts, amount, rawDiscount, kind ->
                val discount = if (kind == TransactionKind.EXPENSE) rawDiscount else 0L
                val row = CsvExportRow(
                    uid = UUID.nameUUIDFromBytes("csv-$ts-$amount-$discount-$kind".toByteArray()).toString(),
                    occurredAtMs = ts,
                    kind = kind,
                    amountCents = amount,
                    category = "餐饮美食",
                    accountName = "微信零钱",
                    merchant = "瑞幸咖啡",
                    note = "优惠测试",
                    source = Source.OCR,
                    origin = "ocr:com.tencent.mm",
                    recordedAtMs = ts,
                    discountCents = discount,
                )
                val bytes = CsvExporter.exportToBytes(listOf(row), shanghai)
                val imported = CsvImportParsers.parseBytes(bytes, shanghai)
                imported.format shouldBe CsvImportFormat.QINGJIAN
                imported.errors.shouldBeEmpty()
                imported.rows shouldHaveSize 1
                imported.rows.single().amountCents shouldBe amount
                imported.rows.single().discountCents shouldBe discount
            }

            // Legacy 21-column CSV without "优惠金额" still parses cleanly with discountCents == 0L.
            CsvCodecSupport.QINGJIAN_REQUIRED_HEADER shouldHaveSize 21
            CsvCodecSupport.QINGJIAN_HEADER shouldHaveSize 26
            CsvCodecSupport.QINGJIAN_HEADER.takeLast(5) shouldBe listOf("优惠金额", "关联原单UID", "复核状态", "时间ISO", "录入时间ISO")

            val legacy21Csv = buildString {
                append(CsvCodecSupport.formatCsvRow(CsvCodecSupport.QINGJIAN_REQUIRED_HEADER)).append("\r\n")
                append(
                    CsvCodecSupport.formatCsvRow(
                        listOf(
                            "2026-06-15 12:00:00", "默认账本", "支出", "餐饮美食", "23.34", "CNY",
                            "微信零钱", "", "瑞幸咖啡", "老版本导出", "uid-legacy-21", "",
                            "手动记账", "manual", "2026-06-15 12:00:00", "交易时间",
                            "", "", "", "", "",
                        ),
                    ),
                ).append("\r\n")
            }
            val legacyParsed = CsvImportParsers.parseText(legacy21Csv, shanghai)
            legacyParsed.format shouldBe CsvImportFormat.QINGJIAN
            legacyParsed.errors.shouldBeEmpty()
            legacyParsed.rows shouldHaveSize 1
            legacyParsed.rows.single().amountCents shouldBe 2_334L
            legacyParsed.rows.single().discountCents shouldBe 0L

            // Invalid discount rows in 22-col CSV (non-EXPENSE with discount, negative discount) counted in errors.
            val legacy22Header = CsvCodecSupport.QINGJIAN_REQUIRED_HEADER + "优惠金额"
            val invalid22Csv = buildString {
                append(CsvCodecSupport.formatCsvRow(legacy22Header)).append("\r\n")
                append(
                    CsvCodecSupport.formatCsvRow(
                        listOf(
                            "2026-06-15 12:00:00", "默认账本", "收入", "工资薪酬", "100.00", "CNY",
                            "微信零钱", "", "公司", "", "uid-bad-inc", "",
                            "手动记账", "manual", "2026-06-15 12:00:00", "交易时间",
                            "", "", "", "", "", "5.00",
                        ),
                    ),
                ).append("\r\n")
                append(
                    CsvCodecSupport.formatCsvRow(
                        listOf(
                            "2026-06-15 12:01:00", "默认账本", "支出", "餐饮美食", "20.00", "CNY",
                            "微信零钱", "", "门店", "", "uid-bad-neg", "",
                            "手动记账", "manual", "2026-06-15 12:01:00", "交易时间",
                            "", "", "", "", "", "-1.00",
                        ),
                    ),
                ).append("\r\n")
            }
            val badParsed = CsvImportParsers.parseText(invalid22Csv, shanghai)
            badParsed.format shouldBe CsvImportFormat.QINGJIAN
            badParsed.rows.shouldBeEmpty()
            badParsed.errors shouldHaveSize 2

            // CsvExporter rejects exporting invalid discountCents upfront.
            shouldThrow<IllegalArgumentException> {
                CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "bad-export-inc",
                            occurredAtMs = 1_750_000_000_000L,
                            kind = TransactionKind.INCOME,
                            amountCents = 1_000L,
                            category = "工资",
                            discountCents = 100L,
                        ),
                    ),
                    shanghai,
                )
            }
        }
}
