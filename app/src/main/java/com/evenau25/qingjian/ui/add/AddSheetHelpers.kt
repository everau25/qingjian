/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.runtime.Immutable
import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Request payload opening [AddTransactionSheet]. */
@Immutable
data class AddSheetRequest(
    val key: Long,
    val editTxId: Long? = null,
    val refundOfTxId: Long? = null,
    val presetEpochDay: Long? = null,
    val templateId: Long? = null,
    val prefill: CaptureAddPrefill? = null,
)

/** Transient in-memory draft retained when the user closes a non-empty new-entry sheet. */
@Immutable
data class SavedAddDraft(
    val kind: TransactionKind,
    val amountCents: Long,
    val categoryId: Long?,
    val accountId: Long?,
    val toAccountId: Long?,
    val ledgerId: Long?,
    val refundOfId: Long?,
    val merchant: String,
    val note: String,
    val occurredAtMs: Long,
) {
    val hasContent: Boolean
        get() = amountCents > 0L || merchant.isNotBlank() || note.isNotBlank() || refundOfId != null
}

/** Process-local draft holder (never touches disk during composition, never used in edit mode). */
object AddDraftStore {
    @Volatile
    private var cached: SavedAddDraft? = null

    fun peek(): SavedAddDraft? = cached?.takeIf { it.hasContent }

    fun save(draft: SavedAddDraft?) {
        cached = draft?.takeIf { it.hasContent }
    }

    fun clear() {
        cached = null
    }
}

private val DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM月dd日 HH:mm", Locale.CHINA)
private val SHORT_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

internal fun formatAddSheetTimestamp(epochMs: Long, today: LocalDate, zoneId: ZoneId): String {
    val ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zoneId)
    val date = ldt.toLocalDate()
    val timeStr = String.format(Locale.ROOT, "%02d:%02d", ldt.hour, ldt.minute)
    return when (date) {
        today -> "今天 $timeStr"
        today.minusDays(1) -> "昨天 $timeStr"
        else -> ldt.format(DATE_TIME_FMT)
    }
}

internal fun formatShortTxTime(epochMs: Long, zoneId: ZoneId): String =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zoneId).format(SHORT_DATE_FMT)

internal fun combineDateAndTime(date: LocalDate, hour: Int, minute: Int, zoneId: ZoneId): Long =
    LocalDateTime.of(date, LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59)))
        .atZone(zoneId)
        .toInstant()
        .toEpochMilli()

internal fun kindDisplayLabel(kind: TransactionKind): String = when (kind) {
    TransactionKind.EXPENSE -> "支出"
    TransactionKind.INCOME -> "收入"
    TransactionKind.TRANSFER -> "转账"
    TransactionKind.REFUND -> "退款"
}

/** Computes remaining refundable cents for a root `EXPENSE` transaction, excluding an optional edited refund. */
internal fun remainingRefundableCents(
    original: Transaction,
    allTransactions: List<Transaction>,
    excludeRefundTxId: Long? = null,
): Long {
    val alreadyRefunded = allTransactions
        .asSequence()
        .filter { it.type == TransactionKind.REFUND && it.refundOfId == original.id && it.id != excludeRefundTxId }
        .sumOf { it.amountCents }
    return (original.amountCents - alreadyRefunded).coerceAtLeast(0L)
}
