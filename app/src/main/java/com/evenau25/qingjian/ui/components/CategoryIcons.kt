/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.CardGiftcard
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.Checkroom
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.CurrencyYen
import androidx.compose.material.icons.rounded.DirectionsTransit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.Flight
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LocalHospital
import androidx.compose.material.icons.rounded.LocalMall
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import java.util.Locale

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
    "category_redpacket", "redpacket" -> Icons.Rounded.Favorite
    "category_secondhand", "secondhand" -> Icons.Rounded.Storefront
    "category_other", "other" -> Icons.Rounded.Category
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
    else -> Icons.Rounded.Category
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

val SelectableCategoryIconKeys: List<String> = listOf(
    "category_dining",
    "category_transport",
    "category_shopping",
    "category_household",
    "category_medical",
    "category_housing",
    "category_telecom",
    "category_leisure",
    "category_education",
    "category_social",
    "category_beauty",
    "category_fitness",
    "category_travel",
    "category_salary",
    "category_bonus",
    "category_invest",
    "category_parttime",
    "category_redpacket",
    "category_secondhand",
    "category_other",
)

val SelectableAccentColors: List<String> = listOf(
    "#1A7F72",
    "#168557",
    "#1E9E5A",
    "#1677FF",
    "#2F7FA3",
    "#4C6EF5",
    "#8E63B5",
    "#C05D93",
    "#C9443F",
    "#D97742",
    "#C28B37",
    "#6C7A89",
)

/**
 * Pure-Kotlin `#RGB`, `#RRGGBB`, or `#AARRGGBB` parser that never throws and requires no Android
 * framework runtime (safe in pure-JVM tests).
 */
fun parseColorHex(hex: String, fallback: Color = Color(0xFF1A7F72)): Color {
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
