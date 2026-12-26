/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantLexicon
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import java.time.ZoneId
import java.util.UUID

/**
 * Header-driven, column-order-independent parsers for official WeChat Pay and Alipay CSV statements
 * (supporting both UTF-8 and GB18030 exports, skipping statement preamble lines, and strictly counting
 * zero-amount / invalid-date / closed rows in [CsvImportResult.errors]).
 */
internal object CsvPlatformParsers {
    private val wechatRequiredColumns = setOf("交易时间", "交易对方", "收/支", "金额(元)")
    private val alipayRequiredBase = setOf("交易对方", "收/支")
    private val alipayFooterSummaryClauseRegex = Regex(
        "^(?:" +
            "共计?\\s*\\d+\\s*笔(?:记录|交易)?" +
            "|(?:已|待)?(?:收入|支出|不计收支|中性交易|退款)\\s*[:：]\\s*\\d+\\s*笔" +
            "|(?:总计|合计)\\s*[:：]" +
            ")",
    )
    private val alipayFooterNoteRegex = Regex(
        "^(?:" +
            "(?:导出时间|统计时间|起始时间|终止时间)\\s*[:：]" +
            "|(?:特别提示|温馨提示|注意事项|提示|注|说明)\\s*[:：]" +
            "|以上为.*(?:明细|记录|账单)" +
            "|本账单由支付宝" +
            ")",
    )

    fun findWechatHeaderIndex(rows: List<List<String>>): Int? =
        rows.indexOfFirst { row ->
            val trimmed = row.map { it.trim() }.toSet()
            wechatRequiredColumns.all { it in trimmed } && ("交易单号" in trimmed || "商品" in trimmed)
        }.takeIf { it >= 0 }

    fun findAlipayHeaderIndex(rows: List<List<String>>): Int? =
        rows.indexOfFirst { row ->
            val trimmed = row.map { it.trim() }.toSet()
            alipayRequiredBase.all { it in trimmed } &&
                ("交易时间" in trimmed || "交易创建时间" in trimmed) &&
                ("金额" in trimmed || "金额（元）" in trimmed || "金额(元)" in trimmed) &&
                ("交易订单号" in trimmed || "交易号" in trimmed || "交易分类" in trimmed || "商品说明" in trimmed)
        }.takeIf { it >= 0 }

    fun parseWechat(
        rows: List<List<String>>,
        headerIndex: Int,
        zoneId: ZoneId,
    ): CsvImportResult {
        val header = rows[headerIndex].map { it.trim() }
        val dataRows = rows.drop(headerIndex + 1)
        val parsed = mutableListOf<ImportedCsvRow>()
        val errors = mutableListOf<CsvRowError>()
        val occurrences = mutableMapOf<String, Int>()

        for ((offset, rawRow) in dataRows.withIndex()) {
            val rowNum = headerIndex + offset + 2
            val cleanedRow = rawRow.map { CsvCodecSupport.unescapeCell(it).trim() }
            if (cleanedRow.all { it.isEmpty() || it.startsWith("---") }) continue
            try {
                require(cleanedRow.size >= header.size) { "列数与表头不一致" }
                val fields = header.indices.associate { idx -> header[idx] to cleanedRow[idx] }
                val status = fields["当前状态"].orEmpty()
                require(!status.contains("已全额退款") && !status.contains("交易关闭")) { "跳过非有效交易状态：$status" }

                val occurredAt = CsvCodecSupport.parseTimestamp(fields.getValue("交易时间"), zoneId)
                val amountCents = CsvCodecSupport.parsePositiveOrZeroCents(fields.getValue("金额(元)"), allowZero = false)
                val rawDir = fields.getValue("收/支")
                val txType = fields["交易类型"].orEmpty()
                val kind = when (rawDir) {
                    "支出" -> TransactionKind.EXPENSE
                    "收入" -> TransactionKind.INCOME
                    "/", "不计收支", "中性交易" -> {
                        if (txType.contains("零钱充值") || txType.contains("零钱提现") ||
                            txType.contains("零钱通") || txType.contains("信用卡还款")
                        ) {
                            TransactionKind.TRANSFER
                        } else {
                            throw IllegalArgumentException("收/支类型不支持：$rawDir")
                        }
                    }
                    else -> throw IllegalArgumentException("收/支类型无效：$rawDir")
                }

                val rawPayMethod = fields["支付方式"].orEmpty()
                val rawCounterparty = fields.getValue("交易对方")
                val merchant = rawCounterparty.ifBlank { txType }.ifBlank { "微信账单" }.take(80)
                val product = fields["商品"].orEmpty().takeIf { it != "/" }.orEmpty()
                val rawNote = fields["备注"].orEmpty().takeIf { it != "/" }.orEmpty()
                val note = listOf(product, rawNote).filter { it.isNotBlank() }.joinToString("；").take(500)
                val txId = fields["交易单号"].orEmpty().trim().takeIf { it.isNotBlank() && it != "/" }?.take(160)
                val (accountName, toAccountName) = if (kind == TransactionKind.TRANSFER) {
                    CsvTransferAccountResolver.resolveWechatTransferAccounts(txType, rawCounterparty, product, rawPayMethod)
                        ?: throw IllegalArgumentException("转账缺少明确对手账户，已跳过")
                } else {
                    rawPayMethod.takeIf { it.isNotBlank() && it != "/" }.orEmpty().ifBlank { "微信零钱" } to ""
                }
                val category = inferCategory(txType, merchant, product, kind)

                val uid = deterministicUid("wechat-csv", txId, occurredAt, amountCents, kind, merchant, occurrences)
                parsed += ImportedCsvRow(
                    uid = uid,
                    occurredAtMs = occurredAt,
                    kind = kind,
                    amountCents = amountCents,
                    category = category,
                    accountName = accountName,
                    toAccountName = toAccountName,
                    merchant = merchant,
                    note = note,
                    source = Source.MANUAL,
                    origin = "csv:${PaymentApps.WECHAT}",
                    transactionId = txId,
                    recordedAtMs = occurredAt,
                    timeExplicit = true,
                )
            } catch (e: IllegalArgumentException) {
                errors += CsvRowError(rowNum, e.message ?: "微信账单行无效")
            }
        }
        return CsvImportResult(
            format = CsvImportFormat.WECHAT_OFFICIAL,
            rows = parsed,
            errors = errors,
            totalDataRows = parsed.size + errors.size,
        )
    }

