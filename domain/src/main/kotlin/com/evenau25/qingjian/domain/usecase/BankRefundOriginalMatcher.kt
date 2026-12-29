/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import kotlin.math.abs

internal sealed class NotificationRefundMatchResult {
    data class Matched(val original: Transaction) : NotificationRefundMatchResult()
    data class Duplicate(
        val existing: Transaction,
        val silentMerge: Boolean = true,
        val markBankConfirmed: Boolean = false,
    ) : NotificationRefundMatchResult()
    data object NotFound : NotificationRefundMatchResult()
}

/**
 * Multi-channel notification refund matcher and dual-path silent deduplicator covering
 * Bank/SMS, Alipay, JD, and Pinduoduo refund notifications within the 30-day lookback window.
 */
internal object BankRefundOriginalMatcher {
    const val DUAL_PATH_REFUND_WINDOW_MS: Long = 10L * 60L * 1_000L
    private const val MAX_FUTURE_SKEW_MS: Long = 120_000L

    private val JD_CONFLICTING_PROVIDERS = setOf("taobao", "pinduoduo", "meituan", "meituan_waimai", "dianping", "douyin")
    private val PDD_CONFLICTING_PROVIDERS = setOf("taobao", "jd", "meituan", "meituan_waimai", "dianping", "douyin")
    private val WECHAT_TOKENS = listOf("微信", "零钱", "零钱通", "分付")
    private val ALIPAY_TOKENS = listOf("支付宝", "花呗", "余额宝", "淘宝", "天猫")

