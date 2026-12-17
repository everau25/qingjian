/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.ints
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.io.ByteArrayInputStream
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
            SyntheticArbs.validTagList(),
            Arb.boolean(),
        ) { ts, expAmt, transferAmt, merchant, txId, tags, prependBom ->
            val uidExp = UUID.nameUUIDFromBytes("exp-$ts-$expAmt".toByteArray()).toString()
            val uidTransfer = UUID.nameUUIDFromBytes("tr-$ts-$transferAmt".toByteArray()).toString()

            val accWechat = BackupAccount("acc_wx", "微信零钱", AccountType.ASSET, 100_000L, "wechat", "日常", true)
            val accCard = BackupAccount("acc_card", "信用花销卡", AccountType.LIABILITY, 20_000L, "card", "账单", true)
            val expEffect = BookkeepingMath.computeAccountEffect(TransactionKind.EXPENSE, expAmt, AccountType.ASSET)
            val trEffect = BookkeepingMath.computeAccountEffect(TransactionKind.TRANSFER, transferAmt, AccountType.ASSET, AccountType.LIABILITY)

            val snapshot = QingJianBackupSnapshot(
                exportedAtMs = ts,
                appVersion = "1.0.0",
                ledgers = listOf(BackupLedger("default", "默认账本", isDefault = true)),
                accounts = listOf(accWechat, accCard),
                categories = listOf(
                    BackupCategory("cat_food", "餐饮美食", Direction.EXPENSE, "food", isSystem = true, sortOrder = 1),
                    BackupCategory("cat_salary", "工资收入", Direction.INCOME, "income", isSystem = true, sortOrder = 1),
                ),
                defaultAccountId = "acc_wx",
                channelDefaults = mapOf("wechat" to "acc_wx", "meituan" to "acc_card"),
                budgets = listOf(BackupBudget("b1", "default", "cat_food", 200_000L)),
                templates = listOf(
                    BackupTemplate("tpl1", "早茶", "default", TransactionKind.EXPENSE, 1500L, "cat_food", "acc_wx", null, merchant, "常规"),
                ),
                recurringRules = listOf(
                    BackupRecurringRule("r1", "default", TransactionKind.EXPENSE, 30_000L, "cat_food", "acc_wx", null, "房租", "", RecurrenceFrequency.MONTHLY, 1, 31, "2026-07-31", true),
                ),
                platformSwitches = mapOf("wechat" to true, "meituan" to true),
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
                        tags = tags,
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
            "{\"format\":\"simple-ledger\",\"version\":9,\"records\":[]}",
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
    fun `BUG-DOM-09 legacy simple-ledger v1 through v8 backups decode and convert to valid QingJian snapshots`() = runBugProperty(
        bugId = "BUG-DOM-09",
        testName = "legacy_simple_ledger_v1_to_v8_decoding",
    ) { config ->
        checkAll(
            config,
            Exhaustive.ints(1..8),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticMerchant(),
            Arb.long(1_700_000_000_000L..1_800_000_000_000L),
        ) { version, amount, merchant, ts ->
            val recUid = UUID.nameUUIDFromBytes("legacy-v$version-$amount".toByteArray()).toString()
            val acc1Uid = UUID.nameUUIDFromBytes("acc1-v$version".toByteArray()).toString()
            val acc2Uid = UUID.nameUUIDFromBytes("acc2-v$version".toByteArray()).toString()
            val trUid = UUID.nameUUIDFromBytes("tr-v$version".toByteArray()).toString()

            val expEffect = if (version >= 6) {
                BookkeepingMath.computeAccountEffect(TransactionKind.EXPENSE, amount, AccountType.ASSET).fromAccountDeltaCents
            } else 0L
            val transferAmt = 5000L
            val trEffect = BookkeepingMath.computeAccountEffect(TransactionKind.TRANSFER, transferAmt, AccountType.ASSET, AccountType.LIABILITY)

            val jsonObj = buildJsonObject {
                put("format", PlainBackupCodec.LEGACY_YIPU_FORMAT)
                put("version", version)
                put("records", buildJsonArray {
                    add(buildJsonObject {
                        put("uid", recUid)
                        put("source", Source.MANUAL.name)
                        put("origin", "manual")
                        put("text", "消费 $merchant")
                        put("receivedAt", ts)
                        put("amount", amount)
                        put("direction", Direction.EXPENSE.name)
                        put("merchant", merchant)
                        put("category", "餐饮美食")
                        put("occurredAt", ts)
                        put("reliable", true)
                        put("reason", "ok")
                        put("timeExplicit", true)
                        put("state", "POSTED")
                        put("note", "旧版备份")
                        if (version >= 4) {
                            put("tags", JsonArray(listOf(JsonPrimitive("出差"), JsonPrimitive(CsvCodecSupport.LEGACY_REIMBURSEMENT_TAG))))
                        }
                        if (version >= 5) {
                            put("requiresReimbursement", true)
                        }
                        if (version >= 6) {
                            put("accountUid", acc1Uid)
                            put("accountEffect", expEffect)
                        }
                    })
                })
                if (version >= 2) {
                    put("accounts", buildJsonArray {
                        add(buildJsonObject {
                            put("uid", acc1Uid)
                            put("name", "微信零钱")
                            put("description", "主力")
                            put("amountCents", 50_000L)
                            put("kind", "wechat")
                            put("type", AccountType.ASSET.name)
                            if (version >= 8) put("includedInAssets", true)
                        })
                        add(buildJsonObject {
                            put("uid", acc2Uid)
                            put("name", "信用卡")
                            put("description", "副卡")
                            put("amountCents", 10_000L)
                            put("kind", "card")
                            put("type", AccountType.LIABILITY.name)
                            if (version >= 8) put("includedInAssets", true)
                        })
                    })
                    put("customCategories", buildJsonObject {
                        put("expense", JsonArray(listOf(JsonPrimitive("咖啡"))))
                        put("income", JsonArray(listOf(JsonPrimitive("奖金"))))
                    })
                }
                if (version >= 6) {
                    put("defaultAccountUid", acc1Uid)
                }
                if (version >= 7) {
                    put("channelDefaultAccounts", buildJsonObject {
                        put("wechat", acc1Uid)
                    })
                }
                if (version >= 8) {
                    put("transfers", buildJsonArray {
                        add(buildJsonObject {
                            put("uid", trUid)
                            put("fromUid", acc1Uid)
                            put("toUid", acc2Uid)
                            put("amountCents", transferAmt)
                            put("occurredAt", ts)
                            put("note", "还款")
                            put("fromEffect", trEffect.fromAccountDeltaCents)
                            put("toEffect", trEffect.toAccountDeltaCents)
                        })
                    })
                }
            }

            val decoded = PlainBackupCodec.decode(jsonObj.toString()).shouldBeInstanceOf<DecodedBackup.LegacyYipu>()
            decoded.legacy.version shouldBe version
            decoded.legacy.records.size shouldBe 1
            if (version >= 4) {
                decoded.legacy.records.single().requiresReimbursement.shouldBeTrue()
                ("报销" !in decoded.legacy.records.single().tags).shouldBeTrue()
            }
            val expectedTxCount = if (version >= 8) 2 else 1
            decoded.snapshot.transactions.size shouldBe expectedTxCount
            // Converted snapshot itself must encode & decode cleanly as QingJian v1!
            val reEncoded = PlainBackupCodec.encode(decoded.snapshot)
            PlainBackupCodec.decode(reEncoded).shouldBeInstanceOf<DecodedBackup.QingJian>().snapshot shouldBe decoded.snapshot
        }

        // Tampered legacy accountEffect in v6+ must be rejected!
        val tamperedV6 = buildJsonObject {
            put("format", PlainBackupCodec.LEGACY_YIPU_FORMAT)
            put("version", 6)
            put("records", buildJsonArray {
                add(buildJsonObject {
                    put("uid", UUID.randomUUID().toString())
                    put("source", Source.MANUAL.name)
                    put("origin", "manual")
                    put("text", "test")
                    put("receivedAt", 1_700_000_000_000L)
                    put("amount", 1000L)
                    put("direction", Direction.EXPENSE.name)
                    put("merchant", "m")
                    put("category", "其他")
                    put("occurredAt", 1_700_000_000_000L)
                    put("reliable", true)
                    put("reason", "ok")
                    put("timeExplicit", true)
                    put("state", "POSTED")
                    put("note", "")
                    put("tags", JsonArray(emptyList()))
                    put("requiresReimbursement", false)
                    put("accountUid", "a1")
                    put("accountEffect", 1000L) // WRONG SIGN for ASSET expense!
                })
            })
            put("accounts", buildJsonArray {
                add(buildJsonObject {
                    put("uid", "a1")
                    put("name", "现金")
                    put("description", "")
                    put("amountCents", Money.MAX_CENTS / 100)
                    put("kind", "cash")
                    put("type", AccountType.ASSET.name)
                })
            })
            put("customCategories", buildJsonObject {
                put("expense", JsonArray(emptyList()))
                put("income", JsonArray(emptyList()))
            })
            put("defaultAccountUid", "a1")
        }
        shouldThrow<IllegalArgumentException> { PlainBackupCodec.decode(tamperedV6.toString()) }
    }
}