    fun parseAlipay(
        rows: List<List<String>>,
        headerIndex: Int,
        zoneId: ZoneId,
    ): CsvImportResult {
        val header = rows[headerIndex].map { it.trim() }
        val dataRows = rows.drop(headerIndex + 1)
        val parsed = mutableListOf<ImportedCsvRow>()
        val errors = mutableListOf<CsvRowError>()
        val occurrences = mutableMapOf<String, Int>()

        for ((offset, rawRow) in dataRows.withIndex()) {
            val rowNum = headerIndex + offset + 2
            val cleanedRow = rawRow.map { CsvCodecSupport.unescapeCell(it).trim() }
            if (cleanedRow.all { it.isEmpty() } ||
                cleanedRow.firstOrNull()?.startsWith("---") == true ||
                isAlipayFooterRow(cleanedRow, header.size)
            ) {
                continue
            }
            try {
                require(cleanedRow.size >= header.size) { "列数与表头不一致" }
                val fields = header.indices.associate { idx -> header[idx] to cleanedRow[idx] }
                val status = fields["交易状态"].orEmpty()
                require(!status.contains("交易关闭") && !status.contains("等待付款")) { "跳过非完成交易状态：$status" }

                val timeRaw = fields["交易时间"] ?: fields["交易创建时间"] ?: ""
                val occurredAt = CsvCodecSupport.parseTimestamp(timeRaw, zoneId)
                val amountRaw = fields["金额"] ?: fields["金额（元）"] ?: fields["金额(元)"] ?: ""
                val amountCents = CsvCodecSupport.parsePositiveOrZeroCents(amountRaw, allowZero = false)

                val rawDir = fields.getValue("收/支")
                val alipayCategory = fields["交易分类"].orEmpty()
                val product = fields["商品说明"] ?: fields["商品名称"] ?: ""
                val kind = when (rawDir) {
                    "支出" -> TransactionKind.EXPENSE
                    "收入" -> TransactionKind.INCOME
                    "不计收支", "其他", "" -> when {
                        status.contains("退款成功") || product.contains("退款") -> TransactionKind.REFUND
                        alipayCategory.contains("转账") || alipayCategory.contains("投资理财") ||
                            alipayCategory.contains("信用卡还款") ||
                            product.contains("余额宝") || product.contains("提现") || product.contains("充值") ||
                            product.contains("转账") || product.contains("转到") || product.contains("转至") ||
                            product.contains("信用卡还款") || (product.contains("花呗") && product.contains("还款")) -> TransactionKind.TRANSFER
                        else -> throw IllegalArgumentException("跳过不计收支行：$rawDir")
                    }
                    else -> throw IllegalArgumentException("收/支类型无效：$rawDir")
                }

                val rawPayMethod = (fields["收/付款方式"] ?: fields["付款方式"]).orEmpty()
                val rawCounterparty = fields.getValue("交易对方")
                val merchant = rawCounterparty.ifBlank { product }.ifBlank { "支付宝账单" }.take(80)
                val rawNote = fields["备注"].orEmpty()
                val note = listOf(product, rawNote).filter { it.isNotBlank() && it != merchant }.joinToString("；").take(500)
                val txId = (fields["交易订单号"] ?: fields["交易号"]).orEmpty().trim().takeIf { it.isNotBlank() }?.take(160)
                val (accountName, toAccountName) = if (kind == TransactionKind.TRANSFER) {
                    CsvTransferAccountResolver.resolveAlipayTransferAccounts(alipayCategory, rawCounterparty, product, rawPayMethod)
                        ?: throw IllegalArgumentException("转账缺少明确对手账户，已跳过")
                } else {
                    rawPayMethod.ifBlank { "支付宝" } to ""
                }
                val category = alipayCategory.ifBlank { inferCategory("", merchant, product, kind) }

                val uid = deterministicUid("alipay-csv", txId, occurredAt, amountCents, kind, merchant, occurrences)
                parsed += ImportedCsvRow(
                    uid = uid,
                    occurredAtMs = occurredAt,
                    kind = kind,
                    amountCents = amountCents,
                    category = category,
                    accountName = accountName,
                    toAccountName = toAccountName,
                    merchant = merchant,
                    note = note,
                    source = Source.MANUAL,
                    origin = "csv:${PaymentApps.ALIPAY}",
                    transactionId = txId,
                    recordedAtMs = occurredAt,
                    timeExplicit = true,
                )
            } catch (e: IllegalArgumentException) {
                errors += CsvRowError(rowNum, e.message ?: "支付宝账单行无效")
            }
        }
        return CsvImportResult(
            format = CsvImportFormat.ALIPAY_OFFICIAL,
            rows = parsed,
            errors = errors,
            totalDataRows = parsed.size + errors.size,
        )
    }

