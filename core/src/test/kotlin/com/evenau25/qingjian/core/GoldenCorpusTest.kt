/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.CsvImportFormat
import com.evenau25.qingjian.core.bookkeeping.CsvImportParsers
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Test
import java.nio.charset.Charset
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * Standalone desensitized real-pattern Golden Corpus verification suite covering:
 * 1. All 11 OCR payment platforms ([PaymentPageDetector.diagnose] + [LocalOcrBillParser.parse]).
 * 2. Multi-bank, regional SMS, Alipay, and WeChat payment notifications ([BankNotificationParser.parse]).
 * 3. All 4 official CSV import/export formats ([CsvImportParsers] + [CsvExporter], UTF-8 & GB18030).
 */
class GoldenCorpusTest {
    private val json = Json { ignoreUnknownKeys = false }
    private val shanghaiZone = ZoneId.of("Asia/Shanghai")
    private val gb18030 = Charset.forName("GB18030")

    @Serializable
    private data class OcrLineFixture(
        val text: String,
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
    )

    @Serializable
    private data class OcrDetectExpectation(
        val matched: Boolean,
        val reason: String? = null,
        val direction: String? = null,
        val statusKind: String? = null,
    )

    @Serializable
    private data class OcrParseExpectation(
        val parsed: Boolean,
        val amountCents: Long? = null,
        val direction: String? = null,
        val merchant: String? = null,
        val category: String? = null,
        val reliable: Boolean? = null,
        val timeExplicit: Boolean? = null,
        val expectedOccurredLocalDateTime: String? = null,
        val transactionId: String? = null,
        val discountCents: Long? = null,
    )

    @Serializable
    private data class OcrCaseFixture(
        val id: String,
        val description: String,
        val packageName: String,
        val activity: String,
        val windowId: Int = 100,
        val editable: Boolean = false,
        val visitId: String = "v-golden",
        val nowLocalDateTime: String = "2026-06-15T12:02:00",
        val recentReceiptTransition: Boolean = false,
        val recentCashierTransition: Boolean = false,
        val width: Int = 1080,
        val height: Int = 2400,
        val livePaymentLocalDateTime: String? = null,
        val expenseOnly: Boolean = true,
        val automatic: Boolean = true,
        val lines: List<OcrLineFixture>,
        val expectDetect: OcrDetectExpectation,
        val expectParse: OcrParseExpectation? = null,
    )

    @Serializable
    private data class NotificationExpectation(
        val matched: Boolean,
        val reason: String,
        val bankId: String? = null,
        val bankName: String? = null,
        val channelKey: String? = null,
        val cardTail: String? = null,
        val cardKind: String? = null,
        val direction: String? = null,
        val amountCents: Long? = null,
        val merchant: String? = null,
        val category: String? = null,
        val timeExplicit: Boolean? = null,
        val occurredAtIso: String? = null,
        val isRefund: Boolean? = null,
        val reliable: Boolean? = null,
    )

    @Serializable
    private data class NotificationCaseFixture(
        val id: String,
        val description: String,
        val packageName: String,
        val title: String,
        val body: String,
        val postedAtIso: String,
        val expected: NotificationExpectation,
    )

    @Serializable
    private data class CsvExpectedRow(
        val kind: String,
        val amountCents: Long,
        val category: String,
        val accountName: String,
        val toAccountName: String,
        val merchant: String,
        val note: String? = null,
        val transactionId: String? = null,
        val refundOriginalCents: Long? = null,
        val refundedCents: Long? = null,
        val externalRefundId: String? = null,
    )

    @Serializable
    private data class CsvCaseFixture(
        val id: String,
        val description: String,
        val csvResource: String,
        val expectedFormat: String,
        val testGb18030: Boolean = false,
        val testRoundTripExport: Boolean = false,
        val expectedTotalDataRows: Int,
        val expectedErrorCount: Int,
        val expectedRows: List<CsvExpectedRow>,
    )

