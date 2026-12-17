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
import kotlinx.serialization.json.Json
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

enum class CsvImportFormat(val label: String) {
    QINGJIAN("青笺记 CSV"),
    LEGACY_YIPU("逸谱记账通用 CSV"),
    WECHAT_OFFICIAL("微信官方账单 CSV"),
    ALIPAY_OFFICIAL("支付宝官方账单 CSV"),
    QIANJI_V10("钱迹 V10 CSV"),
}

/**
 * Portable financial CSV export row.
 * Structurally omits `rawOcrText` and screenshots so private recognition text is never exported to CSV.
 */
data class CsvExportRow(
    val uid: String,
    val occurredAtMs: Long,
    val kind: TransactionKind,
    val amountCents: Long,
    val category: String,
    val accountName: String = "",
    val toAccountName: String = "",
    val merchant: String = "",
    val note: String = "",
    val tags: List<String> = emptyList(),
    val requiresReimbursement: Boolean = false,
    val source: Source = Source.MANUAL,
    val origin: String = "",
    val transactionId: String? = null,
    val recordedAtMs: Long = occurredAtMs,
    val timeExplicit: Boolean = true,
    val refund: RefundInfo? = null,
    val ledgerName: String = "默认账本",
)

data class ImportedCsvRow(
    val uid: String,
    val occurredAtMs: Long,
    val kind: TransactionKind,
    val amountCents: Long,
    val category: String,
    val accountName: String = "",
    val toAccountName: String = "",
    val merchant: String = "",
    val note: String = "",
    val tags: List<String> = emptyList(),
    val requiresReimbursement: Boolean = false,
    val source: Source = Source.MANUAL,
    val origin: String = "",
    val transactionId: String? = null,
    val recordedAtMs: Long = occurredAtMs,
    val timeExplicit: Boolean = true,
    val refund: RefundInfo? = null,
    val ledgerName: String = "默认账本",
)

data class CsvRowError(val rowNumber: Int, val message: String)

data class CsvImportResult(
    val format: CsvImportFormat,
    val rows: List<ImportedCsvRow>,
    val errors: List<CsvRowError>,
    val totalDataRows: Int,
) {
    val errorCount: Int get() = errors.size
}

/** Shared RFC 4180 CSV syntax, formula-injection sanitization, tag JSON, and strict date/amount codecs. */
object CsvCodecSupport {
    const val UTF8_BOM: String = "\uFEFF"
    const val LEGACY_REIMBURSEMENT_TAG: String = "报销"
    const val MAX_ROWS: Int = 50_000
    const val MAX_EPOCH_MS: Long = 4_102_444_800_000L

    private val formulaInjectionPattern = Regex("^[ \\t\\r\\n]*[=+\\-@']")
    private val plainDecimalAmount = Regex("[0-9]+(?:\\.[0-9]{1,2})?")
    private val json = Json { ignoreUnknownKeys = false }

    val QINGJIAN_HEADER: List<String> = listOf(
        "时间", "账本", "类型", "分类", "金额", "币种", "账户", "转入账户",
        "商户", "备注", "标签", "需要报销", "账单UID", "交易订单号",
        "识别来源", "来源应用", "录入时间", "时间来源",
        "原付款金额", "已退款金额", "退款渠道", "退款模式", "退款单号",
    )

    private val timestampParsers: List<DateTimeFormatter> = listOf(
        "uuuu-MM-dd HH:mm:ss",
        "uuuu-MM-dd HH:mm",
        "uuuu/MM/dd HH:mm:ss",
        "uuuu/MM/dd HH:mm",
        "uuuu-M-d H:mm:ss",
        "uuuu-M-d H:mm",
        "uuuu/M/d H:mm:ss",
        "uuuu/M/d H:mm",
    ).map { DateTimeFormatter.ofPattern(it, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT) }