    private fun isAlipayFooterRow(cleanedRow: List<String>, headerSize: Int): Boolean {
        val nonEmpty = cleanedRow.filter { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) return false
        val first = nonEmpty.first().trimStart('#', ' ', '\t')
        if (nonEmpty.size == 1) {
            return alipayFooterSummaryClauseRegex.containsMatchIn(first) ||
                alipayFooterNoteRegex.containsMatchIn(first)
        }
        return cleanedRow.size < headerSize &&
            nonEmpty.size <= 4 &&
            alipayFooterSummaryClauseRegex.containsMatchIn(first) &&
            nonEmpty.drop(1).all { cell ->
                alipayFooterSummaryClauseRegex.containsMatchIn(cell.trimStart('#', ' ', '\t'))
            }
    }

    private fun deterministicUid(
        prefix: String,
        txId: String?,
        occurredAt: Long,
        amountCents: Long,
        kind: TransactionKind,
        merchant: String,
        occurrences: MutableMap<String, Int>,
    ): String {
        val base = if (!txId.isNullOrBlank()) {
            "$prefix\u0000tx:$txId\u0000${kind.name}\u0000$amountCents"
        } else {
            "$prefix\u0000$occurredAt\u0000$amountCents\u0000${kind.name}\u0000$merchant"
        }
        val occ = occurrences.getOrDefault(base, 0)
        occurrences[base] = occ + 1
        return UUID.nameUUIDFromBytes("$base\u0000$occ".toByteArray(Charsets.UTF_8)).toString()
    }

    private fun inferCategory(txType: String, merchant: String, product: String, kind: TransactionKind): String =
        when (kind) {
            TransactionKind.TRANSFER -> "转账"
            TransactionKind.REFUND -> "退款"
            TransactionKind.EXPENSE -> MerchantLexicon.inferCategory("$merchant $product $txType", Direction.EXPENSE)
            TransactionKind.INCOME -> MerchantLexicon.inferCategory("$merchant $product $txType", Direction.INCOME)
        }
}
