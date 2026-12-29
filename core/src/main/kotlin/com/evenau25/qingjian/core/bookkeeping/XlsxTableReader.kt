/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Zero-dependency, pure-JVM/Android OpenXML `.xlsx` first-sheet table reader.
 *
 * Reads official WeChat Pay `.xlsx` statements under strict ZIP-bomb & XXE limits, preserves
 * sparse blank columns via coordinate alignment, skips `<rPh>` phonetic runs, converts 1900/1904
 * Excel date serials to `yyyy-MM-dd HH:mm:ss`, and normalizes IEEE-754 floating cells without
 * losing precision on long integer IDs.
 */
internal object XlsxTableReader {
    private const val MAX_ENTRIES: Int = 128
    private const val MAX_SMALL_ENTRY_BYTES: Int = 4 * 1024 * 1024
    private const val MAX_LARGE_ENTRY_BYTES: Int = 48 * 1024 * 1024
    internal const val MAX_TOTAL_UNCOMPRESSED_BYTES: Int = 64 * 1024 * 1024
    private const val MAX_COLS: Int = 64

    private val OLE2_MAGIC: ByteArray = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
    )

    private val EXCEL_15_SIG_FIG = MathContext(15, RoundingMode.HALF_UP)
    private val SECONDS_PER_DAY = BigDecimal(86_400)
    private val DATE_BASE_1900_STANDARD = LocalDate.of(1899, 12, 30)
    private val DATE_BASE_1900_PRE_LEAP = LocalDate.of(1899, 12, 31)
    private val DATE_BASE_1904 = LocalDate.of(1904, 1, 1)

    fun isZipArchive(bytes: ByteArray): Boolean {
        if (bytes.size < 4 || bytes[0] != 0x50.toByte() || bytes[1] != 0x4B.toByte()) return false
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        return (b2 == 0x03 && b3 == 0x04) || (b2 == 0x05 && b3 == 0x06) || (b2 == 0x07 && b3 == 0x08)
    }

    fun isLegacyOle2(bytes: ByteArray): Boolean {
        if (bytes.size < OLE2_MAGIC.size) return false
        for (i in OLE2_MAGIC.indices) {
            if (bytes[i] != OLE2_MAGIC[i]) return false
        }
        return true
    }

    fun readFirstSheetRows(
        bytes: ByteArray,
        maxRows: Int = CsvCodecSupport.MAX_ROWS,
        maxTotalUncompressedBytes: Int = MAX_TOTAL_UNCOMPRESSED_BYTES,
    ): List<List<String>> {
        require(maxTotalUncompressedBytes > 0) { "XLSX 解压体积超过安全限制，请分批导入" }
        val archive = extractRelevantXmlEntries(bytes, maxTotalUncompressedBytes)
        val workbookInfo = archive.entries["xl/workbook.xml"]
            ?.let(XlsxXmlSupport::parseWorkbook)
            ?: XlsxWorkbookInfo(firstSheetRelId = null, date1904 = false)
        val relTargets = archive.entries["xl/_rels/workbook.xml.rels"]
            ?.let(XlsxXmlSupport::parseRelationships)
            .orEmpty()
        val sheetPath = XlsxXmlSupport.resolveFirstSheetPath(
            firstSheetRelId = workbookInfo.firstSheetRelId,
            relTargets = relTargets,
            availableLowerPaths = archive.entries.keys,
        ) ?: throw IllegalArgumentException(
            if (archive.containsNestedBillFile) {
                "检测到 ZIP 压缩包，请先解压后再选择其中的账单文件（.xlsx / .csv）"
            } else {
                "文件不是有效的 XLSX 表格，请选择未加密的微信官方 XLSX 或 CSV 账单"
            },
        )

        val sheetBytes = archive.entries[sheetPath]
            ?: throw IllegalArgumentException("XLSX 缺少工作表数据，请重新导出账单")
        val styleKinds = archive.entries["xl/styles.xml"]?.let(XlsxXmlSupport::parseStyles).orEmpty()
        val sharedStrings = archive.entries["xl/sharedstrings.xml"]?.let(XlsxXmlSupport::parseSharedStrings).orEmpty()

        val rawRows = parseWorksheet(
            xmlBytes = sheetBytes,
            sharedStrings = sharedStrings,
            styleKinds = styleKinds,
            date1904 = workbookInfo.date1904,
            maxRows = maxRows,
        )
        if (rawRows.isEmpty()) return emptyList()
        val maxWidth = rawRows.maxOf { it.size }.coerceAtLeast(1)
        return rawRows.map { row ->
            if (row.size >= maxWidth) row else row + List(maxWidth - row.size) { "" }
        }
    }

    private data class ArchiveParts(
        val entries: Map<String, ByteArray>,
        val containsNestedBillFile: Boolean,
    )

    private fun extractRelevantXmlEntries(
        bytes: ByteArray,
        maxTotalUncompressedBytes: Int,
    ): ArchiveParts {
        val entries = LinkedHashMap<String, ByteArray>()
        var entryCount = 0
        var totalRead = 0
        var containsNestedBill = false
        val scratchBuffer = ByteArray(8192)
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount += 1
                    require(entryCount <= MAX_ENTRIES) { "XLSX 条目过多，请分批导出后重试" }
                    val lowerName = entry.name.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
                    val remainingBudget = maxTotalUncompressedBytes - totalRead
                    if (!entry.isDirectory) {
                        if (lowerName.endsWith(".xlsx") || lowerName.endsWith(".csv") || lowerName.endsWith(".xls")) {
                            containsNestedBill = true
                        }
                        val limit = entrySizeLimit(lowerName)
                        if (limit != null) {
                            val data = readBoundedEntry(zis, limit, remainingBudget, scratchBuffer)
                            totalRead += data.size
                            entries[lowerName] = data
                        } else {
                            totalRead += drainBoundedEntry(zis, remainingBudget, scratchBuffer)
                        }
                    } else {
                        // Even directory-named entries ('/' suffix) can hold compressed bytes in crafted ZIPs.
                        totalRead += drainBoundedEntry(zis, remainingBudget, scratchBuffer)
                    }
                    zis.closeEntry()
                }
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: ZipException) {
            if (e.message.orEmpty().lowercase(Locale.ROOT).contains("encrypted")) {
                throw IllegalArgumentException("检测到加密 ZIP 压缩包，请先解压后再选择其中的账单文件（.xlsx / .csv）")
            }
            throw IllegalArgumentException("XLSX 文件已损坏或格式不受支持，请重新导出后再试")
        } catch (_: IOException) {
            throw IllegalArgumentException("XLSX 文件读取失败，请确认文件完整后重试")
        }
        return ArchiveParts(entries = entries, containsNestedBillFile = containsNestedBill)
    }

    private fun entrySizeLimit(lowerName: String): Int? = when {
        lowerName == "xl/workbook.xml" ||
            lowerName == "xl/_rels/workbook.xml.rels" ||
            lowerName == "xl/styles.xml" -> MAX_SMALL_ENTRY_BYTES
        lowerName == "xl/sharedstrings.xml" ||
            (lowerName.startsWith("xl/worksheets/") && lowerName.endsWith(".xml")) -> MAX_LARGE_ENTRY_BYTES
        else -> null
    }

    private fun readBoundedEntry(
        zis: ZipInputStream,
        maxEntryBytes: Int,
        maxRemainingTotal: Int,
        buf: ByteArray,
    ): ByteArray {
        val cap = minOf(maxEntryBytes, maxRemainingTotal)
        require(cap >= 0) { "XLSX 解压体积超过安全限制，请分批导入" }
        val out = ByteArrayOutputStream()
        while (true) {
            val n = zis.read(buf)
            if (n < 0) break
            require(n <= cap - out.size()) { "XLSX 解压体积超过安全限制，请分批导入" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun drainBoundedEntry(
        zis: ZipInputStream,
        maxRemainingTotal: Int,
        buf: ByteArray,
    ): Int {
        require(maxRemainingTotal >= 0) { "XLSX 解压体积超过安全限制，请分批导入" }
        var skipped = 0
        while (true) {
            val n = zis.read(buf)
            if (n < 0) break
            require(n <= maxRemainingTotal - skipped) { "XLSX 解压体积超过安全限制，请分批导入" }
            skipped += n
        }
        return skipped
    }

    private fun parseWorksheet(
        xmlBytes: ByteArray,
        sharedStrings: List<String>,
        styleKinds: List<XlsxCellStyleKind>,
        date1904: Boolean,
        maxRows: Int,
    ): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var currentRow: MutableList<String>? = null
        var inCell = false
        var cellType = ""
        var cellStyleIndex = -1
        var cellColIndex = -1
        var inValue = false
        var inInlineStr = false
        var inInlineText = false
        var phoneticDepth = 0
        val cellBuf = StringBuilder()

        XlsxXmlSupport.parseXml(xmlBytes, object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                when (XlsxXmlSupport.elemName(localName, qName)) {
                    "row" -> currentRow = ArrayList()
                    "c" -> {
                        val row = currentRow ?: return
                        inCell = true
                        cellType = attributes?.getValue("t")?.trim().orEmpty()
                        cellStyleIndex = attributes?.getValue("s")?.trim()?.toIntOrNull() ?: -1
                        cellColIndex = parseColumnIndex(attributes?.getValue("r")?.trim().orEmpty()) ?: row.size
                        require(cellColIndex in 0 until MAX_COLS) { "XLSX 列数过多" }
                        cellBuf.setLength(0)
                        inValue = false
                        inInlineStr = false
                        inInlineText = false
                        phoneticDepth = 0
                    }
                    "v" -> if (inCell && !inInlineStr) inValue = true
                    "is" -> if (inCell) inInlineStr = true
                    "rPh" -> if (inInlineStr) phoneticDepth += 1
                    "t" -> if (inInlineStr && phoneticDepth == 0) inInlineText = true
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inValue || (inInlineText && phoneticDepth == 0)) {
                    require(cellBuf.length + length <= XlsxXmlSupport.MAX_CELL_CHARS) { "XLSX 单元格内容过长" }
                    cellBuf.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                when (XlsxXmlSupport.elemName(localName, qName)) {
                    "v" -> inValue = false
                    "t" -> inInlineText = false
                    "rPh" -> if (phoneticDepth > 0) phoneticDepth -= 1
                    "is" -> inInlineStr = false
                    "c" -> {
                        val row = currentRow
                        if (inCell && row != null) {
                            val resolved = resolveCellValue(
                                rawValue = cellBuf.toString(),
                                cellType = cellType,
                                styleKind = styleKinds.getOrNull(cellStyleIndex) ?: XlsxCellStyleKind.OTHER,
                                sharedStrings = sharedStrings,
                                date1904 = date1904,
                            )
                            while (row.size <= cellColIndex) row.add("")
                            row[cellColIndex] = resolved
                        }
                        inCell = false
                    }
                    "row" -> {
                        val row = currentRow
                        currentRow = null
                        if (row != null) {
                            while (row.isNotEmpty() && row.last().isEmpty()) {
                                row.removeAt(row.lastIndex)
                            }
                            if (row.any { it.isNotEmpty() }) {
                                require(rows.size < maxRows + 1) { "最多导入 $maxRows 笔，请分批导入" }
                                rows.add(row)
                            }
                        }
                    }
                }
            }
        })
        return rows
    }

    private fun resolveCellValue(
        rawValue: String,
        cellType: String,
        styleKind: XlsxCellStyleKind,
        sharedStrings: List<String>,
        date1904: Boolean,
    ): String = when (cellType) {
        "s" -> {
            val idx = rawValue.trim().toIntOrNull()
                ?: throw IllegalArgumentException("XLSX 共享文本索引无效")
            sharedStrings.getOrNull(idx)
                ?: throw IllegalArgumentException("XLSX 共享文本索引越界")
        }
        "inlineStr", "str", "e" -> rawValue
        "b" -> if (rawValue.trim() == "1") "TRUE" else "FALSE"
        else -> formatNumericCell(rawValue.trim(), styleKind, date1904)
    }

    private fun formatNumericCell(raw: String, styleKind: XlsxCellStyleKind, date1904: Boolean): String {
        if (raw.isEmpty()) return ""
        if (styleKind == XlsxCellStyleKind.DATE_TIME) {
            formatExcelSerialDate(raw, date1904)?.let { return it }
        }
        val dec = runCatching { BigDecimal(raw) }.getOrNull() ?: return raw
        if (styleKind == XlsxCellStyleKind.TWO_DECIMAL_MONEY) {
            return dec.setScale(2, RoundingMode.HALF_UP).toPlainString()
        }
        val isPlainInteger = !raw.contains('.') && !raw.contains('e', ignoreCase = true)
        if (isPlainInteger) return raw
        return dec.round(EXCEL_15_SIG_FIG).stripTrailingZeros().toPlainString()
    }

    private fun formatExcelSerialDate(raw: String, date1904: Boolean): String? {
        val serial = runCatching { BigDecimal(raw) }.getOrNull() ?: return null
        if (serial.compareTo(BigDecimal.ZERO) < 0 || serial.compareTo(BigDecimal(2_958_465)) > 0) {
            return null
        }
        val wholeDays = serial.toLong()
        val frac = serial.subtract(BigDecimal(wholeDays))
        var roundedSeconds = frac.multiply(SECONDS_PER_DAY).setScale(0, RoundingMode.HALF_UP).toLong()
        var dayOffset = wholeDays
        if (roundedSeconds >= 86_400L) {
            roundedSeconds -= 86_400L
            dayOffset += 1L
        }
        val baseDate = when {
            date1904 -> DATE_BASE_1904
            dayOffset < 60L -> DATE_BASE_1900_PRE_LEAP
            else -> DATE_BASE_1900_STANDARD
        }
        val date = baseDate.plusDays(dayOffset)
        val time = LocalTime.ofSecondOfDay(roundedSeconds.coerceIn(0L, 86_399L))
        return LocalDateTime.of(date, time).format(CsvCodecSupport.exportTimestampFormatter)
    }

    private fun parseColumnIndex(cellRef: String): Int? {
        if (cellRef.isEmpty()) return null
        var col = 0
        var sawLetter = false
        for (ch in cellRef) {
            if (ch in 'A'..'Z') {
                col = col * 26 + (ch - 'A' + 1)
                sawLetter = true
            } else if (ch in 'a'..'z') {
                col = col * 26 + (ch - 'a' + 1)
                sawLetter = true
            } else {
                break
            }
            if (col > MAX_COLS + 1) return col - 1
        }
        return if (sawLetter) col - 1 else null
    }
}
