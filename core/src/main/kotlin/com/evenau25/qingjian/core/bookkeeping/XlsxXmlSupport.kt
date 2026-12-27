/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import org.xml.sax.Attributes
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.SAXParserFactory

internal enum class XlsxCellStyleKind {
    OTHER,
    DATE_TIME,
    TWO_DECIMAL_MONEY,
}

internal data class XlsxWorkbookInfo(
    val firstSheetRelId: String?,
    val date1904: Boolean,
)

/**
 * Safe, XXE-proof OpenXML metadata parsers (`workbook.xml`, `workbook.xml.rels`, `styles.xml`,
 * `sharedStrings.xml`) shared by [XlsxTableReader]. Compatible with both JVM 21 and Android Expat.
 */
internal object XlsxXmlSupport {
    private const val MAX_SHARED_STRINGS: Int = 200_000
    internal const val MAX_CELL_CHARS: Int = 32_768

    private val UNSAFE_XML_DECL = Regex("<!\\s*(?:DOCTYPE|ENTITY)\\b", RegexOption.IGNORE_CASE)
    private val QUOTED_LITERAL_REGEX = Regex("\"[^\"]*\"")
    private val BRACKET_SECTION_REGEX = Regex("\\[[^\\]]*\\]")
    private val ESCAPED_CHAR_REGEX = Regex("\\\\.|_.")
    private val DATE_TOKEN_REGEX = Regex("[ymdhs]", RegexOption.IGNORE_CASE)

    fun elemName(localName: String?, qName: String?): String =
        localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty().substringAfter(':')

