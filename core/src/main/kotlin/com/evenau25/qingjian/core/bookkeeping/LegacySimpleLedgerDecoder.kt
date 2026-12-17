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

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.RecordState
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.UUID

data class LegacyAccount(
    val uid: String,
    val name: String,
    val description: String,
    val amountCents: Long,
    val kind: String,
    val type: AccountType,
    val includedInAssets: Boolean = true,
)

data class LegacyCustomCategory(
    val name: String,
    val direction: Direction,
)

data class LegacyAccountTransfer(
    val uid: String,
    val fromUid: String,
    val toUid: String,
    val amountCents: Long,
    val occurredAt: Long,
    val note: String,
    val fromEffect: Long,
    val toEffect: Long,
)

data class LegacyRecord(
    val uid: String,
    val capture: Capture,
    val bill: ParsedBill,
    val state: RecordState,
    val reason: String,
    val note: String,
    val tags: List<String>,
    val requiresReimbursement: Boolean,
    val identities: List<TransactionIdentity>,
    val accountUid: String?,
    val accountEffect: Long,
)

/** Decoded legacy 逸谱记账 `simple-ledger` v1–v8 backup (pure JVM, zero `org.json`). */
data class LegacySimpleLedgerBackup(
    val version: Int,
    val records: List<LegacyRecord>,
    val accounts: List<LegacyAccount>,
    val categories: List<LegacyCustomCategory>,
    val defaultAccountUid: String?,
    val channelDefaultAccounts: Map<String, String>,
    val transfers: List<LegacyAccountTransfer>,
)

/**
 * Pure-Kotlin `kotlinx.serialization.json` decoder for legacy 逸谱记账 (`simple-ledger` v1–v8)
 * JSON backups, preserving 100% validation parity and mapping cleanly to [QingJianBackupSnapshot].
 */
object LegacySimpleLedgerDecoder {
    private const val DEFAULT_LEDGER_ID = "default"
    private val legacyChannels = setOf("wechat", "alipay", "abc")

    fun decodeObject(root: JsonObject): LegacySimpleLedgerBackup {
        require(root["format"]?.jsonPrimitive?.contentOrNull == PlainBackupCodec.LEGACY_YIPU_FORMAT) {
            "备份格式不支持"
        }
        val version = reqInt(root, "version")
        require(version in 1..8) { "旧版备份版本不支持：v$version" }

        val recordArray = reqArray(root, "records")
        require(recordArray.size <= PlainBackupCodec.MAX_TRANSACTIONS) { "备份记录过多" }

        val recordUids = mutableSetOf<String>()
        val records = recordArray.map { element ->
            val obj = element.jsonObject
            val uid = reqString(obj, "uid", 36)
            require(runCatching { UUID.fromString(uid).toString() }.getOrNull() == uid && recordUids.add(uid)) {
                "账单标识错误或重复"
            }
            val amount = optLong(obj, "amount")
            val refund = obj["refund"]?.takeIf { it !is JsonNull }?.jsonObject?.let { r ->
                val provider = reqString(r, "provider", 32)
                val originalCents = reqLong(r, "originalAmountCents")
                val refundedCents = reqLong(r, "refundedCents")
                val mode = optString(r, "mode") ?: "cumulative"
                val refundId = optString(r, "refundId")
                require(
                    provider in setOf("wechat", "alipay") &&
                        originalCents in 1L..Money.MAX_CENTS &&
                        refundedCents in 1L..originalCents &&
                        mode in setOf("cumulative", "single"),
                ) { "退款信息无效" }
                require(mode != "single" || !refundId.isNullOrBlank()) { "退款单号缺失" }
                require((refundId?.length ?: 0) <= 160) { "退款单号过长" }
                RefundInfo(provider, originalCents, refundedCents, mode, refundId)
            }
            require(
                amount == null || amount in 1L..Money.MAX_CENTS ||
                    (amount == 0L && refund != null && refund.refundedCents == refund.originalAmountCents),
            ) { "账单金额无效" }

            val direction = optString(obj, "direction")?.let { Direction.valueOf(it) }
            val state = RecordState.valueOf(reqString(obj, "state", 32))
            if (refund != null) {
                require(direction == Direction.EXPENSE && (state != RecordState.POSTED || amount == refund.originalAmountCents - refund.refundedCents)) {
                    "退款净额不一致"
                }
            }
            require(state != RecordState.POSTED || (amount != null && direction != null)) {
                "已入账记录缺少金额或收支类型"
            }

            val rawTags = if (version >= 4) {
                val arr = reqArray(obj, "tags")
                arr.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: error("账单标签无效") }
                    .also(CsvCodecSupport::validateTags)
            } else emptyList()
            val reimbursement = if (version >= 5) reqBool(obj, "requiresReimbursement") else CsvCodecSupport.LEGACY_REIMBURSEMENT_TAG in rawTags
            val identities = obj["identities"]?.takeIf { it !is JsonNull }?.let {
                TransactionIdentities.decode(it.toString())
            } ?: emptyList()

            val accountUid = if (version >= 6) optString(obj, "accountUid", 36) else null
            val accountEffect = if (version >= 6) {
                reqLong(obj, "accountEffect").also { require(it in -Money.MAX_CENTS..Money.MAX_CENTS) { "账户影响超界" } }
            } else 0L

            LegacyRecord(
                uid = uid,
                capture = Capture(
                    source = Source.valueOf(reqString(obj, "source", 32)),
                    origin = reqString(obj, "origin", 1024),
                    text = reqString(obj, "text", 32_768),
                    receivedAt = reqPositiveTime(obj, "receivedAt"),
                ),
                bill = ParsedBill(
                    amountCents = amount,
                    direction = direction,
                    merchant = reqString(obj, "merchant", 1024),
                    category = reqString(obj, "category", 1024),
                    occurredAt = reqPositiveTime(obj, "occurredAt"),
                    transactionId = optString(obj, "transactionId", 1024),
                    reliable = reqBool(obj, "reliable"),
                    reason = reqString(obj, "reason", 1024),
                    timeExplicit = reqBool(obj, "timeExplicit"),
                    refund = refund,
                ),
                state = state,
                reason = reqString(obj, "reason", 1024),
                note = reqString(obj, "note", 500),
                tags = rawTags - CsvCodecSupport.LEGACY_REIMBURSEMENT_TAG,
                requiresReimbursement = reimbursement,
                identities = identities,
                accountUid = accountUid,
                accountEffect = accountEffect,
            )
        }

