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
import io.kotest.assertions.throwables.shouldThrow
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
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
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
        SyntheticArbs.source(),
    ) { uid, occurredAt, kind, amount, category, accFrom, accTo, merchant, note, src ->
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
    }

    @Test
    fun `BUG-DOM-08 column permutation invariance across QingJian WeChat Alipay and Qianji V10 CSVs`() = runBugProperty(
        bugId = "BUG-DOM-08",
        testName = "column_permutation_invariance_four_formats",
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

            // 1. QingJian CSV (including backwards-compat with earlier 23-col QingJian CSV carrying 标签/需要报销)
            val qingjianCols = listOf(
                "时间" to "2026-06-15 12:30:00",
                "账本" to "默认账本",
                "类型" to "支出",
                "分类" to "餐饮美食",
                "金额" to amtStr,
                "币种" to "CNY",
                "账户" to "微信零钱",
                "转入账户" to "",
                "商户" to merchant,
                "备注" to "午餐",
                "标签" to "[]",
                "需要报销" to "否",
                "账单UID" to UUID.nameUUIDFromBytes("qj-$txId".toByteArray()).toString(),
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
            )
            val qingjianBase = CsvImportParsers.parseText(buildCsv(qingjianCols), zone)
            val qingjianShuffled = CsvImportParsers.parseText(buildCsv(qingjianCols.shuffled(rnd)), zone)
            qingjianBase.format shouldBe CsvImportFormat.QINGJIAN
            qingjianBase.errors.shouldBeEmpty()
            qingjianShuffled.rows shouldBe qingjianBase.rows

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

    @Test
    fun `BUG-002a WeChat and Alipay CSV transfers resolve deterministic accounts and reject ambiguous rows without inventing defaults`() = runBugProperty(
        bugId = "BUG-002a",
        testName = "wechat_alipay_transfer_deterministic_mapping",
        iterations = 40,
    ) { config ->
        val zone = ZoneId.of("Asia/Shanghai")
        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticNumericTxId(),
        ) { amount, txId ->
            val amt = Money.format(amount)
            val wechatHeader = listOf(
                "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)",
                "支付方式", "当前状态", "交易单号", "商户单号", "备注",
            )
            val wechatRows = listOf(
                // 1. 零钱充值: bank -> 微信零钱
                listOf("2026-06-15 09:00:00", "零钱充值", "/", "/", "/", "¥$amt", "示例储蓄卡(1001)", "充值成功", "${txId}1", "M1", "/"),
                // 2. 零钱提现 (destination in 交易对方, payMethod is 零钱): 微信零钱 -> bank
                listOf("2026-06-15 09:05:00", "零钱提现", "示例储蓄卡(1002)", "/", "/", "¥$amt", "零钱", "提现已到账", "${txId}2", "M2", "/"),
                // 3. 转入零钱通: 微信零钱 -> 零钱通
                listOf("2026-06-15 09:10:00", "转入零钱通", "/", "/", "/", "¥$amt", "零钱", "支付成功", "${txId}3", "M3", "/"),
                // 4. 零钱通转出: 零钱通 -> 微信零钱 (from product)
                listOf("2026-06-15 09:15:00", "零钱通转出", "/", "零钱通转出到零钱", "/", "¥$amt", "/", "转出成功", "${txId}4", "M4", "/"),
                // 5. 信用卡还款: 微信零钱 -> 信用卡片
                listOf("2026-06-15 09:20:00", "信用卡还款", "示例信用卡(2001)", "/", "/", "¥$amt", "零钱", "还款成功", "${txId}5", "M5", "/"),
                // 6. Ambiguous 零钱提现 (no bank anywhere) -> must error, NOT invent account
                listOf("2026-06-15 09:25:00", "零钱提现", "/", "/", "/", "¥$amt", "零钱", "提现已到账", "${txId}6", "M6", "/"),
            )
            val wxResult = CsvImportParsers.parseText("微信支付账单明细\r\n----\r\n" + buildCsvMulti(wechatHeader, wechatRows), zone)
            wxResult.format shouldBe CsvImportFormat.WECHAT_OFFICIAL
            wxResult.rows shouldHaveSize 5
            wxResult.errors shouldHaveSize 1
            wxResult.rows.map { it.accountName to it.toAccountName } shouldBe listOf(
                "示例储蓄卡(1001)" to "微信零钱",
                "微信零钱" to "示例储蓄卡(1002)",
                "微信零钱" to "零钱通",
                "零钱通" to "微信零钱",
                "微信零钱" to "示例信用卡(2001)",
            )
            wxResult.rows.all { it.kind == TransactionKind.TRANSFER }.shouldBeTrue()

            val alipayHeader = listOf(
                "交易时间", "交易分类", "交易对方", "对方账号", "商品说明", "收/支",
                "金额", "收/付款方式", "交易状态", "交易订单号", "备注",
            )
            val alipayRows = listOf(
                // 1. 余额宝转入: 支付宝 -> 余额宝
                listOf("2026-06-15 10:00:00", "投资理财", "天弘基金", "", "余额宝-单次转入", "不计收支", amt, "账户余额", "交易成功", "${txId}A1", ""),
                // 2. 余额宝转出到余额: 余额宝 -> 支付宝
                listOf("2026-06-15 10:05:00", "投资理财", "天弘基金", "", "余额宝-转出到余额", "不计收支", amt, "", "交易成功", "${txId}A2", ""),
                // 3. 余额充值: bank -> 支付宝
                listOf("2026-06-15 10:10:00", "转账", "支付宝", "", "余额充值", "不计收支", amt, "示例储蓄卡(3001)", "交易成功", "${txId}A3", ""),
                // 4. 余额提现: 支付宝 -> bank
                listOf("2026-06-15 10:15:00", "转账", "示例储蓄卡(3002)", "", "余额提现", "不计收支", amt, "账户余额", "交易成功", "${txId}A4", ""),
                // 5. 花呗还款: 支付宝 -> 花呗
                listOf("2026-06-15 10:20:00", "信用借还", "蚂蚁花呗", "", "花呗主动还款", "不计收支", amt, "账户余额", "交易成功", "${txId}A5", ""),
                // 6. Ambiguous 余额宝-转出到银行卡 (no specific card) -> must error
                listOf("2026-06-15 10:25:00", "投资理财", "天弘基金", "", "余额宝-转出到银行卡", "不计收支", amt, "", "交易成功", "${txId}A6", ""),
                // 7. Ambiguous generic 转账 (not bank/self account) -> must error
                listOf("2026-06-15 10:30:00", "转账", "示例联系人", "", "普通转账", "不计收支", amt, "账户余额", "交易成功", "${txId}A7", ""),
            )
            val aliResult = CsvImportParsers.parseText("支付宝交易记录明细查询\r\n----\r\n" + buildCsvMulti(alipayHeader, alipayRows), zone)
            aliResult.format shouldBe CsvImportFormat.ALIPAY_OFFICIAL
            aliResult.rows shouldHaveSize 5
            aliResult.errors shouldHaveSize 2
            aliResult.rows.map { it.accountName to it.toAccountName } shouldBe listOf(
                "支付宝" to "余额宝",
                "余额宝" to "支付宝",
                "示例储蓄卡(3001)" to "支付宝",
                "支付宝" to "示例储蓄卡(3002)",
                "支付宝" to "花呗",
            )
            aliResult.rows.all { it.kind == TransactionKind.TRANSFER }.shouldBeTrue()
        }
    }

    @Test
    fun `REG-08 WeChat and Alipay CSV transfer parser rejects garbage tails from 还款 and 到账 while preserving valid targets`() = runBugProperty(
        bugId = "REG-08",
        testName = "wechat_alipay_transfer_no_garbage_tail_slicing",
        iterations = 40,
    ) { config ->
        val zone = ZoneId.of("Asia/Shanghai")
        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticNumericTxId(),
        ) { amount, txId ->
            val amt = Money.format(amount)
            val wechatHeader = listOf(
                "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)",
                "支付方式", "当前状态", "交易单号", "商户单号", "备注",
            )
            val wechatRows = listOf(
                // 1. Generic 信用卡还款 -> must reject, never slice "款"
                listOf("2026-06-15 09:00:00", "信用卡还款", "/", "信用卡还款", "/", "¥$amt", "零钱", "还款成功", "${txId}W1", "MW1", "/"),
                // 2. Fallback bank credit card repayment -> must preserve "招商银行信用卡还款"
                listOf("2026-06-15 09:01:00", "信用卡还款", "/", "招商银行信用卡还款", "/", "¥$amt", "零钱", "还款成功", "${txId}W2", "MW2", "/"),
                // 3. Dash separator -> must extract "招商银行(1234)", never "款-招商银行(1234)"
                listOf("2026-06-15 09:02:00", "信用卡还款", "/", "信用卡还款-招商银行(1234)", "/", "¥$amt", "零钱", "还款成功", "${txId}W3", "MW3", "/"),
                // 4. Colon separator -> must extract "招商银行(1234)"
                listOf("2026-06-15 09:03:00", "信用卡还款", "/", "信用卡还款：招商银行(1234)", "/", "¥$amt", "零钱", "还款成功", "${txId}W4", "MW4", "/"),
                // 5. Explicit 还款给张三 -> must extract "张三"
                listOf("2026-06-15 09:04:00", "信用卡还款", "/", "还款给张三", "/", "¥$amt", "零钱", "还款成功", "${txId}W5", "MW5", "/"),
                // 6. Bare 还 not followed by 款 -> must extract "招商银行信用卡"
                listOf("2026-06-15 09:05:00", "信用卡还款", "/", "还招商银行信用卡", "/", "¥$amt", "零钱", "还款成功", "${txId}W6", "MW6", "/"),
                // 7. Single-char leftover 还账 -> must reject, never slice "账"
                listOf("2026-06-15 09:06:00", "信用卡还款", "/", "还账", "/", "¥$amt", "零钱", "还款成功", "${txId}W7", "MW7", "/"),
                // 8. Ambiguous 零钱提现到账 -> must reject, never slice "账"
                listOf("2026-06-15 09:07:00", "零钱提现", "/", "零钱提现到账", "/", "¥$amt", "零钱", "提现已到账", "${txId}W8", "MW8", "/"),
                // 9. 零钱提现到账 with valid counterparty -> must fall back to counterparty, not "账"
                listOf("2026-06-15 09:08:00", "零钱提现", "示例储蓄卡(1002)", "零钱提现到账", "/", "¥$amt", "零钱", "提现已到账", "${txId}W9", "MW9", "/"),
                // 10. Ambiguous 零钱通转出到账 -> must reject, never slice "账"
                listOf("2026-06-15 09:09:00", "零钱通转出", "/", "零钱通转出到账", "/", "¥$amt", "/", "转出成功", "${txId}W10", "MW10", "/"),
                // 11. Single-char leftover 提现至账 -> must reject, never slice "账"
                listOf("2026-06-15 09:10:00", "零钱提现", "/", "提现至账", "/", "¥$amt", "零钱", "提现已到账", "${txId}W11", "MW11", "/"),
            )
            val wxResult = CsvImportParsers.parseText("微信支付账单明细\r\n----\r\n" + buildCsvMulti(wechatHeader, wechatRows), zone)
            wxResult.format shouldBe CsvImportFormat.WECHAT_OFFICIAL
            wxResult.rows shouldHaveSize 6
            wxResult.errors shouldHaveSize 5
            wxResult.rows.map { it.accountName to it.toAccountName } shouldBe listOf(
                "微信零钱" to "招商银行信用卡还款",
                "微信零钱" to "招商银行(1234)",
                "微信零钱" to "招商银行(1234)",
                "微信零钱" to "张三",
                "微信零钱" to "招商银行信用卡",
                "微信零钱" to "示例储蓄卡(1002)",
            )
            wxResult.rows.all { row ->
                row.kind == TransactionKind.TRANSFER &&
                    row.toAccountName !in setOf("款", "账") &&
                    !row.toAccountName.startsWith("款-")
            }.shouldBeTrue()

            val alipayHeader = listOf(
                "交易时间", "交易分类", "交易对方", "对方账号", "商品说明", "收/支",
                "金额", "收/付款方式", "交易状态", "交易订单号", "备注",
            )
            val alipayRows = listOf(
                // 1. Generic 信用卡还款 -> must reject, never slice "款"
                listOf("2026-06-15 10:00:00", "信用借还", "", "", "信用卡还款", "不计收支", amt, "账户余额", "交易成功", "${txId}R1", ""),
                // 2. Fallback bank credit card repayment -> must preserve "招商银行信用卡还款"
                listOf("2026-06-15 10:01:00", "信用借还", "", "", "招商银行信用卡还款", "不计收支", amt, "账户余额", "交易成功", "${txId}R2", ""),
                // 3. Dash separator -> must extract "招商银行(1234)", never "款-招商银行(1234)"
                listOf("2026-06-15 10:02:00", "信用借还", "", "", "信用卡还款-招商银行(1234)", "不计收支", amt, "账户余额", "交易成功", "${txId}R3", ""),
                // 4. Em-dash separator -> must extract "招商银行(1234)"
                listOf("2026-06-15 10:03:00", "信用借还", "", "", "信用卡还款—招商银行(1234)", "不计收支", amt, "账户余额", "交易成功", "${txId}R4", ""),
                // 5. Explicit 还款给张三 -> must extract "张三"
                listOf("2026-06-15 10:04:00", "信用借还", "", "", "信用卡还款，还款给张三", "不计收支", amt, "账户余额", "交易成功", "${txId}R5", ""),
                // 6. Ambiguous 余额提现到账 -> must reject, never slice "账"
                listOf("2026-06-15 10:05:00", "转账", "", "", "余额提现到账", "不计收支", amt, "账户余额", "交易成功", "${txId}R6", ""),
                // 7. 余额提现到账 with valid counterparty -> must fall back to counterparty, not "账"
                listOf("2026-06-15 10:06:00", "转账", "示例储蓄卡(3002)", "", "余额提现到账", "不计收支", amt, "账户余额", "交易成功", "${txId}R7", ""),
                // 8. Ambiguous 余额宝-转出到账 -> must reject, never slice "账"
                listOf("2026-06-15 10:07:00", "投资理财", "天弘基金", "", "余额宝-转出到账", "不计收支", amt, "", "交易成功", "${txId}R8", ""),
                // 9. Ambiguous 银行卡转账到账 -> must reject, never slice "账"
                listOf("2026-06-15 10:08:00", "转账", "银行卡", "", "银行卡转账到账", "不计收支", amt, "账户余额", "交易成功", "${txId}R9", ""),
                // 10. Valid 转账到招商银行 -> must extract "招商银行"
                listOf("2026-06-15 10:09:00", "转账", "", "", "转账到招商银行", "不计收支", amt, "账户余额", "交易成功", "${txId}R10", ""),
                // 11. Single-char garbage counterparty "账" -> must reject
                listOf("2026-06-15 10:10:00", "转账", "账", "", "余额提现", "不计收支", amt, "账户余额", "交易成功", "${txId}R11", ""),
            )
            val aliResult = CsvImportParsers.parseText("支付宝交易记录明细查询\r\n----\r\n" + buildCsvMulti(alipayHeader, alipayRows), zone)
            aliResult.format shouldBe CsvImportFormat.ALIPAY_OFFICIAL
            aliResult.rows shouldHaveSize 6
            aliResult.errors shouldHaveSize 5
            aliResult.rows.map { it.accountName to it.toAccountName } shouldBe listOf(
                "支付宝" to "招商银行信用卡还款",
                "支付宝" to "招商银行(1234)",
                "支付宝" to "招商银行(1234)",
                "支付宝" to "张三",
                "支付宝" to "示例储蓄卡(3002)",
                "支付宝" to "招商银行",
            )
            aliResult.rows.all { row ->
                row.kind == TransactionKind.TRANSFER &&
                    row.toAccountName !in setOf("款", "账") &&
                    !row.toAccountName.startsWith("款-")
            }.shouldBeTrue()
        }
    }

    @Test
    fun `BUG-033 Alipay CSV skips official trailing summary and export note rows while preserving real row errors`() = runBugProperty(
        bugId = "BUG-033",
        testName = "alipay_footer_summary_filtered_without_swallowing_corrupted_rows",
        iterations = 40,
    ) { config ->
        val zone = ZoneId.of("Asia/Shanghai")
        val header = listOf(
            "交易时间", "交易分类", "交易对方", "对方账号", "商品说明", "收/支",
            "金额", "收/付款方式", "交易状态", "交易订单号", "备注",
        )
        val footerVariantsArb = Arb.element(
            listOf(
                "共2笔记录",
                "已收入：1笔 88.00元",
                "已支出：1笔 12.50元",
                "导出时间：[2026-06-15 18:00:00]",
                "特别提示：本账单仅作个人对账使用",
            ),
            listOf(
                "共2笔记录，收入：1笔 88.00元，支出：1笔 12.50元,,,,,,,,,,",
                "导出时间：2026-06-15 18:00:00,,,,,,,,,,",
                "注：部分交易可能存在延迟,,,,,,,,,,",
            ),
            listOf(
                "共2笔记录,收入：1笔 88.00元,支出：1笔 12.50元",
                "不计收支：0笔 0.00元",
                "温馨提示：请妥善保管账单文件",
            ),
            listOf(
                "#共计2笔记录",
                "总计：100.50元",
                "以上为全部交易明细",
            ),
        )
        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticNumericTxId(),
            footerVariantsArb,
            Arb.element(Charsets.UTF_8, gb18030),
        ) { amount, txId, footerLines, charset ->
            val amt = Money.format(amount)
            val dataRows = listOf(
                listOf("2026-06-15 10:00:00", "餐饮美食", "示例咖啡馆", "", "美式咖啡", "支出", amt, "余额宝", "交易成功", "${txId}1", ""),
                listOf("2026-06-15 12:00:00", "转账红包", "示例联系人", "", "转账收款", "收入", amt, "账户余额", "交易成功", "${txId}2", ""),
            )
            val cleanCsv = "支付宝交易记录明细查询\r\n----\r\n" +
                buildCsvMulti(header, dataRows) +
                footerLines.joinToString("\r\n") + "\r\n"

            val cleanResult = CsvImportParsers.parseBytes(cleanCsv.toByteArray(charset), zone)
            cleanResult.format shouldBe CsvImportFormat.ALIPAY_OFFICIAL
            cleanResult.rows shouldHaveSize 2
            cleanResult.errors.shouldBeEmpty()
            cleanResult.totalDataRows shouldBe 2

            // Genuinely corrupted rows (truncated data row + invalid amount row + unknown single-cell garbage) MUST still report errors.
            val corruptedCsv = "支付宝交易记录明细查询\r\n----\r\n" +
                buildCsvMulti(header, dataRows) +
                "2026-06-15 13:00:00,餐饮美食,截断商户\r\n" +
                "\"2026-06-15 14:00:00\",\"餐饮美食\",\"坏金额商户\",\"\",\"商品\",\"支出\",\"0.00\",\"余额宝\",\"交易成功\",\"${txId}3\",\"注：说明\"\r\n" +
                "未知乱码截断行\r\n" +
                footerLines.joinToString("\r\n") + "\r\n"

            val corruptedResult = CsvImportParsers.parseBytes(corruptedCsv.toByteArray(charset), zone)
            corruptedResult.format shouldBe CsvImportFormat.ALIPAY_OFFICIAL
            corruptedResult.rows shouldHaveSize 2
            corruptedResult.errors shouldHaveSize 3
            corruptedResult.totalDataRows shouldBe 5
        }
    }

    @Test
    fun `REG-20 restores 到账户 transfer targets while blocking 到账 status and credit-card period fake accounts`() = runBugProperty(
        bugId = "REG-20",
        testName = "wechat_alipay_transfer_account_prefix_and_credit_card_status_filtering",
        iterations = 40,
    ) { config ->
        val zone = ZoneId.of("Asia/Shanghai")
        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticNumericTxId(),
        ) { amount, txId ->
            val amt = Money.format(amount)
            val wechatHeader = listOf(
                "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)",
                "支付方式", "当前状态", "交易单号", "商户单号", "备注",
            )
            val wechatRows = listOf(
                // Valid "到账户..." targets
                listOf("2026-06-15 08:00:00", "零钱提现", "/", "零钱提现到账户(1234)", "/", "¥$amt", "零钱", "提现已到账", "${txId}W1", "MW1", "/"),
                listOf("2026-06-15 08:01:00", "零钱通转出", "/", "零钱通转出到账户(1234)", "/", "¥$amt", "/", "转出成功", "${txId}W2", "MW2", "/"),
                // Valid real credit-card targets preserved
                listOf("2026-06-15 08:02:00", "信用卡还款", "/", "招商银行信用卡还款", "/", "¥$amt", "零钱", "还款成功", "${txId}W3", "MW3", "/"),
                listOf("2026-06-15 08:03:00", "信用卡还款", "/", "信用卡还款-招商银行(1234)", "/", "¥$amt", "零钱", "还款成功", "${txId}W4", "MW4", "/"),
                listOf("2026-06-15 08:04:00", "信用卡还款", "/", "还招商银行信用卡", "/", "¥$amt", "零钱", "还款成功", "${txId}W5", "MW5", "/"),
                listOf("2026-06-15 08:05:00", "信用卡还款", "/", "招商银行信用卡还款-6月账单", "/", "¥$amt", "零钱", "还款成功", "${txId}W6", "MW6", "/"),
                listOf("2026-06-15 08:06:00", "信用卡还款", "招商银行信用卡", "已还清", "/", "¥$amt", "零钱", "还款成功", "${txId}W7", "MW7", "/"),
                // Blocked "到账" / "到账中" / "到账成功" and bare "账户"
                listOf("2026-06-15 08:10:00", "零钱提现", "/", "零钱提现到账", "/", "¥$amt", "零钱", "提现已到账", "${txId}W8", "MW8", "/"),
                listOf("2026-06-15 08:11:00", "零钱提现", "/", "零钱提现到账中", "/", "¥$amt", "零钱", "处理中", "${txId}W9", "MW9", "/"),
                listOf("2026-06-15 08:12:00", "零钱提现", "/", "零钱提现到账成功", "/", "¥$amt", "零钱", "提现已到账", "${txId}W10", "MW10", "/"),
                listOf("2026-06-15 08:13:00", "零钱通转出", "/", "零钱通转出到账中", "/", "¥$amt", "/", "转出中", "${txId}W11", "MW11", "/"),
                listOf("2026-06-15 08:14:00", "零钱通转出", "/", "零钱通转出到账成功", "/", "¥$amt", "/", "转出成功", "${txId}W12", "MW12", "/"),
                listOf("2026-06-15 08:15:00", "零钱提现", "/", "零钱提现到账户", "/", "¥$amt", "零钱", "提现已到账", "${txId}W13", "MW13", "/"),
                // Blocked credit-card status / period fake accounts
                listOf("2026-06-15 08:20:00", "信用卡还款", "/", "已还清", "/", "¥$amt", "零钱", "还款成功", "${txId}W14", "MW14", "/"),
                listOf("2026-06-15 08:21:00", "信用卡还款", "/", "还账单", "/", "¥$amt", "零钱", "还款成功", "${txId}W15", "MW15", "/"),
                listOf("2026-06-15 08:22:00", "信用卡还款", "/", "信用卡还款-6月账单", "/", "¥$amt", "零钱", "还款成功", "${txId}W16", "MW16", "/"),
                listOf("2026-06-15 08:23:00", "信用卡还款", "/", "信用卡还款-已到账", "/", "¥$amt", "零钱", "还款成功", "${txId}W17", "MW17", "/"),
                listOf("2026-06-15 08:24:00", "信用卡还款", "/", "信用卡还款：成功", "/", "¥$amt", "零钱", "还款成功", "${txId}W18", "MW18", "/"),
                listOf("2026-06-15 08:25:00", "信用卡还款", "/", "信用卡还款成功", "/", "¥$amt", "零钱", "还款成功", "${txId}W19", "MW19", "/"),
                listOf("2026-06-15 08:26:00", "信用卡还款", "/", "还信用卡账单", "/", "¥$amt", "零钱", "还款成功", "${txId}W20", "MW20", "/"),
                listOf("2026-06-15 08:27:00", "信用卡还款", "/", "信用卡还款-2026年6月账单", "/", "¥$amt", "零钱", "还款成功", "${txId}W21", "MW21", "/"),
            )
            val wxResult = CsvImportParsers.parseText("微信支付账单明细\r\n----\r\n" + buildCsvMulti(wechatHeader, wechatRows), zone)
            wxResult.format shouldBe CsvImportFormat.WECHAT_OFFICIAL
            wxResult.rows shouldHaveSize 7
            wxResult.errors shouldHaveSize 14
            wxResult.rows.map { it.accountName to it.toAccountName } shouldBe listOf(
                "微信零钱" to "账户(1234)",
                "零钱通" to "账户(1234)",
                "微信零钱" to "招商银行信用卡还款",
                "微信零钱" to "招商银行(1234)",
                "微信零钱" to "招商银行信用卡",
                "微信零钱" to "招商银行信用卡还款",
                "微信零钱" to "招商银行信用卡",
            )
            val forbiddenFakeAccounts = setOf(
                "款", "账", "清", "账单", "6月账单", "2026年6月账单", "已到账", "到账", "到账中", "到账成功",
                "成功", "已还清", "还账单", "账户", "信用卡还款-6月账单", "信用卡还款-已到账", "信用卡还款：成功",
            )
            wxResult.rows.all { row ->
                row.kind == TransactionKind.TRANSFER && row.toAccountName !in forbiddenFakeAccounts
            }.shouldBeTrue()

            val alipayHeader = listOf(
                "交易时间", "交易分类", "交易对方", "对方账号", "商品说明", "收/支",
                "金额", "收/付款方式", "交易状态", "交易订单号", "备注",
            )
            val alipayRows = listOf(
                // Valid "到账户..." targets
                listOf("2026-06-15 09:00:00", "投资理财", "天弘基金", "", "余额宝-转出到账户余额", "不计收支", amt, "", "交易成功", "${txId}A1", ""),
                listOf("2026-06-15 09:01:00", "投资理财", "天弘基金", "", "余额宝-提现到账户余额", "不计收支", amt, "", "交易成功", "${txId}A2", ""),
                listOf("2026-06-15 09:02:00", "投资理财", "天弘基金", "", "余额宝-转出到账户余额-已到账", "不计收支", amt, "", "交易成功", "${txId}A3", ""),
                listOf("2026-06-15 09:03:00", "转账", "", "", "转账到账户余额", "不计收支", amt, "示例储蓄卡(3001)", "交易成功", "${txId}A4", ""),
                listOf("2026-06-15 09:04:00", "转账", "", "", "转到账户(1234)", "不计收支", amt, "账户余额", "交易成功", "${txId}A5", ""),
                listOf("2026-06-15 09:05:00", "转账", "", "", "余额提现到账户(1234)", "不计收支", amt, "账户余额", "交易成功", "${txId}A6", ""),
                // Valid real credit-card targets preserved
                listOf("2026-06-15 09:06:00", "信用借还", "", "", "招商银行信用卡还款", "不计收支", amt, "账户余额", "交易成功", "${txId}A7", ""),
                listOf("2026-06-15 09:07:00", "信用借还", "", "", "信用卡还款-招商银行(1234)", "不计收支", amt, "账户余额", "交易成功", "${txId}A8", ""),
                listOf("2026-06-15 09:08:00", "信用卡还款", "", "", "还招商银行信用卡", "不计收支", amt, "账户余额", "交易成功", "${txId}A9", ""),
                listOf("2026-06-15 09:09:00", "信用借还", "", "", "招商银行信用卡还款-6月账单", "不计收支", amt, "账户余额", "交易成功", "${txId}A10", ""),
                // Blocked "到账" / "到账中" / "到账成功" and bare "账户"
                listOf("2026-06-15 09:10:00", "投资理财", "天弘基金", "", "余额宝-转出到账", "不计收支", amt, "", "交易成功", "${txId}A11", ""),
                listOf("2026-06-15 09:11:00", "投资理财", "天弘基金", "", "余额宝-转出到账中", "不计收支", amt, "", "交易成功", "${txId}A12", ""),
                listOf("2026-06-15 09:12:00", "投资理财", "天弘基金", "", "余额宝-提现到账成功", "不计收支", amt, "", "交易成功", "${txId}A13", ""),
                listOf("2026-06-15 09:13:00", "转账", "", "", "转账到账", "不计收支", amt, "账户余额", "交易成功", "${txId}A14", ""),
                listOf("2026-06-15 09:14:00", "转账", "", "", "转账到账中", "不计收支", amt, "账户余额", "交易成功", "${txId}A15", ""),
                listOf("2026-06-15 09:15:00", "转账", "", "", "转到账成功", "不计收支", amt, "账户余额", "交易成功", "${txId}A16", ""),
                listOf("2026-06-15 09:16:00", "转账", "", "", "转账到账户", "不计收支", amt, "示例储蓄卡(3001)", "交易成功", "${txId}A17", ""),
                listOf("2026-06-15 09:17:00", "投资理财", "天弘基金", "", "余额宝-转出到账户", "不计收支", amt, "", "交易成功", "${txId}A18", ""),
                // Blocked credit-card status / period fake accounts
                listOf("2026-06-15 09:20:00", "信用卡还款", "", "", "已还清", "不计收支", amt, "账户余额", "交易成功", "${txId}A19", ""),
                listOf("2026-06-15 09:21:00", "信用卡还款", "", "", "还账单", "不计收支", amt, "账户余额", "交易成功", "${txId}A20", ""),
                listOf("2026-06-15 09:22:00", "信用借还", "", "", "信用卡还款-6月账单", "不计收支", amt, "账户余额", "交易成功", "${txId}A21", ""),
                listOf("2026-06-15 09:23:00", "信用借还", "", "", "信用卡还款-已到账", "不计收支", amt, "账户余额", "交易成功", "${txId}A22", ""),
                listOf("2026-06-15 09:24:00", "信用借还", "", "", "信用卡还款：成功", "不计收支", amt, "账户余额", "交易成功", "${txId}A23", ""),
                listOf("2026-06-15 09:25:00", "信用借还", "", "", "信用卡还款成功", "不计收支", amt, "账户余额", "交易成功", "${txId}A24", ""),
                listOf("2026-06-15 09:26:00", "信用借还", "", "", "信用卡还款-本期账单", "不计收支", amt, "账户余额", "交易成功", "${txId}A25", ""),
            )
            val aliResult = CsvImportParsers.parseText("支付宝交易记录明细查询\r\n----\r\n" + buildCsvMulti(alipayHeader, alipayRows), zone)
            aliResult.format shouldBe CsvImportFormat.ALIPAY_OFFICIAL
            aliResult.rows shouldHaveSize 10
            aliResult.errors shouldHaveSize 15
            aliResult.rows.map { it.accountName to it.toAccountName } shouldBe listOf(
                "余额宝" to "支付宝",
                "余额宝" to "支付宝",
                "余额宝" to "支付宝",
                "示例储蓄卡(3001)" to "支付宝",
                "支付宝" to "账户(1234)",
                "支付宝" to "账户(1234)",
                "支付宝" to "招商银行信用卡还款",
                "支付宝" to "招商银行(1234)",
                "支付宝" to "招商银行信用卡",
                "支付宝" to "招商银行信用卡还款",
            )
            aliResult.rows.all { row ->
                row.kind == TransactionKind.TRANSFER && row.toAccountName !in forbiddenFakeAccounts
            }.shouldBeTrue()
        }
    }

    @Test
    fun `SSOT WeChat and Alipay CSV category inference aligns with MerchantLexicon and never emits stale 收款转账 or expense category on income`() =
        runBugProperty(
            bugId = "V12-SSOT-01",
            testName = "csv_platform_category_inference_ssot_alignment",
            iterations = 40,
        ) { config ->
            val zone = ZoneId.of("Asia/Shanghai")
            val expenseCases = Arb.of(
                Triple("优衣库官方旗舰店", "T恤", "服饰美容"),
                Triple("万达影城", "电影票", "休闲娱乐"),
                Triple("新华书店", "图书", "学习教育"),
                Triple("乐刻健身", "月卡", "运动健身"),
                Triple("美团单车", "骑行", "交通出行"),
                Triple("瑞幸咖啡", "拿铁", "餐饮美食"),
            )

            checkAll(
                config,
                expenseCases,
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { (merchant, product, expectedExpenseCat), amount, txId ->
                val amt = Money.format(amount)
                val wechatHeader = listOf(
                    "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)",
                    "支付方式", "当前状态", "交易单号", "商户单号", "备注",
                )
                val wechatRows = listOf(
                    // 1. Expense uses full MerchantLexicon (all 12 expense categories)
                    listOf("2026-06-15 10:00:00", "商户消费", merchant, product, "支出", "¥$amt", "零钱", "支付成功", "${txId}C1", "MC1", "/"),
                    // 2. Income transfer with meal note must stay "转账收款", NEVER "收款转账" or "餐饮美食"
                    listOf("2026-06-15 10:05:00", "转账", "示例同事", "吃饭AA", "收入", "¥$amt", "零钱", "已收钱", "${txId}C2", "MC2", "/"),
                    // 3. Income redpacket maps to seeded "人情红包"
                    listOf("2026-06-15 10:10:00", "微信红包", "示例家人", "/", "收入", "¥$amt", "零钱", "已存入零钱", "${txId}C3", "MC3", "/"),
                    // 4. Income salary maps to seeded "工资薪酬"
                    listOf("2026-06-15 10:15:00", "转账", "星河科技", "代发工资", "收入", "¥$amt", "零钱", "已收钱", "${txId}C4", "MC4", "/"),
                )
                val wxResult = CsvImportParsers.parseText("微信支付账单明细\r\n----\r\n" + buildCsvMulti(wechatHeader, wechatRows), zone)
                wxResult.errors.shouldBeEmpty()
                wxResult.rows.map { it.category } shouldBe listOf(
                    expectedExpenseCat,
                    "转账收款",
                    "人情红包",
                    "工资薪酬",
                )
                wxResult.rows.none { it.category == "收款转账" }.shouldBeTrue()

                // 5. Alipay CSV keeps explicit 交易分类 verbatim and falls back to MerchantLexicon when blank
                val alipayHeader = listOf(
                    "交易时间", "交易分类", "交易对方", "对方账号", "商品说明", "收/支",
                    "金额", "收/付款方式", "交易状态", "交易订单号", "备注",
                )
                val alipayRows = listOf(
                    listOf("2026-06-15 11:00:00", "自定义官方分类", merchant, "", product, "支出", amt, "余额宝", "交易成功", "${txId}AC1", ""),
                    listOf("2026-06-15 11:05:00", "", merchant, "", product, "支出", amt, "余额宝", "交易成功", "${txId}AC2", ""),
                    listOf("2026-06-15 11:10:00", "", "示例同事", "", "吃饭AA转账收款", "收入", amt, "账户余额", "交易成功", "${txId}AC3", ""),
                )
                val aliResult = CsvImportParsers.parseText("支付宝交易记录明细查询\r\n----\r\n" + buildCsvMulti(alipayHeader, alipayRows), zone)
                aliResult.errors.shouldBeEmpty()
                aliResult.rows.map { it.category } shouldBe listOf(
                    "自定义官方分类",
                    expectedExpenseCat,
                    "转账收款",
                )
            }
        }

    @Test
    fun `P0-3 WeChat official CSV parses paired full and partial refunds as REFUND instead of INCOME`() =
        runBugProperty(
            bugId = "P0-3",
            testName = "wechat_csv_refund_rows_classified_as_refund_not_income",
            iterations = 40,
        ) { config ->
            val zone = ZoneId.of("Asia/Shanghai")
            val wechatHeader = listOf(
                "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)",
                "支付方式", "当前状态", "交易单号", "商户单号", "备注",
            )
            checkAll(
                config,
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { rawAmt, txId ->
                val origAmt = rawAmt.coerceAtLeast(200L)
                val partialRefundAmt = (origAmt / 3L).coerceAtLeast(1L)
                val fullRefundAmt = origAmt + 100L
                val rows = listOf(
                    // WeChat CSV exports newest-first: partial refund row appears above its original expense
                    listOf("2026-06-15 12:30:00", "商户消费-退款", "美团外卖", "牛肉面套餐", "收入", "¥${Money.format(partialRefundAmt)}", "/", "已存入零钱", "${txId}PR1", "M_PART_$txId", "/"),
                    listOf("2026-06-15 12:00:00", "商户消费", "美团外卖", "牛肉面套餐", "支出", "¥${Money.format(origAmt)}", "零钱", "已退款￥${Money.format(partialRefundAmt)}", "${txId}PE1", "M_PART_$txId", "/"),
                    // Paired full refund: refund row has 收/支=收入 & 当前状态=已存入零钱, original row has 已全额退款
                    listOf("2026-06-15 11:50:00", "商户消费-退款", "示例书店", "精装书", "收入", "¥${Money.format(fullRefundAmt)}", "零钱", "已存入零钱", "${txId}FR1", "M_FULL_$txId", "/"),
                    listOf("2026-06-15 11:40:00", "商户消费", "示例书店", "精装书", "支出", "¥${Money.format(fullRefundAmt)}", "零钱", "已全额退款", "${txId}FE1", "M_FULL_$txId", "/"),
                    // Genuine friend transfer income must STILL parse as INCOME
                    listOf("2026-06-15 10:00:00", "微信转账", "示例好友", "聚餐AA", "收入", "¥${Money.format(origAmt)}", "零钱", "已收钱", "${txId}INC1", "M_INC_$txId", "/"),
                )

                val result = CsvImportParsers.parseText(
                    "微信支付账单明细\r\n----\r\n" + buildCsvMulti(wechatHeader, rows),
                    zone,
                )
                result.format shouldBe CsvImportFormat.WECHAT_OFFICIAL
                // Only the skipped full-refund original expense is an error row
                result.errors shouldHaveSize 1
                result.rows shouldHaveSize 4

                val incomes = result.rows.filter { it.kind == TransactionKind.INCOME }
                incomes shouldHaveSize 1
                incomes.single().transactionId shouldBe "${txId}INC1"

                val refunds = result.rows.filter { it.kind == TransactionKind.REFUND }
                refunds shouldHaveSize 2
                val partialRefund = refunds.single { it.amountCents == partialRefundAmt }
                partialRefund.accountName shouldBe ""
                partialRefund.externalRefundId shouldBe "${txId}PR1"
                val fullRefund = refunds.single { it.amountCents == fullRefundAmt }
                fullRefund.transactionId shouldBe "${txId}FE1"
                fullRefund.externalRefundId shouldBe "${txId}FR1"
            }
        }

    @Test
    fun `P1-17 Alipay official CSV parses income-marked refund rows as REFUND without breaking genuine income or expense`() =
        runBugProperty(
            bugId = "P1-17",
            testName = "alipay_csv_income_direction_refund_rows_classified_as_refund",
            iterations = 40,
        ) { config ->
            val zone = ZoneId.of("Asia/Shanghai")
            val alipayHeader = listOf(
                "交易时间", "交易分类", "交易对方", "对方账号", "商品说明", "收/支",
                "金额", "收/付款方式", "交易状态", "交易订单号", "备注",
            )
            checkAll(
                config,
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticNumericTxId(),
                Arb.element(Charsets.UTF_8, gb18030),
            ) { rawAmt, txId, charset ->
                val origAmt = rawAmt.coerceAtLeast(200L)
                val refundAmt = (origAmt / 2L).coerceAtLeast(1L)
                val origStr = Money.format(origAmt)
                val refStr = Money.format(refundAmt)

                val rows = listOf(
                    // 1. Original expense row (must stay EXPENSE even if status mentions 退款成功)
                    listOf("2026-06-15 10:00:00", "餐饮美食", "示例餐饮店", "", "牛肉面套餐", "支出", origStr, "余额宝", "交易成功", "${txId}E1", ""),
                    listOf("2026-06-15 10:05:00", "服饰装扮", "示例服饰店", "", "纯棉外套", "支出", origStr, "花呗", "退款成功", "${txId}E2", ""),
                    // 2. Alipay refund row marked 收/支=收入 + 交易状态=退款成功 + 商品说明=退款-...
                    listOf("2026-06-15 11:00:00", "餐饮美食", "示例餐饮店", "", "退款-牛肉面套餐", "收入", refStr, "余额宝", "退款成功", "${txId}E1_R1", ""),
                    // 3. Alipay refund row marked 收/支=收入 + 交易状态=退款成功 (product without 退款 prefix)
                    listOf("2026-06-15 11:05:00", "服饰装扮", "示例服饰店", "", "纯棉外套", "收入", refStr, "花呗", "退款成功", "${txId}E2_R2", ""),
                    // 4. Alipay refund row marked 收/支=收入 + 商品说明 startsWith 退款 (status=交易成功)
                    listOf("2026-06-15 11:10:00", "日用百货", "示例超市", "", "退款-抽纸整箱", "收入", refStr, "账户余额", "交易成功", "${txId}E3_R3", ""),
                    // 5. Alipay refund row marked 收/支=收入 + 交易分类=退款
                    listOf("2026-06-15 11:15:00", "退款", "示例书店", "", "退货款项", "收入", refStr, "账户余额", "交易成功", "${txId}E4_R4", ""),
                    // 6. Existing 收/支=不计收支 refund row still parses as REFUND
                    listOf("2026-06-15 11:20:00", "日用百货", "示例商铺", "", "商品部分退款", "不计收支", refStr, "余额宝", "退款成功", "${txId}E5_R5", ""),
                    // 7. Genuine income rows MUST remain INCOME (including casual mention of 退款 in middle of personal transfer note)
                    listOf("2026-06-15 12:00:00", "转账红包", "示例同事", "", "聚餐AA收款", "收入", origStr, "账户余额", "交易成功", "${txId}I1", ""),
                    listOf("2026-06-15 12:05:00", "转账红包", "示例好友", "", "帮你代付后退款给你", "收入", origStr, "账户余额", "交易成功", "${txId}I2", ""),
                )

                val csv = "支付宝交易记录明细查询\r\n----\r\n" + buildCsvMulti(alipayHeader, rows)
                val result = CsvImportParsers.parseBytes(csv.toByteArray(charset), zone)
                result.format shouldBe CsvImportFormat.ALIPAY_OFFICIAL
                result.errors.shouldBeEmpty()
                result.rows shouldHaveSize 9

                val byTxId = result.rows.associateBy { it.transactionId }
                byTxId["${txId}E1"]!!.kind shouldBe TransactionKind.EXPENSE
                byTxId["${txId}E2"]!!.kind shouldBe TransactionKind.EXPENSE
                byTxId["${txId}E1_R1"]!!.kind shouldBe TransactionKind.REFUND
                byTxId["${txId}E2_R2"]!!.kind shouldBe TransactionKind.REFUND
                byTxId["${txId}E3_R3"]!!.kind shouldBe TransactionKind.REFUND
                byTxId["${txId}E4_R4"]!!.kind shouldBe TransactionKind.REFUND
                byTxId["${txId}E5_R5"]!!.kind shouldBe TransactionKind.REFUND
                byTxId["${txId}I1"]!!.kind shouldBe TransactionKind.INCOME
                byTxId["${txId}I2"]!!.kind shouldBe TransactionKind.INCOME
            }
        }

    @Test
    fun `P0-6 QingJian CSV header and parser preserve refundOfUid and reviewState while rejecting invalid values and keeping legacy compat`() =
        runBugProperty(
            bugId = "P0-6",
            testName = "qingjian_csv_refund_of_uid_and_review_state_codec",
            iterations = 40,
        ) { config ->
            val zone = ZoneId.of("Asia/Shanghai")
            val legacy24Header = CsvCodecSupport.QINGJIAN_REQUIRED_HEADER + listOf("优惠金额", "关联原单UID", "复核状态")
            val expectedHeader = legacy24Header + listOf("时间ISO", "录入时间ISO")
            CsvCodecSupport.QINGJIAN_HEADER shouldBe expectedHeader

            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticUuid(),
                SyntheticArbs.syntheticUuid(),
                SyntheticArbs.syntheticNumericTxId(),
                SyntheticArbs.shuffled(expectedHeader.indices.toList()),
            ) { ts, rawAmt, merchant, expUid, refUid, numericParentUid, perm ->
                val origAmt = rawAmt.coerceAtLeast(200L)
                val refundAmt = (origAmt / 2L).coerceAtLeast(1L)
                val numericRefUid = "${numericParentUid}9"

                // 1. Export -> parse lossless round-trip (including 15+ digit numeric refundOfUid Excel protection + REVIEW state)
                val exportRows = listOf(
                    CsvExportRow(
                        uid = expUid,
                        occurredAtMs = ts,
                        kind = TransactionKind.EXPENSE,
                        amountCents = origAmt,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = merchant,
                        note = "原消费",
                        source = Source.MANUAL,
                        origin = "manual:test",
                        recordedAtMs = ts,
                        reviewState = CsvCodecSupport.REVIEW_STATE_POSTED,
                    ),
                    CsvExportRow(
                        uid = refUid,
                        occurredAtMs = ts + 60_000L,
                        kind = TransactionKind.REFUND,
                        amountCents = refundAmt,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = merchant,
                        note = "待核对部分退款",
                        source = Source.NOTIFICATION,
                        origin = "bank:cmb",
                        recordedAtMs = ts + 60_000L,
                        refundOfUid = expUid,
                        reviewState = CsvCodecSupport.REVIEW_STATE_REVIEW,
                    ),
                    CsvExportRow(
                        uid = numericRefUid,
                        occurredAtMs = ts + 120_000L,
                        kind = TransactionKind.REFUND,
                        amountCents = refundAmt,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = merchant,
                        note = "长数字UID退款",
                        source = Source.MANUAL,
                        origin = "manual:test",
                        recordedAtMs = ts + 120_000L,
                        refundOfUid = numericParentUid,
                        reviewState = CsvCodecSupport.REVIEW_STATE_POSTED,
                    ),
                )
                val exportedBytes = CsvExporter.exportToBytes(exportRows, zone)
                val exportedText = exportedBytes.toString(Charsets.UTF_8).removePrefix(CsvCodecSupport.UTF8_BOM)
                val grid = CsvCodecSupport.parseRfc4180Rows(exportedText)
                grid.first() shouldBe expectedHeader
                // Long numeric parent UID in col 22 must be apostrophe-escaped against Excel precision loss.
                grid[3][22] shouldBe "'$numericParentUid"
                grid[1][23] shouldBe "已入账"
                grid[2][23] shouldBe "待核对"

                val reimported = CsvImportParsers.parseBytes(exportedBytes, zone)
                reimported.format shouldBe CsvImportFormat.QINGJIAN
                reimported.errors.shouldBeEmpty()
                reimported.rows shouldHaveSize 3
                reimported.rows[0].refundOfUid shouldBe null
                reimported.rows[0].reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED
                reimported.rows[1].refundOfUid shouldBe expUid
                reimported.rows[1].reviewState shouldBe CsvCodecSupport.REVIEW_STATE_REVIEW
                reimported.rows[2].refundOfUid shouldBe numericParentUid
                reimported.rows[2].reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED

                // Column-order permutation invariance on 26-col QingJian CSV
                val shuffledCsv = buildCsvMulti(
                    perm.map { grid.first()[it] },
                    grid.drop(1).map { r -> perm.map { r[it] } },
                )
                val shuffledParsed = CsvImportParsers.parseText(shuffledCsv, zone)
                shuffledParsed.errors.shouldBeEmpty()
                shuffledParsed.rows shouldBe reimported.rows
            }

            // 2. Review state label aliases (POSTED/REVIEW/已入账/待核对/待复核/blank) on legacy 24-col + 21/22-col compat
            val aliasRows = listOf(
                listOf("2026-06-15 12:00:00", "默认账本", "支出", "餐饮美食", "10.00", "CNY", "微信零钱", "", "门店A", "", "u-alias-1", "", "手动记账", "manual", "2026-06-15 12:00:00", "交易时间", "", "", "", "", "", "", "", ""),
                listOf("2026-06-15 12:01:00", "默认账本", "支出", "餐饮美食", "10.00", "CNY", "微信零钱", "", "门店B", "", "u-alias-2", "", "手动记账", "manual", "2026-06-15 12:01:00", "交易时间", "", "", "", "", "", "", "", "POSTED"),
                listOf("2026-06-15 12:02:00", "默认账本", "支出", "餐饮美食", "10.00", "CNY", "微信零钱", "", "门店C", "", "u-alias-3", "", "手动记账", "manual", "2026-06-15 12:02:00", "交易时间", "", "", "", "", "", "", "", "REVIEW"),
                listOf("2026-06-15 12:03:00", "默认账本", "支出", "餐饮美食", "10.00", "CNY", "微信零钱", "", "门店D", "", "u-alias-4", "", "手动记账", "manual", "2026-06-15 12:03:00", "交易时间", "", "", "", "", "", "", "", "待复核"),
            )
            val aliasParsed = CsvImportParsers.parseText(buildCsvMulti(legacy24Header, aliasRows), zone)
            aliasParsed.errors.shouldBeEmpty()
            aliasParsed.rows.map { it.reviewState } shouldBe listOf("POSTED", "POSTED", "REVIEW", "REVIEW")

            val legacy21Header = CsvCodecSupport.QINGJIAN_REQUIRED_HEADER
            val legacy21Row = listOf(
                "2026-06-15 12:00:00", "默认账本", "支出", "餐饮美食", "20.00", "CNY",
                "微信零钱", "", "老版本21列", "", "u-legacy-21", "",
                "手动记账", "manual", "2026-06-15 12:00:00", "交易时间",
                "", "", "", "", "",
            )
            val legacy21Parsed = CsvImportParsers.parseText(buildCsvMulti(legacy21Header, listOf(legacy21Row)), zone)
            legacy21Parsed.errors.shouldBeEmpty()
            legacy21Parsed.rows.single().refundOfUid shouldBe null
            legacy21Parsed.rows.single().reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED

            val legacy22Header = CsvCodecSupport.QINGJIAN_REQUIRED_HEADER + "优惠金额"
            val legacy22Parsed = CsvImportParsers.parseText(buildCsvMulti(legacy22Header, listOf(legacy21Row + "2.00")), zone)
            legacy22Parsed.errors.shouldBeEmpty()
            legacy22Parsed.rows.single().discountCents shouldBe 200L
            legacy22Parsed.rows.single().refundOfUid shouldBe null
            legacy22Parsed.rows.single().reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED

            // 3. Invalid refundOfUid / reviewState rows must be counted in errors (never silently accepted)
            val invalidRows = listOf(
                // Non-refund carrying refundOfUid
                listOf("2026-06-15 12:00:00", "默认账本", "支出", "餐饮美食", "10.00", "CNY", "微信零钱", "", "门店", "", "u-bad-1", "", "手动记账", "manual", "2026-06-15 12:00:00", "交易时间", "", "", "", "", "", "", "u-parent", "已入账"),
                // Refund referencing itself
                listOf("2026-06-15 12:01:00", "默认账本", "退款", "餐饮美食", "10.00", "CNY", "微信零钱", "", "门店", "", "u-self", "", "手动记账", "manual", "2026-06-15 12:01:00", "交易时间", "", "", "", "", "", "", "u-self", "已入账"),
                // Unknown reviewState
                listOf("2026-06-15 12:02:00", "默认账本", "支出", "餐饮美食", "10.00", "CNY", "微信零钱", "", "门店", "", "u-bad-3", "", "手动记账", "manual", "2026-06-15 12:02:00", "交易时间", "", "", "", "", "", "", "", "未知状态"),
            )
            val badParsed = CsvImportParsers.parseText(buildCsvMulti(legacy24Header, invalidRows), zone)
            badParsed.rows.shouldBeEmpty()
            badParsed.errors shouldHaveSize 3

            // 4. CsvExporter rejects invalid refundOfUid / reviewState upfront
            shouldThrow<IllegalArgumentException> {
                CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "exp-bad-ref",
                            occurredAtMs = 1_750_000_000_000L,
                            kind = TransactionKind.EXPENSE,
                            amountCents = 1_000L,
                            category = "餐饮美食",
                            refundOfUid = "other-uid",
                        ),
                    ),
                    zone,
                )
            }
            shouldThrow<IllegalArgumentException> {
                CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "ref-self",
                            occurredAtMs = 1_750_000_000_000L,
                            kind = TransactionKind.REFUND,
                            amountCents = 1_000L,
                            category = "餐饮美食",
                            refundOfUid = "ref-self",
                        ),
                    ),
                    zone,
                )
            }
            shouldThrow<IllegalArgumentException> {
                CsvExporter.exportToBytes(
                    listOf(
                        CsvExportRow(
                            uid = "exp-bad-review",
                            occurredAtMs = 1_750_000_000_000L,
                            kind = TransactionKind.EXPENSE,
                            amountCents = 1_000L,
                            category = "餐饮美食",
                            reviewState = "INVALID",
                        ),
                    ),
                    zone,
                )
            }
        }

    @Test
    fun `B11 QingJian CSV preserves exact occurredAtMs and recordedAtMs across UTC+8 to UTC and America New_York while keeping human-readable local time`() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val utc = ZoneId.of("UTC")
        val newYork = ZoneId.of("America/New_York")
        val occurredAtMs = ZonedDateTime.of(2026, 1, 1, 0, 30, 0, 456_000_000, shanghai)
            .toInstant()
            .toEpochMilli()
        val recordedAtMs = occurredAtMs + 61_789L
        val row = CsvExportRow(
            uid = "b11-cross-tz-1",
            occurredAtMs = occurredAtMs,
            kind = TransactionKind.EXPENSE,
            amountCents = 3_850L,
            category = "餐饮美食",
            accountName = "微信零钱",
            merchant = "跨时区商户",
            note = "UTC+8 跨日账单",
            source = Source.MANUAL,
            origin = "manual:test",
            recordedAtMs = recordedAtMs,
            timeExplicit = true,
            ledgerName = "默认账本",
        )

        val bytes = CsvExporter.exportToBytes(listOf(row), shanghai)
        val grid = CsvCodecSupport.parseRfc4180Rows(
            bytes.toString(Charsets.UTF_8).removePrefix(CsvCodecSupport.UTF8_BOM),
        )
        val header = grid.first()
        val dataRow = grid[1]
        dataRow[header.indexOf("时间")] shouldBe "2026-01-01 00:30:00"
        dataRow[header.indexOf("录入时间")] shouldBe "2026-01-01 00:31:02"

        for (importZone in listOf(utc, newYork, shanghai)) {
            val parsed = CsvImportParsers.parseBytes(bytes, importZone)
            parsed.format shouldBe CsvImportFormat.QINGJIAN
            parsed.errors.shouldBeEmpty()
            parsed.rows shouldHaveSize 1
            parsed.rows.single().occurredAtMs shouldBe occurredAtMs
            parsed.rows.single().recordedAtMs shouldBe recordedAtMs
        }

        // Column-order permutation invariance across cross-timezone re-import.
        val reversedOrder = header.indices.reversed()
        val permutedCsv = buildCsvMulti(
            reversedOrder.map { header[it] },
            listOf(reversedOrder.map { dataRow[it] }),
        )
        val permutedParsed = CsvImportParsers.parseText(permutedCsv, utc)
        permutedParsed.format shouldBe CsvImportFormat.QINGJIAN
        permutedParsed.errors.shouldBeEmpty()
        permutedParsed.rows shouldHaveSize 1
        permutedParsed.rows.single().occurredAtMs shouldBe occurredAtMs
        permutedParsed.rows.single().recordedAtMs shouldBe recordedAtMs
    }

    @Test
    fun `B11 QingJian CSV disambiguates DST fall-back identical wall-clock instants across same-zone and cross-zone re-import`() {
        val newYork = ZoneId.of("America/New_York")
        val utc = ZoneId.of("UTC")
        val shanghai = ZoneId.of("Asia/Shanghai")
        val earlierInstant = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 123_000_000, ZoneOffset.ofHours(-4))
            .toInstant()
            .toEpochMilli()
        val laterInstant = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 123_000_000, ZoneOffset.ofHours(-5))
            .toInstant()
            .toEpochMilli()
        (laterInstant - earlierInstant) shouldBe 3_600_000L
        Instant.ofEpochMilli(earlierInstant).atZone(newYork).format(CsvCodecSupport.exportTimestampFormatter) shouldBe
            "2026-11-01 01:30:00"
        Instant.ofEpochMilli(laterInstant).atZone(newYork).format(CsvCodecSupport.exportTimestampFormatter) shouldBe
            "2026-11-01 01:30:00"

        val rows = listOf(
            CsvExportRow(
                uid = "b11-dst-edt",
                occurredAtMs = earlierInstant,
                kind = TransactionKind.EXPENSE,
                amountCents = 1_200L,
                category = "餐饮美食",
                accountName = "微信零钱",
                merchant = "夏令时商户A",
                recordedAtMs = earlierInstant + 5_000L,
            ),
            CsvExportRow(
                uid = "b11-dst-est",
                occurredAtMs = laterInstant,
                kind = TransactionKind.EXPENSE,
                amountCents = 2_400L,
                category = "餐饮美食",
                accountName = "微信零钱",
                merchant = "冬令时商户B",
                recordedAtMs = laterInstant + 5_000L,
            ),
        )

        val bytes = CsvExporter.exportToBytes(rows, newYork)
        val grid = CsvCodecSupport.parseRfc4180Rows(
            bytes.toString(Charsets.UTF_8).removePrefix(CsvCodecSupport.UTF8_BOM),
        )
        val timeColIdx = grid.first().indexOf("时间")
        grid[1][timeColIdx] shouldBe "2026-11-01 01:30:00"
        grid[2][timeColIdx] shouldBe "2026-11-01 01:30:00"

        for (importZone in listOf(newYork, utc, shanghai)) {
            val parsed = CsvImportParsers.parseBytes(bytes, importZone)
            parsed.format shouldBe CsvImportFormat.QINGJIAN
            parsed.errors.shouldBeEmpty()
            parsed.rows shouldHaveSize 2
            parsed.rows[0].occurredAtMs shouldBe earlierInstant
            parsed.rows[1].occurredAtMs shouldBe laterInstant
            (parsed.rows[1].occurredAtMs - parsed.rows[0].occurredAtMs) shouldBe 3_600_000L
            parsed.rows[0].recordedAtMs shouldBe (earlierInstant + 5_000L)
            parsed.rows[1].recordedAtMs shouldBe (laterInstant + 5_000L)
        }
    }

    @Test
    fun `B11 legacy offset-less 21 to 24 column QingJian CSV and WeChat Alipay Qianji formats preserve exact backward compatibility`() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val utc = ZoneId.of("UTC")
        val wallClock = "2026-01-01 00:30:00"
        val expectedShanghaiMs = ZonedDateTime.of(2026, 1, 1, 0, 30, 0, 0, shanghai).toInstant().toEpochMilli()
        val expectedUtcMs = ZonedDateTime.of(2026, 1, 1, 0, 30, 0, 0, utc).toInstant().toEpochMilli()

        val base21Row = listOf(
            wallClock, "默认账本", "支出", "餐饮美食", "25.00", "CNY",
            "微信零钱", "", "旧版商户", "", "b11-legacy-uid", "",
            "手动记账", "manual", wallClock, "交易时间",
            "", "", "", "", "",
        )
        val legacyVariants = listOf(
            CsvCodecSupport.QINGJIAN_REQUIRED_HEADER to base21Row,
            (CsvCodecSupport.QINGJIAN_REQUIRED_HEADER + "优惠金额") to (base21Row + "1.00"),
            (CsvCodecSupport.QINGJIAN_REQUIRED_HEADER + listOf("标签", "需要报销")) to (base21Row + listOf("[]", "否")),
            (CsvCodecSupport.QINGJIAN_REQUIRED_HEADER + listOf("优惠金额", "关联原单UID", "复核状态")) to (base21Row + listOf("", "", "已入账")),
        )
        for ((legacyHeader, legacyRow) in legacyVariants) {
            val csvText = buildCsvMulti(legacyHeader, listOf(legacyRow))
            val parsedShanghai = CsvImportParsers.parseText(csvText, shanghai)
            parsedShanghai.format shouldBe CsvImportFormat.QINGJIAN
            parsedShanghai.errors.shouldBeEmpty()
            parsedShanghai.rows.single().occurredAtMs shouldBe expectedShanghaiMs
            parsedShanghai.rows.single().recordedAtMs shouldBe expectedShanghaiMs

            val parsedUtc = CsvImportParsers.parseText(csvText, utc)
            parsedUtc.format shouldBe CsvImportFormat.QINGJIAN
            parsedUtc.errors.shouldBeEmpty()
            parsedUtc.rows.single().occurredAtMs shouldBe expectedUtcMs
        }

        // WeChat Official CSV (UTF-8), Alipay Official CSV (GB18030), and Qianji V10 CSV regression sanity.
        val wechatCsv = "微信支付账单明细\r\n----\r\n" + buildCsvMulti(
            listOf("交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号", "商户单号", "备注"),
            listOf(listOf(wallClock, "商户消费", "示例咖啡馆", "拿铁", "支出", "¥18.00", "零钱", "支付成功", "420000111122223333", "M1", "/")),
        )
        val wxParsed = CsvImportParsers.parseText(wechatCsv, shanghai)
        wxParsed.format shouldBe CsvImportFormat.WECHAT_OFFICIAL
        wxParsed.errors.shouldBeEmpty()
        wxParsed.rows.single().occurredAtMs shouldBe expectedShanghaiMs

        val alipayCsv = "支付宝交易记录明细查询\r\n----\r\n" + buildCsvMulti(
            listOf("交易时间", "交易分类", "交易对方", "对方账号", "商品说明", "收/支", "金额", "收/付款方式", "交易状态", "交易订单号", "备注"),
            listOf(listOf(wallClock, "餐饮美食", "示例餐馆", "", "午餐", "支出", "32.00", "余额宝", "交易成功", "202601010001", "")),
        )
        val aliParsed = CsvImportParsers.parseBytes(alipayCsv.toByteArray(gb18030), shanghai)
        aliParsed.format shouldBe CsvImportFormat.ALIPAY_OFFICIAL
        aliParsed.errors.shouldBeEmpty()
        aliParsed.rows.single().occurredAtMs shouldBe expectedShanghaiMs

        val qianjiCsv = buildCsvMulti(
            listOf("时间", "分类", "二级分类", "类型", "金额", "账户1", "账户2", "备注", "账单标记", "手续费", "优惠券", "标签", "账单图片"),
            listOf(listOf(wallClock, "餐饮", "早饭", "支出", "12.00", "微信零钱", "", "商户：示例早餐店", "", "", "", "", "")),
        )
        val qjParsed = CsvImportParsers.parseText(qianjiCsv, shanghai)
        qjParsed.format shouldBe CsvImportFormat.QIANJI_V10
        qjParsed.errors.shouldBeEmpty()
        qjParsed.rows.single().occurredAtMs shouldBe expectedShanghaiMs
    }

    @Test
    fun `B11 blank ISO cells fall back to local wall-clock and malformed ISO timestamps are strictly counted in errors`() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val utc = ZoneId.of("UTC")
        val header = CsvCodecSupport.QINGJIAN_HEADER
        val expectedLocalMs = ZonedDateTime.of(2026, 1, 1, 0, 30, 0, 0, shanghai).toInstant().toEpochMilli()

        // 1. Blank 时间ISO / 录入时间ISO in 26-col CSV falls back cleanly to local 时间 / 录入时间 in zoneId.
        val blankIsoRow = listOf(
            "2026-01-01 00:30:00", "默认账本", "支出", "餐饮美食", "15.00", "CNY",
            "微信零钱", "", "空白ISO商户", "", "b11-blank-iso", "",
            "手动记账", "manual", "2026-01-01 00:30:00", "交易时间",
            "", "", "", "", "", "", "", "已入账", "", "",
        )
        val blankParsed = CsvImportParsers.parseText(buildCsvMulti(header, listOf(blankIsoRow)), shanghai)
        blankParsed.format shouldBe CsvImportFormat.QINGJIAN
        blankParsed.errors.shouldBeEmpty()
        blankParsed.rows.single().occurredAtMs shouldBe expectedLocalMs
        blankParsed.rows.single().recordedAtMs shouldBe expectedLocalMs

        // 2. Malformed non-blank 时间ISO or 录入时间ISO MUST be counted in errors (never silently ignored).
        fun rowWithIso(uid: String, localTime: String, isoOccurred: String, isoRecorded: String): List<String> = listOf(
            localTime, "默认账本", "支出", "餐饮美食", "15.00", "CNY",
            "微信零钱", "", "异常ISO商户", "", uid, "",
            "手动记账", "manual", "2026-01-01 00:30:00", "交易时间",
            "", "", "", "", "", "", "", "已入账", isoOccurred, isoRecorded,
        )
        val invalidIsoRows = listOf(
            rowWithIso("b11-bad-1", "2026-01-01 00:30:00", "not-a-timestamp", "2026-01-01T00:30:00+08:00"),
            rowWithIso("b11-bad-2", "2026-01-01 00:30:00", "2026-01-01 00:30:00", "2026-01-01T00:30:00+08:00"),
            rowWithIso("b11-bad-3", "2026-01-01 00:30:00", "2026-02-30T12:00:00+08:00", "2026-01-01T00:30:00+08:00"),
            rowWithIso("b11-bad-4", "2026-01-01 00:30:00", "1970-01-01T00:00:00Z", "2026-01-01T00:30:00+08:00"),
            rowWithIso("b11-bad-5", "2026-01-01 00:30:00", "2026-01-01T00:30:00+08:00", "2026-02-30T12:00:00+08:00"),
            rowWithIso("b11-bad-6", "", "2026-01-01T00:30:00+08:00", "2026-01-01T00:30:00+08:00"),
            rowWithIso("b11-bad-7", "2026-01-01 00:30:00", "2026-01-01T00:30:00+08:00" + "0".repeat(50), ""),
        )
        val badIsoParsed = CsvImportParsers.parseText(buildCsvMulti(header, invalidIsoRows), utc)
        badIsoParsed.rows.shouldBeEmpty()
        badIsoParsed.errors shouldHaveSize invalidIsoRows.size

        // 3. CsvExporter rejects invalid recordedAtMs upfront.
        shouldThrow<IllegalArgumentException> {
            CsvExporter.exportToBytes(
                listOf(
                    CsvExportRow(
                        uid = "b11-bad-recorded",
                        occurredAtMs = expectedLocalMs,
                        kind = TransactionKind.EXPENSE,
                        amountCents = 1_000L,
                        category = "餐饮美食",
                        recordedAtMs = 0L,
                    ),
                ),
                shanghai,
            )
        }
    }

    @Test
    fun `B10 CsvExporter assessExport and exportStreamingWithMetrics enforce exact 50000 vs 50001 row and 16 MiB vs 16 MiB plus 1 byte boundaries with linkedRefundCount`() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val baseTs = ZonedDateTime.of(2026, 6, 15, 12, 0, 0, 0, shanghai).toInstant().toEpochMilli()

        // 1. Linked refund counting & exact byte parity between assessExport and exportStreamingWithMetrics.
        val sampleMixed = listOf(
            CsvExportRow("e1", baseTs, TransactionKind.EXPENSE, 5_000L, "食", ledgerName = "L", merchant = "店A", note = "中文字段😀"),
            CsvExportRow("r1", baseTs + 1_000L, TransactionKind.REFUND, 1_000L, "食", ledgerName = "L", refundOfUid = "e1"),
            CsvExportRow("r2", baseTs + 2_000L, TransactionKind.REFUND, 500L, "食", ledgerName = "L", refundOfUid = null),
            CsvExportRow("t1", baseTs + 3_000L, TransactionKind.TRANSFER, 2_000L, "转", accountName = "A", toAccountName = "B", ledgerName = "L"),
        )
        val assessedMixed = CsvExporter.assessExport(sampleMixed, shanghai)
        val trackedOut = CloseTrackingOutputStream()
        val writtenMixed = CsvExporter.exportStreamingWithMetrics(sampleMixed, trackedOut, shanghai)
        trackedOut.closed.shouldBeFalse()
        assessedMixed shouldBe writtenMixed
        assessedMixed.rowCount shouldBe 4
        assessedMixed.utf8ByteSize shouldBe trackedOut.size().toLong()
        assessedMixed.linkedRefundCount shouldBe 1
        assessedMixed.isRoundTripSafe.shouldBeTrue()

        // 2. Exact 50,000 vs 50,001 row boundary (staying under 16 MiB).
        val rowTemplate = CsvExportRow(
            uid = "u00000",
            occurredAtMs = baseTs,
            kind = TransactionKind.EXPENSE,
            amountCents = 100L,
            category = "食",
            ledgerName = "L",
        )
        val rows50k = List(CsvCodecSupport.MAX_ROWS) { rowTemplate }
        val assessed50k = CsvExporter.assessExport(rows50k, shanghai)
        assessed50k.rowCount shouldBe CsvCodecSupport.MAX_ROWS
        assessed50k.exceedsRowLimit.shouldBeFalse()
        assessed50k.exceedsByteLimit.shouldBeFalse()
        assessed50k.isRoundTripSafe.shouldBeTrue()

        val rows50001 = rows50k + rowTemplate
        val assessed50001 = CsvExporter.assessExport(rows50001, shanghai)
        assessed50001.rowCount shouldBe (CsvCodecSupport.MAX_ROWS + 1)
        assessed50001.exceedsRowLimit.shouldBeTrue()
        assessed50001.exceedsByteLimit.shouldBeFalse()
        assessed50001.isRoundTripSafe.shouldBeFalse()

        // 3. Exact 16,777,216 vs 16,777,217 UTF-8 byte boundary using multi-byte Chinese notes + BOM + header + CRLF + B11 ISO cols.
        val chineseMerchant = "店".repeat(150)
        val chineseNote = "账".repeat(400)
        val headerBytes = CsvExporter.assessExport(emptyList(), shanghai).utf8ByteSize
        val heavyRow = CsvExportRow(
            uid = "zh00000",
            occurredAtMs = baseTs,
            kind = TransactionKind.EXPENSE,
            amountCents = 100L,
            category = "食",
            merchant = chineseMerchant,
            note = chineseNote,
            ledgerName = "L",
        )
        val heavyRowBytes = CsvExporter.assessExport(listOf(heavyRow), shanghai).utf8ByteSize - headerBytes
        val emptyNoteRow = heavyRow.copy(uid = "zh_pad", merchant = "", note = "")
        val emptyNoteRowBytes = CsvExporter.assessExport(listOf(emptyNoteRow), shanghai).utf8ByteSize - headerBytes

        val fullHeavyCount = ((CsvImportParsers.MAX_BYTES.toLong() - headerBytes - emptyNoteRowBytes) / heavyRowBytes).toInt()
        val remainingBytes = (CsvImportParsers.MAX_BYTES.toLong() - headerBytes - fullHeavyCount * heavyRowBytes - emptyNoteRowBytes).toInt()
        val merchantPadChars = minOf(150, remainingBytes / 3)
        val afterMerchantBytes = remainingBytes - merchantPadChars * 3
        val noteChinesePadChars = afterMerchantBytes / 3
        val noteAsciiPadChars = afterMerchantBytes % 3
        val exactPadRow = emptyNoteRow.copy(
            merchant = "商".repeat(merchantPadChars),
            note = "补".repeat(noteChinesePadChars) + "a".repeat(noteAsciiPadChars),
        )
        val exact16MiBRows = List(fullHeavyCount) { heavyRow } + exactPadRow

        val assessedExact = CsvExporter.assessExport(exact16MiBRows, shanghai)
        assessedExact.utf8ByteSize shouldBe CsvImportParsers.MAX_BYTES.toLong()
        assessedExact.exceedsRowLimit.shouldBeFalse()
        assessedExact.exceedsByteLimit.shouldBeFalse()
        assessedExact.isRoundTripSafe.shouldBeTrue()

        val exactOut = ByteArrayOutputStream(CsvImportParsers.MAX_BYTES)
        val streamedExact = CsvExporter.exportStreamingWithMetrics(exact16MiBRows, exactOut, shanghai)
        streamedExact shouldBe assessedExact
        exactOut.size() shouldBe CsvImportParsers.MAX_BYTES
        val parsedExact = CsvImportParsers.parseBytes(exactOut.toByteArray(), shanghai)
        parsedExact.format shouldBe CsvImportFormat.QINGJIAN
        parsedExact.errors.shouldBeEmpty()
        parsedExact.totalDataRows shouldBe exact16MiBRows.size

        val over1ByteRows = List(fullHeavyCount) { heavyRow } + exactPadRow.copy(note = exactPadRow.note + "x")
        val assessedOver1 = CsvExporter.assessExport(over1ByteRows, shanghai)
        assessedOver1.utf8ByteSize shouldBe (CsvImportParsers.MAX_BYTES.toLong() + 1L)
        assessedOver1.exceedsRowLimit.shouldBeFalse()
        assessedOver1.exceedsByteLimit.shouldBeTrue()
        assessedOver1.isRoundTripSafe.shouldBeFalse()
        shouldThrow<IllegalArgumentException> {
            CsvImportParsers.parseBytes(CsvExporter.exportToBytes(over1ByteRows, shanghai), shanghai)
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
