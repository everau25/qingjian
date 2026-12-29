/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Money
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.ZoneId

/**
 * Exact preflight / post-export metrics for QingJian single-file CSV output against the unweakened
 * import-side safety limits ([CsvCodecSupport.MAX_ROWS] rows and [CsvImportParsers.MAX_BYTES] UTF-8 bytes).
 */
data class CsvExportAssessment(
    val rowCount: Int,
    val utf8ByteSize: Long,
    val linkedRefundCount: Int,
    val maxRows: Int = CsvCodecSupport.MAX_ROWS,
    val maxBytes: Int = CsvImportParsers.MAX_BYTES,
) {
    val exceedsRowLimit: Boolean get() = rowCount > maxRows
    val exceedsByteLimit: Boolean get() = utf8ByteSize > maxBytes.toLong()
    val isRoundTripSafe: Boolean get() = !exceedsRowLimit && !exceedsByteLimit
}

/**
 * Pure-JVM RFC 4180 UTF-8 BOM CSV exporter for QingJian transactions.
 * - Prepends UTF-8 BOM (`\uFEFF`) so Excel/WPS open Chinese text cleanly.
 * - Neutralizes spreadsheet formula injection (`^[ \t\r\n]*[=+\-@']`).
 * - Formats all numbers and timestamps with `Locale.ROOT`, preserving exact UTC offset & ms via
 *   trailing `时间ISO` / `录入时间ISO` columns while keeping local wall-clock `时间` / `录入时间`.
 * - NEVER closes the caller's [OutputStream] and NEVER exports `rawOcrText`.
 */
object CsvExporter {
    private val numericIdentifierColumns = setOf(10, 11, 20, 22)
    private const val UTF8_BOM_BYTES: Long = 3L
    private const val CRLF_BYTES: Long = 2L

    private val formattedHeaderLine: String =
        CsvCodecSupport.formatCsvRow(CsvCodecSupport.QINGJIAN_HEADER)
    private val headerPrefixBytes: Long =
        UTF8_BOM_BYTES + CsvCodecSupport.utf8ByteLength(formattedHeaderLine) + CRLF_BYTES

    /**
     * Pure-JVM exact preflight measurement of [rows] without allocating a full-file buffer.
     * Byte count matches [exportStreamingWithMetrics] byte-for-byte (3-byte BOM + quoted 26-col
     * header + CRLF + every formatted row + CRLF).
     */
    fun assessExport(
        rows: List<CsvExportRow>,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): CsvExportAssessment {
        rows.forEach(::validateRow)
        var totalBytes = headerPrefixBytes
        var linkedRefundCount = 0
        for (row in rows) {
            if (isLinkedRefund(row)) linkedRefundCount += 1
            totalBytes += CsvCodecSupport.utf8ByteLength(formatDataRowLine(row, zoneId)) + CRLF_BYTES
        }
        return CsvExportAssessment(
            rowCount = rows.size,
            utf8ByteSize = totalBytes,
            linkedRefundCount = linkedRefundCount,
        )
    }

    /**
     * Streams QingJian CSV rows to [output] without closing it, returning exact written metrics
     * (row count, exact UTF-8 bytes written, linked-refund count, and import-limit flags).
     */
    fun exportStreamingWithMetrics(
        rows: List<CsvExportRow>,
        output: OutputStream,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): CsvExportAssessment {
        rows.forEach(::validateRow)
        val counting = ByteCountingOutputStream(output)
        val writer = OutputStreamWriter(counting, Charsets.UTF_8)
        writer.write(CsvCodecSupport.UTF8_BOM)
        writer.write(formattedHeaderLine)
        writer.write("\r\n")

        var linkedRefundCount = 0
        for (row in rows) {
            if (isLinkedRefund(row)) linkedRefundCount += 1
            writer.write(formatDataRowLine(row, zoneId))
            writer.write("\r\n")
        }
        writer.flush()
        counting.flush()
        return CsvExportAssessment(
            rowCount = rows.size,
            utf8ByteSize = counting.bytesWritten,
            linkedRefundCount = linkedRefundCount,
        )
    }