        val accounts = if (version == 1) emptyList() else {
            val accArr = reqArray(root, "accounts")
            require(accArr.size <= 10_000) { "备份账户过多" }
            val seen = mutableSetOf<String>()
            accArr.map { element ->
                val obj = element.jsonObject
                val uid = reqString(obj, "uid", 36)
                require(seen.add(uid)) { "账户标识重复" }
                val balance = reqLong(obj, "amountCents")
                require(balance in -Money.MAX_CENTS..Money.MAX_CENTS) { "账户余额超出范围" }
                val included = if (version >= 8 && "includedInAssets" in obj) reqBool(obj, "includedInAssets") else true
                LegacyAccount(
                    uid = uid,
                    name = reqString(obj, "name", 40).also { require(it.isNotBlank()) { "账户名称不能为空" } },
                    description = reqString(obj, "description", 80),
                    amountCents = balance,
                    kind = reqString(obj, "kind", 16),
                    type = AccountType.valueOf(reqString(obj, "type", 16)),
                    includedInAssets = included,
                )
            }
        }
        val accountsByUid = accounts.associateBy { it.uid }

        val defaultAccountUid = if (version >= 6) optString(root, "defaultAccountUid", 36) else null
        require(defaultAccountUid == null || defaultAccountUid in accountsByUid) { "默认账户不存在" }

        val channelDefaults = if (version >= 7 && "channelDefaultAccounts" in root) {
            val obj = root["channelDefaultAccounts"]!!.jsonObject
            obj.entries.associate { (k, v) ->
                require(k in legacyChannels) { "不支持的默认账户支付渠道：$k" }
                val uid = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("支付渠道默认账户格式错误")
                require(uid in accountsByUid) { "支付渠道默认账户不存在：$uid" }
                k to uid
            }
        } else emptyMap()

