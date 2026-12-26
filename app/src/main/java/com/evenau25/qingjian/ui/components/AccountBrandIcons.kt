/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Immutable
import com.evenau25.qingjian.R
import com.evenau25.qingjian.domain.model.Account
import java.util.Locale

/** Grouping tabs for selecting an account brand vector or illustrated general account icon. */
enum class AccountIconCategory(val label: String) {
    PAYMENT_PLATFORM("支付平台"),
    BANK("主流银行"),
    GENERAL("通用账户"),
}

/** Single source of truth describing a built-in payment platform, bank, or illustrated account icon. */
@Immutable
data class AccountBrandSpec(
    val iconKey: String,
    val displayName: String,
    val category: AccountIconCategory,
    @DrawableRes val drawableRes: Int,
    val isIllustratedWebp: Boolean,
    val defaultColorHex: String,
    val needsLightTrayInDark: Boolean,
    val nameAliases: List<String> = emptyList(),
)

private fun vectorBrand(
    iconKey: String,
    displayName: String,
    category: AccountIconCategory,
    @DrawableRes drawableRes: Int,
    colorHex: String,
    vararg aliases: String,
): AccountBrandSpec = AccountBrandSpec(
    iconKey = iconKey,
    displayName = displayName,
    category = category,
    drawableRes = drawableRes,
    isIllustratedWebp = false,
    defaultColorHex = colorHex,
    needsLightTrayInDark = true,
    nameAliases = aliases.toList(),
)

private fun generalArtwork(
    iconKey: String,
    displayName: String,
    @DrawableRes drawableRes: Int,
    colorHex: String,
    vararg aliases: String,
): AccountBrandSpec = AccountBrandSpec(
    iconKey = iconKey,
    displayName = displayName,
    category = AccountIconCategory.GENERAL,
    drawableRes = drawableRes,
    isIllustratedWebp = true,
    defaultColorHex = colorHex,
    needsLightTrayInDark = false,
    nameAliases = aliases.toList(),
)

