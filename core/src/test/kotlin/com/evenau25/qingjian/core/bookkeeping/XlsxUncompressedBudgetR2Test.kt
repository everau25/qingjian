/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * R17 regression tests verifying that [XlsxTableReader] accounts for ALL ZIP entries (both target
 * XML entries and skipped non-target / directory entries) under the shared 64 MiB uncompressed
 * byte budget, aborting immediately when exceeded.
 */
class XlsxUncompressedBudgetR2Test {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private companion object {
        const val BUDGET_64_MIB: Long = 64L * 1024L * 1024L
    }

    private data class ExtraZipEntry(
        val name: String,
        val zeroByteCount: Long,
    )

    private fun buildWechatXlsxWithExtraEntries(
        beforeSheet: List<ExtraZipEntry> = emptyList(),
        afterSheet: List<ExtraZipEntry> = emptyList(),
    ): ByteArray {
        val workbookXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets>
            </workbook>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val relsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
            </Relationships>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val header = listOf(
            "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)",
            "支付方式", "当前状态", "交易单号", "商户单号", "备注",
        )
        val dataRow = listOf(
            "2026-06-15 12:30:00", "商户消费", "示例咖啡店", "拿铁", "支出", "¥28.50",
            "零钱", "支付成功", "4200001234567890001", "M1001", "/",
        )
        val rows = listOf(
            listOf("微信支付账单明细"),
            listOf("----------------------微信支付账单明细列表--------------------"),
            header,
            dataRow,
        )
        val sheetXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
            rows.forEachIndexed { rIdx, cells ->
                val rowNum = rIdx + 1
                append("""<row r="$rowNum">""")
                cells.forEachIndexed { cIdx, text ->
                    val col = ('A'.code + cIdx).toChar()
                    append("""<c r="$col$rowNum" t="inlineStr"><is><t>$text</t></is></c>""")
                }
                append("</row>")
            }
            append("</sheetData></worksheet>")
        }.toByteArray(Charsets.UTF_8)

        val chunk = ByteArray(8192)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            fun writeBytes(name: String, content: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }

            fun writeZeros(entry: ExtraZipEntry) {
                zos.putNextEntry(ZipEntry(entry.name))
                var remaining = entry.zeroByteCount
                while (remaining > 0L) {
                    val toWrite = minOf(chunk.size.toLong(), remaining).toInt()
                    zos.write(chunk, 0, toWrite)
                    remaining -= toWrite
                }
                zos.closeEntry()
            }