    fun parseXml(xmlBytes: ByteArray, handler: DefaultHandler) {
        rejectUnsafeXml(xmlBytes)
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        try {
            val reader = factory.newSAXParser().xmlReader
            reader.entityResolver = EntityResolver { _, _ -> InputSource(StringReader("")) }
            reader.contentHandler = handler
            reader.parse(InputSource(ByteArrayInputStream(xmlBytes)))
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (_: Exception) {
            throw IllegalArgumentException("XLSX 内容格式无效，请重新导出微信账单后再试")
        }
    }

    fun parseWorkbook(xmlBytes: ByteArray): XlsxWorkbookInfo {
        var firstRelId: String? = null
        var date1904 = false
        parseXml(xmlBytes, object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = elemName(localName, qName)
                val attrs = attributes ?: return
                if (tag == "workbookPr") {
                    val v = attrs.getValue("date1904")?.trim().orEmpty()
                    if (v == "1" || v.equals("true", ignoreCase = true)) date1904 = true
                } else if (tag == "sheet" && firstRelId == null) {
                    firstRelId = findRelationshipId(attrs)
                }
            }
        })
        return XlsxWorkbookInfo(firstSheetRelId = firstRelId, date1904 = date1904)
    }

    fun parseRelationships(xmlBytes: ByteArray): Map<String, String> {
        val targets = HashMap<String, String>()
        parseXml(xmlBytes, object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                if (elemName(localName, qName) != "Relationship") return
                val attrs = attributes ?: return
                val id = attrs.getValue("Id")?.trim().orEmpty()
                val target = attrs.getValue("Target")?.trim().orEmpty()
                if (id.isNotEmpty() && target.isNotEmpty()) targets[id] = target
            }
        })
        return targets
    }

    fun resolveFirstSheetPath(
        firstSheetRelId: String?,
        relTargets: Map<String, String>,
        availableLowerPaths: Set<String>,
    ): String? {
        if (firstSheetRelId != null) {
            val target = relTargets[firstSheetRelId]
            if (target != null) {
                val resolved = normalizeWorkbookTarget(target)
                if (resolved != null && resolved in availableLowerPaths) return resolved
            }
        }
        if ("xl/worksheets/sheet1.xml" in availableLowerPaths) return "xl/worksheets/sheet1.xml"
        return availableLowerPaths
            .filter { it.startsWith("xl/worksheets/") && it.endsWith(".xml") }
            .sorted()
            .firstOrNull()
    }

    fun parseStyles(xmlBytes: ByteArray): List<XlsxCellStyleKind> {
        val customFormats = HashMap<Int, String>()
        val xfNumFmtIds = ArrayList<Int>()
        var inCellXfs = false
        parseXml(xmlBytes, object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = elemName(localName, qName)
                val attrs = attributes ?: return
                when (tag) {
                    "numFmt" -> {
                        val id = attrs.getValue("numFmtId")?.trim()?.toIntOrNull()
                        val code = attrs.getValue("formatCode")
                        if (id != null && code != null) customFormats[id] = code
                    }
                    "cellXfs" -> inCellXfs = true
                    "xf" -> if (inCellXfs) {
                        xfNumFmtIds.add(attrs.getValue("numFmtId")?.trim()?.toIntOrNull() ?: 0)
                    }
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                if (elemName(localName, qName) == "cellXfs") inCellXfs = false
            }
        })
        return xfNumFmtIds.map { numFmtId -> classifyStyle(numFmtId, customFormats[numFmtId]) }
    }

    fun parseSharedStrings(xmlBytes: ByteArray): List<String> {
        val result = ArrayList<String>()
        val buf = StringBuilder()
        var inSi = false
        var phoneticDepth = 0
        var inText = false
        parseXml(xmlBytes, object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                when (elemName(localName, qName)) {
                    "si" -> {
                        inSi = true
                        buf.setLength(0)
                    }
                    "rPh" -> if (inSi) phoneticDepth += 1
                    "t" -> if (inSi && phoneticDepth == 0) inText = true
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inSi && phoneticDepth == 0 && inText) {
                    require(buf.length + length <= MAX_CELL_CHARS) { "XLSX 单元格内容过长" }
                    buf.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                when (elemName(localName, qName)) {
                    "t" -> inText = false
                    "rPh" -> if (phoneticDepth > 0) phoneticDepth -= 1
                    "si" -> if (inSi) {
                        require(result.size < MAX_SHARED_STRINGS) { "XLSX 文本条目过多，请分批导入" }
                        result.add(buf.toString())
                        inSi = false
                    }
                }
            }
        })
        return result
    }

    private fun findRelationshipId(attrs: Attributes): String? {
        for (i in 0 until attrs.length) {
            val local = attrs.getLocalName(i)
            val q = attrs.getQName(i)
            val uri = attrs.getURI(i).orEmpty()
            if (q == "r:id" || (local == "id" && uri.contains("relationships", ignoreCase = true))) {
                return attrs.getValue(i)?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun normalizeWorkbookTarget(rawTarget: String): String? {
        val cleaned = rawTarget.replace('\\', '/').trim()
        if (cleaned.isEmpty()) return null
        val combined = if (cleaned.startsWith("/")) cleaned.trimStart('/') else "xl/$cleaned"
        val segments = ArrayList<String>()
        for (part in combined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    if (segments.isEmpty()) return null
                    segments.removeAt(segments.lastIndex)
                }
                else -> segments.add(part)
            }
        }
        return segments.joinToString("/").lowercase(Locale.ROOT)
    }

    private fun classifyStyle(numFmtId: Int, formatCode: String?): XlsxCellStyleKind {
        if (numFmtId in 14..22 || numFmtId in 27..36 || numFmtId in 45..47 || numFmtId in 50..58) {
            return XlsxCellStyleKind.DATE_TIME
        }
        if (formatCode != null) {
            if (isDateFormatCode(formatCode)) return XlsxCellStyleKind.DATE_TIME
            if (formatCode.contains("0.00") || formatCode.contains("#.00") ||
                formatCode.contains('¥') || formatCode.contains('￥')
            ) {
                return XlsxCellStyleKind.TWO_DECIMAL_MONEY
            }
        }
        return if (numFmtId in setOf(2, 4, 7, 8, 44)) {
            XlsxCellStyleKind.TWO_DECIMAL_MONEY
        } else {
            XlsxCellStyleKind.OTHER
        }
    }

    private fun isDateFormatCode(rawCode: String): Boolean {
        val primarySection = rawCode.substringBefore(';')
        val cleaned = primarySection
            .replace(QUOTED_LITERAL_REGEX, "")
            .replace(BRACKET_SECTION_REGEX, "")
            .replace(ESCAPED_CHAR_REGEX, "")
        return DATE_TOKEN_REGEX.containsMatchIn(cleaned)
    }

    private fun rejectUnsafeXml(xmlBytes: ByteArray) {
        val text = when {
            xmlBytes.size >= 2 && xmlBytes[0] == 0xFE.toByte() && xmlBytes[1] == 0xFF.toByte() ->
                String(xmlBytes, Charsets.UTF_16BE)
            xmlBytes.size >= 2 && xmlBytes[0] == 0xFF.toByte() && xmlBytes[1] == 0xFE.toByte() ->
                String(xmlBytes, Charsets.UTF_16LE)
            xmlBytes.size >= 2 && xmlBytes[0] == 0x00.toByte() && xmlBytes[1] == 0x3C.toByte() ->
                String(xmlBytes, Charsets.UTF_16BE)
            xmlBytes.size >= 2 && xmlBytes[0] == 0x3C.toByte() && xmlBytes[1] == 0x00.toByte() ->
                String(xmlBytes, Charsets.UTF_16LE)
            else -> String(xmlBytes, Charsets.UTF_8)
        }
        require(!text.contains('\u0000') && !UNSAFE_XML_DECL.containsMatchIn(text)) {
            "XLSX 包含不安全的 XML 声明，已拒绝导入"
        }
    }
}
