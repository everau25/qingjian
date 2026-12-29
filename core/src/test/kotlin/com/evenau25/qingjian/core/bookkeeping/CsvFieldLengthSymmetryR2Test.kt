/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.RefundInfo
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * R11 regression tests verifying exact symmetry between [CsvExporter.assessExport] /
 * [CsvExporter.exportStreamingWithMetrics] and [CsvImportParsers.parseBytes] across every
 * QingJian CSV field length limit, while preserving original overlong text without silent truncation.
 */
class CsvFieldLengthSymmetryR2Test {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val baseTsMs: Long =
        ZonedDateTime.of(2026, 6, 15, 12, 0, 0, 0, shanghai).toInstant().toEpochMilli()

    private fun baseRow(
        uid: String = "r11-uid-1",
        kind: TransactionKind = TransactionKind.EXPENSE,
        amountCents: Long = 1_500L,
        category: String = "餐饮美食",
        accountName: String = "微信零钱",
        toAccountName: String = "",
        merchant: String = "示例商户",
        note: String = "",
        origin: String = "manual",
        transactionId: String? = null,
        refund: RefundInfo? = null,
        ledgerName: String = "默认账本",
        externalRefundId: String? = null,
        refundOfUid: String? = null,
    ): CsvExportRow = CsvExportRow(
        uid = uid,
        occurredAtMs = baseTsMs,
        kind = kind,
        amountCents = amountCents,
        category = category,
        accountName = accountName,
        toAccountName = toAccountName,
        merchant = merchant,
        note = note,
        origin = origin,
        transactionId = transactionId,
        recordedAtMs = baseTsMs,
        refund = refund,
        ledgerName = ledgerName,
        externalRefundId = externalRefundId,
        refundOfUid = refundOfUid,
    )

    private fun readRawExportedCell(bytes: ByteArray, columnName: String): String {
        val text = bytes.toString(Charsets.UTF_8).removePrefix(CsvCodecSupport.UTF8_BOM)
        val rawRows = CsvCodecSupport.parseRfc4180Rows(text)
        val header = rawRows.first()
        val colIdx = header.indexOf(columnName)
        return CsvCodecSupport.unescapeCell(rawRows[1][colIdx])
    }

