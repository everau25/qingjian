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
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The namespace belongs to the issuer of an identifier, never to the merchant name. */
@Serializable
data class TransactionIdentity(val scope: String, val value: String)

/**
 * Pure-JVM scoped transaction identity extraction, validation, conflict detection,
 * non-conflicting merge, and JSON serialization (zero `org.json` dependency).
 */
object TransactionIdentities {
    /** Internal status markers persisted in `transaction_identities` without acting as dedup lookup keys. */
    const val BANK_CONFIRMED_SCOPE: String = "bank_confirmed"
    const val BANK_CONFIRMED_VALUE: String = "confirmed"
    const val EXPLICIT_NON_BANK_SCOPE: String = "explicit_non_bank"
    const val EXPLICIT_NON_BANK_VALUE: String = "confirmed"

    private val internalMarkerScopes: Set<String> = setOf(
        BANK_CONFIRMED_SCOPE,
        EXPLICIT_NON_BANK_SCOPE,
    )

    private val json = Json { ignoreUnknownKeys = false }

    private val reservedLabels = Regex(
        "(?:商户\\s*(?:交易号|交易单号|订单号|订单编号)|原\\s*(?:交易号|交易单号|订单号|订单编号))\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{3,159})",
    )
    private val packageName = Regex("[A-Za-z0-9_.]+")
    private val paymentScopes: Set<String>
        get() = PaymentPlatformRegistry.externalWalletProviders
    private val knownProviderScopes: Set<String>
        get() = PaymentPlatformRegistry.knownProviderScopes
    private val legacyScopeAliases: Map<String, List<String>> = mapOf(
        "taobao" to listOf("app:${PaymentApps.TAOBAO}"),
        "meituan" to listOf("app:${PaymentApps.MEITUAN}"),
        "pinduoduo" to listOf("app:${PaymentApps.PINDUODUO}"),
    )
    private val legacyAliasToCanonical: Map<String, String> = mapOf(
        "app:${PaymentApps.TAOBAO}" to "taobao",
        "app:${PaymentApps.MEITUAN}" to "meituan",
        "app:${PaymentApps.PINDUODUO}" to "pinduoduo",
    )
    private val issuerPrefixes = listOf("商户", "原", "支付宝", "微信", "微信支付", "淘宝", "美团", "大众点评", "拼多多")
    private val explicitLabels = listOf(
        "alipay" to Regex("(?:支付宝\\s*交易号|支付宝\\s*交易单号)\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{3,159})"),
        "wechat" to Regex("(?:微信\\s*支付单号|微信\\s*交易号|微信\\s*交易单号)\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{3,159})"),
        "taobao" to Regex("(?:淘宝\\s*订单号|淘宝\\s*订单编号)\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{3,159})"),
        "meituan" to Regex("(?:美团\\s*订单号|美团\\s*订单编号)\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{3,159})"),
        "pinduoduo" to Regex("(?:拼多多\\s*订单号|拼多多\\s*订单编号)\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{3,159})"),
    )
    private val paymentLabel = Regex("(?:(?<![\\p{L}\\p{N}_])(?:交易号|交易单号))\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{3,159})")
    private val orderLabel = Regex("(?:(?<![\\p{L}\\p{N}_])(?:订单编号|订单号码|订单号))\\s*[:：]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{3,159})")

    fun isInternalMarkerScope(scope: String): Boolean = scope in internalMarkerScopes

    /**
     * Single source of truth filtering out internal status markers (such as `bank_confirmed/confirmed`
     * and `explicit_non_bank/confirmed`) before any dedup lookup, in-batch seen-set insertion, or
     * duplicate-parent matching.
     * Persisted markers remain intact for storage, backup export/restore, and direct per-tx status checks.
     */
    fun dedupIdentities(identities: Collection<TransactionIdentity>): List<TransactionIdentity> =
        identities.filterNot { isInternalMarkerScope(it.scope) }

    fun validScope(scope: String): Boolean = isInternalMarkerScope(scope) ||
        scope in knownProviderScopes ||
        (scope.startsWith("app:") && scope.length <= 200 &&
            packageName.matches(scope.removePrefix("app:")) &&
            CapturePrivacy.manualPackageAllowed(scope.removePrefix("app:")))

    fun valid(id: TransactionIdentity): Boolean =
        validScope(id.scope) && id.value.length in 4..160 && id.value.all { it.isLetterOrDigit() || it in "-_" }

    /**
     * Maps historical explicit-label scopes (`"app:com.taobao.taobao"`, `"app:com.sankuai.meituan"`)
     * to their canonical provider scope (`"taobao"`, `"meituan"`) while leaving other scopes intact.
     */
    fun canonicalScope(scope: String): String = legacyAliasToCanonical[scope] ?: scope