    /** Writes QingJian CSV rows to [output] without closing it, returning the exported row count. */
    fun export(
        rows: List<CsvExportRow>,
        output: OutputStream,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Int = exportStreamingWithMetrics(rows, output, zoneId).rowCount

    fun exportToBytes(rows: List<CsvExportRow>, zoneId: ZoneId = ZoneId.systemDefault()): ByteArray {
        val out = ByteArrayOutputStream()
        export(rows, out, zoneId)
        return out.toByteArray()
    }

    private fun validateRow(row: CsvExportRow) {
        require(row.uid.isNotBlank()) { "账单 UID 不能为空" }
        require(row.amountCents in 0L..Money.MAX_CENTS) { "账单金额超出支持范围：${row.amountCents}" }
        require(row.amountCents > 0L || row.refund != null) { "零金额账单缺少完整退款信息" }
        require(row.occurredAtMs in 1L..CsvCodecSupport.MAX_EPOCH_MS) { "交易时间无效" }
        require(row.recordedAtMs in 1L..CsvCodecSupport.MAX_EPOCH_MS) { "录入时间无效" }
        BookkeepingMath.validateDiscountCents(
            kind = row.kind,
            amountCents = row.refund?.originalAmountCents ?: row.amountCents,
            discountCents = row.discountCents,
        )
        val cleanRefundOfUid = row.refundOfUid?.trim()?.ifBlank { null }
        if (cleanRefundOfUid != null) {
            require(row.kind == TransactionKind.REFUND) { "仅退款类型可填写关联原单UID" }
            require(cleanRefundOfUid != row.uid) { "退款关联原单UID不能指向自身" }
        }
        CsvCodecSupport.reviewStateLabel(row.reviewState)
    }

    private fun isLinkedRefund(row: CsvExportRow): Boolean =
        row.kind == TransactionKind.REFUND && !row.refundOfUid.isNullOrBlank()

    private fun formatDataRowLine(row: CsvExportRow, zoneId: ZoneId): String {
        val occurredZdt = Instant.ofEpochMilli(row.occurredAtMs).atZone(zoneId)
        val recordedZdt = Instant.ofEpochMilli(row.recordedAtMs).atZone(zoneId)
        val occurredText = occurredZdt.format(CsvCodecSupport.exportTimestampFormatter)
        val recordedText = recordedZdt.format(CsvCodecSupport.exportTimestampFormatter)
        val occurredIso = CsvCodecSupport.formatIsoOffsetTimestamp(row.occurredAtMs, zoneId)
        val recordedIso = CsvCodecSupport.formatIsoOffsetTimestamp(row.recordedAtMs, zoneId)
        val refund = row.refund
        val cells = listOf(
            occurredText,
            row.ledgerName.ifBlank { "默认账本" },
            CsvCodecSupport.kindLabel(row.kind),
            row.category.ifBlank { "其他" },
            Money.format(row.amountCents),
            "CNY",
            row.accountName,
            if (row.kind == TransactionKind.TRANSFER) row.toAccountName else "",
            row.merchant,
            row.note,
            row.uid,
            row.transactionId.orEmpty(),
            CsvCodecSupport.sourceLabel(row.source),
            row.origin,
            recordedText,
            if (row.timeExplicit) "交易时间" else "识别时间",
            refund?.let { Money.format(it.originalAmountCents) }.orEmpty(),
            refund?.let { Money.format(it.refundedCents) }.orEmpty(),
            refund?.provider.orEmpty(),
            refund?.mode.orEmpty(),
            (refund?.refundId ?: if (row.kind == TransactionKind.REFUND) row.externalRefundId else null).orEmpty(),
            if (row.discountCents > 0L) Money.format(row.discountCents) else "",
            if (row.kind == TransactionKind.REFUND) row.refundOfUid?.trim().orEmpty() else "",
            CsvCodecSupport.reviewStateLabel(row.reviewState),
            occurredIso,
            recordedIso,
        )
        return CsvCodecSupport.formatCsvRow(cells, numericIdentifierColumns)
    }

    /** Non-closing counting wrapper measuring exact UTF-8 bytes emitted to caller's [OutputStream]. */
    private class ByteCountingOutputStream(
        private val delegate: OutputStream,
    ) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            // Never close caller's OutputStream.
        }
    }
}
