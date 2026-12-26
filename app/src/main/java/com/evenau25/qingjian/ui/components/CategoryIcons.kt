/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.CardGiftcard
import androidx.compose.material.icons.rounded.Checkroom
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.CurrencyYen
import androidx.compose.material.icons.rounded.DirectionsTransit
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.Flight
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LocalHospital
import androidx.compose.material.icons.rounded.LocalMall
import androidx.compose.material.icons.rounded.LocalOffer
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Payments
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Redeem
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material.icons.rounded.Savings
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.ShoppingBag
import androidx.compose.material.icons.rounded.ShoppingCart
import androidx.compose.material.icons.rounded.Storefront
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Work
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import com.evenau25.qingjian.R
import java.util.Locale

/** Resolved foreground, soft tray fill, and hairline border colors for a category/account badge. */
@Immutable
data class ResolvedBadgeColors(
    val accent: Color,
    val foreground: Color,
    val container: Color,
    val containerBottom: Color,
    val border: Color,
)

private val LEGACY_OTHER_HEX = "#7B8782"
private val LEGACY_HOUSING_HEX = "#6C7A89"

private val DEFAULT_EXPENSE_OTHER_ACCENT = Color(0xFF5B8FB9)
private val DEFAULT_INCOME_OTHER_ACCENT = Color(0xFF3B9A8C)
private val DEFAULT_HOUSING_ACCENT = Color(0xFF5C7CFA)
private val FALLBACK_JADE_ACCENT = Color(0xFF147A6E)

/** Maps all 21 built-in seeded categories to transparent illustrated WebP drawables (`drawable-nodpi`). */
@DrawableRes
fun resolveCategoryArtworkRes(
    iconKey: String?,
    isIncome: Boolean = false,
): Int? = when (iconKey?.trim()?.lowercase(Locale.ROOT).orEmpty()) {
    // 13 Expense categories
    "category_dining", "dining", "food" -> R.drawable.ic_art_cat_food
    "category_transport", "transport", "transit" -> R.drawable.ic_art_cat_transport
    "category_shopping", "shopping", "category_mall", "mall" -> R.drawable.ic_art_cat_shopping
    "category_household", "household", "groceries" -> R.drawable.ic_art_cat_daily
    "category_medical", "medical", "health" -> R.drawable.ic_art_cat_medical
    "category_housing", "housing", "home" -> R.drawable.ic_art_cat_housing
    "category_telecom", "telecom", "phone" -> R.drawable.ic_art_cat_telecom
    "category_leisure", "leisure", "entertainment" -> R.drawable.ic_art_cat_entertainment
    "category_education", "education", "study" -> R.drawable.ic_art_cat_study
    "category_social", "social", "gift" -> R.drawable.ic_art_cat_social
    "category_beauty", "beauty", "clothes" -> R.drawable.ic_art_cat_clothing
    "category_fitness", "fitness", "sport" -> R.drawable.ic_art_cat_sports
    // 8 Income categories
    "category_salary", "salary" -> R.drawable.ic_art_cat_salary
    "category_bonus", "bonus" -> R.drawable.ic_art_cat_bonus
    "category_invest", "invest", "investment" -> R.drawable.ic_art_cat_investment
    "category_parttime", "parttime" -> R.drawable.ic_art_cat_parttime
    "category_transfer_in", "transfer" -> R.drawable.ic_art_cat_transfer
    "category_redpacket", "redpacket" -> R.drawable.ic_art_cat_redpacket
    "category_secondhand", "secondhand" -> R.drawable.ic_art_cat_idle
    // Shared fallback key split by direction
    "category_other", "other" -> if (isIncome) R.drawable.ic_art_cat_other_income else R.drawable.ic_art_cat_other_expense
    else -> null
}

/**
 * Resolves adaptive light/dark badge colors while upgrading legacy untouched gray seed hexes
 * (`#7B8782` on `category_other`, `#6C7A89` on `category_housing`) without overriding custom user hues.
 */
fun resolveBadgeColors(
    rawHex: String?,
    iconKey: String? = null,
    isIncome: Boolean = false,
    isDark: Boolean = false,
    fallback: Color = FALLBACK_JADE_ACCENT,
): ResolvedBadgeColors {
    val cleanedHex = rawHex?.trim().orEmpty()
    val normalizedKey = iconKey?.trim()?.lowercase(Locale.ROOT).orEmpty()
    val accent = when {
        (cleanedHex.isEmpty() || cleanedHex.equals(LEGACY_OTHER_HEX, ignoreCase = true)) &&
            (normalizedKey.isEmpty() || normalizedKey == "category_other" || normalizedKey == "other") -> {
            if (isIncome) DEFAULT_INCOME_OTHER_ACCENT else DEFAULT_EXPENSE_OTHER_ACCENT
        }
        cleanedHex.equals(LEGACY_HOUSING_HEX, ignoreCase = true) &&
            (normalizedKey == "category_housing" || normalizedKey == "housing" || normalizedKey == "home") -> {
            DEFAULT_HOUSING_ACCENT
        }
        cleanedHex.isEmpty() -> fallback
        else -> parseColorHex(cleanedHex, fallback)
    }
    return if (isDark) {
        val lifted = lerp(accent, Color.White, 0.24f)
        ResolvedBadgeColors(
            accent = accent,
            foreground = lifted,
            container = accent.copy(alpha = 0.26f),
            containerBottom = accent.copy(alpha = 0.17f),
            border = lifted.copy(alpha = 0.24f),
        )
    } else {
        ResolvedBadgeColors(
            accent = accent,
            foreground = accent,
            container = accent.copy(alpha = 0.16f),
            containerBottom = accent.copy(alpha = 0.09f),
            border = accent.copy(alpha = 0.18f),
        )
    }
}