    fun isNotificationRefundOrigin(origin: String): Boolean =
        origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)

    fun isWithinDualPathWindow(
        existingRefund: Transaction,
        incomingOccurredAtMs: Long,
        incomingReceivedAtMs: Long,
    ): Boolean = abs(incomingOccurredAtMs - existingRefund.occurredAtMs) <= DUAL_PATH_REFUND_WINDOW_MS ||
        abs(incomingReceivedAtMs - existingRefund.createdAtMs) <= DUAL_PATH_REFUND_WINDOW_MS

    /**
     * Checks whether [linkedRefunds] on a matched root expense already contains either the exact
     * same [incomingRefundId] or a short-window cross-source refund of identical [amountCents]
     * (e.g., JD/Alipay/PDD notification followed 3s..10min later by bank-card refund, or reverse).
     */
    fun findDualPathDuplicateInLinked(
        linkedRefunds: List<Transaction>,
        amountCents: Long,
        incomingOrigin: String,
        incomingRefundId: String?,
        incomingOccurredAtMs: Long,
        incomingReceivedAtMs: Long,
        bankConfirmedRefundIds: Set<Long> = emptySet(),
    ): Transaction? {
        if (incomingRefundId != null) {
            linkedRefunds.firstOrNull { it.externalRefundId == incomingRefundId }?.let { return it }
        }
        val incomingIsBankTier = CrossAppDedupCoordinator.isBankTierOrigin(incomingOrigin)
        return linkedRefunds.firstOrNull { existing ->
            if (incomingIsBankTier && existing.id in bankConfirmedRefundIds) return@firstOrNull false
            existing.amountCents == amountCents &&
                existing.origin != incomingOrigin &&
                isWithinDualPathWindow(existing, incomingOccurredAtMs, incomingReceivedAtMs)
        }
    }

    /** Preserves concrete merchant names from the original expense while allowing JD product titles to upgrade generic placeholders. */
    fun resolveRefundMerchant(capture: Capture, bill: ParsedBill, orig: Transaction): String {
        if (bill.merchant.isBlank()) return orig.merchant
        if (isNotificationRefundOrigin(capture.origin)) {
            if (bill.merchant.endsWith("退款") || !CrossAppDedupCoordinator.isGenericExternalMerchant(orig.merchant)) {
                return orig.merchant.ifBlank { bill.merchant }
            }
        }
        return bill.merchant
    }

    suspend fun matchNotificationRefund(
        capture: Capture,
        bill: ParsedBill,
        refund: RefundInfo,
        recent: List<Transaction>,
        txRepo: TransactionRepositoryPort,
        channelDefaultRepo: ChannelDefaultRepositoryPort?,
        accountRepo: AccountRepositoryPort?,
        identityRepo: IdentityRepositoryPort? = null,
    ): NotificationRefundMatchResult {
        val pkg = capture.origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX)
        val carrier = BankNotificationApp.byPackage(pkg)
        val incomingHint = BankCardHintExtractor.extract(capture.text, originPackage = pkg)
        val incomingTail = incomingHint?.cardTail
        val incomingBankId = incomingHint?.bankId
            ?: carrier?.takeUnless { it.isSmsCarrier || it.isWalletNotify || it.isEcommerceNotify }?.id
        val resolved = if (channelDefaultRepo != null && accountRepo != null) {
            AccountChannelResolver.resolve(capture.origin, capture.text, channelDefaultRepo, accountRepo)
        } else {
            null
        }
        val specificAccId = resolved?.account?.id?.takeIf { resolved.matchedByCardTail || resolved.isSpecificBankCard }
        val accountsById = accountRepo?.getAll(includeArchived = true)?.associateBy { it.id }.orEmpty()

        val scored = ArrayList<Pair<Int, Transaction>>()
        for (tx in recent) {
            if (tx.type != TransactionKind.EXPENSE || tx.refundOfId != null) continue
            if (tx.occurredAtMs > bill.occurredAt + MAX_FUTURE_SKEW_MS) continue
            if (tx.amountCents != refund.refundedCents) continue

            val txAcc = tx.accountId?.let(accountsById::get)
            val txPkg = tx.origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX)
                .takeIf { tx.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX) }
            val txHintText = listOfNotNull(txAcc?.name, txAcc?.note, tx.note)
                .filter(String::isNotBlank)
                .joinToString("\n")
            val txHint = BankCardHintExtractor.extract(txHintText, originPackage = txPkg)
            val txTail = txHint?.cardTail
            if (incomingTail != null && txTail != null && incomingTail != txTail) continue
            val txBankId = txHint?.bankId
                ?: txPkg?.let(BankNotificationApp::byPackage)
                    ?.takeUnless { it.isSmsCarrier || it.isWalletNotify || it.isEcommerceNotify }?.id
            if (incomingBankId != null && txBankId != null && incomingBankId != txBankId) continue

            val tier = computeAffinityTier(
                carrier = carrier,
                capture = capture,
                bill = bill,
                tx = tx,
                txAcc = txAcc,
                specificAccId = specificAccId,
                resolvedAccountId = resolved?.account?.id,
                incomingBankId = incomingBankId,
                txBankId = txBankId,
            ) ?: continue
            scored += tier to tx
        }
        if (scored.isEmpty()) return NotificationRefundMatchResult.NotFound

        scored.sortWith(
            compareBy<Pair<Int, Transaction>>({ it.first }, { -it.second.occurredAtMs }, { -it.second.id }),
        )
        val candidatesWithLinked = scored.map { (_, tx) -> tx to txRepo.getLinkedRefunds(tx.id) }

        // Pass 1: Short-window dual-path / idempotent dedup across ALL matching originals BEFORE
        // allocating to another unrefunded same-amount expense (prevents cross-order double-refunds).
        val incomingIsBankTier = CrossAppDedupCoordinator.isBankTierOrigin(capture.origin)
        for ((_, linked) in candidatesWithLinked) {
            val confirmedIds = if (incomingIsBankTier && identityRepo != null && linked.isNotEmpty()) {
                linked.mapNotNullTo(HashSet()) { ref ->
                    if (CaptureDedupMarkerSupport.hasBankConfirmedMarker(identityRepo.getByTransactionId(ref.id))) {
                        ref.id
                    } else {
                        null
                    }
                }
            } else {
                emptySet()
            }
            val dup = findDualPathDuplicateInLinked(
                linkedRefunds = linked,
                amountCents = refund.refundedCents,
                incomingOrigin = capture.origin,
                incomingRefundId = refund.refundId,
                incomingOccurredAtMs = bill.occurredAt,
                incomingReceivedAtMs = capture.receivedAt,
                bankConfirmedRefundIds = confirmedIds,
            )
            if (dup != null) {
                return NotificationRefundMatchResult.Duplicate(
                    existing = dup,
                    silentMerge = true,
                    markBankConfirmed = incomingIsBankTier && dup.type == TransactionKind.REFUND,
                )
            }
        }

        // Pass 2: Pick highest-affinity / newest root expense with remaining refundable balance.
        for ((tx, linked) in candidatesWithLinked) {
            if (linked.sumOf { it.amountCents } + refund.refundedCents <= tx.amountCents) {
                return NotificationRefundMatchResult.Matched(tx)
            }
        }

        // Pass 3: All matching root expenses are already fully refunded (e.g., T+1 delayed bank refund)
        // -> silently deduplicate instead of surfacing a noisy "累计退款超过原支出金额" error.
        val (firstOrig, firstLinked) = candidatesWithLinked.first()
        val latestRefund = firstLinked.maxByOrNull { it.createdAtMs } ?: firstOrig
        return NotificationRefundMatchResult.Duplicate(latestRefund, silentMerge = true)
    }

    private fun computeAffinityTier(
        carrier: BankNotificationApp?,
        capture: Capture,
        bill: ParsedBill,
        tx: Transaction,
        txAcc: Account?,
        specificAccId: Long?,
        resolvedAccountId: Long?,
        incomingBankId: String?,
        txBankId: String?,
    ): Int? {
        val txProvider = Money.resolveProvider(tx.origin)
        val cardMatched = specificAccId != null && tx.accountId == specificAccId
        return when (carrier) {
            BankNotificationApp.JD_NOTIFY -> {
                if (txProvider in JD_CONFLICTING_PROVIDERS) return null
                val providerMatched = txProvider == "jd"
                val merchantOverlap = hasMerchantOverlap(tx.merchant, bill.merchant)
                val merchantJd = tx.merchant.contains("京东")
                when {
                    merchantOverlap && (cardMatched || providerMatched) -> 0
                    cardMatched && providerMatched -> 1
                    providerMatched || cardMatched -> 2
                    merchantOverlap || merchantJd -> 3
                    else -> null
                }
            }
            BankNotificationApp.PDD_NOTIFY -> {
                if (txProvider in PDD_CONFLICTING_PROVIDERS) return null
                val providerMatched = txProvider == "pinduoduo"
                val merchantPdd = tx.merchant.contains("拼多多")
                val hintWechat = capture.text.contains("退回至您的微") || capture.text.contains("微信")
                val hintAlipay = capture.text.contains("支付宝")
                val walletHintMatch = (hintWechat && isWechatTx(txProvider, txAcc)) ||
                    (hintAlipay && isAlipayEcosystemTx(txProvider, txAcc, tx))
                when {
                    providerMatched || cardMatched -> 0
                    merchantPdd -> 1
                    walletHintMatch -> 2
                    else -> null
                }
            }
            BankNotificationApp.ALIPAY_NOTIFY -> {
                val alipayEco = isAlipayEcosystemTx(txProvider, txAcc, tx)
                if (isWechatTx(txProvider, txAcc) && !alipayEco) return null
                val providerMatched = txProvider == "alipay" || txProvider == "taobao"
                val accountMatched = (resolvedAccountId != null && tx.accountId == resolvedAccountId) || alipayEco
                when {
                    cardMatched || providerMatched -> 0
                    accountMatched -> 1
                    else -> null
                }
            }
            else -> {
                val bankMatch = when {
                    specificAccId != null -> tx.accountId == specificAccId
                    incomingBankId != null && txBankId != null -> txBankId == incomingBankId
                    else -> tx.origin == capture.origin
                }
                if (bankMatch) 0 else null
            }
        }
    }

    private fun isWechatTx(txProvider: String?, txAcc: Account?): Boolean =
        txProvider == "wechat" ||
            txAcc?.kind.equals("wechat", ignoreCase = true) ||
            WECHAT_TOKENS.any { token -> txAcc?.name?.contains(token) == true }

    private fun isAlipayEcosystemTx(txProvider: String?, txAcc: Account?, tx: Transaction): Boolean =
        txProvider == "alipay" ||
            txProvider == "taobao" ||
            txAcc?.kind.equals("alipay", ignoreCase = true) ||
            ALIPAY_TOKENS.any { token ->
                txAcc?.name?.contains(token) == true ||
                    tx.merchant.contains(token) ||
                    tx.note.contains(token)
            }

    private fun hasMerchantOverlap(existingMerchant: String, incomingMerchant: String): Boolean {
        if (CrossAppDedupCoordinator.isGenericExternalMerchant(existingMerchant) ||
            CrossAppDedupCoordinator.isGenericExternalMerchant(incomingMerchant)
        ) {
            return false
        }
        val a = CrossAppDedupCoordinator.normalizeMerchantKey(existingMerchant)
        val b = CrossAppDedupCoordinator.normalizeMerchantKey(incomingMerchant)
        if (a.length < 2 || b.length < 2) return false
        if (a == b) return true
        val minLen = minOf(a.length, b.length)
        return minLen >= 4 && (a.contains(b) || b.contains(a))
    }

    suspend fun prepareRefundCandidate(
        capture: Capture,
        bill: ParsedBill,
        refund: RefundInfo,
        identities: List<TransactionIdentity>,
        eventKey: String?,
        requireReview: Boolean,
        identityRepo: IdentityRepositoryPort,
        txRepo: TransactionRepositoryPort,
        categoryRepo: CategoryRepositoryPort,
        accountRepo: AccountRepositoryPort,
        channelDefaultRepo: ChannelDefaultRepositoryPort? = null,
        captureEventRepo: CaptureEventRepositoryPort? = null,
        runFencedWriteInTx: suspend (suspend () -> Unit) -> Boolean = { block -> block(); true },
    ): CapturePrepOutcome {
        if (refund.originalAmountCents !in 1L..Money.MAX_CENTS ||
            refund.refundedCents !in 1L..refund.originalAmountCents
        ) {
            return CapturePrepOutcome.Skipped("退款金额数据无效")
        }
        val isNotifyRefund = isNotificationRefundOrigin(capture.origin)
        val orig = if (isNotifyRefund) {
            val recent = txRepo.getRecent(
                sinceMs = (bill.occurredAt - CapturePipelineSupport.REFUND_LOOKBACK_MS).coerceAtLeast(0L),
                limit = 300,
            )
            when (
                val match = matchNotificationRefund(
                    capture, bill, refund, recent, txRepo, channelDefaultRepo, accountRepo, identityRepo,
                )
            ) {
                NotificationRefundMatchResult.NotFound -> return CapturePrepOutcome.Skipped("未找到对应的原支出账单")
                is NotificationRefundMatchResult.Duplicate -> {
                    val applied = runFencedWriteInTx {
                        if (match.markBankConfirmed) {
                            CapturePipelineSupport.mergeIdentitiesSafely(
                                match.existing.id, listOf(CaptureDedupMarkerSupport.BANK_CONFIRMED_IDENTITY), identityRepo,
                            )
                        }
                        eventKey?.let { captureEventRepo?.remember(it, capture.receivedAt) }
                    }
                    if (!applied) return CapturePrepOutcome.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
                    return CapturePrepOutcome.DuplicateSkipped(
                        existing = CapturePipelineSupport.buildSummary(match.existing, categoryRepo, accountRepo),
                        silentMerge = match.silentMerge,
                    )
                }
                is NotificationRefundMatchResult.Matched -> match.original
            }
        } else {
            CapturePipelineSupport.findOriginalExpenseForRefund(
                capture, bill, refund, identities, identityRepo, txRepo,
            ) ?: return CapturePrepOutcome.Skipped("未找到对应的原支出账单")
        }
        val existingRefunds = txRepo.getLinkedRefunds(orig.id)
        val existingSum = existingRefunds.sumOf { it.amountCents }

        val delta = when (refund.mode) {
            "single" -> {
                if (refund.refundId != null && existingRefunds.any { it.externalRefundId == refund.refundId }) {
                    return CapturePrepOutcome.DuplicateSkipped(
                        existing = CapturePipelineSupport.buildSummary(orig, categoryRepo, accountRepo),
                        silentMerge = isNotifyRefund,
                    )
                }
                refund.refundedCents
            }
            else -> {
                val computed = refund.refundedCents - existingSum
                if (computed <= 0L) {
                    return CapturePrepOutcome.DuplicateSkipped(
                        CapturePipelineSupport.buildSummary(orig, categoryRepo, accountRepo),
                    )
                }
                computed
            }
        }
        if (existingSum + delta > orig.amountCents) {
            if (isNotifyRefund) {
                val applied = runFencedWriteInTx { eventKey?.let { captureEventRepo?.remember(it, capture.receivedAt) } }
                if (!applied) return CapturePrepOutcome.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
                return CapturePrepOutcome.DuplicateSkipped(
                    existing = CapturePipelineSupport.buildSummary(orig, categoryRepo, accountRepo),
                    silentMerge = true,
                )
            }
            return CapturePrepOutcome.Skipped("累计退款超过原支出金额")
        }

        val catName = orig.categoryId?.let { categoryRepo.getById(it)?.name } ?: "其他"
        val accName = orig.accountId?.let { accountRepo.getById(it)?.name }.orEmpty()
        return CapturePrepOutcome.Ready(
            PendingCaptureCandidate(
                eventKey = eventKey,
                capture = capture,
                bill = bill,
                ledgerId = orig.ledgerId,
                type = TransactionKind.REFUND,
                amountCents = delta,
                categoryId = orig.categoryId,
                categoryName = catName,
                accountId = orig.accountId,
                accountName = accName,
                merchant = resolveRefundMerchant(capture, bill, orig),
                note = "自动关联退款",
                occurredAtMs = bill.occurredAt,
                timeExplicit = bill.timeExplicit,
                reviewState = if (requireReview || !bill.reliable || orig.reviewState == TransactionReviewState.REVIEW) {
                    TransactionReviewState.REVIEW
                } else {
                    TransactionReviewState.POSTED
                },
                refundOfId = orig.id,
                externalRefundId = refund.refundId,
                identities = identities,
            ),
        )
    }

    suspend fun resolveRefundCommitInTx(
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
        txRepo: TransactionRepositoryPort,
        categoryRepo: CategoryRepositoryPort,
        accountRepo: AccountRepositoryPort,
        captureEventRepo: CaptureEventRepositoryPort,
    ): RefundCommitDecision {
        val refundOfId = candidate.refundOfId
            ?: return RefundCommitDecision.EarlyReturn(CaptureIngestResult.Skipped("原支出账单已不存在"))
        val orig = txRepo.getById(refundOfId)
            ?: return RefundCommitDecision.EarlyReturn(CaptureIngestResult.Skipped("原支出账单已不存在"))
        val refundParentIsReview = orig.reviewState == TransactionReviewState.REVIEW
        val refundOriginalCategoryId = orig.categoryId
        val isNotifyRefund = isNotificationRefundOrigin(candidate.capture.origin)
        val existingRefunds = txRepo.getLinkedRefunds(orig.id)
        val latestExistingSum = existingRefunds.sumOf { it.amountCents }
        val refundInfo = candidate.bill.refund
        val refundAmount = when {
            overrides?.amountCents != null -> overrides.amountCents
            refundInfo != null && refundInfo.mode == "cumulative" -> refundInfo.refundedCents - latestExistingSum
            else -> candidate.amountCents
        }
        val dupLinked = if (isNotifyRefund) {
            findDualPathDuplicateInLinked(
                linkedRefunds = existingRefunds,
                amountCents = refundAmount,
                incomingOrigin = candidate.capture.origin,
                incomingRefundId = candidate.externalRefundId,
                incomingOccurredAtMs = candidate.occurredAtMs,
                incomingReceivedAtMs = candidate.capture.receivedAt,
            )
        } else {
            candidate.externalRefundId?.let { extId -> existingRefunds.firstOrNull { it.externalRefundId == extId } }
        }
        if (dupLinked != null) {
            candidate.eventKey?.let { captureEventRepo.remember(it, candidate.capture.receivedAt) }
            return RefundCommitDecision.EarlyReturn(
                CaptureIngestResult.DuplicateSkipped(
                    existing = CapturePipelineSupport.buildSummary(dupLinked, categoryRepo, accountRepo),
                    silentMerge = isNotifyRefund,
                ),
            )
        }
        if (refundAmount <= 0L || latestExistingSum + refundAmount > orig.amountCents) {
            candidate.eventKey?.let { captureEventRepo.remember(it, candidate.capture.receivedAt) }
            return RefundCommitDecision.EarlyReturn(
                CaptureIngestResult.DuplicateSkipped(
                    existing = CapturePipelineSupport.buildSummary(orig, categoryRepo, accountRepo),
                    silentMerge = isNotifyRefund,
                ),
            )
        }
        return RefundCommitDecision.Proceed(
            amountCents = refundAmount,
            parentIsReview = refundParentIsReview,
            originalCategoryId = refundOriginalCategoryId,
        )
    }
}
