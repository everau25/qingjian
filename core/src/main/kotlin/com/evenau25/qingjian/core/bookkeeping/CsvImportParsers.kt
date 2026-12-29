/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-or-later).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

/**
 * Header-driven, column-order-independent bill importers for all 4 supported formats:
 * 1. QingJian CSV ([CsvImportFormat.QINGJIAN])
 * 2. WeChat Official CSV / XLSX ([CsvImportFormat.WECHAT_OFFICIAL], UTF-8 / GB18030 / `.xlsx`)
 * 3. Alipay Official CSV ([CsvImportFormat.ALIPAY_OFFICIAL], GB18030 / UTF-8)
 * 4. Qianji V10 CSV ([CsvImportFormat.QIANJI_V10])
 *
 * Zero-amount, bad-date, or malformed rows are ALWAYS counted in [CsvImportResult.errors] (never silently dropped).
 */
object CsvImportParsers {
    const val MAX_BYTES: Int = 16 * 1024 * 1024

    private val qingJianOptionalColumns = setOf(
        "标签",
        "需要报销",
        "优惠金额",
        "关联原单UID",
        "复核状态",
        "时间ISO",
        "录入时间ISO",
    )

    private val qianjiV10Header = listOf(
        "时间", "分类", "二级分类", "类型", "金额", "账户1", "账户2",
        "备注", "账单标记", "手续费", "优惠券", "标签", "账单图片",
    )

    private val gb18030: Charset = Charset.forName("GB18030")

