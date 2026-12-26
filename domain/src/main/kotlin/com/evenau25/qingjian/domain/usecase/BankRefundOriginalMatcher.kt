/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort

/** Matches a bank refund notification against a recent root expense on the same bank card. */
internal object BankRefundOriginalMatcher {
    suspend fun findOriginalExpense(
        capture: Capture,
        bill: ParsedBill,
        refund: RefundInfo,
        recent: List<Transaction>,
        txRepo: TransactionRepositoryPort,
        channelDefaultRepo: ChannelDefaultRepositoryPort?,
        accountRepo: AccountRepositoryPort?,
    ): Transaction? {
        val pkg = capture.origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX)
        val incomingTail = BankCardHintExtractor.extract(capture.text, originPackage = pkg)?.cardTail
        val resolved = if (channelDefaultRepo != null && accountRepo != null) {
            AccountChannelResolver.resolve(capture.origin, capture.text, channelDefaultRepo, accountRepo)
        } else {
            null
        }
        val specificAccId = resolved?.account?.id?.takeIf { resolved.matchedByCardTail || resolved.isSpecificBankCard }
        for (tx in recent) {
            if (tx.type != TransactionKind.EXPENSE || tx.refundOfId != null) continue
            if (tx.occurredAtMs > bill.occurredAt + 120_000L) continue
            if (tx.amountCents != refund.refundedCents) continue
            val accMatch = if (specificAccId != null) tx.accountId == specificAccId else tx.origin == capture.origin
            if (!accMatch) continue
            val txTail = BankCardHintExtractor.extract(tx.note, originPackage = null)?.cardTail
            if (incomingTail != null && txTail != null && txTail != incomingTail) continue
            val linked = txRepo.getLinkedRefunds(tx.id)
            if (refund.refundId != null && linked.any { it.externalRefundId == refund.refundId }) return tx
            if (linked.sumOf { it.amountCents } + refund.refundedCents <= tx.amountCents) return tx
        }
        return null
    }
}
