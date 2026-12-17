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
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.InputStream

@Serializable
data class BackupLedger(
    val id: String,
    val name: String,
    val iconKey: String = "ledger_default",
    val isDefault: Boolean = false,
)

@Serializable
data class BackupAccount(
    val id: String,
    val name: String,
    val type: AccountType,
    val balanceCents: Long,
    val iconKey: String = "wallet",
    val description: String = "",
    val includedInAssets: Boolean = true,
)

@Serializable
data class BackupCategory(
    val id: String,
    val name: String,
    val direction: Direction,
    val iconKey: String = "category_other",
    val isSystem: Boolean = false,
    val sortOrder: Int = 0,
)

@Serializable
data class BackupBudget(
    val id: String,
    val ledgerId: String,
    val categoryId: String? = null,
    val limitCents: Long,
    val period: String = "MONTHLY",
)

@Serializable
data class BackupTemplate(
    val id: String,
    val name: String,
    val ledgerId: String,
    val kind: TransactionKind,
    val amountCents: Long? = null,
    val categoryId: String? = null,
    val accountId: String? = null,
    val toAccountId: String? = null,
    val merchant: String = "",
    val note: String = "",
)

@Serializable
data class BackupRecurringRule(
    val id: String,
    val ledgerId: String,
    val kind: TransactionKind,
    val amountCents: Long,
    val categoryId: String? = null,
    val accountId: String? = null,
    val toAccountId: String? = null,
    val merchant: String = "",
    val note: String = "",
    val frequency: RecurrenceFrequency,
    val interval: Int = 1,
    val anchorDay: Int,
    val nextDueDateIso: String,
    val enabled: Boolean = true,
)

@Serializable
data class BackupRefundMeta(
    val provider: String,
    val originalAmountCents: Long,
    val refundedCents: Long,
    val mode: String = "cumulative",
    val refundId: String? = null,
)

@Serializable
data class BackupTransaction(
    val uid: String,
    val ledgerId: String,
    val kind: TransactionKind,
    val amountCents: Long,
    val occurredAtMs: Long,
    val recordedAtMs: Long,
    val categoryId: String? = null,
    val categoryName: String = "其他",
    val accountId: String? = null,
    val toAccountId: String? = null,
    val accountEffectCents: Long = 0L,
    val toAccountEffectCents: Long = 0L,
    val refundOfUid: String? = null,
    val merchant: String = "",
    val note: String = "",
    val tags: List<String> = emptyList(),
    val requiresReimbursement: Boolean = false,
    val source: Source = Source.MANUAL,
    val origin: String = "",
    val transactionId: String? = null,
    val timeExplicit: Boolean = true,
    val refund: BackupRefundMeta? = null,
)

/**
 * QingJian manual plaintext full JSON snapshot (config-first, then transactions).
 * 100% cross-device portable with zero encryption/keystore lock-in.
 */
@Serializable
data class QingJianBackupSnapshot(
    val format: String = PlainBackupCodec.QINGJIAN_FORMAT,
    val schemaVersion: Int = PlainBackupCodec.CURRENT_SCHEMA_VERSION,
    val exportedAtMs: Long,
    val appVersion: String = "",
    val ledgers: List<BackupLedger> = emptyList(),
    val accounts: List<BackupAccount> = emptyList(),
    val categories: List<BackupCategory> = emptyList(),
    val defaultAccountId: String? = null,
    val channelDefaults: Map<String, String> = emptyMap(),
    val budgets: List<BackupBudget> = emptyList(),
    val templates: List<BackupTemplate> = emptyList(),
    val recurringRules: List<BackupRecurringRule> = emptyList(),
    val platformSwitches: Map<String, Boolean> = emptyMap(),
    val transactions: List<BackupTransaction> = emptyList(),
    val transactionIdentities: Map<String, List<TransactionIdentity>> = emptyMap(),
)

sealed class DecodedBackup {
    abstract val snapshot: QingJianBackupSnapshot