        val transfers = if (version >= 8) {
            val arr = reqArray(root, "transfers")
            require(arr.size <= PlainBackupCodec.MAX_TRANSACTIONS) { "备份转账记录过多" }
            val seen = mutableSetOf<String>()
            arr.map { element ->
                val obj = element.jsonObject
                val uid = reqString(obj, "uid", 36)
                require(seen.add(uid)) { "转账标识重复" }
                val fromUid = reqString(obj, "fromUid", 36)
                val toUid = reqString(obj, "toUid", 36)
                require(fromUid != toUid) { "转出与转入账户不能相同" }
                val from = requireNotNull(accountsByUid[fromUid]) { "转出账户不存在" }
                val to = requireNotNull(accountsByUid[toUid]) { "转入账户不存在" }
                val amt = reqLong(obj, "amountCents").also { require(it in 1L..Money.MAX_CENTS) { "转账金额无效" } }
                val fromEffect = reqLong(obj, "fromEffect")
                val toEffect = reqLong(obj, "toEffect")
                val expected = BookkeepingMath.computeAccountEffect(TransactionKind.TRANSFER, amt, from.type, to.type)
                require(fromEffect == expected.fromAccountDeltaCents && toEffect == expected.toAccountDeltaCents) {
                    "转账余额关联不一致"
                }
                LegacyAccountTransfer(
                    uid = uid,
                    fromUid = fromUid,
                    toUid = toUid,
                    amountCents = amt,
                    occurredAt = reqPositiveTime(obj, "occurredAt"),
                    note = reqString(obj, "note", 500),
                    fromEffect = fromEffect,
                    toEffect = toEffect,
                )
            }
        } else emptyList()

        // Verify per-record accountEffect invariant for legacy v6-v8 backups.
        for (record in records) {
            val account = record.accountUid?.let { uid -> accountsByUid[uid] ?: error("关联账户不存在") }
            val expected = if (record.state != RecordState.POSTED || account == null || record.bill.amountCents == null || record.bill.direction == null) {
                0L
            } else {
                val kind = if (record.bill.direction == Direction.EXPENSE) TransactionKind.EXPENSE else TransactionKind.INCOME
                BookkeepingMath.computeAccountEffect(kind, record.bill.amountCents, account.type).fromAccountDeltaCents
            }
            require(record.accountEffect == expected) { "账户余额关联不一致" }
        }

        val categories = if (version == 1) emptyList() else {
            val custom = root["customCategories"]?.jsonObject ?: error("缺少分类字段")
            Direction.entries.flatMap { direction ->
                val key = if (direction == Direction.EXPENSE) "expense" else "income"
                val names = reqArray(custom, key)
                require(names.size <= 1_000) { "备份分类过多" }
                val unique = mutableSetOf<String>()
                names.map { item ->
                    val name = (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("分类名称格式错误")
                    require(name.isNotBlank() && name.length <= 24 && unique.add(name)) { "分类名称无效或重复" }
                    LegacyCustomCategory(name, direction)
                }
            }
        }

        return LegacySimpleLedgerBackup(
            version = version,
            records = records,
            accounts = accounts,
            categories = categories,
            defaultAccountUid = defaultAccountUid,
            channelDefaultAccounts = channelDefaults,
            transfers = transfers,
        )
    }