    @Test
    fun `R11 merchant 160 vs 161 and note 500 vs 501 round-trip safety matches CsvImportParsers and preserves original text`() {
        // 1. Exact upper limits (merchant = 160, note = 500): safe and lossless round-trip.
        val exactMerchant = "测".repeat(160)
        val exactNote = "备".repeat(500)
        val exactRow = baseRow(uid = "r11-exact", merchant = exactMerchant, note = exactNote)
        val assessedExact = CsvExporter.assessExport(listOf(exactRow), shanghai)
        val exactOut = ByteArrayOutputStream()
        val streamedExact = CsvExporter.exportStreamingWithMetrics(listOf(exactRow), exactOut, shanghai)
        assessedExact shouldBe streamedExact
        val parsedExact = CsvImportParsers.parseBytes(exactOut.toByteArray(), shanghai)
        parsedExact.format shouldBe CsvImportFormat.QINGJIAN
        parsedExact.errors.shouldBeEmpty()
        assessedExact.isRoundTripSafe.shouldBeTrue()
        assessedExact.isRoundTripSafe shouldBe parsedExact.errors.isEmpty()
        parsedExact.rows.single().merchant shouldBe exactMerchant
        parsedExact.rows.single().note shouldBe exactNote

        // 2. Merchant = 161 chars: import rejects row, so assessExport/exportStreaming MUST report unsafe
        //    while exported CSV bytes still preserve all 161 chars without silent truncation.
        val overMerchant = "测".repeat(161)
        val overMerchantRow = baseRow(uid = "r11-over-merchant", merchant = overMerchant)
        val assessedOverMerchant = CsvExporter.assessExport(listOf(overMerchantRow), shanghai)
        val overMerchantOut = ByteArrayOutputStream()
        val streamedOverMerchant = CsvExporter.exportStreamingWithMetrics(
            listOf(overMerchantRow),
            overMerchantOut,
            shanghai,
        )
        assessedOverMerchant shouldBe streamedOverMerchant
        val overMerchantBytes = overMerchantOut.toByteArray()
        val parsedOverMerchant = CsvImportParsers.parseBytes(overMerchantBytes, shanghai)
        parsedOverMerchant.rows.shouldBeEmpty()
        parsedOverMerchant.errors shouldHaveSize 1
        parsedOverMerchant.errors.single().message shouldContain "商户"
        assessedOverMerchant.isRoundTripSafe.shouldBeFalse()
        assessedOverMerchant.isRoundTripSafe shouldBe parsedOverMerchant.errors.isEmpty()
        readRawExportedCell(overMerchantBytes, "商户") shouldBe overMerchant

        // 3. Note = 501 chars: import rejects row, assessExport MUST report unsafe and preserve 501 chars.
        val overNote = "备".repeat(501)
        val overNoteRow = baseRow(uid = "r11-over-note", note = overNote)
        val assessedOverNote = CsvExporter.assessExport(listOf(overNoteRow), shanghai)
        val overNoteOut = ByteArrayOutputStream()
        val streamedOverNote = CsvExporter.exportStreamingWithMetrics(listOf(overNoteRow), overNoteOut, shanghai)
        assessedOverNote shouldBe streamedOverNote
        val overNoteBytes = overNoteOut.toByteArray()
        val parsedOverNote = CsvImportParsers.parseBytes(overNoteBytes, shanghai)
        parsedOverNote.rows.shouldBeEmpty()
        parsedOverNote.errors shouldHaveSize 1
        parsedOverNote.errors.single().message shouldContain "备注"
        assessedOverNote.isRoundTripSafe.shouldBeFalse()
        assessedOverNote.isRoundTripSafe shouldBe parsedOverNote.errors.isEmpty()
        readRawExportedCell(overNoteBytes, "备注") shouldBe overNote

        // 4. Formula-prefixed merchant at exact 160 vs 161 chars (leading '\'' added by sanitizer is
        //    unescaped before length validation on import).
        val formulaSafe = "=" + "商".repeat(159)
        val formulaSafeBytes = CsvExporter.exportToBytes(listOf(baseRow(uid = "r11-f-160", merchant = formulaSafe)), shanghai)
        val assessedFormulaSafe = CsvExporter.assessExport(listOf(baseRow(uid = "r11-f-160", merchant = formulaSafe)), shanghai)
        val parsedFormulaSafe = CsvImportParsers.parseBytes(formulaSafeBytes, shanghai)
        assessedFormulaSafe.isRoundTripSafe.shouldBeTrue()
        parsedFormulaSafe.errors.shouldBeEmpty()
        parsedFormulaSafe.rows.single().merchant shouldBe formulaSafe

        val formulaOver = "=" + "商".repeat(160)
        val formulaOverRow = baseRow(uid = "r11-f-161", merchant = formulaOver)
        val assessedFormulaOver = CsvExporter.assessExport(listOf(formulaOverRow), shanghai)
        val formulaOverBytes = CsvExporter.exportToBytes(listOf(formulaOverRow), shanghai)
        val parsedFormulaOver = CsvImportParsers.parseBytes(formulaOverBytes, shanghai)
        assessedFormulaOver.isRoundTripSafe.shouldBeFalse()
        assessedFormulaOver.isRoundTripSafe shouldBe parsedFormulaOver.errors.isEmpty()
        readRawExportedCell(formulaOverBytes, "商户") shouldBe formulaOver
    }

