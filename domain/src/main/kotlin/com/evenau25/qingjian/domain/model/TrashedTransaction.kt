/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.model

import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.TransactionKind

const val TRASH_RETENTION_DAYS: Int = 30
const val TRASH_DAY_MS: Long = 24L * 60L * 60L * 1_000L
const val TRASH_RETENTION_MS: Long = TRASH_RETENTION_DAYS.toLong() * TRASH_DAY_MS

/**
 * Isolated Recycle Bin snapshot of a deleted [Transaction].
 * Stored in its own table (`trashed_transactions`) without RESTRICT foreign keys so live
 * transactions, balances, triggers, stats, and account/category lifecycle remain untouched.
 */
data class TrashedTransaction(
    val id: Long = 0L,
    val uid: String,
    val ledgerId: Long,
    val ledgerNameSnapshot: String = "",
    val type: TransactionKind,
    val amountCents: Long,
    val discountCents: Long = 0L,
    val categoryId: Long? = null,
    val categoryNameSnapshot: String = "",
    val accountId: Long? = null,
    val accountNameSnapshot: String = "",
    val toAccountId: Long? = null,
    val toAccountNameSnapshot: String = "",
    val refundOfId: Long? = null,
    val refundOfUid: String? = null,
    val merchant: String = "",
    val note: String = "",
    val occurredAtMs: Long,
    val timeExplicit: Boolean = true,
    val source: TransactionSource = TransactionSource.MANUAL,
    val origin: String = "",
    val externalTxId: String? = null,
    val externalRefundId: String? = null,
    val reviewState: TransactionReviewState = TransactionReviewState.POSTED,
    val duplicateOfId: Long? = null,
    val recurringRuleId: Long? = null,
    val recurringDueDay: Long? = null,
    val importBatchId: Long? = null,
    val identities: List<TransactionIdentity> = emptyList(),
    val deletedAtMs: Long,
)

/**
 * Computes whole remaining retention days (`1..retentionDays` while active, `0` once expired).
 */
fun remainingTrashDays(
    deletedAtMs: Long,
    nowMs: Long,
    retentionDays: Int = TRASH_RETENTION_DAYS,
): Int {
    if (retentionDays <= 0) return 0
    val expiresAtMs = deletedAtMs + retentionDays.toLong() * TRASH_DAY_MS
    val remainingMs = expiresAtMs - nowMs
    if (remainingMs <= 0L) return 0
    val days = ((remainingMs + TRASH_DAY_MS - 1L) / TRASH_DAY_MS).toInt()
    return days.coerceIn(1, retentionDays)
}

/** Encodes dedup identities into a compact tab/newline representation without external JSON deps. */
fun encodeTrashedIdentities(identities: List<TransactionIdentity>): String {
    if (identities.isEmpty()) return ""
    return identities.asSequence()
        .mapNotNull { id ->
            val scope = id.scope.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
            val value = id.value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
            if (scope.isEmpty() || value.isEmpty()) null else "$scope\t$value"
        }
        .joinToString("\n")
}

/** Decodes [encodeTrashedIdentities] output safely, ignoring blank or malformed rows. */
fun decodeTrashedIdentities(raw: String): List<TransactionIdentity> {
    if (raw.isBlank()) return emptyList()
    return raw.lineSequence()
        .mapNotNull { line ->
            val sep = line.indexOf('\t')
            if (sep <= 0 || sep >= line.lastIndex) return@mapNotNull null
            val scope = line.substring(0, sep).trim()
            val value = line.substring(sep + 1).trim()
            if (scope.isEmpty() || value.isEmpty()) null else TransactionIdentity(scope, value)
        }
        .toList()
}
