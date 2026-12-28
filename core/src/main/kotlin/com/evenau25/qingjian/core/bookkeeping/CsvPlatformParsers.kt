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

    private const val WECHAT_FALLBACK_REFUND_WINDOW_MS: Long = 30L * 24L * 60L * 60L * 1_000L
    private val wechatStatusRefundAmountRegex = Regex("已退款\\s*[（(]?\\s*[¥￥]?\\s*([0-9,]+(?:\\.[0-9]{1,2})?)\\s*元?[)）]?")
    private val wechatRefundStatusCue = Regex("退款|退货|已退回|退回零钱|退回银行卡|退回卡|退回付款方")

    private data class WechatExpenseCandidate(
        val uid: String?,
        val txId: String?,
        val merchantOrderId: String?,
        val counterparty: String,
        val product: String,
        val amountCents: Long,
        val occurredAtMs: Long,
        val statusRefundedHintCents: Long?,
        val isSkippedFullRefund: Boolean,
        var remainingRefundableCents: Long,
    )

    private data class WechatParsedEntry(
        val row: ImportedCsvRow,
        val merchantOrderId: String?,
        val counterparty: String,
        val product: String,
    )

    fun parseWechat(
        rows: List<List<String>>,
        headerIndex: Int,
        zoneId: ZoneId,
    ): CsvImportResult {
        val header = rows[headerIndex].map { it.trim() }
        val dataRows = rows.drop(headerIndex + 1)
        val entries = mutableListOf<WechatParsedEntry>()
        val expenseCandidates = mutableListOf<WechatExpenseCandidate>()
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
                require(!status.contains("交易关闭")) { "跳过非有效交易状态：$status" }

                val rawDir = fields.getValue("收/支")
                val txType = fields["交易类型"].orEmpty()
                val rawCounterparty = fields.getValue("交易对方")
                val product = fields["商品"].orEmpty().takeIf { it != "/" }.orEmpty()
                val txId = fields["交易单号"].orEmpty().trim().takeIf { it.isNotBlank() && it != "/" }?.take(160)
                val merchantOrderId = fields["商户单号"].orEmpty().trim()
                    .takeIf { it.isNotBlank() && it != "/" }?.take(160)
                val isRefundRow = isWechatRefundRow(rawDir, txType, status, product)

                if (!isRefundRow && status.contains("已全额退款")) {
                    val skippedOccurred = runCatching {
                        CsvCodecSupport.parseTimestamp(fields.getValue("交易时间"), zoneId)
                    }.getOrNull()
                    val skippedAmount = runCatching {
                        CsvCodecSupport.parsePositiveOrZeroCents(fields.getValue("金额(元)"), allowZero = false)
                    }.getOrNull()
                    if (skippedOccurred != null && skippedAmount != null) {
                        expenseCandidates += WechatExpenseCandidate(
                            uid = null,
                            txId = txId,
                            merchantOrderId = merchantOrderId,
                            counterparty = rawCounterparty.trim(),
                            product = product,
                            amountCents = skippedAmount,
                            occurredAtMs = skippedOccurred,
                            statusRefundedHintCents = skippedAmount,
                            isSkippedFullRefund = true,
                            remainingRefundableCents = skippedAmount,
                        )
                    }
                    throw IllegalArgumentException("跳过非有效交易状态：$status")
                }

                val occurredAt = CsvCodecSupport.parseTimestamp(fields.getValue("交易时间"), zoneId)
                val amountCents = CsvCodecSupport.parsePositiveOrZeroCents(fields.getValue("金额(元)"), allowZero = false)
                val kind = when {
                    isRefundRow -> TransactionKind.REFUND
                    rawDir == "支出" -> TransactionKind.EXPENSE
                    rawDir == "收入" -> TransactionKind.INCOME
                    rawDir == "/" || rawDir == "不计收支" || rawDir == "中性交易" -> {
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
                val merchant = rawCounterparty.ifBlank { txType }.ifBlank { "微信账单" }.take(80)
                val rawNote = fields["备注"].orEmpty().takeIf { it != "/" }.orEmpty()
                val note = listOf(product, rawNote).filter { it.isNotBlank() }.joinToString("；").take(500)
                val (accountName, toAccountName) = when (kind) {
                    TransactionKind.TRANSFER ->
                        CsvTransferAccountResolver.resolveWechatTransferAccounts(txType, rawCounterparty, product, rawPayMethod)
                            ?: throw IllegalArgumentException("转账缺少明确对手账户，已跳过")
                    TransactionKind.REFUND ->
                        rawPayMethod.takeIf { it.isNotBlank() && it != "/" }.orEmpty() to ""
                    else ->
                        rawPayMethod.takeIf { it.isNotBlank() && it != "/" }.orEmpty().ifBlank { "微信零钱" } to ""
                }
                val category = inferCategory(txType, merchant, product, kind)

                val uid = deterministicUid("wechat-csv", txId, occurredAt, amountCents, kind, merchant, occurrences)
                val imported = ImportedCsvRow(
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
                    externalRefundId = if (kind == TransactionKind.REFUND) txId else null,
                )
                entries += WechatParsedEntry(
                    row = imported,
                    merchantOrderId = merchantOrderId,
                    counterparty = rawCounterparty.trim(),
                    product = product,
                )
                if (kind == TransactionKind.EXPENSE) {
                    expenseCandidates += WechatExpenseCandidate(
                        uid = uid,
                        txId = txId,
                        merchantOrderId = merchantOrderId,
                        counterparty = rawCounterparty.trim(),
                        product = product,
                        amountCents = amountCents,
                        occurredAtMs = occurredAt,
                        statusRefundedHintCents = parseWechatStatusRefundHint(status),
                        isSkippedFullRefund = false,
                        remainingRefundableCents = amountCents,
                    )
                }
            } catch (e: IllegalArgumentException) {
                errors += CsvRowError(rowNum, e.message ?: "微信账单行无效")
            }
        }
        val parsed = linkWechatRefundParents(entries, expenseCandidates)
        return CsvImportResult(
            format = CsvImportFormat.WECHAT_OFFICIAL,
            rows = parsed,
            errors = errors,
            totalDataRows = parsed.size + errors.size,
        )
    }

    private fun isWechatRefundRow(rawDir: String, txType: String, status: String, product: String): Boolean {
        if (rawDir == "支出") return false
        if (txType.contains("退款") || txType.contains("退货")) return true
        if (wechatRefundStatusCue.containsMatchIn(status)) return true
        if ((rawDir == "/" || rawDir == "不计收支" || rawDir == "中性交易") && product.contains("退款")) return true
        return false
    }

    private fun parseWechatStatusRefundHint(status: String): Long? {
        val raw = wechatStatusRefundAmountRegex.find(status)?.groupValues?.get(1) ?: return null
        return runCatching { CsvCodecSupport.parsePositiveOrZeroCents(raw, allowZero = false) }.getOrNull()
    }

    private fun linkWechatRefundParents(
        entries: List<WechatParsedEntry>,
        candidates: List<WechatExpenseCandidate>,
    ): List<ImportedCsvRow> {
        if (candidates.isEmpty() || entries.none { it.row.kind == TransactionKind.REFUND }) {
            return entries.map { it.row }
        }
        val linked = entries.map { it.row }.toMutableList()
        val refundIndices = entries.indices
            .filter { entries[it].row.kind == TransactionKind.REFUND }
            .sortedBy { entries[it].row.occurredAtMs }

        for (idx in refundIndices) {
            val entry = entries[idx]
            val row = entry.row
            val eligible = candidates.filter { cand ->
                cand.occurredAtMs <= row.occurredAtMs + 60_000L &&
                    cand.remainingRefundableCents >= row.amountCents
            }
            if (eligible.isEmpty()) continue

            val winner = pickWechatRefundParent(entry, eligible) ?: continue
            winner.remainingRefundableCents -= row.amountCents
            val parentTxId = winner.txId
            val ownRefundTxId = row.externalRefundId ?: row.transactionId
            linked[idx] = row.copy(
                refundOfUid = if (winner.isSkippedFullRefund) null else winner.uid,
                transactionId = parentTxId ?: row.transactionId,
                externalRefundId = ownRefundTxId?.takeIf { parentTxId == null || it != parentTxId },
            )
        }
        return linked
    }

    private fun pickWechatRefundParent(
        refund: WechatParsedEntry,
        eligible: List<WechatExpenseCandidate>,
    ): WechatExpenseCandidate? {
        val refundTxId = refund.row.transactionId
        val refundMoid = refund.merchantOrderId
        val refundAt = refund.row.occurredAtMs
        val refundAmt = refund.row.amountCents
        val orderByClosest = compareBy<WechatExpenseCandidate> {
            kotlin.math.abs(refundAt - it.occurredAtMs)
        }.thenByDescending { it.occurredAtMs }

        if (!refundTxId.isNullOrBlank()) {
            val prefix = refundTxId.substringBefore('_')
            eligible.filter { cand ->
                !cand.txId.isNullOrBlank() && (cand.txId == refundTxId || cand.txId == prefix)
            }.minWithOrNull(orderByClosest)?.let { return it }
            eligible.filter { cand ->
                !cand.merchantOrderId.isNullOrBlank() &&
                    (cand.merchantOrderId == refundTxId || cand.merchantOrderId == prefix)
            }.minWithOrNull(orderByClosest)?.let { return it }
        }
        if (!refundMoid.isNullOrBlank()) {
            val moidPrefix = refundMoid.substringBefore('_')
            eligible.filter { cand ->
                val cm = cand.merchantOrderId
                !cm.isNullOrBlank() && (
                    cm == refundMoid ||
                        cm == moidPrefix ||
                        (cm.length >= 6 && refundMoid.startsWith(cm))
                    )
            }.minWithOrNull(orderByClosest)?.let { return it }
        }

        val counterparty = refund.counterparty
        if (counterparty.isBlank() || counterparty == "/") return null
        val withinWindow = eligible.filter { cand ->
            cand.counterparty == counterparty &&
                (refundAt - cand.occurredAtMs) <= WECHAT_FALLBACK_REFUND_WINDOW_MS
        }
        if (withinWindow.isEmpty()) return null

        val scoreComparator = compareByDescending<WechatExpenseCandidate> {
            if (it.statusRefundedHintCents == refundAmt) 2 else if (it.amountCents == refundAmt) 1 else 0
        }.thenByDescending {
            if (it.isSkippedFullRefund && it.amountCents == refundAmt) 1 else 0
        }.thenBy { kotlin.math.abs(refundAt - it.occurredAtMs) }

        if (refund.product.isNotBlank() && !refund.product.contains("退款")) {
            withinWindow.filter { it.product == refund.product }
                .minWithOrNull(scoreComparator)
                ?.let { return it }
        }
        return withinWindow.filter {
            it.statusRefundedHintCents == refundAmt || it.amountCents == refundAmt
        }.minWithOrNull(scoreComparator)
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
                    "收入" -> when {
                        status.contains("退款成功") || product.startsWith("退款") || alipayCategory == "退款" ->
                            TransactionKind.REFUND
                        else -> TransactionKind.INCOME
                    }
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
