/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.PaymentSubChannel
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort

/**
 * Pure-JVM channel-to-account resolver honoring [PaymentPlatformRegistry.resolveDefaultChannel]:
 * explicit ABC card / payment-method hints route to `"abc"` only when configured, while bare
 * `"农行"` in merchant or memo NEVER hijacks WeChat/Alipay channel routing.
 */
object AccountChannelResolver {
    const val CHANNEL_DEFAULT: String = "default"
    private const val CHANNEL_WECHAT: String = "wechat"
    private const val CHANNEL_ALIPAY: String = "alipay"
    private val WECHAT_NAME_KEYWORDS: List<String> = listOf("微信", "零钱")
    private val WECHAT_SUBCHANNEL_EXCLUDES: List<String> = listOf("零钱通", "分付")
    private val ALIPAY_NAME_KEYWORDS: List<String> = listOf("支付宝")
    private val ALIPAY_SUBCHANNEL_EXCLUDES: List<String> = listOf("花呗", "余额宝")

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
        val cardTail = cardHint?.cardTail
        if (cardHint != null && cardTail != null) {
            val activeAccounts = accountRepo.getAll(includeArchived = false)
            val tailMatched = matchAccountByCardTail(
                accounts = activeAccounts,
                tail = cardTail,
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
            unmatchedTail = cardTail
        }

        // Priority 1.5: Explicit non-tail sub-channel routing (花呗/余额宝/零钱通/分付/白条/美团月付/抖音月付).
        // Matches configured binding or existing user account name/note; NEVER auto-creates new accounts.
        val subChannel = SubChannelResolver.extract(rawText)
        if (subChannel != null) {
            val mappedSub = channelMap[subChannel.channelKey]
                ?.let { accountRepo.getById(it) }
                ?.takeUnless { it.isArchived }
            val matchedSub = mappedSub ?: matchAccountBySubChannel(
                accounts = accountRepo.getAll(includeArchived = false),
                subChannel = subChannel,
            )
            if (matchedSub != null) {
                return ResolvedChannelAccount(
                    channel = subChannel.channelKey,
                    account = matchedSub,
                    matchedByCardTail = false,
                    unmatchedCardTail = unmatchedTail,
                    isSpecificBankCard = true,
                )
            }
        }

        // Priority 2: Bank / wallet notification origin -> configured channel or bank-name account lookup.
        if (isBankNotify) {
            val originCarrier = BankNotificationApp.byPackage(originPkg)
            val isRealBankOrigin = originCarrier != null && !originCarrier.isSmsCarrier &&
                !originCarrier.isWalletNotify && !originCarrier.isEcommerceNotify
            val bankKey = cardHint?.channelKey ?: originCarrier?.channelKey
            val mappedBankAccount = bankKey?.let(channelMap::get)
                ?.let { accountRepo.getById(it) }
                ?.takeUnless { it.isArchived }
            if (mappedBankAccount != null) {
                return ResolvedChannelAccount(
                    channel = bankKey,
                    account = mappedBankAccount,
                    matchedByCardTail = false,
                    unmatchedCardTail = unmatchedTail,
                    isSpecificBankCard = isRealBankOrigin || cardHint?.bankId != null,
                )
            }
            val bankApp = cardHint?.bankId?.let(BankNotificationApp::byId)
                ?: originCarrier?.takeUnless { it.isSmsCarrier || it.isWalletNotify || it.isEcommerceNotify }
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
            val walletChannel = bankKey?.takeIf { it == CHANNEL_WECHAT || it == CHANNEL_ALIPAY }
                ?: originCarrier?.takeIf { it.isWalletNotify }?.channelKey
            if (walletChannel != null) {
                val walletFallback = matchAccountByWalletChannel(
                    accounts = accountRepo.getAll(includeArchived = false),
                    channel = walletChannel,
                )
                if (walletFallback != null) {
                    return ResolvedChannelAccount(
                        channel = bankKey ?: walletChannel,
                        account = walletFallback,
                        matchedByCardTail = false,
                        unmatchedCardTail = unmatchedTail,
                        isSpecificBankCard = false,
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
        val mappedAccount = resolvedChannel?.let(channelMap::get)
            ?.let { accountRepo.getById(it) }
            ?.takeUnless { it.isArchived }
        val abcFallbackAccount = if (mappedAccount == null && resolvedChannel == "abc") {
            matchAccountByBankName(
                accounts = accountRepo.getAll(includeArchived = false),
                bank = BankNotificationApp.ABC,
                cardKind = cardHint?.cardKind ?: BankCardKind.UNKNOWN,
            )
        } else {
            null
        }
        val walletFallbackAccount = if (
            mappedAccount == null &&
            (resolvedChannel == CHANNEL_WECHAT || resolvedChannel == CHANNEL_ALIPAY)
        ) {
            matchAccountByWalletChannel(
                accounts = accountRepo.getAll(includeArchived = false),
                channel = resolvedChannel,
            )
        } else {
            null
        }
        val matchedSpecificAbc = resolvedChannel == "abc" && (mappedAccount != null || abcFallbackAccount != null)
        val account = mappedAccount
            ?: abcFallbackAccount
            ?: walletFallbackAccount
            ?: channelMap[CHANNEL_DEFAULT]?.let { accountRepo.getById(it) }?.takeUnless { it.isArchived }
        return ResolvedChannelAccount(
            channel = resolvedChannel,
            account = account,
            matchedByCardTail = false,
            unmatchedCardTail = unmatchedTail,
            isSpecificBankCard = matchedSpecificAbc,
        )
    }

    private fun matchAccountByWalletChannel(
        accounts: List<Account>,
        channel: String,
    ): Account? {
        val active = accounts.filterNot { it.isArchived }
        if (active.isEmpty()) return null

        val byKind = active.filter { it.kind.trim().equals(channel, ignoreCase = true) }
        if (byKind.isNotEmpty()) {
            return byKind.minWithOrNull(
                compareBy<Account>(
                    { if (it.accountType == AccountType.ASSET) 0 else 1 },
                    { it.sortOrder },
                    { it.id },
                ),
            )
        }

        val (keywords, excludedSubTokens) = when (channel) {
            CHANNEL_WECHAT -> WECHAT_NAME_KEYWORDS to WECHAT_SUBCHANNEL_EXCLUDES
            CHANNEL_ALIPAY -> ALIPAY_NAME_KEYWORDS to ALIPAY_SUBCHANNEL_EXCLUDES
            else -> return null
        }
        val byName = active.filter { acc ->
            acc.accountType == AccountType.ASSET &&
                keywords.any { kw -> acc.name.contains(kw) } &&
                excludedSubTokens.none { sub -> acc.name.contains(sub) }
        }
        return byName.minWithOrNull(compareBy<Account> { it.sortOrder }.thenBy { it.id })
    }

    private fun matchAccountBySubChannel(
        accounts: List<Account>,
        subChannel: PaymentSubChannel,
    ): Account? {
        val candidates = accounts.filter { acc ->
            !acc.isArchived && subChannel.aliases.any { alias -> acc.name.contains(alias) || acc.note.contains(alias) }
        }
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.single()
        return candidates.maxWithOrNull(
            compareBy<Account>(
                {
                    if (subChannel.preferLiability && it.accountType == AccountType.LIABILITY) 2
                    else if (!subChannel.preferLiability && it.accountType == AccountType.ASSET) 2
                    else 0
                },
                { -it.sortOrder },
                { -it.id },
            ),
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
