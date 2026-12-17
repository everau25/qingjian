/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.platforms

import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentApps

/**
 * Central plugin registry for all 11 isolated [PaymentPlatformRule] implementations.
 * Guarantees 1-to-1 disjoint package-name ownership across every supported payment app.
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

    private val byPackage: Map<String, PaymentPlatformRule>
    private val byApp: Map<PaymentApp, PaymentPlatformRule>

    init {
        val pkgMap = LinkedHashMap<String, PaymentPlatformRule>(allRules.size)
        val appMap = LinkedHashMap<PaymentApp, PaymentPlatformRule>(allRules.size)
        for (rule in allRules) {
            check(pkgMap.put(rule.app.packageName, rule) == null) {
                "Duplicate platform package registration: ${rule.app.packageName}"
            }
            check(appMap.put(rule.app, rule) == null) {
                "Duplicate PaymentApp registration: ${rule.app}"
            }
        }
        check(appMap.size == PaymentApp.entries.size) {
            "Platform registry count (${appMap.size}) must match PaymentApp.entries (${PaymentApp.entries.size})"
        }
        byPackage = pkgMap
        byApp = appMap
    }

    fun ruleFor(packageName: String): PaymentPlatformRule? = byPackage[packageName]

    fun ruleFor(app: PaymentApp): PaymentPlatformRule = requireNotNull(byApp[app])

    fun allPackageNames(): Set<String> = byPackage.keys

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
        if (originPkg in setOf(PaymentApps.MEITUAN, PaymentApps.MEITUAN_WAIMAI, PaymentApps.DIANPING) &&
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
