/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.platforms

import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentApps
import java.util.Collections

/**
 * Central plugin registry for all 11 isolated [PaymentPlatformRule] implementations.
 * Guarantees 1-to-1 disjoint package-name ownership across every supported payment app
 * and serves as the SSOT for platform metadata derived by `:core` and `:app` consumers.
 */
object PaymentPlatformRegistry {
    val allRules: List<PaymentPlatformRule> = listOf(
        WechatPlatformRule,
        AlipayPlatformRule,
        TaobaoPlatformRule,
        MeituanPlatformRule,
        MeituanWaimaiPlatformRule,
        DianpingPlatformRule,
        PddPlatformRule,
        JdPlatformRule,
        DouyinPlatformRule,
        DouyinMallPlatformRule,
        AbcBankPlatformRule,
    )

    /** Generic cross-platform payment/cashier/transfer/QR glob tokens (zero browsing/menu/home/chat tokens). */
    private val sharedWakeActivityTokens: List<String> = listOf(
        "*Cash*",
        "*Cashier*",
        "*Pay*",
        "*wxpay*",
        "*SchemeLauncher*",
        "*Transfer*",
        "*Payee*",
        "*WebView*",
        "*WebActivity*",
        "*Qr*",
        "*QR*",
        "*Counter*",
    )

    private val byPackage: Map<String, PaymentPlatformRule>
    private val byApp: Map<PaymentApp, PaymentPlatformRule>

    /** E-commerce / local-life package names (Taobao, Meituan family, PDD, JD, Douyin/Mall). */
    val ecommercePackages: Set<String>

    /** Meituan-ecosystem package names (Meituan, Meituan Waimai, Dianping). */
    val meituanFamilyPackages: Set<String>

    /** External wallet provider scopes (`wechat`, `alipay`). */
    val externalWalletProviders: Set<String>

    /** Merchant provider scopes participating in 120s post-cashier cross-app dedup. */
    val postCashierDedupProviders: Set<String>

    /** All canonical provider scopes across registered payment platforms. */
    val knownProviderScopes: Set<String>

    private val wakeActivityTokens: List<String>
    private val classPrefixesBySpecificity: List<Pair<String, String>>

    init {
        val pkgMap = LinkedHashMap<String, PaymentPlatformRule>(allRules.size)
        val appMap = LinkedHashMap<PaymentApp, PaymentPlatformRule>(allRules.size)
        val ecom = LinkedHashSet<String>()
        val meituan = LinkedHashSet<String>()
        val wallets = LinkedHashSet<String>()
        val dedupMerchants = LinkedHashSet<String>()
        val scopes = LinkedHashSet<String>()
        val seenClassPrefixes = HashSet<String>()
        val rawClassPrefixes = ArrayList<Pair<String, String>>(32)
        val wakeTokens = LinkedHashSet<String>(64)

        for (rule in allRules) {
            val pkg = rule.app.packageName
            check(pkgMap.put(pkg, rule) == null) {
                "Duplicate platform package registration: $pkg"
            }
            check(appMap.put(rule.app, rule) == null) {
                "Duplicate PaymentApp registration: ${rule.app}"
            }
            val scope = rule.identityScope
            check(scope.isNotBlank()) { "Blank identityScope for ${rule.app}" }
            scopes.add(scope)
            if (rule.isEcommerce) ecom.add(pkg)
            if (rule.isMeituanFamily) meituan.add(pkg)
            if (rule.isExternalWallet) wallets.add(scope)
            if (rule.participatesInPostCashierDedup) dedupMerchants.add(scope)
            check(rule.inferredClassPrefixes.isNotEmpty()) {
                "Empty inferredClassPrefixes for ${rule.app}"
            }
            for (prefix in rule.inferredClassPrefixes) {
                check(prefix.endsWith(".")) {
                    "Inferred class prefix must end with '.': $prefix (${rule.app})"
                }
                check(seenClassPrefixes.add(prefix)) {
                    "Duplicate inferred class prefix registration: $prefix"
                }
                rawClassPrefixes.add(prefix to pkg)
            }
            wakeTokens.addAll(rule.wakeActivityTokens)
        }
        check(appMap.size == PaymentApp.entries.size) {
            "Platform registry count (${appMap.size}) must match PaymentApp.entries (${PaymentApp.entries.size})"
        }
        wakeTokens.addAll(sharedWakeActivityTokens)

        byPackage = Collections.unmodifiableMap(pkgMap)
        byApp = Collections.unmodifiableMap(appMap)
        ecommercePackages = Collections.unmodifiableSet(ecom)
        meituanFamilyPackages = Collections.unmodifiableSet(meituan)
        externalWalletProviders = Collections.unmodifiableSet(wallets)
        postCashierDedupProviders = Collections.unmodifiableSet(dedupMerchants)
        knownProviderScopes = Collections.unmodifiableSet(scopes)
        wakeActivityTokens = Collections.unmodifiableList(wakeTokens.toList())
        // Longest prefix first so `com.sankuai.meituan.takeoutnew.` ALWAYS beats `com.sankuai.meituan.`.
        classPrefixesBySpecificity = Collections.unmodifiableList(
            rawClassPrefixes.sortedByDescending { it.first.length },
        )
    }