    /**
     * Returns all persisted scopes equivalent to [scope] (canonical first, then any historical alias)
     * so exact dedup remains compatible with identities written prior to scope canonicalization.
     * Internal marker scopes never act as lookup keys and return an empty list.
     */
    fun lookupScopes(scope: String): List<String> {
        if (isInternalMarkerScope(scope)) return emptyList()
        val canonical = canonicalScope(scope)
        val aliases = legacyScopeAliases[canonical]
        return if (aliases == null) listOf(canonical) else buildList(1 + aliases.size) {
            add(canonical)
            addAll(aliases)
        }
    }

    /**
     * Returns true iff any scope present in both collections carries two distinct identifier values,
     * proving that the two identity sets belong to genuinely different real transactions.
     */
    fun hasSameScopeConflict(
        left: Collection<TransactionIdentity>,
        right: Collection<TransactionIdentity>,
    ): Boolean {
        val leftByScope = left.groupBy { canonicalScope(it.scope) }
        return right.any { incoming ->
            leftByScope[canonicalScope(incoming.scope)]?.any { it.value != incoming.value } == true
        }
    }

    /**
     * Merges [incoming] identities into [existing] ONLY when there is zero same-scope conflict.
     * On any same-scope conflict, returns [existing] deduplicated and completely unchanged.
     */
    fun mergeNonConflictingIdentities(
        existing: List<TransactionIdentity>,
        incoming: List<TransactionIdentity>,
    ): List<TransactionIdentity> {
        val cleanExisting = existing.filter(::valid).distinct()
        val cleanIncoming = incoming.filter(::valid).distinct()
        if (cleanIncoming.isEmpty()) return cleanExisting
        if (hasSameScopeConflict(cleanExisting, cleanIncoming)) return cleanExisting
        // Also ensure incoming itself does not introduce conflicting values within the same canonical scope.
        if (cleanIncoming.groupBy { canonicalScope(it.scope) }.any { (_, values) ->
                values.map { it.value }.distinct().size > 1
            }
        ) {
            return cleanExisting
        }
        return (cleanExisting + cleanIncoming).distinct()
    }

    fun encode(ids: List<TransactionIdentity>): String {
        val distinct = ids.distinct()
        distinct.forEach { require(valid(it)) { "无效交易标识：${it.scope}" } }
        require(distinct.groupBy { canonicalScope(it.scope) }.all { (_, values) ->
            values.map { it.value }.distinct().size == 1
        }) { "同域交易标识冲突" }
        return json.encodeToString(distinct)
    }

    fun decode(text: String): List<TransactionIdentity> {
        val trimmed = text.trim()
        if (trimmed == "[]") return emptyList()
        val decoded = json.decodeFromString<List<TransactionIdentity>>(trimmed)
        require(decoded.size <= 16) { "交易标识过多" }
        val distinct = decoded.distinct()
        distinct.forEach { require(valid(it)) { "无效交易标识：${it.scope}" } }
        require(distinct.groupBy { canonicalScope(it.scope) }.all { (_, values) ->
            values.map { it.value }.distinct().size == 1
        }) { "同域交易标识冲突" }
        return distinct
    }

    fun from(capture: Capture, bill: ParsedBill): List<TransactionIdentity> {
        val result = mutableListOf<TransactionIdentity>()
        val reserved = mutableSetOf<String>()
        fun labelled(pattern: Regex, scope: String, generic: Boolean = false) {
            pattern.findAll(capture.text).forEach {
                if (generic && issuerPrefixBefore(capture.text, it.range.first)) return@forEach
                result.add(TransactionIdentity(scope, it.groupValues[1]))
            }
        }
        explicitLabels.forEach { (scope, pattern) -> labelled(pattern, scope) }
        reservedLabels.findAll(capture.text).forEach { reserved.add(it.groupValues[1]) }
        val scope = DuplicateDetector.identityScope(capture)
        if (scope != null && validScope(scope)) {
            labelled(if (scope in paymentScopes) paymentLabel else orderLabel, scope, generic = true)
            bill.transactionId?.takeIf { value -> value !in reserved && result.none { it.value == value } }
                ?.let { result.add(TransactionIdentity(scope, it)) }
        }
        // Ambiguous OCR never establishes a namespace link.
        return result.filter(::valid).distinct().groupBy { it.scope }.values.filter { it.size == 1 }.flatten()
    }

    private fun issuerPrefixBefore(text: String, offset: Int): Boolean {
        var end = offset
        while (end > 0 && text[end - 1].isWhitespace()) end--
        return issuerPrefixes.any { prefix ->
            end >= prefix.length && text.regionMatches(end - prefix.length, prefix, 0, prefix.length)
        }
    }
}