    data class QingJian(override val snapshot: QingJianBackupSnapshot) : DecodedBackup()

    data class LegacyYipu(
        val legacy: LegacySimpleLedgerBackup,
        override val snapshot: QingJianBackupSnapshot,
    ) : DecodedBackup()
}

/**
 * Pure-Kotlin `kotlinx.serialization` codec for:
 * - QingJian manual plaintext full JSON snapshots (`format == "qingjian-ledger"`, `schemaVersion == 1`).
 * - Legacy 逸谱记账 `simple-ledger` v1–v8 JSON backups.
 */
object PlainBackupCodec {
    const val QINGJIAN_FORMAT: String = "qingjian-ledger"
    const val LEGACY_YIPU_FORMAT: String = "simple-ledger"
    const val CURRENT_SCHEMA_VERSION: Int = 1
    const val MAX_BYTES: Int = 32 * 1024 * 1024
    const val MAX_TRANSACTIONS: Int = 100_000
    const val MAX_EPOCH_MS: Long = 4_102_444_800_000L

    private val allowedChannels = setOf("wechat", "alipay", "abc", "meituan")

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    private val decodeJson = Json {
        ignoreUnknownKeys = false
    }

    fun encode(snapshot: QingJianBackupSnapshot): String {
        validateSnapshot(snapshot)
        val encoded = prettyJson.encodeToString(snapshot)
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "备份文件超过 32 MB" }
        return encoded
    }

    /** Reads [input] without closing it, enforces [MAX_BYTES], and decodes QingJian or legacy v1–v8 JSON. */
    fun decodeStream(input: InputStream): DecodedBackup {
        val collected = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            require(collected.size() + read <= MAX_BYTES) { "备份文件超过 32 MB" }
            collected.write(buffer, 0, read)
        }
        return decode(collected.toByteArray().toString(Charsets.UTF_8))
    }

    fun decode(rawJson: String): DecodedBackup {
        val text = rawJson.removePrefix(CsvCodecSupport.UTF8_BOM).trim()
        require(text.isNotEmpty()) { "备份文件为空" }
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "备份文件超过 32 MB" }

        val element = runCatching { decodeJson.parseToJsonElement(text) }
            .getOrElse { throw IllegalArgumentException("备份 JSON 格式无效：${it.message}") }
        val root: JsonObject = runCatching { element.jsonObject }
            .getOrElse { throw IllegalArgumentException("备份根节点必须是 JSON 对象") }

        return when (val format = root["format"]?.jsonPrimitive?.contentOrNull) {
            QINGJIAN_FORMAT -> {
                val snapshot = runCatching { decodeJson.decodeFromString<QingJianBackupSnapshot>(text) }
                    .getOrElse { throw IllegalArgumentException("青笺记备份解析失败：${it.message}") }
                validateSnapshot(snapshot)
                DecodedBackup.QingJian(snapshot)
            }
            LEGACY_YIPU_FORMAT -> {
                val legacy = LegacySimpleLedgerDecoder.decodeObject(root)
                val converted = LegacySimpleLedgerDecoder.toQingJianSnapshot(legacy)
                validateSnapshot(converted)
                DecodedBackup.LegacyYipu(legacy = legacy, snapshot = converted)
            }
            else -> throw IllegalArgumentException("不支持的备份格式：$format")
        }
    }

    fun validateSnapshot(snapshot: QingJianBackupSnapshot) {
        require(snapshot.format == QINGJIAN_FORMAT) { "备份格式标识不匹配：${snapshot.format}" }
        require(snapshot.schemaVersion in 1..CURRENT_SCHEMA_VERSION) {
            "备份版本过高或不支持：v${snapshot.schemaVersion}"
        }
        require(snapshot.exportedAtMs in 1L..MAX_EPOCH_MS) { "导出时间无效" }
        require(snapshot.ledgers.size <= 100) { "账本数量过多" }
        require(snapshot.accounts.size <= 10_000) { "账户数量过多" }
        require(snapshot.categories.size <= 2_000) { "分类数量过多" }
        require(snapshot.transactions.size <= MAX_TRANSACTIONS) { "交易记录过多" }

        val ledgerIds = mutableSetOf<String>()
        snapshot.ledgers.forEach { ledger ->
            require(ledger.id.isNotBlank() && ledger.name.isNotBlank()) { "账本 ID 或名称为空" }
            require(ledgerIds.add(ledger.id)) { "账本 ID 重复：${ledger.id}" }
        }

        val accountIds = mutableSetOf<String>()
        snapshot.accounts.forEach { account ->
            require(account.id.isNotBlank() && account.name.isNotBlank()) { "账户 ID 或名称为空" }
            require(account.balanceCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "账户余额超出范围" }
            require(accountIds.add(account.id)) { "账户 ID 重复：${account.id}" }
        }

        val categoryIds = mutableSetOf<String>()
        snapshot.categories.forEach { category ->
            require(category.id.isNotBlank() && category.name.isNotBlank()) { "分类 ID 或名称为空" }
            require(categoryIds.add(category.id)) { "分类 ID 重复：${category.id}" }
        }

        snapshot.defaultAccountId?.let { defId ->
            require(defId in accountIds) { "默认账户不存在：$defId" }
        }
        snapshot.channelDefaults.forEach { (channel, accountId) ->
            require(channel in allowedChannels) { "不支持的支付渠道默认账户：$channel" }
            require(accountId in accountIds) { "渠道默认账户不存在：$accountId" }
        }

        snapshot.budgets.forEach { budget ->
            require(budget.id.isNotBlank()) { "预算 ID 为空" }
            require(budget.limitCents in 1L..Money.MAX_CENTS) { "预算限额无效" }
        }
        snapshot.recurringRules.forEach { rule ->
            require(rule.id.isNotBlank()) { "周期规则 ID 为空" }
            require(rule.amountCents in 1L..Money.MAX_CENTS) { "周期金额无效" }
            require(rule.interval >= 1 && rule.anchorDay in 1..31) { "周期规则参数无效" }
        }

        val txUids = mutableSetOf<String>()
        snapshot.transactions.forEach { tx ->
            require(tx.uid.isNotBlank() && txUids.add(tx.uid)) { "交易 UID 缺失或重复：${tx.uid}" }
            require(tx.occurredAtMs in 1L..MAX_EPOCH_MS && tx.recordedAtMs in 1L..MAX_EPOCH_MS) { "交易时间无效" }
            require(tx.amountCents in 0L..Money.MAX_CENTS) { "交易金额超出范围" }
            require(tx.amountCents > 0L || tx.refund != null) { "零金额交易缺少退款信息" }
            require(tx.accountEffectCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "账户影响值超出范围" }
            require(tx.toAccountEffectCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "转入账户影响值超出范围" }
            if (tx.accountId != null && accountIds.isNotEmpty()) {
                require(tx.accountId in accountIds) { "交易关联账户不存在：${tx.accountId}" }
            }
            if (tx.toAccountId != null && accountIds.isNotEmpty()) {
                require(tx.toAccountId in accountIds) { "交易转入账户不存在：${tx.toAccountId}" }
            }
            CsvCodecSupport.validateTags(tx.tags)
            tx.refund?.let { r ->
                require(r.originalAmountCents in 1L..Money.MAX_CENTS && r.refundedCents in 1L..r.originalAmountCents) {
                    "退款金额信息无效"
                }
            }
        }

        snapshot.transactionIdentities.forEach { (uid, ids) ->
            require(uid in txUids) { "交易标识未关联有效账单：$uid" }
            require(ids.size <= 16) { "单笔交易标识过多" }
            ids.forEach { require(TransactionIdentities.valid(it)) { "无效交易标识：${it.scope}" } }
            require(ids.groupBy { it.scope }.all { (_, list) -> list.size == 1 }) { "同域交易标识冲突" }
        }
    }
}
