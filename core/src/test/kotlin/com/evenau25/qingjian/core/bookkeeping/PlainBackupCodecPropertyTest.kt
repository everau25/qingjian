/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID

class PlainBackupCodecPropertyTest {

    private class CloseTrackingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }

    /**
     * Generative streaming [InputStream] that emits a large QingJian backup JSON payload on the fly
     * in small chunks without ever materializing the entire file in memory.
     */
    private class StreamingLargeBackupInputStream(
        private val txCount: Int,
        prependBom: Boolean = false,
        private val trailingSpacesAfterClose: Long = 0L,
    ) : InputStream() {
        var totalBytesEmitted: Long = 0L
            private set
        var closed: Boolean = false
            private set

        private val headerBytes: ByteArray = buildString {
            if (prependBom) append(CsvCodecSupport.UTF8_BOM)
            append(
                """{"format":"qingjian-ledger","schemaVersion":1,"exportedAtMs":1750000000000,"appVersion":"1.1.0",""" +
                    """"ledgers":[{"id":"l1","name":"日常账本","isDefault":true}],""" +
                    """"accounts":[{"id":"a1","name":"微信零钱","type":"ASSET","balanceCents":500000,"isArchived":false},""" +
                    """{"id":"a2","name":"旧归档卡","type":"ASSET","balanceCents":1000,"isArchived":true,"creditLimitCents":null}],""" +
                    """"categories":[{"id":"c1","name":"餐饮美食","direction":"EXPENSE","isArchived":false}],""" +
                    """"transactions":[""",
            )
        }.toByteArray(Charsets.UTF_8)
        private val footerBytes: ByteArray = "]}".toByteArray(Charsets.UTF_8)

        private var stage = 0 // 0=header, 1=txs, 2=footer, 3=trailingSpaces, 4=eof
        private var txIndex = 0
        private var currentChunk: ByteArray = headerBytes
        private var chunkPos = 0
        private var trailingRemaining = trailingSpacesAfterClose

        private fun refillChunk(): Boolean {
            if (chunkPos < currentChunk.size) return true
            while (true) {
                when (stage) {
                    0 -> {
                        stage = if (txCount > 0) 1 else 2
                    }
                    1 -> {
                        if (txIndex >= txCount) {
                            stage = 2
                            continue
                        }
                        val sb = StringBuilder(4096)
                        val batchEnd = minOf(txCount, txIndex + 16)
                        while (txIndex < batchEnd) {
                            if (txIndex > 0) sb.append(',')
                            val isReview = (txIndex % 10 == 0)
                            val reviewState = if (isReview) "REVIEW" else "POSTED"
                            val effect = if (isReview) 0L else -(100L + (txIndex % 500))
                            sb.append(
                                """{"uid":"tx-stream-$txIndex","ledgerId":"l1","kind":"EXPENSE",""" +
                                    """"amountCents":${100L + (txIndex % 500)},"occurredAtMs":${1750000000000L + txIndex * 1000L},""" +
                                    """"recordedAtMs":${1750000000000L + txIndex * 1000L},"categoryId":"c1","categoryName":"餐饮美食",""" +
                                    """"accountId":"a1","accountEffectCents":$effect,"merchant":"流式测试商户_$txIndex",""" +
                                    """"note":"大备份流式校验备注内容_$txIndex","reviewState":"$reviewState"}""",
                            )
                            txIndex += 1
                        }
                        currentChunk = sb.toString().toByteArray(Charsets.UTF_8)
                        chunkPos = 0
                        return true
                    }
                    2 -> {
                        currentChunk = footerBytes
                        chunkPos = 0
                        stage = 3
                        return true
                    }
                    3 -> {
                        if (trailingRemaining <= 0L) {
                            stage = 4
                            return false
                        }
                        val n = minOf(trailingRemaining, 8192L).toInt()
                        currentChunk = ByteArray(n) { ' '.code.toByte() }
                        chunkPos = 0
                        trailingRemaining -= n.toLong()
                        return true
                    }
                    else -> return false
                }
            }
        }

        override fun read(): Int {
            if (!refillChunk()) return -1
            totalBytesEmitted += 1L
            return currentChunk[chunkPos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!refillChunk()) return -1
            val n = minOf(len, currentChunk.size - chunkPos)
            currentChunk.copyInto(b, destinationOffset = off, startIndex = chunkPos, endIndex = chunkPos + n)
            chunkPos += n
            totalBytesEmitted += n.toLong()
            return n
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `BUG-DOM-09 QingJian plaintext JSON snapshot round-trips losslessly with config-first ordering and BOM safety`() = runBugProperty(
        bugId = "BUG-DOM-09",
        testName = "qingjian_plain_json_round_trip_and_bom",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.wholeSecondEpochMs(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticTxId(),
            Arb.boolean(),
        ) { ts, expAmt, transferAmt, merchant, txId, prependBom ->
            val uidExp = UUID.nameUUIDFromBytes("exp-$ts-$expAmt".toByteArray()).toString()
            val uidTransfer = UUID.nameUUIDFromBytes("tr-$ts-$transferAmt".toByteArray()).toString()

            val accWechat = BackupAccount("acc_wx", "微信零钱", AccountType.ASSET, 100_000L, "wechat", "日常", true)
            val accCard = BackupAccount("acc_card", "信用花销卡", AccountType.LIABILITY, 20_000L, "card", "账单", true)
            val expEffect = BookkeepingMath.computeAccountEffect(TransactionKind.EXPENSE, expAmt, AccountType.ASSET)
            val trEffect = BookkeepingMath.computeAccountEffect(TransactionKind.TRANSFER, transferAmt, AccountType.ASSET, AccountType.LIABILITY)

            val snapshot = QingJianBackupSnapshot(
                exportedAtMs = ts,
                appVersion = "1.0.3",
                ledgers = listOf(BackupLedger("default", "默认账本", isDefault = true)),
                accounts = listOf(accWechat, accCard),
                categories = listOf(
                    BackupCategory("cat_food", "餐饮美食", Direction.EXPENSE, "food", isSystem = true, sortOrder = 1),
                    BackupCategory("cat_salary", "工资收入", Direction.INCOME, "income", isSystem = true, sortOrder = 1),
                ),
                defaultAccountId = "acc_wx",
                channelDefaults = mapOf("wechat" to "acc_wx", "meituan" to "acc_card"),
                budgets = listOf(BackupBudget("b1", "default", "cat_food", 200_000L)),
                recurringRules = listOf(
                    BackupRecurringRule("r1", "default", TransactionKind.EXPENSE, 30_000L, "cat_food", "acc_wx", null, "房租", "", RecurrenceFrequency.MONTHLY, 1, 31, "2026-07-31", true),
                ),
                transactions = listOf(
                    BackupTransaction(
                        uid = uidExp,
                        ledgerId = "default",
                        kind = TransactionKind.EXPENSE,
                        amountCents = expAmt,
                        occurredAtMs = ts,
                        recordedAtMs = ts,
                        categoryId = "cat_food",
                        categoryName = "餐饮美食",
                        accountId = "acc_wx",
                        accountEffectCents = expEffect.fromAccountDeltaCents,
                        merchant = merchant,
                        note = "明文JSON备份校验",
                        source = Source.OCR,
                        origin = "payment_auto:com.tencent.mm",
                        transactionId = txId,
                        timeExplicit = true,
                    ),
                    BackupTransaction(
                        uid = uidTransfer,
                        ledgerId = "default",
                        kind = TransactionKind.TRANSFER,
                        amountCents = transferAmt,
                        occurredAtMs = ts,
                        recordedAtMs = ts,
                        categoryName = "转账",
                        accountId = "acc_wx",
                        toAccountId = "acc_card",
                        accountEffectCents = trEffect.fromAccountDeltaCents,
                        toAccountEffectCents = trEffect.toAccountDeltaCents,
                        merchant = "账户转账",
                    ),
                ),
                transactionIdentities = mapOf(
                    uidExp to listOf(TransactionIdentity("wechat", txId)),
                ),
            )

            val encoded = PlainBackupCodec.encode(snapshot)
            // Config sections serialized strictly before transactions.
            encoded.indexOf("\"ledgers\"") shouldBeLessThan encoded.indexOf("\"transactions\"")
            encoded.indexOf("\"accounts\"") shouldBeLessThan encoded.indexOf("\"transactions\"")
            encoded.indexOf("\"categories\"") shouldBeLessThan encoded.indexOf("\"transactions\"")

            val payload = if (prependBom) CsvCodecSupport.UTF8_BOM + encoded else encoded
            val decoded = PlainBackupCodec.decode(payload).shouldBeInstanceOf<DecodedBackup.QingJian>()
            decoded.snapshot shouldBe snapshot

            // decodeStream leaves caller InputStream open and returns identical snapshot.
            val stream = CloseTrackingInputStream(payload.toByteArray(Charsets.UTF_8))
            val streamDecoded = PlainBackupCodec.decodeStream(stream).shouldBeInstanceOf<DecodedBackup.QingJian>()
            stream.closed.shouldBeFalse()
            streamDecoded.snapshot shouldBe snapshot
        }
    }

    @Test
    fun `BUG-DOM-09 earlier QingJian v1 backups carrying removed fields still decode cleanly`() {
        val compatJson = buildJsonObject {
            put("format", PlainBackupCodec.QINGJIAN_FORMAT)
            put("schemaVersion", 1)
            put("exportedAtMs", 1_750_000_000_000L)
            put("appVersion", "1.0.2")
            put("templates", JsonArray(emptyList()))
            put("platformSwitches", buildJsonObject { put("wechat", true) })
        }
        val decoded = PlainBackupCodec.decode(compatJson.toString()).shouldBeInstanceOf<DecodedBackup.QingJian>()
        decoded.snapshot.appVersion shouldBe "1.0.2"
    }

    @Test
    fun `BUG-001a legacy v1_0 and v1_1_0 JSON without newly added fields decodes with safe backward-compatible defaults`() {
        val legacyJson = """
            {
              "format": "qingjian-ledger",
              "schemaVersion": 1,
              "exportedAtMs": 1750000000000,
              "appVersion": "1.1.0",
              "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
              "accounts": [{"id": "a1", "name": "微信零钱", "type": "ASSET", "balanceCents": 50000}],
              "categories": [{"id": "c1", "name": "餐饮美食", "direction": "EXPENSE"}],
              "budgets": [{"id": "b1", "ledgerId": "l1", "categoryId": "c1", "limitCents": 100000}],
              "recurringRules": [{
                "id": "r1", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": 20000,
                "categoryId": "c1", "accountId": "a1", "merchant": "房租",
                "frequency": "MONTHLY", "interval": 1, "anchorDay": 15, "nextDueDateIso": "2026-08-15"
              }],
              "transactions": [{
                "uid": "legacy-tx-1", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": 1200,
                "occurredAtMs": 1750000000000, "recordedAtMs": 1750000000000,
                "categoryId": "c1", "accountId": "a1", "accountEffectCents": -1200
              }]
            }
        """.trimIndent()
        val decoded = PlainBackupCodec.decode(legacyJson).shouldBeInstanceOf<DecodedBackup.QingJian>().snapshot
        decoded.accounts.single().isArchived shouldBe false
        decoded.accounts.single().creditLimitCents shouldBe null
        decoded.accounts.single().billDay shouldBe null
        decoded.accounts.single().repayDay shouldBe null
        decoded.categories.single().isArchived shouldBe false
        decoded.categories.single().parentId shouldBe null
        decoded.budgets.single().yearMonth shouldBe 0
        decoded.budgets.single().alertThresholdPct shouldBe 80
        decoded.recurringRules.single().autoPost shouldBe true
        decoded.recurringRules.single().timeOfDayMinutes shouldBe 540
        decoded.recurringRules.single().endEpochDay shouldBe null
        decoded.transactions.single().reviewState shouldBe "POSTED"
        decoded.transactions.single().externalRefundId shouldBe null
        decoded.transactions.single().recurringRuleUid shouldBe null
    }

    @Test
    fun `BUG-DOM-09 invalid format version dangling references or malformed JSON are always rejected`() = runBugProperty(
        bugId = "BUG-DOM-09",
        testName = "invalid_backup_snapshots_rejected",
    ) { config ->
        val badVersions = Arb.of(0, -1, 2, 99, 999)
        checkAll(config, badVersions) { ver ->
            val badSnapshot = QingJianBackupSnapshot(schemaVersion = ver, exportedAtMs = 1_700_000_000_000L)
            shouldThrow<IllegalArgumentException> { PlainBackupCodec.encode(badSnapshot) }
        }

        // Dangling defaultAccountId rejected.
        shouldThrow<IllegalArgumentException> {
            PlainBackupCodec.validateSnapshot(
                QingJianBackupSnapshot(
                    exportedAtMs = 1_700_000_000_000L,
                    accounts = listOf(BackupAccount("a1", "现金", AccountType.ASSET, 0L)),
                    defaultAccountId = "missing_acc",
                ),
            )
        }

        // Unsupported format & tampered/truncated JSON rejected cleanly.
        val malformedJson = Arb.of(
            "",
            "   ",
            "[]",
            "{}",
            "{\"format\":\"unknown-format\",\"schemaVersion\":1}",
            "{\"format\":\"simple-ledger\",\"version\":8,\"records\":[]}",
            "{\"format\":\"qingjian-ledger\",\"schemaVersion\":1", // truncated
        )
        checkAll(config, malformedJson) { raw ->
            shouldThrow<IllegalArgumentException> { PlainBackupCodec.decode(raw) }
        }

        checkAll(config, Arb.string(0..40)) { fuzz ->
            if (!fuzz.trimStart().startsWith("{")) {
                shouldThrow<IllegalArgumentException> { PlainBackupCodec.decode(fuzz) }
            }
        }
    }

    @Test
    fun `BUG-001b validateSnapshot rejects duplicate normalized account names, self-transfer, invalid refund parent, bad dates, and huge intervals`() = runBugProperty(
        bugId = "BUG-001b",
        testName = "pre_transaction_snapshot_validation_rejects_malformed_constraints",
        iterations = 40,
    ) { config ->
        val badDates = Arb.of("", "2026-02-30", "2026/07/01", "not-a-date", "1800-01-01", "2200-01-01")
        val badIntervals = Arb.of(0, -1, PlainBackupCodec.MAX_RECURRING_INTERVAL + 1, 9_999, Int.MAX_VALUE)
        checkAll(config, badDates, badIntervals) { badDate, badInterval ->
            val baseLedgers = listOf(BackupLedger("l1", "日常", isDefault = true))
            val baseAccounts = listOf(
                BackupAccount("a1", "Wallet A", AccountType.ASSET, 0L),
                BackupAccount("a2", "Wallet B", AccountType.ASSET, 0L),
            )

            // 1. Duplicate normalized account name (case & whitespace insensitive)
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    QingJianBackupSnapshot(
                        exportedAtMs = 1_750_000_000_000L,
                        ledgers = baseLedgers,
                        accounts = listOf(
                            BackupAccount("a1", "  MyCard ", AccountType.ASSET, 0L),
                            BackupAccount("a2", "mycard", AccountType.LIABILITY, 0L),
                        ),
                    ),
                )
            }

            // 2. TRANSFER with identical from/to account or missing toAccountId
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    QingJianBackupSnapshot(
                        exportedAtMs = 1_750_000_000_000L,
                        ledgers = baseLedgers,
                        accounts = baseAccounts,
                        transactions = listOf(
                            BackupTransaction("tr1", "l1", TransactionKind.TRANSFER, 100L, 1_750_000_000_000L, 1_750_000_000_000L, accountId = "a1", toAccountId = "a1"),
                        ),
                    ),
                )
            }
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    QingJianBackupSnapshot(
                        exportedAtMs = 1_750_000_000_000L,
                        ledgers = baseLedgers,
                        accounts = baseAccounts,
                        transactions = listOf(
                            BackupTransaction("tr2", "l1", TransactionKind.TRANSFER, 100L, 1_750_000_000_000L, 1_750_000_000_000L, accountId = "a1", toAccountId = null),
                        ),
                    ),
                )
            }

            // 3. REFUND referencing missing / non-EXPENSE / self parent UID
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    QingJianBackupSnapshot(
                        exportedAtMs = 1_750_000_000_000L,
                        ledgers = baseLedgers,
                        accounts = baseAccounts,
                        transactions = listOf(
                            BackupTransaction("inc1", "l1", TransactionKind.INCOME, 500L, 1_750_000_000_000L, 1_750_000_000_000L, accountId = "a1"),
                            BackupTransaction("ref1", "l1", TransactionKind.REFUND, 100L, 1_750_000_000_000L, 1_750_000_000_000L, accountId = "a1", refundOfUid = "inc1"),
                        ),
                    ),
                )
            }
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    QingJianBackupSnapshot(
                        exportedAtMs = 1_750_000_000_000L,
                        ledgers = baseLedgers,
                        accounts = baseAccounts,
                        transactions = listOf(
                            BackupTransaction("ref_self", "l1", TransactionKind.REFUND, 100L, 1_750_000_000_000L, 1_750_000_000_000L, accountId = "a1", refundOfUid = "ref_self"),
                        ),
                    ),
                )
            }

            // 4. Invalid nextDueDateIso
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    QingJianBackupSnapshot(
                        exportedAtMs = 1_750_000_000_000L,
                        ledgers = baseLedgers,
                        accounts = baseAccounts,
                        recurringRules = listOf(
                            BackupRecurringRule("r1", "l1", TransactionKind.EXPENSE, 100L, null, "a1", null, "测试", "", RecurrenceFrequency.MONTHLY, 1, 15, badDate, true),
                        ),
                    ),
                )
            }

            // 5. Interval out of [1..MAX_RECURRING_INTERVAL]
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    QingJianBackupSnapshot(
                        exportedAtMs = 1_750_000_000_000L,
                        ledgers = baseLedgers,
                        accounts = baseAccounts,
                        recurringRules = listOf(
                            BackupRecurringRule("r2", "l1", TransactionKind.EXPENSE, 100L, null, "a1", null, "测试", "", RecurrenceFrequency.DAILY, badInterval, 15, "2026-08-15", true),
                        ),
                    ),
                )
            }
        }
    }

    @Test
    fun `BUG-034a decodeStream handles large 10MB+ JSON payload losslessly with BOM and without closing caller stream`() {
        val txCount = 34_000
        val stream = StreamingLargeBackupInputStream(txCount = txCount, prependBom = true)
        val decoded = PlainBackupCodec.decodeStream(stream).shouldBeInstanceOf<DecodedBackup.QingJian>()

        stream.closed.shouldBeFalse()
        stream.totalBytesEmitted shouldBeGreaterThan (10L * 1024L * 1024L)
        stream.totalBytesEmitted shouldBeLessThanOrEqual PlainBackupCodec.MAX_BYTES.toLong()

        val snap = decoded.snapshot
        snap.transactions.size shouldBe txCount
        snap.accounts.first { it.id == "a2" }.isArchived shouldBe true
        snap.transactions.first().uid shouldBe "tx-stream-0"
        snap.transactions.first().reviewState shouldBe "REVIEW"
        snap.transactions.first().accountEffectCents shouldBe 0L
        snap.transactions[1].reviewState shouldBe "POSTED"
        snap.transactions[1].accountEffectCents shouldBe -101L
        snap.transactions.last().uid shouldBe "tx-stream-${txCount - 1}"
    }

    @Test
    fun `BUG-034a decodeStream rejects truncated JSON, non-object roots, missing format, and trailing garbage without closing stream`() =
        runBugProperty(
            bugId = "BUG-034a",
            testName = "streaming_decode_rejects_truncated_and_malformed_json",
            iterations = 50,
        ) { config ->
            val validPayload = PlainBackupCodec.encode(
                QingJianBackupSnapshot(
                    exportedAtMs = 1_750_000_000_000L,
                    ledgers = listOf(BackupLedger("l1", "日常账本", isDefault = true)),
                    accounts = listOf(BackupAccount("a1", "现金", AccountType.ASSET, 5000L)),
                    transactions = listOf(
                        BackupTransaction("tx1", "l1", TransactionKind.EXPENSE, 1200L, 1_750_000_000_000L, 1_750_000_000_000L, accountId = "a1", accountEffectCents = -1200L),
                    ),
                ),
            ).toByteArray(Charsets.UTF_8)

            // Random truncation cut points (0 until size) must all fail cleanly with IllegalArgumentException.
            // Pin cut=566/567 (EOF directly at boolean value start, hitting kotlinx.serialization ReaderJsonLexer OOB).
            val edgeCuts = listOf(0, 1, 566, 567, validPayload.size - 1).filter { it in 0 until validPayload.size }
            checkAll(config, Arb.int(0 until validPayload.size).withEdgecases(edgeCuts), Arb.boolean()) { cut, addBom ->
                val raw = if (addBom) CsvCodecSupport.UTF8_BOM.toByteArray(Charsets.UTF_8) + validPayload.copyOf(cut) else validPayload.copyOf(cut)
                val stream = CloseTrackingInputStream(raw)
                shouldThrow<IllegalArgumentException> { PlainBackupCodec.decodeStream(stream) }
                stream.closed.shouldBeFalse()
            }

            // Malformed roots, missing format key, unsupported format, truncated boolean, and trailing junk.
            val badCases = listOf(
                "",
                "   \r\n\t ",
                CsvCodecSupport.UTF8_BOM,
                CsvCodecSupport.UTF8_BOM + "   ",
                "[]",
                "\"hello\"",
                "123",
                "null",
                "{}",
                """{"schemaVersion":1,"exportedAtMs":1750000000000}""",
                """{"format":null,"schemaVersion":1,"exportedAtMs":1750000000000}""",
                """{"format":"other-app","schemaVersion":1,"exportedAtMs":1750000000000}""",
                """{"format":"qingjian-ledger","schemaVersion":1}""",
                String(validPayload.copyOf(566.coerceAtMost(validPayload.size)), Charsets.UTF_8),
                String(validPayload, Charsets.UTF_8) + " trailing_garbage",
            )
            for (bad in badCases) {
                val stream = CloseTrackingInputStream(bad.toByteArray(Charsets.UTF_8))
                shouldThrow<IllegalArgumentException> { PlainBackupCodec.decodeStream(stream) }
                stream.closed.shouldBeFalse()
                shouldThrow<IllegalArgumentException> { PlainBackupCodec.decode(bad) }
            }
        }

    @Test
    fun `BUG-034a decodeStream and decode strictly reject payloads over 32MB immediately without reading past cap`() {
        // 1. Huge transactions stream (~45 MB) must abort immediately upon crossing 32 MB.
        val overLimitTxStream = StreamingLargeBackupInputStream(txCount = 120_000, prependBom = true)
        val err1 = shouldThrow<IllegalArgumentException> { PlainBackupCodec.decodeStream(overLimitTxStream) }
        err1.message.orEmpty() shouldContain "32 MB"
        overLimitTxStream.closed.shouldBeFalse()
        overLimitTxStream.totalBytesEmitted shouldBeGreaterThan PlainBackupCodec.MAX_BYTES.toLong()
        overLimitTxStream.totalBytesEmitted shouldBeLessThanOrEqual (PlainBackupCodec.MAX_BYTES.toLong() + 16_384L)

        // 2. Small valid JSON padded with >32 MB trailing whitespace must also fail immediately at 32 MB.
        val paddedStream = StreamingLargeBackupInputStream(
            txCount = 1,
            trailingSpacesAfterClose = PlainBackupCodec.MAX_BYTES.toLong() + 1024L * 1024L,
        )
        val err2 = shouldThrow<IllegalArgumentException> { PlainBackupCodec.decodeStream(paddedStream) }
        err2.message.orEmpty() shouldContain "32 MB"
        paddedStream.closed.shouldBeFalse()
        paddedStream.totalBytesEmitted shouldBeLessThanOrEqual (PlainBackupCodec.MAX_BYTES.toLong() + 16_384L)

        // 3. Zero-allocation UTF-8 length check must match ByteArray UTF-8 size across ASCII, CJK, and emoji surrogates.
        val mixed = "aé青😀" // 1 + 2 + 3 + 4 = 10 UTF-8 bytes
        PlainBackupCodec.utf8ByteLengthWithin(mixed, 10).shouldBeTrue()
        PlainBackupCodec.utf8ByteLengthWithin(mixed, 9).shouldBeFalse()

        // Multibyte string whose Char length (< 12M) is under 32 MiB chars but UTF-8 byte length (> 32 MiB) exceeds MAX_BYTES.
        val cjkOverLimit = "青".repeat(11_200_000) // 11.2M chars = 33,600,000 UTF-8 bytes > 33,554,432 (32 MiB)
        PlainBackupCodec.utf8ByteLengthWithin(cjkOverLimit, PlainBackupCodec.MAX_BYTES).shouldBeFalse()
        val err3 = shouldThrow<IllegalArgumentException> { PlainBackupCodec.decode("{\"a\":\"$cjkOverLimit\"}") }
        err3.message.orEmpty() shouldContain "32 MB"
    }

    @Test
    fun `P1-9 validateSnapshot enforces category budget recurring FK uniqueness canonical identity scopes and refund invariants`() =
        runBugProperty(
            bugId = "P1-9",
            testName = "backup_validator_enforces_fk_uniqueness_identities_and_refund_invariants",
            iterations = 50,
        ) { config ->
            val ts = 1_750_000_000_000L
            val ledgers = listOf(
                BackupLedger("l1", "日常账本", isDefault = true),
                BackupLedger("l2", "旅行账本", isDefault = false),
            )
            val accounts = listOf(
                BackupAccount("a1", "微信零钱", AccountType.ASSET, 100_000L),
                BackupAccount("a2", "招行信用卡", AccountType.LIABILITY, 20_000L),
            )
            val categories = listOf(
                BackupCategory("c_exp", "餐饮美食", Direction.EXPENSE),
                BackupCategory("c_inc", "工资薪酬", Direction.INCOME),
            )
            val base = QingJianBackupSnapshot(
                exportedAtMs = ts,
                ledgers = ledgers,
                accounts = accounts,
                categories = categories,
            )

            checkAll(
                config,
                SyntheticArbs.realisticBillCents().withEdgecases(100L, 5_000L),
                SyntheticArbs.syntheticTxId(),
            ) { cents, txId ->
                // 1. Category uniqueness & parent hierarchy invariants.
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            categories = categories + BackupCategory("c_exp_dup", "餐饮美食", Direction.EXPENSE),
                        ),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            categories = categories + BackupCategory("c_bad_parent", "咖啡", Direction.EXPENSE, parentId = "missing_cat"),
                        ),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            categories = categories + BackupCategory("c_wrong_dir", "咖啡", Direction.EXPENSE, parentId = "c_inc"),
                        ),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            categories = categories + listOf(
                                BackupCategory("c_child", "咖啡", Direction.EXPENSE, parentId = "c_exp"),
                                BackupCategory("c_grand", "拿铁", Direction.EXPENSE, parentId = "c_child"),
                            ),
                        ),
                    )
                }

                // 2. Budget FK, period enum, direction & scope uniqueness.
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            budgets = listOf(
                                BackupBudget("b1", "l1", "c_exp", cents, "MONTHLY", 202612),
                                BackupBudget("b2", "l1", "c_exp", cents + 100L, "MONTHLY", 202612),
                            ),
                        ),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(budgets = listOf(BackupBudget("b1", "missing_ledger", "c_exp", cents))),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(budgets = listOf(BackupBudget("b1", "l1", "c_inc", cents))),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(budgets = listOf(BackupBudget("b1", "l1", "c_exp", cents, period = "QUARTERLY"))),
                    )
                }

                // 3. Recurring rule uniqueness, FK & range constraints.
                val validRule = BackupRecurringRule(
                    id = "r1", ledgerId = "l1", kind = TransactionKind.EXPENSE, amountCents = cents,
                    categoryId = "c_exp", accountId = "a1", toAccountId = null, merchant = "房租",
                    note = "", frequency = RecurrenceFrequency.MONTHLY, interval = 1, anchorDay = 15,
                    nextDueDateIso = "2026-08-15",
                )
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(base.copy(recurringRules = listOf(validRule, validRule)))
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(base.copy(recurringRules = listOf(validRule.copy(accountId = "missing_acc"))))
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(base.copy(recurringRules = listOf(validRule.copy(ledgerId = "missing_ledger"))))
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(base.copy(recurringRules = listOf(validRule.copy(kind = TransactionKind.REFUND))))
                }

                // 4. Transaction recurring uniqueness & FK.
                val expTx = BackupTransaction(
                    uid = "exp1", ledgerId = "l1", kind = TransactionKind.EXPENSE, amountCents = cents,
                    occurredAtMs = ts, recordedAtMs = ts, categoryId = "c_exp", accountId = "a1",
                    recurringRuleUid = "r1", recurringDueDay = 20_600L,
                )
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            recurringRules = listOf(validRule),
                            transactions = listOf(expTx, expTx.copy(uid = "exp2")),
                        ),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(base.copy(transactions = listOf(expTx.copy(recurringRuleUid = "missing_r"))))
                }

                // 5. Canonical transaction identity scope conflict (taobao vs app:com.taobao.taobao).
                val cleanExp = expTx.copy(recurringRuleUid = null, recurringDueDay = null)
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            transactions = listOf(cleanExp),
                            transactionIdentities = mapOf(
                                "exp1" to listOf(
                                    TransactionIdentity("taobao", txId),
                                    TransactionIdentity("app:com.taobao.taobao", "${txId}X"),
                                ),
                            ),
                        ),
                    )
                }

                // 6. Refund invariants: same ledger, cumulative <= parent, REVIEW parent blocks POSTED refund, EXPENSE category only.
                val refundHalf = (cents / 2L).coerceAtLeast(1L)
                val refundOver = cents - refundHalf + 1L
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            transactions = listOf(
                                cleanExp,
                                BackupTransaction(
                                    uid = "ref_cross_ledger", ledgerId = "l2", kind = TransactionKind.REFUND,
                                    amountCents = refundHalf, occurredAtMs = ts + 1000L, recordedAtMs = ts + 1000L,
                                    categoryId = "c_exp", accountId = "a1", refundOfUid = "exp1",
                                ),
                            ),
                        ),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            transactions = listOf(
                                cleanExp,
                                BackupTransaction(
                                    uid = "ref_p1", ledgerId = "l1", kind = TransactionKind.REFUND,
                                    amountCents = refundHalf, occurredAtMs = ts + 1000L, recordedAtMs = ts + 1000L,
                                    categoryId = "c_exp", accountId = "a1", refundOfUid = "exp1",
                                ),
                                BackupTransaction(
                                    uid = "ref_p2", ledgerId = "l1", kind = TransactionKind.REFUND,
                                    amountCents = refundOver, occurredAtMs = ts + 2000L, recordedAtMs = ts + 2000L,
                                    categoryId = "c_exp", accountId = "a1", refundOfUid = "exp1",
                                ),
                            ),
                        ),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            transactions = listOf(
                                cleanExp.copy(reviewState = "REVIEW"),
                                BackupTransaction(
                                    uid = "ref_posted_on_review", ledgerId = "l1", kind = TransactionKind.REFUND,
                                    amountCents = refundHalf, occurredAtMs = ts + 1000L, recordedAtMs = ts + 1000L,
                                    categoryId = "c_exp", accountId = "a1", refundOfUid = "exp1", reviewState = "POSTED",
                                ),
                            ),
                        ),
                    )
                }
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(
                            transactions = listOf(
                                cleanExp,
                                BackupTransaction(
                                    uid = "ref_income_cat", ledgerId = "l1", kind = TransactionKind.REFUND,
                                    amountCents = refundHalf, occurredAtMs = ts + 1000L, recordedAtMs = ts + 1000L,
                                    categoryId = "c_inc", accountId = "a1", refundOfUid = "exp1",
                                ),
                            ),
                        ),
                    )
                }
            }
        }

    @Test
    fun `B07 validateSnapshot rejects nextDue before startEpochDay and out-of-range epoch days while accepting completed historical and month-end rules`() {
        val ts = 1_750_000_000_000L
        val base = QingJianBackupSnapshot(
            exportedAtMs = ts,
            ledgers = listOf(BackupLedger("l1", "日常账本", isDefault = true)),
            accounts = listOf(BackupAccount("a1", "微信零钱", AccountType.ASSET, 100_000L)),
            categories = listOf(BackupCategory("c_exp", "餐饮美食", Direction.EXPENSE)),
        )
        val today = java.time.LocalDate.of(2026, 6, 15)
        val tomorrow = today.plusDays(1)

        fun rule(
            id: String,
            nextDueIso: String,
            startDay: Long?,
            endDay: Long? = null,
            lastExecDay: Long? = null,
            anchorDay: Int = 15,
            freq: RecurrenceFrequency = RecurrenceFrequency.MONTHLY,
            enabled: Boolean = true,
            timeOfDayMinutes: Int = 540,
        ) = BackupRecurringRule(
            id = id,
            ledgerId = "l1",
            kind = TransactionKind.EXPENSE,
            amountCents = 10_000L,
            categoryId = "c_exp",
            accountId = "a1",
            merchant = "房租",
            frequency = freq,
            interval = 1,
            anchorDay = anchorDay,
            nextDueDateIso = nextDueIso,
            enabled = enabled,
            name = "房租",
            timeOfDayMinutes = timeOfDayMinutes,
            startEpochDay = startDay,
            endEpochDay = endDay,
            lastExecutedEpochDay = lastExecDay,
            autoPost = true,
        )

        // 1. Contradictory nextDue < start MUST be rejected (enabled AND disabled, with or without endEpochDay).
        for (enabled in listOf(true, false)) {
            val badSnap = base.copy(
                recurringRules = listOf(
                    rule("r_bad_$enabled", today.toString(), startDay = tomorrow.toEpochDay(), enabled = enabled),
                ),
            )
            shouldThrow<IllegalArgumentException> { PlainBackupCodec.validateSnapshot(badSnap) }
                .message.orEmpty() shouldContain "开始日期"

            val rawJson = """
                {
                  "format": "qingjian-ledger",
                  "schemaVersion": 1,
                  "exportedAtMs": $ts,
                  "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
                  "accounts": [{"id": "a1", "name": "微信零钱", "type": "ASSET", "balanceCents": 100000}],
                  "categories": [{"id": "c_exp", "name": "餐饮美食", "direction": "EXPENSE"}],
                  "recurringRules": [{
                    "id": "r_bad_json_$enabled", "ledgerId": "l1", "kind": "EXPENSE", "amountCents": 10000,
                    "categoryId": "c_exp", "accountId": "a1", "merchant": "房租",
                    "frequency": "DAILY", "interval": 1, "anchorDay": 15,
                    "nextDueDateIso": "$today", "enabled": $enabled, "autoPost": true,
                    "timeOfDayMinutes": 60, "startEpochDay": ${tomorrow.toEpochDay()}
                  }]
                }
            """.trimIndent()
            shouldThrow<IllegalArgumentException> { PlainBackupCodec.decode(rawJson) }
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.decodeStream(ByteArrayInputStream(rawJson.toByteArray(Charsets.UTF_8)))
            }
        }

        // 2. Out-of-range startEpochDay / endEpochDay / lastExecutedEpochDay MUST be rejected without DateTimeException.
        for (badEpochDay in listOf(-1L, Long.MIN_VALUE, 50_000L, Long.MAX_VALUE)) {
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    base.copy(recurringRules = listOf(rule("r_bad_start", today.toString(), startDay = badEpochDay))),
                )
            }
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    base.copy(
                        recurringRules = listOf(
                            rule("r_bad_end", today.toString(), startDay = today.toEpochDay(), endDay = badEpochDay),
                        ),
                    ),
                )
            }
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(
                    base.copy(
                        recurringRules = listOf(
                            rule("r_bad_last", today.toString(), startDay = today.toEpochDay(), lastExecDay = badEpochDay),
                        ),
                    ),
                )
            }
        }

        // 3. Valid scenarios MUST ALL pass cleanly:
        //    (a) start == today, nextDue == today (time not yet reached)
        //    (b) month-end anchor rules (Jan 31 -> Feb 28/29, Feb 28 with anchorDay 31, leap Feb 29 -> Feb 28)
        //    (c) CRITICAL REDLINE: normally completed historical rules (nextDue > endEpochDay >= startEpochDay)
        //    (d) legacy backups omitting startEpochDay (startEpochDay == null)
        val validSnapshot = base.copy(
            recurringRules = listOf(
                rule("r_start_today", today.toString(), startDay = today.toEpochDay(), timeOfDayMinutes = 22 * 60),
                rule(
                    "r_leap_anchor31",
                    "2024-02-29",
                    startDay = java.time.LocalDate.of(2024, 1, 31).toEpochDay(),
                    anchorDay = 31,
                ),
                rule(
                    "r_nonleap_anchor31",
                    "2026-02-28",
                    startDay = java.time.LocalDate.of(2026, 1, 31).toEpochDay(),
                    anchorDay = 31,
                ),
                rule(
                    "r_start_feb28_anchor31",
                    "2026-02-28",
                    startDay = java.time.LocalDate.of(2026, 2, 28).toEpochDay(),
                    anchorDay = 31,
                ),
                rule(
                    "r_completed_enabled",
                    "2026-01-01",
                    startDay = java.time.LocalDate.of(2025, 1, 1).toEpochDay(),
                    endDay = java.time.LocalDate.of(2025, 12, 31).toEpochDay(),
                    lastExecDay = java.time.LocalDate.of(2025, 12, 31).toEpochDay(),
                    enabled = true,
                ),
                rule(
                    "r_completed_disabled",
                    "2026-01-31",
                    startDay = java.time.LocalDate.of(2025, 1, 31).toEpochDay(),
                    endDay = java.time.LocalDate.of(2025, 12, 31).toEpochDay(),
                    anchorDay = 31,
                    enabled = false,
                ),
                rule("r_legacy_null_start", "2026-08-15", startDay = null),
                rule(
                    "r_legacy_null_start_completed",
                    "2026-01-01",
                    startDay = null,
                    endDay = java.time.LocalDate.of(2025, 12, 31).toEpochDay(),
                ),
            ),
        )
        PlainBackupCodec.validateSnapshot(validSnapshot)
        val encoded = PlainBackupCodec.encode(validSnapshot)
        PlainBackupCodec.decode(encoded).snapshot.recurringRules.size shouldBe 8
    }

    @Test
    fun `R09 validateSnapshot decode and decodeStream require valid accountId for all recurring rules including empty accounts`() {
        val ts = 1_750_000_000_000L
        val ledgers = listOf(BackupLedger("l1", "日常账本", isDefault = true))
        val accounts = listOf(
            BackupAccount("a1", "微信零钱", AccountType.ASSET, 100_000L, isArchived = false),
            BackupAccount("a2", "旧归档卡", AccountType.ASSET, 50_000L, isArchived = true),
            BackupAccount("a3", "招行信用卡", AccountType.LIABILITY, 20_000L, isArchived = false),
        )
        val categories = listOf(
            BackupCategory("c_exp", "餐饮美食", Direction.EXPENSE),
            BackupCategory("c_inc", "工资薪酬", Direction.INCOME),
        )
        val base = QingJianBackupSnapshot(
            exportedAtMs = ts,
            ledgers = ledgers,
            accounts = accounts,
            categories = categories,
        )
        val accountsJson = """[
            {"id":"a1","name":"微信零钱","type":"ASSET","balanceCents":100000,"isArchived":false},
            {"id":"a2","name":"旧归档卡","type":"ASSET","balanceCents":50000,"isArchived":true},
            {"id":"a3","name":"招行信用卡","type":"LIABILITY","balanceCents":20000,"isArchived":false}
        ]"""

        fun buildRawJson(
            accountsArrayJson: String,
            ruleBodyJson: String,
        ): String = """
            {
              "format": "qingjian-ledger",
              "schemaVersion": 1,
              "exportedAtMs": $ts,
              "ledgers": [{"id": "l1", "name": "日常账本", "isDefault": true}],
              "accounts": $accountsArrayJson,
              "categories": [
                {"id": "c_exp", "name": "餐饮美食", "direction": "EXPENSE"},
                {"id": "c_inc", "name": "工资薪酬", "direction": "INCOME"}
              ],
              "recurringRules": [$ruleBodyJson]
            }
        """.trimIndent()

        fun assertJsonRejected(raw: String) {
            shouldThrow<IllegalArgumentException> { PlainBackupCodec.decode(raw) }
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.decodeStream(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)))
            }
        }

        // 1. Non-TRANSFER (EXPENSE & INCOME): missing/null/empty/whitespace/unknown accountId & empty accounts table.
        for (kind in listOf(TransactionKind.EXPENSE, TransactionKind.INCOME)) {
            val catId = if (kind == TransactionKind.EXPENSE) "c_exp" else "c_inc"

            // Omitted accountId key in JSON (exact R09 report repro: schemaVersion=1, 500c, 2027-01-01).
            val omittedAccountJson = buildRawJson(
                accountsJson,
                """{"id":"r_omit_${kind.name}","ledgerId":"l1","kind":"${kind.name}","amountCents":500,"categoryId":"$catId","merchant":"月费","frequency":"MONTHLY","interval":1,"anchorDay":1,"nextDueDateIso":"2027-01-01"}""",
            )
            assertJsonRejected(omittedAccountJson)

            // Explicit null, empty, whitespace, and unknown accountId with non-empty accounts.
            for (badAcc in listOf(null, "", "   ", "unknown-acc")) {
                val rule = BackupRecurringRule(
                    id = "r_bad_${kind.name}_${badAcc ?: "null"}",
                    ledgerId = "l1",
                    kind = kind,
                    amountCents = 500L,
                    categoryId = catId,
                    accountId = badAcc,
                    merchant = "月费",
                    frequency = RecurrenceFrequency.MONTHLY,
                    interval = 1,
                    anchorDay = 1,
                    nextDueDateIso = "2027-01-01",
                )
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(base.copy(recurringRules = listOf(rule)))
                }
                val accFieldJson = if (badAcc == null) "null" else "\"$badAcc\""
                val raw = buildRawJson(
                    accountsJson,
                    """{"id":"${rule.id}","ledgerId":"l1","kind":"${kind.name}","amountCents":500,"categoryId":"$catId","accountId":$accFieldJson,"merchant":"月费","frequency":"MONTHLY","interval":1,"anchorDay":1,"nextDueDateIso":"2027-01-01"}""",
                )
                assertJsonRejected(raw)
            }

            // Empty accounts table MUST reject even a non-blank accountId (as well as null/blank).
            for (accInEmpty in listOf("a1", "", "   ", null)) {
                val rule = BackupRecurringRule(
                    id = "r_empty_acc_${kind.name}_${accInEmpty ?: "null"}",
                    ledgerId = "l1",
                    kind = kind,
                    amountCents = 500L,
                    categoryId = catId,
                    accountId = accInEmpty,
                    merchant = "空账户表规则",
                    frequency = RecurrenceFrequency.MONTHLY,
                    interval = 1,
                    anchorDay = 1,
                    nextDueDateIso = "2027-01-01",
                )
                shouldThrow<IllegalArgumentException> {
                    PlainBackupCodec.validateSnapshot(
                        base.copy(accounts = emptyList(), recurringRules = listOf(rule)),
                    )
                }
                val accFieldJson = if (accInEmpty == null) "null" else "\"$accInEmpty\""
                val raw = buildRawJson(
                    "[]",
                    """{"id":"${rule.id}","ledgerId":"l1","kind":"${kind.name}","amountCents":500,"categoryId":"$catId","accountId":$accFieldJson,"merchant":"空账户表规则","frequency":"MONTHLY","interval":1,"anchorDay":1,"nextDueDateIso":"2027-01-01"}""",
                )
                assertJsonRejected(raw)
            }
        }

        // 2. TRANSFER recurring rules: missing/blank/unknown accountId or toAccountId, and empty accounts table.
        val badTransferCases = listOf(
            Triple(accounts, null, "a3"),
            Triple(accounts, "", "a3"),
            Triple(accounts, "   ", "a3"),
            Triple(accounts, "unknown-from", "a3"),
            Triple(accounts, "a1", null),
            Triple(accounts, "a1", ""),
            Triple(accounts, "a1", "   "),
            Triple(accounts, "a1", "unknown-to"),
            Triple(emptyList(), "a1", "a3"),
        )
        badTransferCases.forEachIndexed { idx, (accs, fromId, toId) ->
            val rule = BackupRecurringRule(
                id = "r_tr_bad_$idx",
                ledgerId = "l1",
                kind = TransactionKind.TRANSFER,
                amountCents = 10_000L,
                categoryId = null,
                accountId = fromId,
                toAccountId = toId,
                merchant = "定投转账",
                frequency = RecurrenceFrequency.MONTHLY,
                interval = 1,
                anchorDay = 5,
                nextDueDateIso = "2027-01-05",
            )
            shouldThrow<IllegalArgumentException> {
                PlainBackupCodec.validateSnapshot(base.copy(accounts = accs, recurringRules = listOf(rule)))
            }
            val accsJson = if (accs.isEmpty()) "[]" else accountsJson
            val fromJson = if (fromId == null) "null" else "\"$fromId\""
            val toJson = if (toId == null) "null" else "\"$toId\""
            val raw = buildRawJson(
                accsJson,
                """{"id":"${rule.id}","ledgerId":"l1","kind":"TRANSFER","amountCents":10000,"accountId":$fromJson,"toAccountId":$toJson,"merchant":"定投转账","frequency":"MONTHLY","interval":1,"anchorDay":5,"nextDueDateIso":"2027-01-05"}""",
            )
            assertJsonRejected(raw)
        }

        // 3. Positive controls: valid EXPENSE, INCOME (including archived account UID), TRANSFER,
        //    and legacy snapshots omitting ledgers/categories while retaining accounts.
        val validSnapshot = base.copy(
            recurringRules = listOf(
                BackupRecurringRule(
                    id = "r_ok_exp",
                    ledgerId = "l1",
                    kind = TransactionKind.EXPENSE,
                    amountCents = 500L,
                    categoryId = "c_exp",
                    accountId = "a1",
                    merchant = "会员扣费",
                    frequency = RecurrenceFrequency.MONTHLY,
                    interval = 1,
                    anchorDay = 1,
                    nextDueDateIso = "2027-01-01",
                ),
                BackupRecurringRule(
                    id = "r_ok_inc_archived",
                    ledgerId = "l1",
                    kind = TransactionKind.INCOME,
                    amountCents = 80_000L,
                    categoryId = "c_inc",
                    accountId = "a2",
                    merchant = "历史工资卡",
                    frequency = RecurrenceFrequency.MONTHLY,
                    interval = 1,
                    anchorDay = 10,
                    nextDueDateIso = "2027-01-10",
                    enabled = false,
                ),
                BackupRecurringRule(
                    id = "r_ok_tr",
                    ledgerId = "l1",
                    kind = TransactionKind.TRANSFER,
                    amountCents = 20_000L,
                    categoryId = null,
                    accountId = "a1",
                    toAccountId = "a3",
                    merchant = "自动还卡",
                    frequency = RecurrenceFrequency.MONTHLY,
                    interval = 1,
                    anchorDay = 20,
                    nextDueDateIso = "2027-01-20",
                ),
            ),
        )
        PlainBackupCodec.validateSnapshot(validSnapshot)
        val encoded = PlainBackupCodec.encode(validSnapshot)
        PlainBackupCodec.decode(encoded).snapshot.recurringRules.size shouldBe 3
        PlainBackupCodec.decodeStream(ByteArrayInputStream(encoded.toByteArray(Charsets.UTF_8)))
            .snapshot.recurringRules.size shouldBe 3

        // Legacy fallback compatibility: omitted ledgers/categories with valid account still accepted.
        val legacyMinimalValid = QingJianBackupSnapshot(
            exportedAtMs = ts,
            accounts = listOf(BackupAccount("a1", "微信零钱", AccountType.ASSET, 10_000L)),
            recurringRules = listOf(
                BackupRecurringRule(
                    id = "r_ok_minimal",
                    ledgerId = "default",
                    kind = TransactionKind.EXPENSE,
                    amountCents = 500L,
                    categoryId = null,
                    accountId = "a1",
                    merchant = "简版规则",
                    frequency = RecurrenceFrequency.MONTHLY,
                    interval = 1,
                    anchorDay = 1,
                    nextDueDateIso = "2027-01-01",
                ),
            ),
        )
        PlainBackupCodec.validateSnapshot(legacyMinimalValid)
    }
}