            writeBytes("xl/workbook.xml", workbookXml)
            writeBytes("xl/_rels/workbook.xml.rels", relsXml)
            beforeSheet.forEach(::writeZeros)
            writeBytes("xl/worksheets/sheet1.xml", sheetXml)
            afterSheet.forEach(::writeZeros)
        }
        return out.toByteArray()
    }

    @Test
    fun `R17 valid WeChat XLSX with small non-target metadata entries still imports cleanly`() {
        val bytes = buildWechatXlsxWithExtraEntries(
            beforeSheet = listOf(
                ExtraZipEntry("[Content_Types].xml", 256L),
                ExtraZipEntry("docProps/core.xml", 512L),
            ),
            afterSheet = listOf(
                ExtraZipEntry("xl/theme/theme1.xml", 1024L),
                ExtraZipEntry("xl/media/", 0L),
            ),
        )
        val parsed = CsvImportParsers.parseBytes(bytes, shanghai)
        parsed.format shouldBe CsvImportFormat.WECHAT_OFFICIAL
        parsed.errors.shouldBeEmpty()
        parsed.rows shouldHaveSize 1
        parsed.rows.single().amountCents shouldBe 2_850L
    }

    @Test
    fun `R17 single skipped non-target ZIP entry expanding over 64 MiB is rejected by shared uncompressed budget`() {
        val bombBytes = buildWechatXlsxWithExtraEntries(
            beforeSheet = listOf(ExtraZipEntry("xl/media/junk.bin", BUDGET_64_MIB + 1L)),
        )
        // Archive itself stays tiny (~66 KB) well under 16 MiB compressed input guard.
        (bombBytes.size < CsvImportParsers.MAX_BYTES).shouldBe(true)

        val readerErr = shouldThrow<IllegalArgumentException> {
            XlsxTableReader.readFirstSheetRows(bombBytes)
        }
        readerErr.message.orEmpty() shouldContain "解压体积"

        val parserErr = shouldThrow<IllegalArgumentException> {
            CsvImportParsers.parseBytes(bombBytes, shanghai)
        }
        parserErr.message.orEmpty() shouldContain "解压体积"
    }

    @Test
    fun `R17 multiple interleaved non-target ZIP entries and padded directory entry exceeding 64 MiB are rejected`() {
        // Two 33 MiB non-target entries (each individually < 64 MiB, combined 66 MiB > 64 MiB)
        // interleaved before and after the target worksheet.
        val splitBombBytes = buildWechatXlsxWithExtraEntries(
            beforeSheet = listOf(ExtraZipEntry("xl/media/part1.bin", 33L * 1024L * 1024L)),
            afterSheet = listOf(ExtraZipEntry("customXml/part2.bin", 33L * 1024L * 1024L)),
        )
        (splitBombBytes.size < CsvImportParsers.MAX_BYTES).shouldBe(true)
        val splitErr = shouldThrow<IllegalArgumentException> {
            XlsxTableReader.readFirstSheetRows(splitBombBytes)
        }
        splitErr.message.orEmpty() shouldContain "解压体积"

        // Crafted directory entry ('/' suffix) carrying > 64 MiB compressed payload must also count.
        val paddedDirBombBytes = buildWechatXlsxWithExtraEntries(
            beforeSheet = listOf(ExtraZipEntry("xl/media/padded_dir/", BUDGET_64_MIB + 1L)),
        )
        (paddedDirBombBytes.size < CsvImportParsers.MAX_BYTES).shouldBe(true)
        val dirErr = shouldThrow<IllegalArgumentException> {
            XlsxTableReader.readFirstSheetRows(paddedDirBombBytes)
        }
        dirErr.message.orEmpty() shouldContain "解压体积"
    }

    @Test
    fun `R17 injectable small budget enforces exact boundary equality vs plus-one byte across interleaved target and non-target entries`() {
        fun exactUncompressedBytes(zipBytes: ByteArray): Int {
            var total = 0
            val buf = ByteArray(4096)
            java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(zipBytes)).use { zis ->
                while (zis.nextEntry != null) {
                    while (true) {
                        val n = zis.read(buf)
                        if (n < 0) break
                        total += n
                    }
                    zis.closeEntry()
                }
            }
            return total
        }

        val baselineZip = buildWechatXlsxWithExtraEntries(
            beforeSheet = listOf(ExtraZipEntry("xl/media/before.bin", 1_000L)),
            afterSheet = listOf(
                ExtraZipEntry("customXml/after.bin", 1_500L),
                ExtraZipEntry("xl/media/", 0L),
            ),
        )
        val exactBudget = exactUncompressedBytes(baselineZip)

        // Exact == budget (including trailing 0-byte directory entry) MUST succeed.
        val okRows = XlsxTableReader.readFirstSheetRows(
            bytes = baselineZip,
            maxTotalUncompressedBytes = exactBudget,
        )
        okRows shouldHaveSize 4

        // budget - 1 (i.e. archive exceeds budget by exactly 1 byte) MUST fail immediately.
        val minusOneErr = shouldThrow<IllegalArgumentException> {
            XlsxTableReader.readFirstSheetRows(
                bytes = baselineZip,
                maxTotalUncompressedBytes = exactBudget - 1,
            )
        }
        minusOneErr.message.orEmpty() shouldContain "解压体积"

        // +1 byte in non-target entry BEFORE sheet crosses exactBudget -> rejected.
        val plusOneBefore = buildWechatXlsxWithExtraEntries(
            beforeSheet = listOf(ExtraZipEntry("xl/media/before.bin", 1_001L)),
            afterSheet = listOf(
                ExtraZipEntry("customXml/after.bin", 1_500L),
                ExtraZipEntry("xl/media/", 0L),
            ),
        )
        shouldThrow<IllegalArgumentException> {
            XlsxTableReader.readFirstSheetRows(plusOneBefore, maxTotalUncompressedBytes = exactBudget)
        }.message.orEmpty() shouldContain "解压体积"

        // +1 byte in non-target entry AFTER sheet crosses exactBudget -> rejected.
        val plusOneAfter = buildWechatXlsxWithExtraEntries(
            beforeSheet = listOf(ExtraZipEntry("xl/media/before.bin", 1_000L)),
            afterSheet = listOf(
                ExtraZipEntry("customXml/after.bin", 1_501L),
                ExtraZipEntry("xl/media/", 0L),
            ),
        )
        shouldThrow<IllegalArgumentException> {
            XlsxTableReader.readFirstSheetRows(plusOneAfter, maxTotalUncompressedBytes = exactBudget)
        }.message.orEmpty() shouldContain "解压体积"

        // +1 byte hidden in trailing '/' directory entry crosses exactBudget -> rejected.
        val plusOneDir = buildWechatXlsxWithExtraEntries(
            beforeSheet = listOf(ExtraZipEntry("xl/media/before.bin", 1_000L)),
            afterSheet = listOf(
                ExtraZipEntry("customXml/after.bin", 1_500L),
                ExtraZipEntry("xl/media/", 1L),
            ),
        )
        shouldThrow<IllegalArgumentException> {
            XlsxTableReader.readFirstSheetRows(plusOneDir, maxTotalUncompressedBytes = exactBudget)
        }.message.orEmpty() shouldContain "解压体积"
    }
}
