/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import kotlinx.serialization.Serializable

@Serializable
data class BackupLedger(
    val id: String,
    val name: String,
    val iconKey: String = "ledger_default",
    val isDefault: Boolean = false,
    val colorHex: String = "#1A7F72",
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
    val kind: String? = null,
    val colorHex: String = "#1A7F72",
    val creditLimitCents: Long? = null,
    val billDay: Int? = null,
    val repayDay: Int? = null,
    val isArchived: Boolean = false,
)

@Serializable
data class BackupCategory(
    val id: String,
    val name: String,
    val direction: Direction,
    val iconKey: String = "category_other",
    val isSystem: Boolean = false,
    val sortOrder: Int = 0,
    val colorHex: String = "#1A7F72",
    val parentId: String? = null,
    val isArchived: Boolean = false,
)

@Serializable
data class BackupBudget(
    val id: String,
    val ledgerId: String,
    val categoryId: String? = null,
    val limitCents: Long,
    val period: String = "MONTHLY",
    val yearMonth: Int = 0,
    val alertThresholdPct: Int = 80,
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
    val name: String = "",
    val dayOfWeek: Int? = null,
    val monthOfYear: Int? = null,
    val timeOfDayMinutes: Int = 540,
    val startEpochDay: Long? = null,
    val endEpochDay: Long? = null,
    val lastExecutedEpochDay: Long? = null,
    val autoPost: Boolean = true,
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
    val source: Source = Source.MANUAL,
    val origin: String = "",
    val transactionId: String? = null,
    val timeExplicit: Boolean = true,
    val refund: BackupRefundMeta? = null,
    val reviewState: String = "POSTED",
    val externalRefundId: String? = null,
    val recurringRuleUid: String? = null,
    val recurringDueDay: Long? = null,
    val discountCents: Long = 0L,
)

@Serializable
data class BackupMerchantRule(
    val direction: Direction,
    val matchMode: MerchantMatchMode = MerchantMatchMode.EXACT_MERCHANT,
    val pattern: String,
    val categoryId: String? = null,
    val accountId: String? = null,
    val isAutoLearned: Boolean = true,
    val hitCount: Int = 1,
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
    val recurringRules: List<BackupRecurringRule> = emptyList(),
    val merchantRules: List<BackupMerchantRule> = emptyList(),
    val transactions: List<BackupTransaction> = emptyList(),
    val transactionIdentities: Map<String, List<TransactionIdentity>> = emptyMap(),
)

sealed class DecodedBackup {
    abstract val snapshot: QingJianBackupSnapshot

    data class QingJian(override val snapshot: QingJianBackupSnapshot) : DecodedBackup()
}
