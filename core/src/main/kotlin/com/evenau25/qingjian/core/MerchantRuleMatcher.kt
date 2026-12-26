/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import java.util.Locale

enum class MerchantMatchMode {
    EXACT_MERCHANT,
    CONTAINS_KEYWORD,
}

/** Pure-JVM rule projection evaluated by [MerchantRuleMatcher]. */
data class MerchantRuleCandidate(
    val id: Long,
    val direction: Direction,
    val matchMode: MerchantMatchMode,
    val patternNormalized: String,
    val categoryId: Long?,
    val accountId: Long?,
    val isAutoLearned: Boolean,
    val hitCount: Int = 1,
    val updatedAtMs: Long = 0L,
)

/**
 * Pure-JVM offline merchant normalization & rule priority matcher.
 *
 * Priority order:
 * 1. User-created (`isAutoLearned == false`) `EXACT_MERCHANT`
 * 2. User-created (`isAutoLearned == false`) `CONTAINS_KEYWORD` (longest pattern wins)
 * 3. Auto-learned (`isAutoLearned == true`) `EXACT_MERCHANT`
 * 4. Auto-learned (`isAutoLearned == true`) `CONTAINS_KEYWORD` (longest pattern wins)
 */
object MerchantRuleMatcher {
    private val branchSuffixRegex = Regex("[（(][^（）()]{1,24}[)）]\\s*$")
    private val noiseCharsRegex = Regex("[\\s·•:：()（）\\-—_.,，。!！/\\\\]+")
    private val digitsOnlyRegex = Regex("^[0-9]+$")
    private val nonLearnableMerchants = setOf(
        "微信支出", "微信消费", "微信收入", "微信转账", "微信转账收款", "微信二维码收款", "微信收款", "微信支付",
        "支付宝支出", "支付宝消费", "支付宝收入", "支付宝收款", "支付宝收钱码收款", "支付宝",
        "银行短信消费", "银行短信入账", "农业银行支出", "农业银行收入",
        "支出记账", "收入记账", "账户互转", "信用卡还款", "信用卡/信用还款",
    )

    /** Normalizes a merchant or keyword into a canonical key (strips branch suffix, casing, and punctuation). */
    fun normalizeMerchantKey(raw: String): String {
        val base = normalize(raw).trim()
        if (base.isEmpty()) return ""
        val withoutBranch = branchSuffixRegex.replace(base, "").trim().ifEmpty { base }
        return withoutBranch
            .lowercase(Locale.ROOT)
            .replace(noiseCharsRegex, "")
            .trim()
    }

    /** Normalizes a user-entered keyword cleanly without stripping parenthesized text. */
    fun normalizeKeywordKey(raw: String): String =
        normalize(raw)
            .trim()
            .lowercase(Locale.ROOT)
            .replace(noiseCharsRegex, "")
            .trim()

    /**
     * Returns `true` only when [merchant] is a concrete, non-generic business/payee name safe
     * to auto-learn (prevents polluting rules with `微信支出`, `美团平台商户`, `农业银行信用卡消费`, etc.).
     */
    fun isLearnableMerchant(merchant: String): Boolean {
        val trimmed = normalize(merchant).trim()
        if (trimmed.length < 2 || trimmed.length > 60) return false
        if (trimmed in nonLearnableMerchants) return false
        if (CrossAppDedupCoordinator.isGenericExternalMerchant(trimmed)) return false
        val key = normalizeMerchantKey(trimmed)
        if (key.length < 2 || digitsOnlyRegex.matches(key)) return false
        if (CrossAppDedupCoordinator.isGenericExternalMerchant(key)) return false
        return true
    }

    fun matchBestRule(
        direction: Direction,
        merchant: String,
        rules: List<MerchantRuleCandidate>,
    ): MerchantRuleCandidate? {
        if (merchant.isBlank() || rules.isEmpty()) return null
        val merchantKey = normalizeMerchantKey(merchant)
        val rawKeywordKey = normalizeKeywordKey(merchant)
        if (merchantKey.isEmpty() && rawKeywordKey.isEmpty()) return null

        val matching = rules.filter { rule ->
            if (rule.direction != direction || rule.patternNormalized.isBlank()) return@filter false
            if (rule.categoryId == null && rule.accountId == null) return@filter false
            when (rule.matchMode) {
                MerchantMatchMode.EXACT_MERCHANT ->
                    rule.patternNormalized == merchantKey || rule.patternNormalized == rawKeywordKey
                MerchantMatchMode.CONTAINS_KEYWORD ->
                    (merchantKey.isNotEmpty() && merchantKey.contains(rule.patternNormalized)) ||
                        (rawKeywordKey.isNotEmpty() && rawKeywordKey.contains(rule.patternNormalized))
            }
        }
        if (matching.isEmpty()) return null

        return matching.maxWithOrNull(
            compareBy<MerchantRuleCandidate>(
                { priorityTier(it) },
                { it.patternNormalized.length },
                { it.hitCount },
                { it.updatedAtMs },
                { it.id },
            ),
        )
    }

    private fun priorityTier(rule: MerchantRuleCandidate): Int = when {
        !rule.isAutoLearned && rule.matchMode == MerchantMatchMode.EXACT_MERCHANT -> 4
        !rule.isAutoLearned && rule.matchMode == MerchantMatchMode.CONTAINS_KEYWORD -> 3
        rule.isAutoLearned && rule.matchMode == MerchantMatchMode.EXACT_MERCHANT -> 2
        else -> 1
    }
}