    val exportTimestampFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)

    /**
     * Neutralizes spreadsheet formula injection matching `^[ \t\r\n]*[=+\-@']` (and leading control
     * whitespace) and optionally protects 15+ digit numeric identifiers from precision loss without
     * double-escaping.
     */
    fun sanitizeCell(value: String, isNumericIdentifier: Boolean = false): String {
        if (isNumericIdentifier && value.length >= 15 && value.all(Char::isDigit)) {
            return "'$value"
        }
        return if (formulaInjectionPattern.containsMatchIn(value) ||
            value.startsWith('\t') || value.startsWith('\r') || value.startsWith('\n')
        ) {
            "'$value"
        } else {
            value
        }
    }

    /** Inverse of [sanitizeCell] for safe round-trip CSV imports. */
    fun unescapeCell(value: String): String {
        if (!value.startsWith("'")) return value
        val rest = value.substring(1)
        return if ((rest.length >= 15 && rest.all(Char::isDigit)) ||
            formulaInjectionPattern.containsMatchIn(rest) ||
            rest.startsWith('\t') || rest.startsWith('\r') || rest.startsWith('\n')
        ) {
            rest
        } else {
            value
        }
    }

    fun formatCsvRow(cells: List<String>, numericIdentifierColumns: Set<Int> = emptySet()): String =
        cells.mapIndexed { index, raw ->
            val safe = sanitizeCell(raw, isNumericIdentifier = index in numericIdentifierColumns)
            "\"${safe.replace("\"", "\"\"")}\""
        }.joinToString(",")

    fun encodeTagsJson(tags: List<String>): String {
        validateTags(tags)
        if (tags.isEmpty()) return "[]"
        return json.encodeToString(tags)
    }

    /** Pure-JVM JSON string-array decoder with `"[]"` fast-path (zero `org.json`). */
    fun decodeTagsJson(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "[]") return emptyList()
        val decoded = runCatching { json.decodeFromString<List<String>>(trimmed) }
            .getOrElse { throw IllegalArgumentException("账单标签格式错误") }
        validateTags(decoded)
        return decoded
    }

    fun validateTags(tags: List<String>) {
        require(
            tags.size <= 10 &&
                tags.distinct().size == tags.size &&
                tags.all { it.isNotBlank() && it == it.trim() && it.length <= 24 && it.none(Char::isISOControl) },
        ) { "账单标签无效" }
    }

    fun parsePositiveOrZeroCents(raw: String, allowZero: Boolean = false): Long {
        val cleaned = raw.trim()
            .removePrefix("¥").removePrefix("￥")
            .removePrefix("人民币").removePrefix("RMB").removePrefix("CNY")
            .trim().removeSuffix("元").trim()
            .replace(",", "")
        require(plainDecimalAmount.matches(cleaned)) { "金额须为非负数字，最多两位小数" }
        val parts = cleaned.split('.')
        val whole = parts[0].toLongOrNull() ?: throw IllegalArgumentException("金额过大")
        require(whole <= Money.MAX_CENTS / 100L) { "金额过大" }
        val cents = whole * 100L + (parts.getOrNull(1) ?: "").padEnd(2, '0').toLong()
        val minAllowed = if (allowZero) 0L else 1L
        require(cents in minAllowed..Money.MAX_CENTS) { "金额须在支持范围内" }
        return cents
    }

    fun parseTimestamp(raw: String, zoneId: ZoneId = ZoneId.systemDefault()): Long {
        val value = raw.trim()
        require(value.isNotEmpty()) { "时间为空" }
        for (formatter in timestampParsers) {
            val ldt = runCatching { LocalDateTime.parse(value, formatter) }.getOrNull() ?: continue
            val epochMs = ldt.atZone(zoneId).toInstant().toEpochMilli()
            if (epochMs in 1L..MAX_EPOCH_MS) return epochMs
        }
        throw IllegalArgumentException("时间格式无效：$value")
    }

    fun sourceLabel(source: Source): String = when (source) {
        Source.OCR -> "屏幕识别"
        Source.IMAGE -> "图片导入"
        Source.SMS -> "短信识别"
        Source.NOTIFICATION -> "通知识别"
        Source.MANUAL -> "手动记账"
    }

    fun parseSourceLabel(label: String): Source = when (label.trim()) {
        "屏幕识别" -> Source.OCR
        "图片导入" -> Source.IMAGE
        "短信识别" -> Source.SMS
        "通知识别" -> Source.NOTIFICATION
        "手动记账" -> Source.MANUAL
        else -> throw IllegalArgumentException("识别来源不支持：$label")
    }

    fun kindLabel(kind: TransactionKind): String = when (kind) {
        TransactionKind.EXPENSE -> "支出"
        TransactionKind.INCOME -> "收入"
        TransactionKind.TRANSFER -> "转账"
        TransactionKind.REFUND -> "退款"
    }

    fun parseKindLabel(label: String): TransactionKind = when (label.trim()) {
        "支出" -> TransactionKind.EXPENSE
        "收入" -> TransactionKind.INCOME
        "转账" -> TransactionKind.TRANSFER
        "退款" -> TransactionKind.REFUND
        else -> throw IllegalArgumentException("交易类型不支持：$label")
    }

    /** Strict RFC 4180 CSV parser supporting CRLF/LF, quoted commas/newlines, and escaped `""`. */
    fun parseRfc4180Rows(text: String, maxRows: Int = MAX_ROWS): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var closed = false
        var i = 0

        fun addCell() {
            require(row.size < 64) { "CSV 列数过多" }
            row.add(cell.toString())
            cell.setLength(0)
            closed = false
        }

        fun addRow() {
            addCell()
            if (row.any { it.isNotEmpty() }) {
                rows.add(row)
            }
            row = mutableListOf()
            require(rows.size <= maxRows + 1) { "最多导入 $maxRows 笔，请分批导入" }
        }

        while (i < text.length) {
            val c = text[i++]
            if (quoted) {
                if (c == '"') {
                    if (i < text.length && text[i] == '"') {
                        cell.append('"')
                        i++
                    } else {
                        quoted = false
                        closed = true
                    }
                } else {
                    cell.append(c)
                }
            } else {
                when (c) {
                    '"' -> {
                        require(cell.isEmpty() && !closed) { "CSV 引号格式错误" }
                        quoted = true
                    }
                    ',' -> addCell()
                    '\r' -> {
                        if (i < text.length && text[i] == '\n') i++
                        addRow()
                    }
                    '\n' -> addRow()
                    else -> {
                        require(!closed && c != '\u0000') { "CSV 字段格式错误" }
                        cell.append(c)
                    }
                }
            }
            require(cell.length <= 32_768) { "CSV 单元格过长" }
        }
        require(!quoted) { "CSV 引号未闭合，文件可能不完整" }
        if (cell.isNotEmpty() || row.isNotEmpty() || closed) {
            addRow()
        }
        return rows
    }
}