    @Test
    fun `R11 every QingJian CSV field length boundary maintains 100 percent symmetry between assessExport and CsvImportParsers`() {
        data class FieldBoundaryCase(
            val columnName: String,
            val expectedSafe: Boolean,
            val expectedRawValue: String?,
            val row: CsvExportRow,
        )

        val cases = listOf(
            // Ledger name: 80 vs 81
            FieldBoundaryCase("账本", true, "本".repeat(80), baseRow(ledgerName = "本".repeat(80))),
            FieldBoundaryCase("账本", false, "本".repeat(81), baseRow(ledgerName = "本".repeat(81))),
            // Category: 80 vs 81
            FieldBoundaryCase("分类", true, "类".repeat(80), baseRow(category = "类".repeat(80))),
            FieldBoundaryCase("分类", false, "类".repeat(81), baseRow(category = "类".repeat(81))),
            // Account: 80 vs 81
            FieldBoundaryCase("账户", true, "户".repeat(80), baseRow(accountName = "户".repeat(80))),
            FieldBoundaryCase("账户", false, "户".repeat(81), baseRow(accountName = "户".repeat(81))),
            // To-account on TRANSFER: 80 vs 81
            FieldBoundaryCase(
                "转入账户",
                true,
                "转".repeat(80),
                baseRow(kind = TransactionKind.TRANSFER, accountName = "转出卡", toAccountName = "转".repeat(80)),
            ),
            FieldBoundaryCase(
                "转入账户",
                false,
                "转".repeat(81),
                baseRow(kind = TransactionKind.TRANSFER, accountName = "转出卡", toAccountName = "转".repeat(81)),
            ),
            // Non-transfer ignores toAccountName (exported cell is empty) -> safe
            FieldBoundaryCase(
                "转入账户",
                true,
                "",
                baseRow(kind = TransactionKind.EXPENSE, toAccountName = "转".repeat(81)),
            ),
            // Origin: 200 vs 201
            FieldBoundaryCase("来源应用", true, "p".repeat(200), baseRow(origin = "p".repeat(200))),
            FieldBoundaryCase("来源应用", false, "p".repeat(201), baseRow(origin = "p".repeat(201))),
            // UID: 160 vs 161
            FieldBoundaryCase("账单UID", true, "u".repeat(160), baseRow(uid = "u".repeat(160))),
            FieldBoundaryCase("账单UID", false, "u".repeat(161), baseRow(uid = "u".repeat(161))),
            // Transaction ID: 160 vs 161
            FieldBoundaryCase("交易订单号", true, "t".repeat(160), baseRow(transactionId = "t".repeat(160))),
            FieldBoundaryCase("交易订单号", false, "t".repeat(161), baseRow(transactionId = "t".repeat(161))),
            // External refund ID on REFUND: 160 vs 161
            FieldBoundaryCase(
                "退款单号",
                true,
                "r".repeat(160),
                baseRow(kind = TransactionKind.REFUND, externalRefundId = "r".repeat(160)),
            ),
            FieldBoundaryCase(
                "退款单号",
                false,
                "r".repeat(161),
                baseRow(kind = TransactionKind.REFUND, externalRefundId = "r".repeat(161)),
            ),
            // RefundInfo.refundId on EXPENSE: 160 vs 161
            FieldBoundaryCase(
                "退款单号",
                true,
                "s".repeat(160),
                baseRow(
                    kind = TransactionKind.EXPENSE,
                    amountCents = 4_000L,
                    refund = RefundInfo(
                        provider = "wechat",
                        originalAmountCents = 5_000L,
                        refundedCents = 1_000L,
                        mode = "single",
                        refundId = "s".repeat(160),
                    ),
                ),
            ),
            FieldBoundaryCase(
                "退款单号",
                false,
                "s".repeat(161),
                baseRow(
                    kind = TransactionKind.EXPENSE,
                    amountCents = 4_000L,
                    refund = RefundInfo(
                        provider = "wechat",
                        originalAmountCents = 5_000L,
                        refundedCents = 1_000L,
                        mode = "single",
                        refundId = "s".repeat(161),
                    ),
                ),
            ),
            // refundOfUid on REFUND: 160 vs 161
            FieldBoundaryCase(
                "关联原单UID",
                true,
                "o".repeat(160),
                baseRow(uid = "r11-ref-ok", kind = TransactionKind.REFUND, refundOfUid = "o".repeat(160)),
            ),
            FieldBoundaryCase(
                "关联原单UID",
                false,
                "o".repeat(161),
                baseRow(uid = "r11-ref-over", kind = TransactionKind.REFUND, refundOfUid = "o".repeat(161)),
            ),
        )

        for (case in cases) {
            val rows = listOf(case.row)
            val assessed = CsvExporter.assessExport(rows, shanghai)
            val out = ByteArrayOutputStream()
            val streamed = CsvExporter.exportStreamingWithMetrics(rows, out, shanghai)
            assessed shouldBe streamed

            val bytes = out.toByteArray()
            val parsed = CsvImportParsers.parseBytes(bytes, shanghai)
            parsed.errors.isEmpty() shouldBe case.expectedSafe
            assessed.isRoundTripSafe shouldBe case.expectedSafe
            assessed.isRoundTripSafe shouldBe parsed.errors.isEmpty()

            if (case.expectedRawValue != null) {
                readRawExportedCell(bytes, case.columnName) shouldBe case.expectedRawValue
            }
        }
    }

