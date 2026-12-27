/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WechatXlsxImportPropertyTest {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private sealed interface TestCell {
        data class Shared(val text: String) : TestCell
        data class Inline(val text: String, val phonetic: String? = null) : TestCell
        data class FormulaString(val text: String) : TestCell
        data class Number(val raw: String, val styleIndex: Int? = null) : TestCell
        data object Blank : TestCell
    }

    @Test
    fun `WeChat official XLSX statement parses shared strings numeric dates sparse cells floating noise and red-packet refund linkage`() =
        runBugProperty(
            bugId = "WECHAT-XLSX-01",
            testName = "wechat_official_xlsx_round_trip_and_edge_cases",
            iterations = 40,
        ) { config ->
            val wechatHeader = listOf(
                "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)",
                "支付方式", "当前状态", "交易单号", "商户单号", "备注",
            )
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents().withEdgecases(100L, 650L, 1_190L, 300_000L),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
                Arb.boolean(),
                Arb.int(),
            ) { baseEpochMs, rawAmt, merchant, txId, use1904DateSystem, seed ->
                val expenseCents = rawAmt.coerceAtLeast(200L)
                val refundCents = 1_190L
                val redPacketCents = 10_000L
                val bigIncomeCents = 300_000L

                val t1 = Instant.ofEpochMilli(baseEpochMs).atZone(shanghai).toLocalDateTime()
                val t2 = t1.plusMinutes(2)
                val t3 = t1.plusMinutes(5)
                val t4 = t1.plusMinutes(8)
                val t5 = t1.plusHours(1)
                val t6 = t1.plusHours(2)

                // Style 0 = General, Style 1 = custom YYYY-MM-DD HH:MM:SS, Style 2 = ¥#,##0.00
                val dataRows: List<List<TestCell>> = listOf(
                    // 1. Standard merchant expense with Excel serial date + IEEE-754 floating noise amount + omitted trailing remark cell
                    listOf(
                        TestCell.Number(toExcelSerial(t1, use1904DateSystem), styleIndex = 1),
                        TestCell.Shared("商户消费"),
                        TestCell.Inline(merchant, phonetic = "IGN_PHONETIC"),
                        TestCell.Shared("示例商品"),
                        TestCell.Shared("支出"),
                        TestCell.Number("${Money.format(expenseCents)}00000000000004", styleIndex = 2),
                        TestCell.Shared("零钱"),
                        TestCell.Shared("支付成功"),
                        TestCell.Shared("${txId}E1"),
                        TestCell.Shared("M_${txId}E1"),
                        TestCell.Blank,
                    ),
                    // 2. Large transfer income with formatted currency + comma text string
                    listOf(
                        TestCell.Shared(t2.format(CsvCodecSupport.exportTimestampFormatter)),
                        TestCell.Shared("转账"),
                        TestCell.Shared("示例亲友"),
                        TestCell.Shared("转账备注:微信转账"),
                        TestCell.Shared("收入"),
                        TestCell.Shared("¥3,000.00"),
                        TestCell.Shared("/"),
                        TestCell.Shared("已存入零钱"),
                        TestCell.Shared("${txId}I1"),
                        TestCell.Shared("/"),
                        TestCell.Shared("/"),
                    ),
                    // 3 & 4. Paired PDD full-refund: refund row has sparse blank J column (商户单号) + numeric currency amount
                    listOf(
                        TestCell.Number(toExcelSerial(t4, use1904DateSystem), styleIndex = 1),
                        TestCell.Shared("拼多多平台商户-退款"),
                        TestCell.Shared("拼多多平台商户"),
                        TestCell.Shared("拼多多平台商户"),
                        TestCell.Shared("收入"),
                        TestCell.Number("11.9", styleIndex = 2),
                        TestCell.Shared("零钱"),
                        TestCell.Shared("已全额退款"),
                        TestCell.Shared("${txId}PR1"),
                        TestCell.Blank,
                        TestCell.Shared("/"),
                    ),
                    listOf(
                        TestCell.Number(toExcelSerial(t3, use1904DateSystem), styleIndex = 1),
                        TestCell.Shared("商户消费"),
                        TestCell.Shared("拼多多平台商户"),
                        TestCell.Shared("商户单号XP_${txId}"),
                        TestCell.Shared("支出"),
                        TestCell.Number("11.90", styleIndex = 2),
                        TestCell.Shared("零钱"),
                        TestCell.Shared("已全额退款"),
                        TestCell.Shared("${txId}PE1"),
                        TestCell.Shared("XP_${txId}"),
                        TestCell.Shared("/"),
                    ),
                    // 5 & 6. WeChat Red-Packet refund: refund's 交易单号 matches original red-packet's 商户单号!
                    listOf(
                        TestCell.FormulaString(t6.format(CsvCodecSupport.exportTimestampFormatter)),
                        TestCell.Shared("微信红包-退款"),
                        TestCell.Shared("/"),
                        TestCell.Shared("/"),
                        TestCell.Shared("收入"),
                        TestCell.Shared("¥${Money.format(redPacketCents)}"),
                        TestCell.Shared("零钱"),
                        TestCell.Shared("已全额退款"),
                        TestCell.Shared("1000039901${txId.take(12)}"),
                        TestCell.Blank,
                        TestCell.Shared("/"),
                    ),
                    listOf(
                        TestCell.Shared(t5.format(CsvCodecSupport.exportTimestampFormatter)),
                        TestCell.Shared("微信红包（单发）"),
                        TestCell.Shared("发给示例好友"),
                        TestCell.Shared("/"),
                        TestCell.Shared("支出"),
                        TestCell.Shared("¥${Money.format(redPacketCents)}"),
                        TestCell.Shared("零钱"),
                        TestCell.Shared("已全额退款"),
                        TestCell.Shared("1000039901ORIG${txId.take(12)}"),
                        TestCell.Shared("1000039901${txId.take(12)}"),
                        TestCell.Shared("/"),
                    ),
                )

                val preambleRows = listOf(
                    listOf(TestCell.Shared("微信支付账单明细")),
                    listOf(TestCell.Shared("微信昵称：[示例用户]")),
                    listOf(TestCell.Shared("共6笔记录")),
                    listOf(TestCell.Shared("----------------------微信支付账单明细列表--------------------")),
                )

                val xlsxBytes = buildWechatXlsx(
                    preambleRows = preambleRows,
                    header = wechatHeader,
                    dataRows = dataRows,
                    use1904DateSystem = use1904DateSystem,
                )

                // Verify stream parsing does not close caller's stream
                var streamClosed = false
                val input = object : ByteArrayInputStream(xlsxBytes) {
                    override fun close() {
                        streamClosed = true
                        super.close()
                    }
                }
                val parsed = CsvImportParsers.parse(input, shanghai)
                streamClosed.shouldBeFalse()

                parsed.format shouldBe CsvImportFormat.WECHAT_OFFICIAL
                // Only the 2 skipped "已全额退款" original expense rows should be counted in errors; zero column-count errors!
                parsed.errors shouldHaveSize 2
                parsed.errors.all { it.message.contains("已全额退款") }.shouldBeTrue()
                parsed.rows shouldHaveSize 4

                val expRow = parsed.rows.single { it.kind == TransactionKind.EXPENSE }
                expRow.amountCents shouldBe expenseCents
                expRow.merchant shouldBe merchant
                expRow.occurredAtMs shouldBe t1.atZone(shanghai).toInstant().toEpochMilli()
                expRow.transactionId shouldBe "${txId}E1"
                expRow.accountName shouldBe "零钱"

                val incRow = parsed.rows.single { it.kind == TransactionKind.INCOME }
                incRow.amountCents shouldBe bigIncomeCents
                incRow.accountName shouldBe "微信零钱"
                incRow.occurredAtMs shouldBe t2.atZone(shanghai).toInstant().toEpochMilli()

                val refunds = parsed.rows.filter { it.kind == TransactionKind.REFUND }
                refunds shouldHaveSize 2
                val pddRefund = refunds.single { it.amountCents == refundCents }
                pddRefund.transactionId shouldBe "${txId}PE1"
                pddRefund.externalRefundId shouldBe "${txId}PR1"
                pddRefund.occurredAtMs shouldBe t4.atZone(shanghai).toInstant().toEpochMilli()

                // Red-packet refund cross-matches original expense's 商户单号 -> inherits original 交易单号!
                val rpRefund = refunds.single { it.amountCents == redPacketCents }
                rpRefund.transactionId shouldBe "1000039901ORIG${txId.take(12)}"
                rpRefund.externalRefundId shouldBe "1000039901${txId.take(12)}"

                // Column permutation invariance on XLSX too
                val rnd = kotlin.random.Random(seed)
                val perm = wechatHeader.indices.shuffled(rnd)
                val shuffledBytes = buildWechatXlsx(
                    preambleRows = preambleRows,
                    header = perm.map { wechatHeader[it] },
                    dataRows = dataRows.map { row -> perm.map { row[it] } },
                    use1904DateSystem = use1904DateSystem,
                )
                val shuffledParsed = CsvImportParsers.parseBytes(shuffledBytes, shanghai)
                shuffledParsed.format shouldBe CsvImportFormat.WECHAT_OFFICIAL
                shuffledParsed.errors shouldHaveSize 2
                shuffledParsed.rows shouldBe parsed.rows
            }
        }

    @Test
    fun `XLSX reader rejects nested unextracted ZIP legacy OLE2 XLS XXE DOCTYPE and corrupted archives with clear messages`() =
        runBugProperty(
            bugId = "WECHAT-XLSX-02",
            testName = "xlsx_security_and_invalid_archive_guards",
            iterations = 20,
        ) { config ->
            val nestedNameArb = Arb.element("微信支付账单(20261127-20261227).xlsx", "bill.csv")
            checkAll(config, nestedNameArb) { nestedName ->
                // 1. Unextracted outer ZIP containing a bill file -> tells user to extract first
                val outerZip = buildZip(mapOf(nestedName to "placeholder".toByteArray(Charsets.UTF_8)))
                val zipErr = shouldThrow<IllegalArgumentException> {
                    CsvImportParsers.parseBytes(outerZip, shanghai)
                }
                zipErr.message.orEmpty() shouldContain "解压"

                // 2. Legacy .xls / password-encrypted OLE2 header -> clear message
                val ole2 = byteArrayOf(
                    0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
                    0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
                    0x00, 0x00, 0x00, 0x00,
                )
                val oleErr = shouldThrow<IllegalArgumentException> {
                    CsvImportParsers.parseBytes(ole2, shanghai)
                }
                oleErr.message.orEmpty() shouldContain "XLS"

                // 3. XXE / DOCTYPE declaration inside XLSX XML -> rejected strictly
                val xxeZip = buildZip(
                    mapOf(
                        "xl/workbook.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                            <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                              <sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets>
                            </workbook>
                        """.trimIndent().toByteArray(Charsets.UTF_8),
                        "xl/_rels/workbook.xml.rels" to """<?xml version="1.0" encoding="UTF-8"?>
                            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                              <Relationship Id="rId1" Target="worksheets/sheet1.xml"/>
                            </Relationships>
                        """.trimIndent().toByteArray(Charsets.UTF_8),
                        "xl/worksheets/sheet1.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                              <sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>&xxe;</t></is></c></row></sheetData>
                            </worksheet>
                        """.trimIndent().toByteArray(Charsets.UTF_8),
                    ),
                )
                val xxeErr = shouldThrow<IllegalArgumentException> {
                    CsvImportParsers.parseBytes(xxeZip, shanghai)
                }
                xxeErr.message.orEmpty() shouldContain "安全"

                // 4. Truncated/corrupted ZIP magic bytes -> clean IllegalArgumentException
                val brokenZip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0xFF.toByte(), 0xEE.toByte())
                shouldThrow<IllegalArgumentException> {
                    CsvImportParsers.parseBytes(brokenZip, shanghai)
                }

                // 5. Non-ZIP invalid binary bytes still keep existing CSV charset error behavior
                val badBinary = byteArrayOf(0x80.toByte(), 0xFF.toByte(), 0xFE.toByte(), 0xC0.toByte(), 0xAF.toByte())
                val encErr = shouldThrow<IllegalArgumentException> {
                    CsvImportParsers.parseBytes(badBinary, shanghai)
                }
                encErr.message.orEmpty() shouldContain "UTF-8"
            }
        }

    private fun toExcelSerial(ldt: LocalDateTime, use1904: Boolean): String {
        val baseDate = if (use1904) LocalDate.of(1904, 1, 1) else LocalDate.of(1899, 12, 30)
        val days = ChronoUnit.DAYS.between(baseDate, ldt.toLocalDate())
        val secondsOfDay = ldt.toLocalTime().toSecondOfDay()
        val frac = BigDecimal(secondsOfDay).divide(BigDecimal(86_400), 12, RoundingMode.HALF_UP)
        return BigDecimal(days).add(frac).stripTrailingZeros().toPlainString()
    }

    private fun buildWechatXlsx(
        preambleRows: List<List<TestCell>>,
        header: List<String>,
        dataRows: List<List<TestCell>>,
        use1904DateSystem: Boolean,
    ): ByteArray {
        val sharedStrings = ArrayList<String>()
        val sharedIndex = HashMap<String, Int>()
        fun intern(s: String): Int = sharedIndex.getOrPut(s) {
            sharedStrings.add(s)
            sharedStrings.lastIndex
        }

        val allRows = buildList<List<TestCell>> {
            addAll(preambleRows)
            add(header.map { TestCell.Shared(it) })
            addAll(dataRows)
        }

        val sheetXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
            allRows.forEachIndexed { rIdx, cells ->
                val rowNum = rIdx + 1
                append("""<row r="$rowNum">""")
                cells.forEachIndexed { cIdx, cell ->
                    val ref = "${colLetters(cIdx)}$rowNum"
                    when (cell) {
                        TestCell.Blank -> Unit // Deliberately omit sparse blank cells
                        is TestCell.Shared -> {
                            val idx = intern(cell.text)
                            append("""<c r="$ref" t="s"><v>$idx</v></c>""")
                        }
                        is TestCell.Inline -> {
                            append("""<c r="$ref" t="inlineStr"><is><t>${xmlEscape(cell.text)}</t>""")
                            if (cell.phonetic != null) {
                                append("""<rPh sb="0" eb="1"><t>${xmlEscape(cell.phonetic)}</t></rPh>""")
                            }
                            append("""</is></c>""")
                        }
                        is TestCell.FormulaString -> {
                            append("""<c r="$ref" t="str"><f>"x"</f><v>${xmlEscape(cell.text)}</v></c>""")
                        }
                        is TestCell.Number -> {
                            val styleAttr = cell.styleIndex?.let { """ s="$it"""" }.orEmpty()
                            append("""<c r="$ref"$styleAttr><v>${cell.raw}</v></c>""")
                        }
                    }
                }
                append("</row>")
            }
            append("</sheetData></worksheet>")
        }

        val sharedStringsXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="${sharedStrings.size}" uniqueCount="${sharedStrings.size}">""")
            for (s in sharedStrings) {
                append("""<si><t xml:space="preserve">${xmlEscape(s)}</t></si>""")
            }
            append("</sst>")
        }

        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="2">
                <numFmt numFmtId="164" formatCode="YYYY-MM-DD HH:MM:SS"/>
                <numFmt numFmtId="165" formatCode="&quot;¥&quot;#,##0.00"/>
              </numFmts>
              <cellStyleXfs count="1"><xf numFmtId="0"/></cellStyleXfs>
              <cellXfs count="3">
                <xf numFmtId="0"/>
                <xf numFmtId="164" applyNumberFormat="1"/>
                <xf numFmtId="165" applyNumberFormat="1"/>
              </cellXfs>
            </styleSheet>
        """.trimIndent()

        val workbookPr = if (use1904DateSystem) """<workbookPr date1904="1"/>""" else """<workbookPr date1904="0"/>"""
        val workbookXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              $workbookPr
              <sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets>
            </workbook>
        """.trimIndent()

        val relsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
              <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
              <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" Target="sharedStrings.xml"/>
            </Relationships>
        """.trimIndent()

        return buildZip(
            mapOf(
                "xl/workbook.xml" to workbookXml.toByteArray(Charsets.UTF_8),
                "xl/_rels/workbook.xml.rels" to relsXml.toByteArray(Charsets.UTF_8),
                "xl/styles.xml" to stylesXml.toByteArray(Charsets.UTF_8),
                "xl/sharedStrings.xml" to sharedStringsXml.toByteArray(Charsets.UTF_8),
                "xl/worksheets/sheet1.xml" to sheetXml.toByteArray(Charsets.UTF_8),
            ),
        )
    }

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun colLetters(index: Int): String {
        var n = index
        val sb = StringBuilder()
        while (n >= 0) {
            sb.append(('A'.code + (n % 26)).toChar())
            n = n / 26 - 1
        }
        return sb.reverse().toString()
    }

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