/** Maps immutable category/account/ledger `iconKey` values to Material Rounded vector icons. */
fun iconForKey(iconKey: String): ImageVector = when (iconKey.trim().lowercase(Locale.ROOT)) {
    // Expense categories
    "category_dining", "dining", "food" -> Icons.Rounded.Restaurant
    "category_transport", "transport", "transit" -> Icons.Rounded.DirectionsTransit
    "category_shopping", "shopping" -> Icons.Rounded.ShoppingBag
    "category_household", "household", "groceries" -> Icons.Rounded.ShoppingCart
    "category_medical", "medical", "health" -> Icons.Rounded.LocalHospital
    "category_housing", "housing", "home" -> Icons.Rounded.Home
    "category_telecom", "telecom", "phone" -> Icons.Rounded.PhoneAndroid
    "category_leisure", "leisure", "entertainment" -> Icons.Rounded.Movie
    "category_education", "education", "study" -> Icons.Rounded.School
    "category_social", "social", "gift" -> Icons.Rounded.CardGiftcard
    "category_beauty", "beauty", "clothes" -> Icons.Rounded.Checkroom
    "category_fitness", "fitness", "sport" -> Icons.Rounded.FitnessCenter
    "category_travel", "travel" -> Icons.Rounded.Flight
    "category_mall", "mall" -> Icons.Rounded.LocalMall
    // Income categories
    "category_salary", "salary" -> Icons.Rounded.Work
    "category_bonus", "bonus" -> Icons.Rounded.Redeem
    "category_invest", "invest", "investment" -> Icons.AutoMirrored.Rounded.TrendingUp
    "category_parttime", "parttime" -> Icons.Rounded.CurrencyYen
    "category_transfer_in", "transfer" -> Icons.Rounded.SwapHoriz
    "category_redpacket", "redpacket" -> Icons.Rounded.Redeem
    "category_secondhand", "secondhand" -> Icons.Rounded.Storefront
    "category_other", "other" -> Icons.Rounded.LocalOffer
    // Accounts
    "account_wechat", "wechat" -> Icons.AutoMirrored.Rounded.Chat
    "account_alipay", "alipay" -> Icons.Rounded.QrCode2
    "account_bank_abc", "account_bank", "bank" -> Icons.Rounded.AccountBalance
    "account_cash", "cash" -> Icons.Rounded.Payments
    "account_credit", "credit" -> Icons.Rounded.CreditCard
    "account_invest", "account_savings", "savings" -> Icons.Rounded.Savings
    "account_ewallet", "ewallet", "wallet" -> Icons.Rounded.AccountBalanceWallet
    // Ledgers
    "ledger_default", "ledger" -> Icons.AutoMirrored.Rounded.MenuBook
    "ledger_family" -> Icons.Rounded.Home
    "ledger_travel" -> Icons.Rounded.Flight
    "ledger_business" -> Icons.Rounded.Work
    "ledger_saving" -> Icons.Rounded.Savings
    else -> Icons.Rounded.LocalOffer
}

/** Curated selectable icon keys for AccountEditScreen and CategoryManageScreen. */
val SelectableAccountIconKeys: List<Pair<String, String>> = listOf(
    "account_wechat" to "微信",
    "account_alipay" to "支付宝",
    "account_bank" to "银行",
    "account_cash" to "现金",
    "account_credit" to "信用",
    "account_savings" to "储蓄",
    "wallet" to "钱包",
)

val SelectableCategoryIconChoices: List<Pair<String, String>> = listOf(
    "category_dining" to "餐饮",
    "category_transport" to "交通",
    "category_shopping" to "购物",
    "category_household" to "日用",
    "category_medical" to "医疗",
    "category_housing" to "居住",
    "category_telecom" to "通讯",
    "category_leisure" to "娱乐",
    "category_education" to "学习",
    "category_social" to "人情",
    "category_beauty" to "服饰",
    "category_fitness" to "运动",
    "category_salary" to "薪资",
    "category_bonus" to "奖金",
    "category_invest" to "理财",
    "category_parttime" to "兼职",
    "category_transfer_in" to "转账",
    "category_redpacket" to "红包",
    "category_secondhand" to "闲置",
    "category_other" to "其他",
)

val SelectableAccentColors: List<String> = listOf(
    "#147A6E",
    "#159A63",
    "#17A38E",
    "#2C8CE0",
    "#4361EE",
    "#5C7CFA",
    "#9B63E6",
    "#D958A3",
    "#E85D75",
    "#E04F5F",
    "#F07A36",
    "#F29F38",
)

/**
 * Pure-Kotlin `#RGB`, `#RRGGBB`, or `#AARRGGBB` parser that never throws and requires no Android
 * framework runtime (safe in pure-JVM tests).
 */
fun parseColorHex(hex: String, fallback: Color = FALLBACK_JADE_ACCENT): Color {
    val cleaned = hex.trim().removePrefix("#")
    val argb = when (cleaned.length) {
        3 -> {
            val r = cleaned[0].toString().repeat(2)
            val g = cleaned[1].toString().repeat(2)
            val b = cleaned[2].toString().repeat(2)
            "FF$r$g$b".toLongOrNull(16)
        }
        6 -> "FF$cleaned".toLongOrNull(16)
        8 -> cleaned.toLongOrNull(16)
        else -> null
    } ?: return fallback
    return Color(argb)
}
