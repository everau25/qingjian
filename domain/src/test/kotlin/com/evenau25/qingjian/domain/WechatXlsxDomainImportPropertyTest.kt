/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.property.checkAll
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WechatXlsxDomainImportPropertyTest {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    @Test
    fun `WeChat XLSX end-to-end previewStream commit dedup and atomic undo preserve exact balances and link refunds`() =
        runBugProperty(
            bugId = "WECHAT-XLSX-DOM",
            testName = "wechat_xlsx_end_to_end_import_balance_and_refund_conservation",
            iterations = 30,
        ) { config ->
            checkAll(
                config,
                SyntheticArbs.wholeSecondEpochMs(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.syntheticMerchant(),
                SyntheticArbs.syntheticNumericTxId(),
            ) { ts, rawAmt, merchant, txId ->
                val expenseCents = rawAmt.coerceAtLeast(300L)
                val incomeCents = 150_000L
                val pddFullRefundCents = 1_190L
                val redPacketCents = 10_000L

                val clock = TestClockPort(ts, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val wxAcc = db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 500_000L)
                val wxCashAcc = db.seedAccount("u_wx_cash", "零钱", AccountType.ASSET, 300_000L)
                val initialWxBalance = wxAcc.balanceCents
                val initialCashBalance = wxCashAcc.balanceCents

                // Pre-existing locally captured WeChat red-packet expense (original txId != refund txId;
                // refund's 交易单号 equals original's 商户单号)
                val origRpTxId = "1000039901ORIG${txId.take(10)}"
                val origRpMoid = "1000039901MOID${txId.take(10)}"
                val preExistingRp = fixture.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("pre-rp-$ts-$txId".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = redPacketCents,
                        categoryId = basics.foodCategoryId,
                        accountId = wxCashAcc.id,
                        merchant = "微信红包",
                        occurredAtMs = ts,
                        externalTxId = origRpTxId,
                        identities = listOf(TransactionIdentity("wechat", origRpTxId)),
                    ),
                )
                val cashBeforeImport = db.accountRepo.getById(wxCashAcc.id)!!.balanceCents
                cashBeforeImport shouldBe (initialCashBalance - redPacketCents)

                val t0 = Instant.ofEpochMilli(ts).atZone(shanghai).toLocalDateTime()
                val xlsxBytes = buildMinimalWechatXlsx(
                    t0 = t0,
                    expenseCents = expenseCents,
                    incomeCents = incomeCents,
                    pddRefundCents = pddFullRefundCents,
                    redPacketCents = redPacketCents,
                    merchant = merchant,
                    txId = txId,
                    origRpTxId = origRpTxId,
                    origRpMoid = origRpMoid,
                )

                val preview = fixture.importer.previewStream(
                    ByteArrayInputStream(xlsxBytes),
                    "微信支付账单流水文件(20261127-20261227).xlsx",
                )
                preview.format shouldBe ImportBatchFormat.WECHAT_CSV
                // 2 skipped "已全额退款" original rows -> 2 preview errors; 4 valid rows (expense, income, pdd refund, rp refund)
                preview.errorCount shouldBe 2
                preview.newRowCount shouldBe 4

                val committed = fixture.importer.commit(preview, basics.ledgerId, skipDuplicates = true)
                // Expense + income + linked red-packet refund imported (3); orphan pdd full-refund skipped cleanly (1, never inflated as INCOME)
                committed.batch.importedCount shouldBe 3
                committed.batch.skippedCount shouldBe 1
                committed.linkedRefundCount shouldBe 1

                val linkedRefunds = db.txRepo.getLinkedRefunds(preExistingRp.id)
                linkedRefunds.size shouldBe 1
                linkedRefunds.single().amountCents shouldBe redPacketCents

                // Net balance changes: "微信零钱" receives +incomeCents, "零钱" reflects -expenseCents + redPacketCents
                // (paired PDD full refund adds 0 to both accounts and never inflates INCOME!)
                val expectedWxBalance = initialWxBalance + incomeCents
                val expectedCashBalance = cashBeforeImport - expenseCents + redPacketCents
                db.accountRepo.getById(wxAcc.id)!!.balanceCents shouldBe expectedWxBalance
                db.accountRepo.getById(wxCashAcc.id)!!.balanceCents shouldBe expectedCashBalance

                // Re-importing the exact same XLSX skips all previously imported rows (idempotent)
                val secondPreview = fixture.importer.previewStream(
                    ByteArrayInputStream(xlsxBytes),
                    "微信支付账单流水文件(20261127-20261227).xlsx",
                )
                val secondCommit = fixture.importer.commit(secondPreview, basics.ledgerId, skipDuplicates = true)
                secondCommit.batch.importedCount shouldBe 0
                db.accountRepo.getById(wxAcc.id)!!.balanceCents shouldBe expectedWxBalance
                db.accountRepo.getById(wxCashAcc.id)!!.balanceCents shouldBe expectedCashBalance

                // Atomic undo restores pre-import balances and removes the imported refund cleanly
                val undone = fixture.importer.undoBatch(committed.batch.id)
                undone.found.shouldBeTrue()
                undone.deletedTransactionCount shouldBe 3
                db.txRepo.getLinkedRefunds(preExistingRp.id).isEmpty().shouldBeTrue()
                db.accountRepo.getById(wxAcc.id)!!.balanceCents shouldBe initialWxBalance
                db.accountRepo.getById(wxCashAcc.id)!!.balanceCents shouldBe cashBeforeImport
            }
        }

    private fun buildMinimalWechatXlsx(
        t0: LocalDateTime,
        expenseCents: Long,
        incomeCents: Long,
        pddRefundCents: Long,
        redPacketCents: Long,
        merchant: String,
        txId: String,
        origRpTxId: String,
        origRpMoid: String,
    ): ByteArray {
        val header = listOf("交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号", "商户单号", "备注")
        fun serial(dt: LocalDateTime): String {
            val days = ChronoUnit.DAYS.between(LocalDate.of(1899, 12, 30), dt.toLocalDate())
            val sec = dt.toLocalTime().toSecondOfDay()
            return BigDecimal(days).add(BigDecimal(sec).divide(BigDecimal(86_400), 12, RoundingMode.HALF_UP))
                .stripTrailingZeros().toPlainString()
        }
        val rows = listOf(
            listOf("微信支付账单明细"),
            listOf("----------------------微信支付账单明细列表--------------------"),
            header,
            listOf(serial(t0.plusMinutes(1)), "商户消费", merchant, "商品A", "支出", Money.format(expenseCents), "零钱", "支付成功", "${txId}E1", "M_${txId}E1", "/"),
            listOf(serial(t0.plusMinutes(2)), "转账", "示例亲友", "微信转账", "收入", "¥${Money.format(incomeCents)}", "/", "已存入零钱", "${txId}I1", "/", "/"),
            listOf(serial(t0.plusMinutes(4)), "拼多多平台商户-退款", "拼多多平台商户", "拼多多平台商户", "收入", Money.format(pddRefundCents), "零钱", "已全额退款", "${txId}PR1", "", "/"),
            listOf(serial(t0.plusMinutes(3)), "商户消费", "拼多多平台商户", "商户单号XP1", "支出", Money.format(pddRefundCents), "零钱", "已全额退款", "${txId}PE1", "XP1", "/"),
            listOf(t0.plusMinutes(10).format(CsvCodecSupport.exportTimestampFormatter), "微信红包-退款", "/", "/", "收入", "¥${Money.format(redPacketCents)}", "零钱", "已全额退款", origRpMoid, "", "/"),
            listOf(t0.format(CsvCodecSupport.exportTimestampFormatter), "微信红包（单发）", "发给好友", "/", "支出", "¥${Money.format(redPacketCents)}", "零钱", "已全额退款", origRpTxId, origRpMoid, "/"),
        )
        val sheetXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
            rows.forEachIndexed { rIdx, r ->
                val rowNum = rIdx + 1
                append("""<row r="$rowNum">""")
                r.forEachIndexed { cIdx, v ->
                    if (v.isNotEmpty()) {
                        val ref = "${('A'.code + cIdx).toChar()}$rowNum"
                        val isSerialDate = rIdx in 3..6 && cIdx == 0
                        val isNumericMoney = rIdx in 3..6 && cIdx == 5 && !v.startsWith("¥")
                        when {
                            isSerialDate -> append("""<c r="$ref" s="1"><v>$v</v></c>""")
                            isNumericMoney -> append("""<c r="$ref" s="2"><v>$v</v></c>""")
                            else -> append("""<c r="$ref" t="inlineStr"><is><t>${v.replace("&", "&amp;").replace("<", "&lt;")}</t></is></c>""")
                        }
                    }
                }
                append("</row>")
            }
            append("</sheetData></worksheet>")
        }
        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="2">
                <numFmt numFmtId="164" formatCode="YYYY-MM-DD HH:MM:SS"/>
                <numFmt numFmtId="165" formatCode="&quot;¥&quot;#,##0.00"/>
              </numFmts>
              <cellXfs count="3"><xf numFmtId="0"/><xf numFmtId="164"/><xf numFmtId="165"/></cellXfs>
            </styleSheet>
        """.trimIndent()
        val workbookXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets>
            </workbook>
        """.trimIndent()
        val relsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Target="worksheets/sheet1.xml"/>
            </Relationships>
        """.trimIndent()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, text) in listOf(
                "xl/workbook.xml" to workbookXml,
                "xl/_rels/workbook.xml.rels" to relsXml,
                "xl/styles.xml" to stylesXml,
                "xl/worksheets/sheet1.xml" to sheetXml,
            )) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(text.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