/** Complete offline catalog: 8 payment platforms + 22 banks + 6 Nano Banana general account WebPs. */
val AllAccountBrandSpecs: List<AccountBrandSpec> = listOf(
    // 8 Payment platforms & consumer credit wallets
    vectorBrand("account_wechat", "微信", AccountIconCategory.PAYMENT_PLATFORM, R.drawable.ic_brand_wechat, "#07C160", "微信支付", "微信零钱", "零钱通", "微信", "wechat", "wx"),
    vectorBrand("account_alipay", "支付宝", AccountIconCategory.PAYMENT_PLATFORM, R.drawable.ic_brand_alipay, "#1677FF", "支付宝余额", "支付宝", "alipay"),
    vectorBrand("account_huabei", "花呗", AccountIconCategory.PAYMENT_PLATFORM, R.drawable.ic_brand_huabei, "#12A8F5", "蚂蚁花呗", "花呗", "huabei"),
    vectorBrand("account_yuebao", "余额宝", AccountIconCategory.PAYMENT_PLATFORM, R.drawable.ic_brand_yuebao, "#FF5A00", "余额宝", "余利宝", "yuebao"),
    vectorBrand("account_unionpay", "云闪付", AccountIconCategory.PAYMENT_PLATFORM, R.drawable.ic_brand_unionpay, "#00447C", "云闪付", "中国银联", "银联", "unionpay"),
    vectorBrand("account_jd", "京东", AccountIconCategory.PAYMENT_PLATFORM, R.drawable.ic_brand_jd, "#E1251B", "京东白条", "京东金融", "京东支付", "白条", "京东", "jd"),
    vectorBrand("account_meituan", "美团", AccountIconCategory.PAYMENT_PLATFORM, R.drawable.ic_brand_meituan, "#FFD100", "美团月付", "美团钱包", "美团支付", "美团", "大众点评", "meituan"),
    vectorBrand("account_douyin", "抖音支付", AccountIconCategory.PAYMENT_PLATFORM, R.drawable.ic_brand_douyin, "#161823", "抖音月付", "抖音支付", "抖音零钱", "抖音", "douyin"),

    // 22 Mainstream banks (aligned with BankNotificationApp + MYbank)
    vectorBrand("account_bank_abc", "农业银行", AccountIconCategory.BANK, R.drawable.ic_bank_abc, "#009174", "中国农业银行", "农业银行", "农行掌银", "农行", "abc"),
    vectorBrand("account_bank_icbc", "工商银行", AccountIconCategory.BANK, R.drawable.ic_bank_icbc, "#C7000B", "中国工商银行", "工商银行", "工行", "icbc"),
    vectorBrand("account_bank_ccb", "建设银行", AccountIconCategory.BANK, R.drawable.ic_bank_ccb, "#0066B3", "中国建设银行", "建设银行", "建行", "ccb"),
    vectorBrand("account_bank_boc", "中国银行", AccountIconCategory.BANK, R.drawable.ic_bank_boc, "#B81C22", "中国银行", "中行", "boc"),
    vectorBrand("account_bank_bocom", "交通银行", AccountIconCategory.BANK, R.drawable.ic_bank_bocom, "#00367A", "交通银行", "交行", "买单吧", "bocom"),
    vectorBrand("account_bank_psbc", "邮储银行", AccountIconCategory.BANK, R.drawable.ic_bank_psbc, "#007E3E", "中国邮政储蓄银行", "邮政储蓄银行", "邮储银行", "邮政储蓄", "邮储", "psbc"),
    vectorBrand("account_bank_cmb", "招商银行", AccountIconCategory.BANK, R.drawable.ic_bank_cmb, "#C8161D", "招商银行", "招行", "掌上生活", "cmb"),
    vectorBrand("account_bank_citic", "中信银行", AccountIconCategory.BANK, R.drawable.ic_bank_citic, "#D7000F", "中信银行", "中信", "citic"),
    vectorBrand("account_bank_spdb", "浦发银行", AccountIconCategory.BANK, R.drawable.ic_bank_spdb, "#003B79", "上海浦东发展银行", "浦东发展银行", "浦发银行", "浦发", "spdb"),
    vectorBrand("account_bank_cib", "兴业银行", AccountIconCategory.BANK, R.drawable.ic_bank_cib, "#004098", "兴业银行", "兴业", "cib"),
    vectorBrand("account_bank_ceb", "光大银行", AccountIconCategory.BANK, R.drawable.ic_bank_ceb, "#6A2C91", "中国光大银行", "光大银行", "光大", "ceb"),
    vectorBrand("account_bank_cmbc", "民生银行", AccountIconCategory.BANK, R.drawable.ic_bank_cmbc, "#0072BC", "中国民生银行", "民生银行", "民生", "cmbc"),
    vectorBrand("account_bank_pingan", "平安银行", AccountIconCategory.BANK, R.drawable.ic_bank_pingan, "#EA5504", "平安口袋银行", "平安银行", "平安信用卡", "平安", "pingan"),
    vectorBrand("account_bank_cgb", "广发银行", AccountIconCategory.BANK, R.drawable.ic_bank_cgb, "#C8161D", "广发银行", "广发", "发现精彩", "cgb"),
    vectorBrand("account_bank_hxb", "华夏银行", AccountIconCategory.BANK, R.drawable.ic_bank_hxb, "#D81E06", "华夏银行", "华夏", "hxb"),
    vectorBrand("account_bank_czb", "浙商银行", AccountIconCategory.BANK, R.drawable.ic_bank_czb, "#C7161E", "浙商银行", "浙商", "czb"),
    vectorBrand("account_bank_bob", "北京银行", AccountIconCategory.BANK, R.drawable.ic_bank_bob, "#D70C18", "北京银行", "bob"),
    vectorBrand("account_bank_bos", "上海银行", AccountIconCategory.BANK, R.drawable.ic_bank_bos, "#004B97", "上海银行", "bos"),
    vectorBrand("account_bank_nbcb", "宁波银行", AccountIconCategory.BANK, R.drawable.ic_bank_nbcb, "#E87722", "宁波银行", "nbcb"),
    vectorBrand("account_bank_jsb", "江苏银行", AccountIconCategory.BANK, R.drawable.ic_bank_jsb, "#005BAC", "江苏银行", "jsb"),
    vectorBrand("account_bank_webank", "微众银行", AccountIconCategory.BANK, R.drawable.ic_bank_webank, "#1C6AE4", "微众银行", "微粒贷", "微众", "webank"),
    vectorBrand("account_bank_mybank", "网商银行", AccountIconCategory.BANK, R.drawable.ic_bank_mybank, "#00B5B5", "网商银行", "网商", "mybank"),

    // 6 General illustrated Nano Banana WebP accounts
    generalArtwork("account_cash", "现金", R.drawable.ic_art_acc_cash, "#C28B37", "现金", "零花钱", "cash"),
    generalArtwork("account_bank", "银行卡", R.drawable.ic_art_acc_bank, "#147A6E", "储蓄卡", "借记卡", "银行卡", "银行", "bank"),
    generalArtwork("account_credit", "信用卡", R.drawable.ic_art_acc_credit, "#E06B58", "信用卡", "贷记卡", "信用", "负债", "credit"),
    generalArtwork("account_savings", "储蓄罐", R.drawable.ic_art_acc_savings, "#20A47A", "储蓄罐", "存钱罐", "定期存款", "定期", "储蓄", "savings"),
    generalArtwork("account_invest", "理财投资", R.drawable.ic_art_acc_invest, "#2C8CE0", "理财", "基金", "股票", "证券", "投资", "invest"),
    generalArtwork("account_ewallet", "电子钱包", R.drawable.ic_art_acc_wallet, "#9A6B4C", "电子钱包", "钱包", "ewallet", "wallet"),
)