    /** Maps a validated legacy 逸谱记账 v1–v8 backup into a clean [QingJianBackupSnapshot]. */
    fun toQingJianSnapshot(legacy: LegacySimpleLedgerBackup, exportedAtMs: Long = System.currentTimeMillis()): QingJianBackupSnapshot {
        val defaultLedger = BackupLedger(id = DEFAULT_LEDGER_ID, name = "默认账本", isDefault = true)
        val accounts = legacy.accounts.map { acc ->
            BackupAccount(
                id = acc.uid,
                name = acc.name,
                type = acc.type,
                balanceCents = acc.amountCents,
                iconKey = acc.kind.ifBlank { "wallet" },
                description = acc.description,
                includedInAssets = acc.includedInAssets,
            )
        }
        val categories = legacy.categories.mapIndexed { idx, cat ->
            BackupCategory(
                id = "legacy_${cat.direction.name.lowercase()}_${UUID.nameUUIDFromBytes(cat.name.toByteArray(Charsets.UTF_8))}",
                name = cat.name,
                direction = cat.direction,
                sortOrder = idx,
            )
        }
        val postedRecords = legacy.records.filter { it.state == RecordState.POSTED && it.bill.amountCents != null && it.bill.direction != null }
        val recordTransactions = postedRecords.map { rec ->
            val kind = if (rec.bill.direction == Direction.EXPENSE) TransactionKind.EXPENSE else TransactionKind.INCOME
            BackupTransaction(
                uid = rec.uid,
                ledgerId = DEFAULT_LEDGER_ID,
                kind = kind,
                amountCents = rec.bill.amountCents!!,
                occurredAtMs = rec.bill.occurredAt,
                recordedAtMs = rec.capture.receivedAt,
                categoryName = rec.bill.category.ifBlank { "其他" },
                accountId = rec.accountUid,
                accountEffectCents = rec.accountEffect,
                merchant = rec.bill.merchant,
                note = rec.note,
                tags = rec.tags,
                requiresReimbursement = rec.requiresReimbursement,
                source = rec.capture.source,
                origin = rec.capture.origin,
                transactionId = rec.bill.transactionId,
                timeExplicit = rec.bill.timeExplicit,
                refund = rec.bill.refund?.let {
                    BackupRefundMeta(it.provider, it.originalAmountCents, it.refundedCents, it.mode, it.refundId)
                },
            )
        }
        val transferTransactions = legacy.transfers.map { t ->
            BackupTransaction(
                uid = t.uid,
                ledgerId = DEFAULT_LEDGER_ID,
                kind = TransactionKind.TRANSFER,
                amountCents = t.amountCents,
                occurredAtMs = t.occurredAt,
                recordedAtMs = t.occurredAt,
                categoryName = "转账",
                accountId = t.fromUid,
                toAccountId = t.toUid,
                accountEffectCents = t.fromEffect,
                toAccountEffectCents = t.toEffect,
                merchant = "账户转账",
                note = t.note,
                source = Source.MANUAL,
                origin = "legacy:simple-ledger",
                timeExplicit = true,
            )
        }
        val identities = postedRecords
            .filter { it.identities.isNotEmpty() }
            .associate { it.uid to it.identities }

        return QingJianBackupSnapshot(
            exportedAtMs = exportedAtMs.coerceIn(1L, PlainBackupCodec.MAX_EPOCH_MS),
            appVersion = "legacy-simple-ledger-v${legacy.version}",
            ledgers = listOf(defaultLedger),
            accounts = accounts,
            categories = categories,
            defaultAccountId = legacy.defaultAccountUid,
            channelDefaults = legacy.channelDefaultAccounts,
            transactions = recordTransactions + transferTransactions,
            transactionIdentities = identities,
        )
    }

    private fun reqString(obj: JsonObject, key: String, maxLen: Int): String {
        val prim = obj[key] as? JsonPrimitive ?: throw IllegalArgumentException("字段类型错误：$key")
        require(prim.isString) { "字段类型错误：$key" }
        return prim.content.also { require(it.length <= maxLen) { "字段过长：$key" } }
    }

    private fun optString(obj: JsonObject, key: String, maxLen: Int = 1024): String? {
        val el = obj[key] ?: return null
        if (el is JsonNull) return null
        val prim = el as? JsonPrimitive ?: throw IllegalArgumentException("字段类型错误：$key")
        require(prim.isString) { "字段类型错误：$key" }
        return prim.content.also { require(it.length <= maxLen) { "字段过长：$key" } }
    }

    private fun reqLong(obj: JsonObject, key: String): Long {
        val prim = obj[key] as? JsonPrimitive ?: throw IllegalArgumentException("字段必须是整数：$key")
        require(!prim.isString) { "字段必须是整数：$key" }
        return prim.longOrNull ?: throw IllegalArgumentException("字段必须是整数：$key")
    }

    private fun optLong(obj: JsonObject, key: String): Long? {
        val el = obj[key] ?: return null
        if (el is JsonNull) return null
        return reqLong(obj, key)
    }

    private fun reqInt(obj: JsonObject, key: String): Int =
        reqLong(obj, key).let {
            require(it in Int.MIN_VALUE..Int.MAX_VALUE) { "整数超界：$key" }
            it.toInt()
        }

    private fun reqPositiveTime(obj: JsonObject, key: String): Long =
        reqLong(obj, key).also { require(it in 1L..PlainBackupCodec.MAX_EPOCH_MS) { "时间格式错误：$key" } }

    private fun reqBool(obj: JsonObject, key: String): Boolean {
        val prim = obj[key] as? JsonPrimitive ?: throw IllegalArgumentException("开关格式错误：$key")
        require(!prim.isString) { "开关格式错误：$key" }
        return prim.booleanOrNull ?: throw IllegalArgumentException("开关格式错误：$key")
    }

    private fun reqArray(obj: JsonObject, key: String): JsonArray =
        obj[key]?.jsonArray ?: throw IllegalArgumentException("数组字段缺失：$key")
}
