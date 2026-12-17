/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.BankCrossSourceDecision
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ConfirmedExternalPayment
import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.core.CrossAppDedupDecision
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ExistingBill
import com.evenau25.qingjian.core.IncomingPostCashierDetection
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.core.platforms.MeituanFamilySupport
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort

/**
 * Pure-JVM channel-to-account resolver honoring [PaymentPlatformRegistry.resolveDefaultChannel]:
 * explicit ABC card / payment-method hints route to `"abc"` only when configured, while bare
 * `"农行"` in merchant or memo NEVER hijacks WeChat/Alipay channel routing.
 */
object AccountChannelResolver {
    const val CHANNEL_DEFAULT: String = "default"

    data class ResolvedChannelAccount(
        val channel: String?,
        val account: Account?,
        val matchedByCardTail: Boolean = false,
        val unmatchedCardTail: String? = null,
        val isSpecificBankCard: Boolean = false,
    )

    suspend fun resolve(
        origin: String,
        rawText: String,
        channelDefaultRepo: ChannelDefaultRepositoryPort,
        accountRepo: AccountRepositoryPort,
    ): ResolvedChannelAccount {
        val allDefaults = channelDefaultRepo.getAll()
        val channelMap = allDefaults.associate { it.channel to it.accountId }
        val configuredChannels = channelMap.keys - CHANNEL_DEFAULT
        val isBankNotify = origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)
        val originPkg = origin.substringAfter(':')

        // Priority 1: Explicit 4-digit card tail match against user's own account names/notes.
        val cardHint = BankCardHintExtractor.extract(rawText, originPackage = originPkg)
        var unmatchedTail: String? = null
        if (cardHint?.cardTail != null) {
            val activeAccounts = accountRepo.getAll(includeArchived = false)
            val tailMatched = matchAccountByCardTail(
                accounts = activeAccounts,
                tail = cardHint.cardTail!!,
                cardKind = cardHint.cardKind,
                bankId = cardHint.bankId,
            )
            if (tailMatched != null) {
                return ResolvedChannelAccount(
                    channel = cardHint.channelKey,
                    account = tailMatched,
                    matchedByCardTail = true,
                    unmatchedCardTail = null,
                    isSpecificBankCard = true,
                )
            }
            unmatchedTail = cardHint.cardTail
        }

        // Priority 2: Bank notification origin -> configured bank channel or bank-name account lookup.
        if (isBankNotify) {
            val bankKey = cardHint?.channelKey ?: BankNotificationApp.byPackage(originPkg)?.channelKey
            val mappedBankAccount = bankKey?.let(channelMap::get)
                ?.let { accountRepo.getById(it) }
                ?.takeUnless { it.isArchived }
            if (mappedBankAccount != null) {
                return ResolvedChannelAccount(
                    channel = bankKey,
                    account = mappedBankAccount,
                    matchedByCardTail = false,
                    unmatchedCardTail = unmatchedTail,
                    isSpecificBankCard = true,
                )
            }
            val bankApp = cardHint?.bankId?.let(BankNotificationApp::byId)
                ?: BankNotificationApp.byPackage(originPkg)?.takeUnless { it.isSmsCarrier }
            if (bankApp != null) {
                val activeAccounts = accountRepo.getAll(includeArchived = false)
                val byName = matchAccountByBankName(activeAccounts, bankApp, cardHint?.cardKind ?: BankCardKind.UNKNOWN)
                if (byName != null) {
                    return ResolvedChannelAccount(
                        channel = bankApp.channelKey,
                        account = byName,
                        matchedByCardTail = false,
                        unmatchedCardTail = unmatchedTail,
                        isSpecificBankCard = true,
                    )
                }
            }
            val fallbackDefault = channelMap[CHANNEL_DEFAULT]?.let { accountRepo.getById(it) }?.takeUnless { it.isArchived }
            return ResolvedChannelAccount(
                channel = bankKey,
                account = fallbackDefault,
                matchedByCardTail = false,
                unmatchedCardTail = unmatchedTail,
                isSpecificBankCard = false,
            )
        }