/** Grouped catalog in presentation order for AccountEditIconPicker. */
val GroupedAccountIconSpecs: List<Pair<AccountIconCategory, List<AccountBrandSpec>>> =
    AccountIconCategory.entries.map { category ->
        category to AllAccountBrandSpecs.filter { it.category == category }
    }

private val SPEC_BY_KEY: Map<String, AccountBrandSpec> = AllAccountBrandSpecs.associateBy { it.iconKey }

private val DEFAULT_EWALLET_SPEC: AccountBrandSpec = SPEC_BY_KEY.getValue("account_ewallet")
private val DEFAULT_CASH_SPEC: AccountBrandSpec = SPEC_BY_KEY.getValue("account_cash")
private val DEFAULT_BANK_SPEC: AccountBrandSpec = SPEC_BY_KEY.getValue("account_bank")
private val DEFAULT_CREDIT_SPEC: AccountBrandSpec = SPEC_BY_KEY.getValue("account_credit")
private val DEFAULT_SAVINGS_SPEC: AccountBrandSpec = SPEC_BY_KEY.getValue("account_savings")
private val DEFAULT_INVEST_SPEC: AccountBrandSpec = SPEC_BY_KEY.getValue("account_invest")

private val SPECIFIC_BRAND_BY_KEY: Map<String, AccountBrandSpec> = buildMap {
    for (spec in AllAccountBrandSpecs) {
        if (spec.category == AccountIconCategory.GENERAL) continue
        put(spec.iconKey, spec)
        val shortKey = spec.iconKey.removePrefix("account_")
        put(shortKey, spec)
        if (shortKey.startsWith("bank_")) {
            put(shortKey.removePrefix("bank_"), spec)
        }
    }
    put("wx", SPEC_BY_KEY.getValue("account_wechat"))
    put("notify_wechat", SPEC_BY_KEY.getValue("account_wechat"))
    put("notify_alipay", SPEC_BY_KEY.getValue("account_alipay"))
    put("bank_unionpay", SPEC_BY_KEY.getValue("account_unionpay"))
}

