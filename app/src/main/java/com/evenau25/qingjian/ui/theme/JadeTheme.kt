/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.data.prefs.ThemeMode

/**
 * Pure theme resolution driving both [QingJianTheme] and edge-to-edge system bar luminance so
 * dark-app / light-system never renders invisible status or navigation icons.
 */
fun resolveIsAppDark(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
    ThemeMode.SYSTEM -> systemDark
}

/** Semantic financial, discount, status, hairline, and hero-card tokens provided alongside M3 colorScheme. */
@Immutable
data class JadeExtendedColors(
    val isDark: Boolean,
    val expense: Color,
    val expenseContainer: Color,
    val income: Color,
    val incomeContainer: Color,
    val transfer: Color,
    val transferContainer: Color,
    val refund: Color,
    val refundContainer: Color,
    val discount: Color,
    val discountContainer: Color,
    val statusHealthy: Color,
    val statusWarn: Color,
    val statusError: Color,
    val hairline: Color,
    val heroCard: Color,
    val heroGradientStart: Color,
    val heroGradientEnd: Color,
    val heroBorder: Color,
    val onHeroCard: Color,
)

private val JadeExtendedLight = JadeExtendedColors(
    isDark = false,
    expense = JadePalette.LightExpense,
    expenseContainer = JadePalette.LightExpenseContainer,
    income = JadePalette.LightIncome,
    incomeContainer = JadePalette.LightIncomeContainer,
    transfer = JadePalette.LightTransfer,
    transferContainer = JadePalette.LightTransferContainer,
    refund = JadePalette.LightRefund,
    refundContainer = JadePalette.LightRefundContainer,
    discount = JadePalette.LightDiscount,
    discountContainer = JadePalette.LightDiscountContainer,
    statusHealthy = JadePalette.LightIncome,
    statusWarn = JadePalette.LightTertiary,
    statusError = JadePalette.LightExpense,
    hairline = JadePalette.LightOutlineVariant,
    heroCard = JadePalette.LightHeroCard,
    heroGradientStart = JadePalette.LightHeroGradientStart,
    heroGradientEnd = JadePalette.LightHeroGradientEnd,
    heroBorder = JadePalette.LightHeroBorder,
    onHeroCard = JadePalette.LightOnHeroCard,
)

private val JadeExtendedDark = JadeExtendedColors(
    isDark = true,
    expense = JadePalette.DarkExpense,
    expenseContainer = JadePalette.DarkExpenseContainer,
    income = JadePalette.DarkIncome,
    incomeContainer = JadePalette.DarkIncomeContainer,
    transfer = JadePalette.DarkTransfer,
    transferContainer = JadePalette.DarkTransferContainer,
    refund = JadePalette.DarkRefund,
    refundContainer = JadePalette.DarkRefundContainer,
    discount = JadePalette.DarkDiscount,
    discountContainer = JadePalette.DarkDiscountContainer,
    statusHealthy = JadePalette.DarkIncome,
    statusWarn = JadePalette.DarkTertiary,
    statusError = JadePalette.DarkExpense,
    hairline = JadePalette.DarkOutlineVariant,
    heroCard = JadePalette.DarkHeroCard,
    heroGradientStart = JadePalette.DarkHeroGradientStart,
    heroGradientEnd = JadePalette.DarkHeroGradientEnd,
    heroBorder = JadePalette.DarkHeroBorder,
    onHeroCard = JadePalette.DarkOnHeroCard,
)

val LocalJadeColors: ProvidableCompositionLocal<JadeExtendedColors> =
    staticCompositionLocalOf { JadeExtendedLight }

val MoneyHero: TextStyle = TextStyle(
    fontFamily = FontFamily.Default,
    fontWeight = FontWeight.SemiBold,
    fontSize = 32.sp,
    lineHeight = 38.sp,
    letterSpacing = (-0.5).sp,
    fontFeatureSettings = "tnum",
)

val MoneyLarge: TextStyle = TextStyle(
    fontFamily = FontFamily.Default,
    fontWeight = FontWeight.SemiBold,
    fontSize = 22.sp,
    lineHeight = 28.sp,
    letterSpacing = (-0.2).sp,
    fontFeatureSettings = "tnum",
)

val MoneyRow: TextStyle = TextStyle(
    fontFamily = FontFamily.Default,
    fontWeight = FontWeight.SemiBold,
    fontSize = 16.sp,
    lineHeight = 22.sp,
    letterSpacing = 0.sp,
    fontFeatureSettings = "tnum",
)

val MicroCalendar: TextStyle = TextStyle(
    fontFamily = FontFamily.Default,
    fontWeight = FontWeight.Medium,
    fontSize = 10.sp,
    lineHeight = 12.sp,
    letterSpacing = (-0.2).sp,
    fontFeatureSettings = "tnum",
)

val JadeTypography: Typography = Typography(
    displaySmall = MoneyHero,
    headlineSmall = MoneyLarge,
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = 0.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.1.sp,
        fontFeatureSettings = "tnum",
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.1.sp,
        fontFeatureSettings = "tnum",
    ),
)

private val JadeShapes = Shapes(
    small = RoundedCornerShape(JadeRadii.chip),
    medium = RoundedCornerShape(JadeRadii.input),
    large = RoundedCornerShape(JadeRadii.card),
    extraLarge = RoundedCornerShape(JadeRadii.hero),
)

/** Root Material 3 theme using Warm Ivory Paper Light and Ink-Jade Velvet Dark tonal surfaces. */
@Composable
fun QingJianTheme(
    darkTheme: Boolean,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) JadeDarkColorScheme else JadeLightColorScheme
    val extended = if (darkTheme) JadeExtendedDark else JadeExtendedLight
    CompositionLocalProvider(LocalJadeColors provides extended) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = JadeTypography,
            shapes = JadeShapes,
            content = content,
        )
    }
}