    @Test
    fun `R11 CsvExportAssessment tracks distinct overlongFieldRowCount and canonical overlongFieldLabels symmetrically`() {
        val safeAssessment = CsvExporter.assessExport(listOf(baseRow(uid = "r11-safe")), shanghai)
        safeAssessment.hasOverlongFields.shouldBeFalse()
        safeAssessment.overlongFieldRowCount shouldBe 0
        safeAssessment.overlongFieldLabels.shouldBeEmpty()

        // Single row violating BOTH merchant and note counts as 1 overlong row with both labels.
        val dualViolationRow = baseRow(
            uid = "r11-dual",
            merchant = "商".repeat(CsvCodecSupport.MAX_MERCHANT_LENGTH + 1),
            note = "注".repeat(CsvCodecSupport.MAX_NOTE_LENGTH + 1),
        )
        val dualAssessed = CsvExporter.assessExport(listOf(dualViolationRow), shanghai)
        val dualOut = ByteArrayOutputStream()
        val dualStreamed = CsvExporter.exportStreamingWithMetrics(listOf(dualViolationRow), dualOut, shanghai)
        dualAssessed shouldBe dualStreamed
        dualAssessed.hasOverlongFields.shouldBeTrue()
        dualAssessed.isRoundTripSafe.shouldBeFalse()
        dualAssessed.overlongFieldRowCount shouldBe 1
        dualAssessed.overlongFieldLabels shouldBe listOf("商户", "备注")

        // Multi-row mixed batch preserves distinct affected row count and deterministic label order.
        val mixedRows = listOf(
            baseRow(uid = "r11-ok"),
            baseRow(uid = "r11-note", note = "注".repeat(CsvCodecSupport.MAX_NOTE_LENGTH + 2)),
            baseRow(
                uid = "r11-merchant-cat",
                merchant = "商".repeat(CsvCodecSupport.MAX_MERCHANT_LENGTH + 5),
                category = "类".repeat(CsvCodecSupport.MAX_CATEGORY_NAME_LENGTH + 1),
            ),
            baseRow(uid = "u".repeat(CsvCodecSupport.MAX_UID_LENGTH + 1)),
        )
        val mixedAssessed = CsvExporter.assessExport(mixedRows, shanghai)
        val mixedOut = ByteArrayOutputStream()
        val mixedStreamed = CsvExporter.exportStreamingWithMetrics(mixedRows, mixedOut, shanghai)
        mixedAssessed shouldBe mixedStreamed
        mixedAssessed.rowCount shouldBe 4
        mixedAssessed.hasOverlongFields.shouldBeTrue()
        mixedAssessed.overlongFieldRowCount shouldBe 3
        mixedAssessed.overlongFieldLabels shouldBe listOf("商户", "备注", "分类", "账单UID")

        val parsedMixed = CsvImportParsers.parseBytes(mixedOut.toByteArray(), shanghai)
        parsedMixed.rows shouldHaveSize 1
        parsedMixed.rows.single().uid shouldBe "r11-ok"
        parsedMixed.errors shouldHaveSize 3

        // Surrogate-safe truncation helper preserves valid UTF-16 pairs and trims trailing whitespace when requested.
        val emojiText = "a".repeat(159) + "\uD83D\uDE00" + "tail"
        CsvCodecSupport.truncateAtCharLimit(emojiText, CsvCodecSupport.MAX_MERCHANT_LENGTH) shouldBe "a".repeat(159)
        CsvCodecSupport.truncateAtCharLimit("a".repeat(159) + "   tail", CsvCodecSupport.MAX_MERCHANT_LENGTH, trimEnd = true) shouldBe
            "a".repeat(159)
    }
}