    /** Reads bytes from [input] without closing it, auto-detects charset & format, and parses all rows. */
    fun parse(input: InputStream, zoneId: ZoneId = ZoneId.systemDefault()): CsvImportResult {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            require(out.size() + read <= MAX_BYTES) { "CSV 超过 16 MB，请分批导入" }
            out.write(buffer, 0, read)
        }
        return parseBytes(out.toByteArray(), zoneId)
    }

    fun parseBytes(bytes: ByteArray, zoneId: ZoneId = ZoneId.systemDefault()): CsvImportResult {
        require(bytes.size <= MAX_BYTES) { "CSV 超过 16 MB，请分批导入" }
        if (XlsxTableReader.isZipArchive(bytes)) {
            val rows = XlsxTableReader.readFirstSheetRows(bytes)
            return parseRows(rows, zoneId, isSpreadsheet = true)
        }
        if (XlsxTableReader.isLegacyOle2(bytes)) {
            throw IllegalArgumentException("暂不支持加密或旧版 XLS 文件，请先另存为未加密 XLSX 或 CSV 后再导入")
        }
        val text = decodeUtf8OrGb18030(bytes)
        return parseText(text, zoneId)
    }

    fun parseText(rawText: String, zoneId: ZoneId = ZoneId.systemDefault()): CsvImportResult {
        val text = rawText.removePrefix(CsvCodecSupport.UTF8_BOM)
        val rows = CsvCodecSupport.parseRfc4180Rows(text)
        return parseRows(rows, zoneId, isSpreadsheet = false)
    }

    private fun parseRows(
        rows: List<List<String>>,
        zoneId: ZoneId,
        isSpreadsheet: Boolean,
    ): CsvImportResult {
        require(rows.isNotEmpty()) { if (isSpreadsheet) "XLSX 工作表为空" else "CSV 没有表头" }
        val firstHeader = rows.first().map { it.trim() }

        if (isQingJianHeader(firstHeader)) {
            return parseQingJian(firstHeader, rows.drop(1), zoneId)
        }
        if (isQianjiV10Header(firstHeader)) {
            return parseQianjiV10(firstHeader, rows.drop(1), zoneId)
        }
        CsvPlatformParsers.findWechatHeaderIndex(rows)?.let { idx ->
            return CsvPlatformParsers.parseWechat(rows, idx, zoneId)
        }
        CsvPlatformParsers.findAlipayHeaderIndex(rows)?.let { idx ->
            return CsvPlatformParsers.parseAlipay(rows, idx, zoneId)
        }
        throw IllegalArgumentException(
            if (isSpreadsheet) {
                "无法识别的表格表头，请选择微信官方 XLSX 或青笺记/微信/支付宝/钱迹 CSV"
            } else {
                "无法识别的 CSV 表头，请选择青笺记、微信、支付宝或钱迹 V10 CSV"
            },
        )
    }

    private fun decodeUtf8OrGb18030(bytes: ByteArray): String {
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            try {
                gb18030.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                throw IllegalArgumentException("CSV 编码须为 UTF-8 或 GB18030")
            }
        }
    }

    private fun isQingJianHeader(header: List<String>): Boolean {
        val headerSet = header.toSet()
        if (headerSet.size != header.size) return false
        val required = CsvCodecSupport.QINGJIAN_REQUIRED_HEADER.toSet()
        return headerSet.containsAll(required) && (headerSet - required).all { it in qingJianOptionalColumns }
    }

    private fun isQianjiV10Header(header: List<String>): Boolean =
        header.size == qianjiV10Header.size && header.toSet() == qianjiV10Header.toSet()

    private fun parseQingJian(
        header: List<String>,
        dataRows: List<List<String>>,
        zoneId: ZoneId,
    ): CsvImportResult {
        val parsed = mutableListOf<ImportedCsvRow>()
        val errors = mutableListOf<CsvRowError>()
        for ((index, row) in dataRows.withIndex()) {
            try {
                require(row.size == header.size) { "列数与表头不一致" }
                val f = header.zip(row).toMap().mapValues { (_, v) -> CsvCodecSupport.unescapeCell(v) }
                fun field(key: String, max: Int = 1024): String =
                    f.getValue(key).also { require(it.length <= max) { "$key 过长" } }

                require(field("币种").uppercase(Locale.ROOT) in setOf("CNY", "RMB", "人民币")) { "仅支持人民币" }
                val uid = field("账单UID", CsvCodecSupport.MAX_UID_LENGTH).also {
                    require(it.isNotBlank()) { "账单 UID 不能为空" }
                }
                val kind = CsvCodecSupport.parseKindLabel(field("类型"))
                val amount = CsvCodecSupport.parsePositiveOrZeroCents(field("金额"), allowZero = true)
                val rawRefundId = field("退款单号", CsvCodecSupport.MAX_REFUND_ID_LENGTH).trim().ifBlank { null }
                val refund = parseOptionalRefund(
                    original = field("原付款金额"),
                    refunded = field("已退款金额"),
                    provider = field("退款渠道"),
                    mode = field("退款模式"),
                    refundId = rawRefundId,
                    kind = kind,
                    netAmountCents = amount,
                )
                require(amount > 0L || refund != null) { "零金额账单缺少完整退款信息" }
                val rawDiscount = f["优惠金额"]?.trim().orEmpty()
                require(rawDiscount.length <= CsvCodecSupport.MAX_DISCOUNT_TEXT_LENGTH) { "优惠金额 过长" }
                val discountCents = if (rawDiscount.isEmpty()) {
                    0L
                } else {
                    CsvCodecSupport.parsePositiveOrZeroCents(rawDiscount, allowZero = true)
                }
                BookkeepingMath.validateDiscountCents(
                    kind = kind,
                    amountCents = refund?.originalAmountCents ?: amount,
                    discountCents = discountCents,
                )
                val occurredAt = parseQingJianTimestamp(
                    localRaw = field("时间"),
                    isoRaw = f["时间ISO"],
                    isoLabel = "时间ISO",
                    zoneId = zoneId,
                )
                val recordedAt = parseQingJianTimestamp(
                    localRaw = field("录入时间"),
                    isoRaw = f["录入时间ISO"],
                    isoLabel = "录入时间ISO",
                    zoneId = zoneId,
                )
                val source = CsvCodecSupport.parseSourceLabel(field("识别来源"))
                val timeExplicit = field("时间来源").also {
                    require(it in setOf("交易时间", "识别时间")) { "时间来源无效" }
                } == "交易时间"
                val rawRefundOfUid = f["关联原单UID"]?.trim().orEmpty()
                require(rawRefundOfUid.length <= CsvCodecSupport.MAX_REFUND_OF_UID_LENGTH) { "关联原单UID 过长" }
                val refundOfUid = rawRefundOfUid.ifBlank { null }
                if (refundOfUid != null) {
                    require(kind == TransactionKind.REFUND) { "仅退款类型可填写关联原单UID" }
                    require(refundOfUid != uid) { "退款关联原单UID不能指向自身" }
                }
                val rawReviewState = f["复核状态"]?.trim().orEmpty()
                require(rawReviewState.length <= CsvCodecSupport.MAX_REVIEW_STATE_LENGTH) { "复核状态 过长" }
                val reviewState = CsvCodecSupport.parseReviewStateLabel(rawReviewState)
                parsed += ImportedCsvRow(
                    uid = uid,
                    occurredAtMs = occurredAt,
                    kind = kind,
                    amountCents = amount,
                    category = field("分类", CsvCodecSupport.MAX_CATEGORY_NAME_LENGTH).ifBlank { "其他" },
                    accountName = field("账户", CsvCodecSupport.MAX_ACCOUNT_NAME_LENGTH),
                    toAccountName = if (kind == TransactionKind.TRANSFER) {
                        field("转入账户", CsvCodecSupport.MAX_ACCOUNT_NAME_LENGTH)
                    } else {
                        ""
                    },
                    merchant = field("商户", CsvCodecSupport.MAX_MERCHANT_LENGTH),
                    note = field("备注", CsvCodecSupport.MAX_NOTE_LENGTH),
                    source = source,
                    origin = field("来源应用", CsvCodecSupport.MAX_ORIGIN_LENGTH),
                    transactionId = field("交易订单号", CsvCodecSupport.MAX_TRANSACTION_ID_LENGTH).ifBlank { null },
                    recordedAtMs = recordedAt,
                    timeExplicit = timeExplicit,
                    refund = refund,
                    ledgerName = field("账本", CsvCodecSupport.MAX_LEDGER_NAME_LENGTH).ifBlank { "默认账本" },
                    externalRefundId = if (kind == TransactionKind.REFUND) rawRefundId else null,
                    discountCents = discountCents,
                    refundOfUid = refundOfUid,
                    reviewState = reviewState,
                )
            } catch (e: IllegalArgumentException) {
                errors += CsvRowError(index + 2, e.message ?: "字段无效")
            }
        }
        return CsvImportResult(CsvImportFormat.QINGJIAN, parsed, errors, dataRows.size)
    }

    private fun parseQianjiV10(
        header: List<String>,
        dataRows: List<List<String>>,
        zoneId: ZoneId,
    ): CsvImportResult {
        val parsed = mutableListOf<ImportedCsvRow>()
        val errors = mutableListOf<CsvRowError>()
        val occurrences = mutableMapOf<String, Int>()
        for ((index, row) in dataRows.withIndex()) {
            try {
                require(row.size == header.size) { "列数与表头不一致" }
                val f = header.zip(row).toMap().mapValues { (_, v) -> CsvCodecSupport.unescapeCell(v) }
                require(f.values.all { it.length <= 1024 }) { "字段过长" }

                val kind = when (f.getValue("类型").trim()) {
                    "支出" -> TransactionKind.EXPENSE
                    "收入" -> TransactionKind.INCOME
                    "转账" -> TransactionKind.TRANSFER
                    else -> throw IllegalArgumentException("账单类型不支持：${f.getValue("类型")}")
                }
                val amount = CsvCodecSupport.parsePositiveOrZeroCents(f.getValue("金额"), allowZero = false)
                val mark = f.getValue("账单标记").trim()
                require(mark.isEmpty()) {
                    if (mark == "不计收支") "暂不支持不计收支账单，请使用通用 CSV" else "账单标记不支持：$mark"
                }
                require(listOf("手续费", "优惠券").all { key ->
                    val v = f.getValue(key).trim()
                    v.isEmpty() || CsvCodecSupport.parsePositiveOrZeroCents(v, allowZero = true) == 0L
                }) { "含手续费或优惠券，请先整理为最终金额" }

                val occurredAt = CsvCodecSupport.parseTimestamp(f.getValue("时间"), zoneId)
                // Deterministic UUID follows canonical Qianji V10 column order even when input columns are shuffled.
                val signature = qianjiV10Header.joinToString("") { key ->
                    f.getValue(key).let { "${it.length}:$it" }
                }
                val occ = occurrences.getOrDefault(signature, 0)
                occurrences[signature] = occ + 1
                val uid = UUID.nameUUIDFromBytes("qianji-v10\u0000$signature\u0000$occ".toByteArray(Charsets.UTF_8)).toString()

                val rawNote = f.getValue("备注")
                val merchant = Regex("^商户：([^；]*)").find(rawNote)?.groupValues?.get(1).orEmpty().ifBlank { "导入账单" }
                val transactionId = Regex("(?:^|；)交易订单号：([^；]+)").find(rawNote)?.groupValues?.get(1)
                val category = listOf(f.getValue("分类"), f.getValue("二级分类"))
                    .filter { it.isNotBlank() }.joinToString("/").ifBlank { "其他" }
                val tagText = f.getValue("标签").trim()
                val note = buildList {
                    if (rawNote.isNotBlank()) add(rawNote)
                    if (tagText.isNotBlank()) add("标签：$tagText")
                }.joinToString("；").also {
                    require(it.length <= CsvCodecSupport.MAX_NOTE_LENGTH) { "备注超过 ${CsvCodecSupport.MAX_NOTE_LENGTH} 字" }
                }

                parsed += ImportedCsvRow(
                    uid = uid,
                    occurredAtMs = occurredAt,
                    kind = kind,
                    amountCents = amount,
                    category = category,
                    accountName = f.getValue("账户1").trim(),
                    toAccountName = if (kind == TransactionKind.TRANSFER) f.getValue("账户2").trim() else "",
                    merchant = merchant,
                    note = note,
                    source = Source.MANUAL,
                    origin = "csv:qianji",
                    transactionId = transactionId,
                    recordedAtMs = occurredAt,
                    timeExplicit = true,
                )
            } catch (e: IllegalArgumentException) {
                errors += CsvRowError(index + 2, e.message ?: "钱迹 CSV 行无效")
            }
        }
        return CsvImportResult(CsvImportFormat.QIANJI_V10, parsed, errors, dataRows.size)
    }

    private fun parseQingJianTimestamp(
        localRaw: String,
        isoRaw: String?,
        isoLabel: String,
        zoneId: ZoneId,
    ): Long {
        val trimmedIso = isoRaw?.trim().orEmpty()
        if (trimmedIso.isNotEmpty()) {
            require(trimmedIso.length <= CsvCodecSupport.MAX_ISO_TIMESTAMP_LENGTH) { "$isoLabel 过长" }
            require(localRaw.trim().isNotEmpty()) { "时间为空" }
            return CsvCodecSupport.parseIsoOffsetTimestamp(trimmedIso)
        }
        return CsvCodecSupport.parseTimestamp(localRaw, zoneId)
    }

    private fun parseOptionalRefund(
        original: String,
        refunded: String,
        provider: String,
        mode: String,
        refundId: String?,
        kind: TransactionKind,
        netAmountCents: Long,
    ): RefundInfo? {
        if (original.isEmpty() && refunded.isEmpty()) return null
        val originalCents = CsvCodecSupport.parsePositiveOrZeroCents(original, allowZero = false)
        val refundedCents = CsvCodecSupport.parsePositiveOrZeroCents(refunded, allowZero = false)
        require(
            kind == TransactionKind.EXPENSE &&
                provider in setOf("wechat", "alipay") &&
                mode in setOf("single", "cumulative") &&
                refundedCents <= originalCents &&
                netAmountCents == originalCents - refundedCents &&
                (mode != "single" || !refundId.isNullOrBlank()),
        ) { "退款净额或退款信息不一致" }
        return RefundInfo(provider, originalCents, refundedCents, mode, refundId)
    }
}