private val GENERAL_SPEC_BY_KEY: Map<String, AccountBrandSpec> = mapOf(
    "account_cash" to DEFAULT_CASH_SPEC,
    "cash" to DEFAULT_CASH_SPEC,
    "account_bank" to DEFAULT_BANK_SPEC,
    "bank" to DEFAULT_BANK_SPEC,
    "account_credit" to DEFAULT_CREDIT_SPEC,
    "credit" to DEFAULT_CREDIT_SPEC,
    "account_savings" to DEFAULT_SAVINGS_SPEC,
    "savings" to DEFAULT_SAVINGS_SPEC,
    "account_invest" to DEFAULT_INVEST_SPEC,
    "invest" to DEFAULT_INVEST_SPEC,
    "account_ewallet" to DEFAULT_EWALLET_SPEC,
    "ewallet" to DEFAULT_EWALLET_SPEC,
    "wallet" to DEFAULT_EWALLET_SPEC,
)

/** Priority-ordered brand specs: specific sub-brands (花呗/余额宝) -> 22 banks -> payment platforms. */
private val BRAND_MATCH_PRIORITY: List<AccountBrandSpec> = buildList {
    val subBrands = setOf("account_huabei", "account_yuebao")
    AllAccountBrandSpecs.filter { it.iconKey in subBrands }.forEach(::add)
    AllAccountBrandSpecs.filter { it.category == AccountIconCategory.BANK }.forEach(::add)
    AllAccountBrandSpecs.filter {
        it.category == AccountIconCategory.PAYMENT_PLATFORM && it.iconKey !in subBrands
    }.forEach(::add)
}

/**
 * Resolves the authoritative [AccountBrandSpec] for an account:
 * 1) Exact match on specific brand/bank [iconKey] (and legacy keys like `wechat`, `alipay`, `bank_abc`),
 *    plus explicit `account_cash` / `cash`.
 * 2) When [iconKey] is generic (`account_bank`, `account_credit`, `wallet`, `account_savings`, etc.)
 *    or blank/unknown, auto-matches via [accountName] aliases (sub-brands before parent brands) and [kind].
 * 3) Falls back cleanly to the matching general Nano Banana WebP artwork.
 */
fun resolveAccountBrandSpec(
    iconKey: String?,
    kind: String? = null,
    accountName: String? = null,
): AccountBrandSpec {
    val normalizedIconKey = iconKey?.trim()?.lowercase(Locale.ROOT).orEmpty()
    SPECIFIC_BRAND_BY_KEY[normalizedIconKey]?.let { return it }
    if (normalizedIconKey == "account_cash" || normalizedIconKey == "cash") {
        return DEFAULT_CASH_SPEC
    }

    val normalizedName = accountName?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (normalizedName.isNotEmpty()) {
        matchBrandSpecByText(normalizedName)?.let { return it }
    }

    val normalizedKind = kind?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (normalizedKind.isNotEmpty()) {
        SPECIFIC_BRAND_BY_KEY[normalizedKind]?.let { return it }
        matchBrandSpecByText(normalizedKind)?.let { return it }
    }

    GENERAL_SPEC_BY_KEY[normalizedIconKey]?.let { return it }
    GENERAL_SPEC_BY_KEY[normalizedKind]?.let { return it }
    if (normalizedName.isNotEmpty()) {
        matchGeneralSpecByName(normalizedName)?.let { return it }
    }
    return DEFAULT_EWALLET_SPEC
}

/** Convenience overload resolving [AccountBrandSpec] directly from a domain [Account]. */
fun resolveAccountBrandSpec(account: Account?): AccountBrandSpec =
    if (account == null) {
        DEFAULT_EWALLET_SPEC
    } else {
        resolveAccountBrandSpec(iconKey = account.iconKey, kind = account.kind, accountName = account.name)
    }

/**
 * Returns `true` when [spec] should be placed inside a crisp soft light-frost tray in dark mode
 * so dark crimson/navy/obsidian vector logos retain high contrast and never blend into dark surfaces.
 */
fun shouldUseLightBrandTray(spec: AccountBrandSpec, isDark: Boolean): Boolean =
    isDark && !spec.isIllustratedWebp && spec.needsLightTrayInDark