    private fun readResourceText(resourcePath: String): String {
        val stream = requireNotNull(javaClass.classLoader.getResourceAsStream(resourcePath)) {
            "Missing golden fixture on classpath: $resourcePath"
        }
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun resolveSystemLocalEpochMs(isoLocalDateTime: String): Long =
        LocalDateTime.parse(isoLocalDateTime).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun `golden OCR corpus covers all 11 payment platforms with positive and negative contracts`() {
        val cases = json.decodeFromString<List<OcrCaseFixture>>(readResourceText("golden/ocr_platforms.json"))

        // Meta-completeness: every supported payment app has >= 1 positive AND >= 1 negative golden sample.
        val casesByPkg = cases.groupBy { it.packageName }
        casesByPkg.keys shouldContainAll PaymentApps.allPackageNames
        PaymentApps.allPackageNames.forEach { pkg ->
            val pkgCases = casesByPkg.getValue(pkg)
            withClue("Platform $pkg must have at least 1 positive OCR golden sample") {
                pkgCases.any { it.expectDetect.matched }.shouldBeTrue()
            }
            withClue("Platform $pkg must have at least 1 negative OCR golden sample") {
                pkgCases.any { !it.expectDetect.matched }.shouldBeTrue()
            }
        }
        cases.map { it.id }.distinct() shouldHaveSize cases.size

        for (case in cases) {
            withClue("OCR golden case [${case.id}]: ${case.description}") {
                val nowMs = resolveSystemLocalEpochMs(case.nowLocalDateTime)
                val page = PaymentPage(
                    packageName = case.packageName,
                    windowId = case.windowId,
                    activity = case.activity,
                    texts = case.lines.map { it.text },
                    editable = case.editable,
                )

                val diag = PaymentPageDetector.diagnose(
                    page = page,
                    visitId = case.visitId,
                    nowMs = nowMs,
                    recentReceiptTransition = case.recentReceiptTransition,
                    recentCashierTransition = case.recentCashierTransition,
                )

                if (case.expectDetect.matched) {
                    val match = diag.match.shouldNotBeNull()
                    case.expectDetect.direction?.let { match.direction shouldBe Direction.valueOf(it) }
                } else {
                    diag.match.shouldBeNull()
                }
                case.expectDetect.reason?.let { diag.reason shouldBe it }
                case.expectDetect.statusKind?.let { diag.signals.shouldNotBeNull().statusKind shouldBe it }

                if (case.id == "wechat_neg_pending_incoming_receipt") {
                    PaymentPageDetector.isPendingWechatReceipt(page).shouldBeTrue()
                }

                val parseExp = case.expectParse
                if (parseExp != null) {
                    val ocrLines = case.lines.map { LocalOcrLine(it.text, it.left, it.top, it.right, it.bottom) }
                    val liveAt = case.livePaymentLocalDateTime?.let(::resolveSystemLocalEpochMs)
                    val parsed = LocalOcrBillParser.parse(
                        lines = ocrLines,
                        width = case.width,
                        height = case.height,
                        capturedAt = nowMs,
                        livePaymentAt = liveAt,
                        expenseOnly = case.expenseOnly,
                        origin = "ocr:${case.packageName}",
                        automatic = case.automatic,
                    )
                    if (!parseExp.parsed) {
                        parsed.shouldBeNull()
                    } else {
                        val bill = parsed.shouldNotBeNull()
                        parseExp.amountCents?.let { bill.amountCents shouldBe it }
                        parseExp.direction?.let { bill.direction shouldBe Direction.valueOf(it) }
                        parseExp.merchant?.let { bill.merchant shouldBe it }
                        parseExp.category?.let { bill.category shouldBe it }
                        parseExp.reliable?.let { bill.reliable shouldBe it }
                        parseExp.timeExplicit?.let { bill.timeExplicit shouldBe it }
                        parseExp.expectedOccurredLocalDateTime?.let {
                            bill.occurredAt shouldBe resolveSystemLocalEpochMs(it)
                        }
                        parseExp.transactionId?.let { bill.transactionId shouldBe it }
                        parseExp.discountCents?.let { bill.discountCents shouldBe it }
                    }
                }
            }
        }
    }

    @Test
    fun `golden notification corpus covers bank apps regional SMS Alipay WeChat and strict noise rejection`() {
        val cases = json.decodeFromString<List<NotificationCaseFixture>>(readResourceText("golden/notifications.json"))

        // Meta-completeness across bank apps, SMS carriers, Alipay, WeChat, and negative guards.
        cases.map { it.id }.distinct() shouldHaveSize cases.size
        cases.any { it.expected.matched && it.expected.bankId == BankNotificationApp.PSBC.id }.shouldBeTrue()
        cases.any { it.expected.matched && it.expected.bankId == BankNotificationApp.CMB.id }.shouldBeTrue()
        cases.any { it.expected.matched && it.expected.bankId == "bank_sms_generic" }.shouldBeTrue()
        cases.any { it.expected.matched && it.packageName == PaymentApps.ALIPAY }.shouldBeTrue()
        cases.any { it.expected.matched && it.packageName == PaymentApps.WECHAT }.shouldBeTrue()
        cases.any { !it.expected.matched && it.expected.reason == "wechat_not_payment_sender" }.shouldBeTrue()
        cases.any { !it.expected.matched && it.expected.reason == "wallet_refund_arrival_ignored" }.shouldBeTrue()
        cases.any { !it.expected.matched && it.expected.reason.startsWith("noise_keyword:") }.shouldBeTrue()

        for (case in cases) {
            withClue("Notification golden case [${case.id}]: ${case.description}") {
                val postedAtMs = OffsetDateTime.parse(case.postedAtIso).toInstant().toEpochMilli()
                val res = BankNotificationParser.parse(
                    packageName = case.packageName,
                    title = case.title,
                    body = case.body,
                    postedAtMs = postedAtMs,
                    zoneId = shanghaiZone,
                )
                val exp = case.expected
                res.reason shouldBe exp.reason
                if (!exp.matched) {
                    res.parsed.shouldBeNull()
                } else {
                    val parsed = res.parsed.shouldNotBeNull()
                    exp.bankId?.let { parsed.bankId shouldBe it }
                    exp.bankName?.let { parsed.bankName shouldBe it }
                    exp.channelKey?.let { parsed.channelKey shouldBe it }
                    exp.cardTail?.let { parsed.cardTail shouldBe it }
                    exp.cardKind?.let { parsed.cardKind shouldBe BankCardKind.valueOf(it) }
                    exp.direction?.let { parsed.direction shouldBe Direction.valueOf(it) }
                    exp.amountCents?.let { parsed.amountCents shouldBe it }
                    exp.merchant?.let { parsed.merchant shouldBe it }
                    exp.timeExplicit?.let { parsed.timeExplicit shouldBe it }
                    exp.occurredAtIso?.let {
                        val expectedMs = OffsetDateTime.parse(it).toInstant().toEpochMilli()
                        Instant.ofEpochMilli(parsed.occurredAtMs) shouldBe Instant.ofEpochMilli(expectedMs)
                    }
                    val bill = parsed.toParsedBill()
                    exp.category?.let { bill.category shouldBe it }
                    exp.isRefund?.let { parsed.isRefund shouldBe it }
                    val expectedReliable = exp.reliable ?: !parsed.isRefund
                    bill.reliable shouldBe expectedReliable
                }
            }
        }
    }

    @Test
    fun `golden CSV corpus verifies all 4 formats UTF-8 and GB18030 decoding error counting and QingJian round-trip`() {
        val cases = json.decodeFromString<List<CsvCaseFixture>>(readResourceText("golden/csv_corpus.json"))

        // Meta-completeness: every supported CsvImportFormat must be present in the golden corpus.
        cases.map { CsvImportFormat.valueOf(it.expectedFormat) }.toSet() shouldBe CsvImportFormat.entries.toSet()
        cases.map { it.id }.distinct() shouldHaveSize cases.size

        for (case in cases) {
            withClue("CSV golden case [${case.id}]: ${case.description}") {
                val csvText = readResourceText(case.csvResource)
                val expectedFormat = CsvImportFormat.valueOf(case.expectedFormat)

                val utf8Result = CsvImportParsers.parseBytes(csvText.toByteArray(Charsets.UTF_8), shanghaiZone)
                assertCsvMatches(utf8Result, expectedFormat, case)

                if (case.testGb18030) {
                    val gbBytes = csvText.toByteArray(gb18030)
                    val gbResult = CsvImportParsers.parseBytes(gbBytes, shanghaiZone)
                    assertCsvMatches(gbResult, expectedFormat, case)
                    gbResult.rows shouldBe utf8Result.rows
                }

                if (case.testRoundTripExport) {
                    val exportRows = utf8Result.rows.map { row ->
                        CsvExportRow(
                            uid = row.uid,
                            occurredAtMs = row.occurredAtMs,
                            kind = row.kind,
                            amountCents = row.amountCents,
                            category = row.category,
                            accountName = row.accountName,
                            toAccountName = row.toAccountName,
                            merchant = row.merchant,
                            note = row.note,
                            source = row.source,
                            origin = row.origin,
                            transactionId = row.transactionId,
                            recordedAtMs = row.recordedAtMs,
                            timeExplicit = row.timeExplicit,
                            refund = row.refund,
                            ledgerName = row.ledgerName,
                            externalRefundId = row.externalRefundId,
                        )
                    }
                    val exportedBytes = CsvExporter.exportToBytes(exportRows, shanghaiZone)
                    val exportedText = exportedBytes.toString(Charsets.UTF_8)
                    exportedText shouldNotContain "\"=SUM("
                    val reimported = CsvImportParsers.parseBytes(exportedBytes, shanghaiZone)
                    reimported.format shouldBe CsvImportFormat.QINGJIAN
                    reimported.errors shouldHaveSize 0
                    reimported.rows shouldBe utf8Result.rows
                }
            }
        }
    }

    private fun assertCsvMatches(
        result: com.evenau25.qingjian.core.bookkeeping.CsvImportResult,
        expectedFormat: CsvImportFormat,
        case: CsvCaseFixture,
    ) {
        result.format shouldBe expectedFormat
        result.totalDataRows shouldBe case.expectedTotalDataRows
        result.errorCount shouldBe case.expectedErrorCount
        result.rows shouldHaveSize case.expectedRows.size

        result.rows.zip(case.expectedRows).forEachIndexed { idx, (actual, expected) ->
            withClue("CSV [${case.id}] row #$idx") {
                actual.kind shouldBe TransactionKind.valueOf(expected.kind)
                actual.amountCents shouldBe expected.amountCents
                actual.category shouldBe expected.category
                actual.accountName shouldBe expected.accountName
                actual.toAccountName shouldBe expected.toAccountName
                actual.merchant shouldBe expected.merchant
                expected.note?.let { actual.note shouldBe it }
                expected.transactionId?.let { actual.transactionId shouldBe it }
                expected.refundOriginalCents?.let { actual.refund.shouldNotBeNull().originalAmountCents shouldBe it }
                expected.refundedCents?.let { actual.refund.shouldNotBeNull().refundedCents shouldBe it }
                expected.externalRefundId?.let { actual.externalRefundId shouldBe it }
            }
        }
    }
}