    fun ruleFor(packageName: String): PaymentPlatformRule? = byPackage[packageName]

    fun ruleFor(app: PaymentApp): PaymentPlatformRule = requireNotNull(byApp[app])

    fun allPackageNames(): Set<String> = byPackage.keys

    /**
     * Returns all `logcat -b events` shell wildcard patterns for [packageName]:
     * the package's own `*<packageName>*` glob followed by any platform-specific SDK patterns.
     */
    fun streamPackagePatternsFor(packageName: String): List<String> {
        if (packageName.isBlank()) return emptyList()
        val extra = ruleFor(packageName)?.streamPackagePatterns.orEmpty()
        return buildList(1 + extra.size) {
            add("*$packageName*")
            for (pattern in extra) {
                if (pattern !in this) add(pattern)
            }
        }
    }

    /** Returns the distinct set of focused payment/cashier/receipt wake glob tokens across all platforms. */
    fun allWakeActivityTokens(): List<String> = wakeActivityTokens

    /** Infers the owning supported payment package for a slashless Activity class name (longest prefix wins). */
    fun inferPackageForClass(className: String): String? {
        if (className.isBlank()) return null
        return classPrefixesBySpecificity
            .firstOrNull { (prefix, _) -> className.startsWith(prefix) }
            ?.second
    }

    /** True when [activity] is a rapid post-capture cashier bounce-back surface for [packageName]. */
    fun isPostCaptureBounceActivity(packageName: String, activity: String): Boolean =
        ruleFor(packageName)?.isPostCaptureBounceActivity(activity) ?: false

    /**
     * Resolves the default payment account channel (`"wechat"`, `"alipay"`, `"abc"`, `"meituan"`)
     * from the capture origin and OCR text without letting bare "农行" in merchant/memo hijack WeChat/Alipay.
     */
    fun resolveDefaultChannel(
        origin: String,
        rawText: String,
        configuredChannels: Set<String> = emptySet(),
    ): String? {
        val originPkg = origin.substringAfter(':')
        if (originPkg == PaymentApps.ABC_BANK) return "abc"
        if ("abc" in configuredChannels && AbcBankPlatformRule.hasAbcPaymentHint(rawText)) return "abc"
        if (originPkg in meituanFamilyPackages &&
            "meituan" in configuredChannels &&
            MeituanFamilySupport.hasMeituanInternalPaymentHint(rawText)
        ) {
            return "meituan"
        }
        return when (originPkg) {
            PaymentApps.WECHAT -> "wechat"
            PaymentApps.ALIPAY -> "alipay"
            else -> null
        }
    }
}