/** Selectable Nano Banana ledger cover artwork choices for LedgerManageScreen. */
val SelectableLedgerCoverChoices: List<Pair<String, String>> = listOf(
    "ledger_default" to "日常",
    "ledger_family" to "家庭",
    "ledger_travel" to "旅行",
    "ledger_business" to "生意",
    "ledger_saving" to "存钱",
)

/** Maps ledger `iconKey` (with fallback keyword inference from [name]) to its Nano Banana cover WebP. */
@DrawableRes
fun resolveLedgerArtworkRes(
    iconKey: String?,
    name: String? = null,
): Int {
    when (iconKey?.trim()?.lowercase(Locale.ROOT).orEmpty()) {
        "ledger_family", "family" -> return R.drawable.ic_art_ledger_family
        "ledger_travel", "travel" -> return R.drawable.ic_art_ledger_travel
        "ledger_business", "business" -> return R.drawable.ic_art_ledger_business
        "ledger_saving", "saving", "savings" -> return R.drawable.ic_art_ledger_saving
    }
    val lowerName = name?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when {
        lowerName.contains("家庭") || lowerName.contains("夫妻") || lowerName.contains("亲子") ->
            R.drawable.ic_art_ledger_family
        lowerName.contains("旅行") || lowerName.contains("旅游") || lowerName.contains("出游") ->
            R.drawable.ic_art_ledger_travel
        lowerName.contains("生意") || lowerName.contains("经营") || lowerName.contains("公司") ||
            lowerName.contains("办公") -> R.drawable.ic_art_ledger_business
        lowerName.contains("存钱") || lowerName.contains("储蓄") || lowerName.contains("目标") ||
            lowerName.contains("攒钱") -> R.drawable.ic_art_ledger_saving
        else -> R.drawable.ic_art_ledger_default
    }
}

private fun matchBrandSpecByText(normalizedText: String): AccountBrandSpec? =
    BRAND_MATCH_PRIORITY.firstOrNull { spec ->
        spec.nameAliases.any { alias -> matchesAlias(normalizedText, alias) }
    }

private fun matchGeneralSpecByName(normalizedName: String): AccountBrandSpec? = when {
    normalizedName.contains("现金") || normalizedName.contains("零花") ||
        matchesAlias(normalizedName, "cash") -> DEFAULT_CASH_SPEC
    normalizedName.contains("信用") || normalizedName.contains("贷记") || normalizedName.contains("负债") ||
        matchesAlias(normalizedName, "credit") -> DEFAULT_CREDIT_SPEC
    normalizedName.contains("储蓄罐") || normalizedName.contains("存钱") || normalizedName.contains("定期") ||
        matchesAlias(normalizedName, "savings") -> DEFAULT_SAVINGS_SPEC
    normalizedName.contains("理财") || normalizedName.contains("基金") || normalizedName.contains("股票") ||
        normalizedName.contains("证券") || normalizedName.contains("投资") ||
        matchesAlias(normalizedName, "invest") -> DEFAULT_INVEST_SPEC
    normalizedName.contains("储蓄卡") || normalizedName.contains("借记卡") || normalizedName.contains("银行") ||
        matchesAlias(normalizedName, "bank") -> DEFAULT_BANK_SPEC
    else -> null
}

private fun matchesAlias(text: String, alias: String): Boolean {
    val isPureAscii = alias.all { it.code in 0..127 }
    if (!isPureAscii || alias.length >= 6) return text.contains(alias)
    var searchStart = 0
    while (searchStart <= text.length - alias.length) {
        val idx = text.indexOf(alias, startIndex = searchStart)
        if (idx < 0) return false
        val beforeOk = idx == 0 || !text[idx - 1].isAsciiLetter()
        val endIdx = idx + alias.length
        val afterOk = endIdx == text.length || !text[endIdx].isAsciiLetter()
        if (beforeOk && afterOk) return true
        searchStart = idx + 1
    }
    return false
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