        // Priority 3: Standard screen-capture channel resolution (preserves BUG-ROOT-12 invariants).
        val resolvedChannel = PaymentPlatformRegistry.resolveDefaultChannel(
            origin = origin,
            rawText = rawText,
            configuredChannels = configuredChannels,
        )
        val preferredAccountId = resolvedChannel?.let(channelMap::get) ?: channelMap[CHANNEL_DEFAULT]
        val account = preferredAccountId?.let { accountRepo.getById(it) }?.takeUnless { it.isArchived }
            ?: channelMap[CHANNEL_DEFAULT]?.let { accountRepo.getById(it) }?.takeUnless { it.isArchived }
        return ResolvedChannelAccount(
            channel = resolvedChannel,
            account = account,
            matchedByCardTail = false,
            unmatchedCardTail = unmatchedTail,
            isSpecificBankCard = resolvedChannel == "abc",
        )
    }

    private fun matchAccountByCardTail(
        accounts: List<Account>,
        tail: String,
        cardKind: BankCardKind,
        bankId: String?,
    ): Account? {
        val tailRegex = Regex("(?<!\\d)${Regex.escape(tail)}(?!\\d)")
        val candidates = accounts.filter { !it.isArchived && (tailRegex.containsMatchIn(it.name) || tailRegex.containsMatchIn(it.note)) }
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.single()
        val bankAliases = bankId?.let(BankNotificationApp::byId)?.aliases.orEmpty()
        return candidates.maxWithOrNull(
            compareBy<Account>(
                { scoreCardKind(it, cardKind) },
                { if (bankAliases.any { alias -> it.name.contains(alias) || it.note.contains(alias) }) 1 else 0 },
                { -it.sortOrder },
                { -it.id },
            ),
        )
    }

    private fun matchAccountByBankName(
        accounts: List<Account>,
        bank: BankNotificationApp,
        cardKind: BankCardKind,
    ): Account? {
        val candidates = accounts.filter { acc ->
            !acc.isArchived && bank.aliases.any { alias -> acc.name.contains(alias) || acc.note.contains(alias) }
        }
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.single()
        val kindMatched = candidates.filter { scoreCardKind(it, cardKind) > 0 }
        if (kindMatched.size == 1) return kindMatched.single()
        return candidates.minWithOrNull(compareBy<Account> { it.sortOrder }.thenBy { it.id })
    }

    private fun scoreCardKind(account: Account, cardKind: BankCardKind): Int = when (cardKind) {
        BankCardKind.CREDIT -> if (account.accountType == AccountType.LIABILITY ||
            account.kind.contains("credit", ignoreCase = true) ||
            account.name.contains("信用卡")
        ) 2 else 0
        BankCardKind.DEBIT -> if (account.accountType == AccountType.ASSET &&
            (account.kind.contains("bank", ignoreCase = true) ||
                account.kind.contains("debit", ignoreCase = true) ||
                account.name.contains("储蓄卡") ||
                account.name.contains("借记卡"))
        ) 2 else 0
        BankCardKind.UNKNOWN -> 0
    }
}

/** Internal dedup, refund-matching, and summary helpers shared by [CapturePipelineUseCase]. */
internal object CapturePipelineSupport {
    const val RECENT_DEDUP_LOOKBACK_MS: Long = 24L * 60L * 60L * 1_000L
    const val REFUND_LOOKBACK_MS: Long = 30L * 24L * 60L * 60L * 1_000L

    suspend fun findExistingByScopedIdentity(
        identities: List<TransactionIdentity>,
        identityRepo: IdentityRepositoryPort,
        txRepo: TransactionRepositoryPort,
    ): Transaction? {
        for (id in identities) {
            val txId = identityRepo.findTransactionIdByIdentity(id.scope, id.value) ?: continue
            val existingIds = identityRepo.getByTransactionId(txId)
            if (TransactionIdentities.hasSameScopeConflict(existingIds, identities)) continue
            txRepo.getById(txId)?.let { return it }
        }
        return null
    }

    suspend fun findOriginalExpenseForRefund(
        capture: Capture,
        bill: ParsedBill,
        refund: RefundInfo,
        identities: List<TransactionIdentity>,
        identityRepo: IdentityRepositoryPort,
        txRepo: TransactionRepositoryPort,
    ): Transaction? {
        findExistingByScopedIdentity(identities, identityRepo, txRepo)
            ?.takeIf { it.type == TransactionKind.EXPENSE && it.refundOfId == null }
            ?.let { return it }
        bill.transactionId?.let { txId ->
            txRepo.findByExternalTxId(txId)
                .firstOrNull { it.type == TransactionKind.EXPENSE && it.refundOfId == null }
                ?.let { return it }
        }
        val recent = txRepo.getRecent(
            sinceMs = (bill.occurredAt - REFUND_LOOKBACK_MS).coerceAtLeast(0L),
            limit = 300,
        )
        return recent.firstOrNull { tx ->
            tx.type == TransactionKind.EXPENSE &&
                tx.refundOfId == null &&
                tx.amountCents == refund.originalAmountCents &&
                Money.resolveProvider(tx.origin) == Money.resolveProvider(capture.origin)
        }
    }

