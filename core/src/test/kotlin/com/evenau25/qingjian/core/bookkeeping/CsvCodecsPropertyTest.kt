/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

class CsvCodecsPropertyTest {
    private val fixedDecimalRegex = Regex("^\\d+\\.\\d{2}$")
    private val formulaDangerRegex = Regex("^[ \\t\\r\\n]*[=+\\-@]")
    private val gb18030 = Charset.forName("GB18030")

    private class CloseTrackingOutputStream : ByteArrayOutputStream() {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }

    private class CloseTrackingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }

    private fun csvExportRowArb(): Arb<CsvExportRow> = Arb.bind(
        SyntheticArbs.syntheticUuid(),
        SyntheticArbs.wholeSecondEpochMs(),
        SyntheticArbs.transactionKind(),
        SyntheticArbs.realisticBillCents(),
        Arb.of("餐饮美食", "交通出行", "购物消费", "日用购物", "其他"),
        SyntheticArbs.syntheticAccountName(),
        SyntheticArbs.syntheticAccountName(),
        SyntheticArbs.syntheticMerchant(),
        SyntheticArbs.richNoteText(),
        SyntheticArbs.validTagList(),
        Arb.boolean(),
        SyntheticArbs.source(),
    ) { uid, occurredAt, kind, amount, category, accFrom, accTo, merchant, note, tags, reimb, src ->
        val refund = if (kind == TransactionKind.EXPENSE && amount % 5L == 0L) {
            val orig = amount + 500L
            RefundInfo(provider = "wechat", originalAmountCents = orig, refundedCents = 500L, mode = "cumulative")
        } else null
        CsvExportRow(
            uid = uid,
            occurredAtMs = occurredAt,
            kind = kind,
            amountCents = amount,
            category = category,
            accountName = accFrom,
            toAccountName = if (kind == TransactionKind.TRANSFER) accTo else "",
            merchant = merchant,
            note = note,
            tags = tags,
            requiresReimbursement = reimb,
            source = src,
            origin = "manual:test",
            transactionId = if (amount % 3L == 0L) "42000012345678901234" else null,
            recordedAtMs = occurredAt,
            timeExplicit = true,
            refund = refund,
            ledgerName = "默认账本",
        )
    }

    @Test
    fun `BUG-DOM-08 QingJian CSV export and import round-trips losslessly with BOM CRLF formula hygiene and open streams`() = runBugProperty(
        bugId = "BUG-DOM-08",
        testName = "qingjian_csv_round_trip_and_rfc4180_hygiene",
        iterations = 80,
    ) { config ->
        val zone = ZoneId.of("Asia/Shanghai")
        checkAll(
            config,
            Arb.list(csvExportRowArb(), 0..12),
            SyntheticArbs.locale(),
        ) { rows, locale ->
            val previousLocale = Locale.getDefault()
            try {
                Locale.setDefault(locale)
                val out = CloseTrackingOutputStream()
                val exportedCount = CsvExporter.export(rows, out, zone)
                exportedCount shouldBe rows.size
                out.closed.shouldBeFalse()

                val bytes = out.toByteArray()
                // Strict UTF-8 BOM (EF BB BF)
                (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()).shouldBeTrue()

                val text = bytes.toString(Charsets.UTF_8)
                text.startsWith(CsvCodecSupport.UTF8_BOM).shouldBeTrue()
                text.endsWith("\r\n").shouldBeTrue()
                text shouldNotContain "rawOcrText"

                // Independent RFC 4180 parse: uniform 23-column width, exact decimal formatting, formula hygiene.
                val rawRows = CsvCodecSupport.parseRfc4180Rows(text.removePrefix(CsvCodecSupport.UTF8_BOM))
                rawRows shouldHaveSize (rows.size + 1)
                rawRows.first() shouldBe CsvCodecSupport.QINGJIAN_HEADER
                rawRows.drop(1).forEach { r ->
                    r shouldHaveSize CsvCodecSupport.QINGJIAN_HEADER.size
                    r[4] shouldMatch fixedDecimalRegex
                    r.forEach { cell ->
                        // Every cell matching dangerous spreadsheet formula prefix must be neutralized with leading '\''.
                        formulaDangerRegex.containsMatchIn(cell).shouldBeFalse()
                    }
                }

                // Import back via InputStream without closing stream.
                val input = CloseTrackingInputStream(bytes)
                val imported = CsvImportParsers.parse(input, zone)
                input.closed.shouldBeFalse()
                imported.format shouldBe CsvImportFormat.QINGJIAN
                imported.errors.shouldBeEmpty()
                imported.rows shouldHaveSize rows.size

                rows.zip(imported.rows).forEach { (expected, actual) ->
                    actual.uid shouldBe expected.uid
                    actual.occurredAtMs shouldBe expected.occurredAtMs
                    actual.kind shouldBe expected.kind
                    actual.amountCents shouldBe expected.amountCents
                    actual.category shouldBe expected.category
                    actual.accountName shouldBe expected.accountName
                    actual.toAccountName shouldBe expected.toAccountName
                    actual.merchant shouldBe expected.merchant
                    actual.note shouldBe expected.note
                    actual.tags shouldBe expected.tags
                    actual.requiresReimbursement shouldBe expected.requiresReimbursement
                    actual.source shouldBe expected.source
                    actual.origin shouldBe expected.origin
                    actual.transactionId shouldBe expected.transactionId
                    actual.refund shouldBe expected.refund
                    actual.ledgerName shouldBe expected.ledgerName
                }
            } finally {
                Locale.setDefault(previousLocale)
            }
        }
    }

    @Test
    fun `BUG-DOM-08 formula injection sanitizer and unescaper round-trip all dangerous prefixes`() = runBugProperty(
        bugId = "BUG-DOM-08",
        testName = "formula_injection_sanitize_unescape_round_trip",
    ) { config ->
        val dangerousArb = Arb.of(
            "=SUM(A1:A10)",
            "+1+1",
            "-2+3",
            "@HYPERLINK(\"x\")",
            "   =CMD|' /C calc'!A0",
            "\t=1+1",
            "\r\n+evil",
            "'alreadyQuoted",
            "''doubleQuoted",
            "普通文本",
            "123456789012345",
        )
        checkAll(config, dangerousArb, Arb.boolean()) { value, isNumericId ->
            val safe = CsvCodecSupport.sanitizeCell(value, isNumericIdentifier = isNumericId)
            if (formulaDangerRegex.containsMatchIn(value)) {
                safe.startsWith("'").shouldBeTrue()
            }
            if (isNumericId && value.length >= 15 && value.all(Char::isDigit)) {
                safe shouldBe "'$value"
            }
            CsvCodecSupport.unescapeCell(safe) shouldBe value
        }
        // Pure-JVM "[]" tag fast path works with zero org.json.
        CsvCodecSupport.decodeTagsJson("[]") shouldBe emptyList()
    }

    @Test
    fun `BUG-DOM-08 column permutation invariance across QingJian Legacy Yipu WeChat Alipay and Qianji V10 CSVs`() = runBugProperty(
        bugId = "BUG-DOM-08",
        testName = "column_permutation_invariance_five_formats",
        iterations = 60,
    ) { config ->
        val zone = ZoneId.of("Asia/Shanghai")
        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticNumericTxId(),
            Arb.int(),
            Arb.element(Charsets.UTF_8, gb18030),
        ) { amount, merchant, txId, seed, charset ->
            val amtStr = Money.format(amount)
            val rnd = kotlin.random.Random(seed)

            // 1. Legacy 逸谱记账 21-col CSV (including "[]" tags)
            val legacyCols = listOf(
                "时间" to "2026-06-15 12:30:00",
                "分类" to "餐饮美食",
                "类型" to "支出",
                "金额" to amtStr,
                "币种" to "CNY",
                "商户" to merchant,
                "备注" to "午餐",
                "账单UID" to UUID.nameUUIDFromBytes("legacy-$txId".toByteArray()).toString(),
                "交易订单号" to txId,
                "识别来源" to "手动记账",
                "来源应用" to "manual",
                "录入时间" to "2026-06-15 12:31:00",
                "时间来源" to "交易时间",
                "原付款金额" to "",
                "已退款金额" to "",
                "退款渠道" to "",
                "退款模式" to "",
                "退款单号" to "",
                "账单状态" to "已入账",
                "标签" to "[]",
                "需要报销" to "否",
            )
            val legacyBase = CsvImportParsers.parseText(buildCsv(legacyCols), zone)
            val legacyShuffled = CsvImportParsers.parseText(buildCsv(legacyCols.shuffled(rnd)), zone)
            legacyBase.format shouldBe CsvImportFormat.LEGACY_YIPU
            legacyBase.errors.shouldBeEmpty()
            legacyShuffled.rows shouldBe legacyBase.rows

            // 2. WeChat Official CSV (preamble + shuffled columns + UTF-8/GB18030 + bad zero row counted in errors)
            val wechatCols = listOf(
                "交易时间" to "2026-06-15 12:30:00",
                "交易类型" to "商户消费",
                "交易对方" to merchant,
                "商品" to "拿铁",
                "收/支" to "支出",
                "金额(元)" to "¥$amtStr",
                "支付方式" to "零钱",
                "当前状态" to "支付成功",
                "交易单号" to txId,
                "商户单号" to "M$txId",
                "备注" to "/",
            )
            val wechatBadCols = wechatCols.map { (k, v) -> if (k == "金额(元)") k to "¥0.00" else k to v }
            val wechatOrder = wechatCols.indices.shuffled(rnd)
            val wechatPreamble = "微信支付账单明细\r\n--------\r\n"
            val wechatBaseText = wechatPreamble + buildCsvMulti(wechatCols.map { it.first }, listOf(wechatCols.map { it.second }, wechatBadCols.map { it.second }))
            val wechatShuffledText = wechatPreamble + buildCsvMulti(
                wechatOrder.map { wechatCols[it].first },
                listOf(wechatOrder.map { wechatCols[it].second }, wechatOrder.map { wechatBadCols[it].second }),
            )
            val wxBase = CsvImportParsers.parseBytes(wechatBaseText.toByteArray(charset), zone)
            val wxShuffled = CsvImportParsers.parseBytes(wechatShuffledText.toByteArray(charset), zone)
            wxBase.format shouldBe CsvImportFormat.WECHAT_OFFICIAL
            wxBase.rows shouldHaveSize 1
            wxBase.errors.size shouldBeGreaterThan 0 // zero-amount row counted in errors, never silently dropped
            wxShuffled.rows shouldBe wxBase.rows
            wxShuffled.errors.size shouldBe wxBase.errors.size

            // 3. Alipay Official CSV (preamble + shuffled columns + GB18030/UTF-8)
            val alipayCols = listOf(
                "交易时间" to "2026-06-15 12:30:00",
                "交易分类" to "餐饮美食",
                "交易对方" to merchant,
                "对方账号" to "merchant@example.invalid",
                "商品说明" to "咖啡一杯",
                "收/支" to "支出",
                "金额" to amtStr,
                "收/付款方式" to "余额宝",
                "交易状态" to "交易成功",
                "交易订单号" to txId,
                "备注" to "",
            )
            val alipayPreamble = "支付宝交易记录明细查询\r\n--------\r\n"
            val aliBase = CsvImportParsers.parseBytes((alipayPreamble + buildCsv(alipayCols)).toByteArray(charset), zone)
            val aliShuffled = CsvImportParsers.parseBytes((alipayPreamble + buildCsv(alipayCols.shuffled(rnd))).toByteArray(charset), zone)
            aliBase.format shouldBe CsvImportFormat.ALIPAY_OFFICIAL
            aliBase.errors.shouldBeEmpty()
            aliShuffled.rows shouldBe aliBase.rows

            // 4. Qianji V10 CSV (shuffled columns produce identical rows AND identical deterministic UUID!)
            val qianjiCols = listOf(
                "时间" to "2026-06-15 12:30:00",
                "分类" to "餐饮",
                "二级分类" to "咖啡",
                "类型" to "支出",
                "金额" to amtStr,
                "账户1" to "微信零钱",
                "账户2" to "",
                "备注" to "商户：$merchant；交易订单号：$txId",
                "账单标记" to "",
                "手续费" to "0",
                "优惠券" to "",
                "标签" to "日常;咖啡",
                "账单图片" to "",
            )
            val qjBase = CsvImportParsers.parseText(buildCsv(qianjiCols), zone)
            val qjShuffled = CsvImportParsers.parseText(buildCsv(qianjiCols.shuffled(rnd)), zone)
            qjBase.format shouldBe CsvImportFormat.QIANJI_V10
            qjBase.errors.shouldBeEmpty()
            qjShuffled.rows shouldBe qjBase.rows
        }
    }

    private fun buildCsv(cols: List<Pair<String, String>>): String =
        buildCsvMulti(cols.map { it.first }, listOf(cols.map { it.second }))

    private fun buildCsvMulti(header: List<String>, dataRows: List<List<String>>): String = buildString {
        append(header.joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" })
        append("\r\n")
        dataRows.forEach { row ->
            append(row.joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" })
            append("\r\n")
        }
    }
}
