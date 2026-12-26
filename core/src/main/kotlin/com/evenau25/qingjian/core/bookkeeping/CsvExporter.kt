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
 * Pure-JVM RFC 4180 UTF-8 BOM CSV exporter for QingJian transactions.
 * - Prepends UTF-8 BOM (`\uFEFF`) so Excel/WPS open Chinese text cleanly.
 * - Neutralizes spreadsheet formula injection (`^[ \t\r\n]*[=+\-@']`).
 * - Formats all numbers and timestamps with `Locale.ROOT`.
 * - NEVER closes the caller's [OutputStream] and NEVER exports `rawOcrText`.
 */
object CsvExporter {
    private val numericIdentifierColumns = setOf(10, 11, 20, 22)

    /** Writes QingJian CSV rows to [output] without closing it, returning the exported row count. */
    fun export(
        rows: List<CsvExportRow>,
        output: OutputStream,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Int {
        rows.forEach { row ->
            require(row.uid.isNotBlank()) { "账单 UID 不能为空" }
            require(row.amountCents in 0L..Money.MAX_CENTS) { "账单金额超出支持范围：${row.amountCents}" }
            require(row.amountCents > 0L || row.refund != null) { "零金额账单缺少完整退款信息" }
            require(row.occurredAtMs in 1L..CsvCodecSupport.MAX_EPOCH_MS) { "交易时间无效" }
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

        val writer = OutputStreamWriter(output, Charsets.UTF_8)
        writer.write(CsvCodecSupport.UTF8_BOM)
        writer.write(CsvCodecSupport.formatCsvRow(CsvCodecSupport.QINGJIAN_HEADER))
        writer.write("\r\n")

        for (row in rows) {
            val occurredText = Instant.ofEpochMilli(row.occurredAtMs)
                .atZone(zoneId)
                .format(CsvCodecSupport.exportTimestampFormatter)
            val recordedText = Instant.ofEpochMilli(row.recordedAtMs)
                .atZone(zoneId)
                .format(CsvCodecSupport.exportTimestampFormatter)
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
            )
            writer.write(CsvCodecSupport.formatCsvRow(cells, numericIdentifierColumns))
            writer.write("\r\n")
        }
        writer.flush()
        return rows.size
    }

    fun exportToBytes(rows: List<CsvExportRow>, zoneId: ZoneId = ZoneId.systemDefault()): ByteArray {
        val out = ByteArrayOutputStream()
        export(rows, out, zoneId)
        return out.toByteArray()
    }
}