    suspend fun mergeIdentitiesSafely(
        txId: Long,
        incoming: List<TransactionIdentity>,
        identityRepo: IdentityRepositoryPort,
    ) {
        if (incoming.isEmpty()) return
        val existing = identityRepo.getByTransactionId(txId)
        val merged = TransactionIdentities.mergeNonConflictingIdentities(existing, incoming)
        if (merged.size > existing.size) {
            identityRepo.upsertAll(txId, merged)
        }
    }

    fun evaluateCrossAppDedup(
        capture: Capture,
        bill: ParsedBill,
        amountCents: Long,
        direction: Direction,
        recentTxs: List<Transaction>,
    ): CrossAppDedupDecision {
        val externalPayments = recentTxs
            .asSequence()
            .filter { tx ->
                tx.reviewState == TransactionReviewState.POSTED &&
                    tx.type == TransactionKind.EXPENSE &&
                    Money.resolveProvider(tx.origin) in CrossAppDedupCoordinator.EXTERNAL_WALLET_PROVIDERS
            }
            .map { tx ->
                ConfirmedExternalPayment(
                    txId = tx.id,
                    provider = tx.origin,
                    amountCents = tx.amountCents,
                    occurredAtMs = tx.occurredAtMs,
                    merchant = tx.merchant,
                    direction = Direction.EXPENSE,
                )
            }
            .toList()
        val incoming = IncomingPostCashierDetection(
            provider = capture.origin,
            amountCents = amountCents,
            occurredAtMs = bill.occurredAt,
            merchant = bill.merchant,
            direction = direction,
            isInternalWalletPayment = MeituanFamilySupport.hasMeituanInternalPaymentHint(capture.text),
        )
        return CrossAppDedupCoordinator.evaluate(incoming, externalPayments)
    }

    fun evaluateBankCrossSource(
        capture: Capture,
        bill: ParsedBill,
        amountCents: Long,
        direction: Direction,
        recentTxs: List<Transaction>,
    ): BankCrossSourceDecision {
        val incomingIsBank = capture.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)
        val recentComparable = recentTxs
            .asSequence()
            .filter { tx ->
                tx.type == TransactionKind.EXPENSE || tx.type == TransactionKind.INCOME
            }
            .map { tx ->
                ConfirmedExternalPayment(
                    txId = tx.id,
                    provider = tx.origin,
                    amountCents = tx.amountCents,
                    occurredAtMs = tx.occurredAtMs,
                    merchant = tx.merchant,
                    direction = if (tx.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE,
                )
            }
            .toList()
        return CrossAppDedupCoordinator.evaluateBankCrossSource(
            incomingIsBankNotification = incomingIsBank,
            incomingOrigin = capture.origin,
            incomingDirection = direction,
            incomingAmountCents = amountCents,
            incomingOccurredAtMs = bill.occurredAt,
            incomingMerchant = bill.merchant,
            recentTransactions = recentComparable,
        )
    }

    fun toExistingBills(transactions: List<Transaction>): List<ExistingBill> =
        transactions
            .asSequence()
            .filter { it.type == TransactionKind.EXPENSE || it.type == TransactionKind.INCOME }
            .map { tx ->
                ExistingBill(
                    id = tx.id,
                    source = tx.source.toCoreSource(),
                    origin = tx.origin,
                    text = "",
                    amountCents = tx.amountCents,
                    direction = if (tx.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE,
                    merchant = tx.merchant,
                    occurredAt = tx.occurredAtMs,
                    transactionId = tx.externalTxId,
                    timeExplicit = tx.timeExplicit,
                )
            }
            .toList()

    suspend fun buildSummary(
        tx: Transaction,
        categoryRepo: CategoryRepositoryPort,
        accountRepo: AccountRepositoryPort,
    ): CapturedTxSummary {
        val categoryName = tx.categoryId?.let { categoryRepo.getById(it)?.name }
            ?: if (tx.type == TransactionKind.TRANSFER) "转账" else ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME
        val accountName = tx.accountId?.let { accountRepo.getById(it)?.name }.orEmpty()
        return CapturedTxSummary(
            transactionId = tx.id,
            uid = tx.uid,
            type = tx.type,
            amountCents = tx.amountCents,
            merchant = tx.merchant,
            categoryName = categoryName,
            accountName = accountName,
            occurredAtMs = tx.occurredAtMs,
            reviewState = tx.reviewState,
            createdAtMs = tx.createdAtMs,
            origin = tx.origin,
        )
    }
}
