/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Warm Ivory Paper & Ink-Jade Velvet ("温润宣纸 · 翡翠墨绿") raw color palette. */
object JadePalette {
    // Light — Warm Ivory Paper
    val LightBackground = Color(0xFFF7F6F2)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceLow = Color(0xFFF1EFE9)
    val LightSurfaceContainer = Color(0xFFEAE7DF)
    val LightSurfaceHigh = Color(0xFFFDFCF9)
    val LightSurfaceHighest = Color(0xFFE2DFD6)
    val LightPrimary = Color(0xFF147A6E)
    val LightOnPrimary = Color(0xFFFFFFFF)
    val LightPrimaryContainer = Color(0xFFDCF3EE)
    val LightOnPrimaryContainer = Color(0xFF0A423B)
    val LightSecondary = Color(0xFF4A635E)
    val LightOnSecondary = Color(0xFFFFFFFF)
    val LightSecondaryContainer = Color(0xFFE5EDE9)
    val LightOnSecondaryContainer = Color(0xFF1E322E)
    val LightTertiary = Color(0xFFB56E1D)
    val LightOnTertiary = Color(0xFFFFFFFF)
    val LightTertiaryContainer = Color(0xFFFBF0DF)
    val LightOnTertiaryContainer = Color(0xFF4A2B08)
    val LightOnSurface = Color(0xFF191E1C)
    val LightOnSurfaceVariant = Color(0xFF636C68)
    val LightOutline = Color(0xFFC2C6BD)
    val LightOutlineVariant = Color(0xFFE8E6DF)
    val LightInverseSurface = Color(0xFF1F3531)
    val LightInverseOnSurface = Color(0xFFF4FAF8)
    val LightInversePrimary = Color(0xFF6AE6D0)
    val LightExpense = Color(0xFFD64541)
    val LightExpenseContainer = Color(0xFFFDF0EF)
    val LightIncome = Color(0xFF158B5B)
    val LightIncomeContainer = Color(0xFFE5F7EF)
    val LightTransfer = Color(0xFF3B6FA0)
    val LightTransferContainer = Color(0xFFEAF2FA)
    val LightRefund = Color(0xFFB8621E)
    val LightRefundContainer = Color(0xFFFCF2E8)
    val LightDiscount = Color(0xFF0F8A6C)
    val LightDiscountContainer = Color(0xFFE3F6F0)
    val LightHeroCard = Color(0xFF147A6E)
    val LightHeroGradientStart = Color(0xFF1A8778)
    val LightHeroGradientEnd = Color(0xFF11645B)
    val LightHeroBorder = Color.Transparent
    val LightOnHeroCard = Color(0xFFFFFFFF)

    // Dark — Ink-Jade Velvet
    val DarkBackground = Color(0xFF0D1110)
    val DarkSurface = Color(0xFF151B19)
    val DarkSurfaceLow = Color(0xFF1B2320)
    val DarkSurfaceContainer = Color(0xFF222C28)
    val DarkSurfaceHigh = Color(0xFF1E2825)
    val DarkSurfaceHighest = Color(0xFF2A3632)
    val DarkPrimary = Color(0xFF4AD0BE)
    val DarkOnPrimary = Color(0xFF06332D)
    val DarkPrimaryContainer = Color(0xFF133E38)
    val DarkOnPrimaryContainer = Color(0xFFC0F3EB)
    val DarkSecondary = Color(0xFF9DB5AF)
    val DarkOnSecondary = Color(0xFF0F2320)
    val DarkSecondaryContainer = Color(0xFF22332F)
    val DarkOnSecondaryContainer = Color(0xFFD3E4DF)
    val DarkTertiary = Color(0xFFE8AD61)
    val DarkOnTertiary = Color(0xFF3A2306)
    val DarkTertiaryContainer = Color(0xFF3B2B15)
    val DarkOnTertiaryContainer = Color(0xFFF8DFC0)
    val DarkOnSurface = Color(0xFFEEF3F1)
    val DarkOnSurfaceVariant = Color(0xFF95A6A0)
    val DarkOutline = Color(0xFF3C4A45)
    val DarkOutlineVariant = Color(0xFF26322E)
    val DarkInverseSurface = Color(0xFF243935)
    val DarkInverseOnSurface = Color(0xFFEEF5F3)
    val DarkInversePrimary = Color(0xFF5CE0BE)
    val DarkExpense = Color(0xFFF47C76)
    val DarkExpenseContainer = Color(0xFF3A1F1F)
    val DarkIncome = Color(0xFF4DD89B)
    val DarkIncomeContainer = Color(0xFF143627)
    val DarkTransfer = Color(0xFF7FB4E6)
    val DarkTransferContainer = Color(0xFF1A2D3D)
    val DarkRefund = Color(0xFFEDA964)
    val DarkRefundContainer = Color(0xFF392817)
    val DarkDiscount = Color(0xFF5CE0BE)
    val DarkDiscountContainer = Color(0xFF143A32)
    val DarkHeroCard = Color(0xFF14342F)
    val DarkHeroGradientStart = Color(0xFF183E38)
    val DarkHeroGradientEnd = Color(0xFF102825)
    val DarkHeroBorder = Color(0xFF2B5B53)
    val DarkOnHeroCard = Color(0xFFEFF7F5)
}

/** Shared spacing constants following the 4dp layout rhythm. */
object JadeSpacing {
    val xs: Dp = 4.dp
    val sm: Dp = 8.dp
    val md: Dp = 12.dp
    val lg: Dp = 16.dp
    val xl: Dp = 20.dp
    val xxl: Dp = 24.dp
}

/** Shared corner radius and stroke tokens. */
object JadeRadii {
    val chip: Dp = 12.dp
    val input: Dp = 14.dp
    val card: Dp = 20.dp
    val hero: Dp = 24.dp
    val hairline: Dp = 0.5.dp
}

val JadeLightColorScheme = lightColorScheme(
    primary = JadePalette.LightPrimary,
    onPrimary = JadePalette.LightOnPrimary,
    primaryContainer = JadePalette.LightPrimaryContainer,
    onPrimaryContainer = JadePalette.LightOnPrimaryContainer,
    secondary = JadePalette.LightSecondary,
    onSecondary = JadePalette.LightOnSecondary,
    secondaryContainer = JadePalette.LightSecondaryContainer,
    onSecondaryContainer = JadePalette.LightOnSecondaryContainer,
    tertiary = JadePalette.LightTertiary,
    onTertiary = JadePalette.LightOnTertiary,
    tertiaryContainer = JadePalette.LightTertiaryContainer,
    onTertiaryContainer = JadePalette.LightOnTertiaryContainer,
    background = JadePalette.LightBackground,
    onBackground = JadePalette.LightOnSurface,
    surface = JadePalette.LightSurface,
    onSurface = JadePalette.LightOnSurface,
    surfaceVariant = JadePalette.LightSurfaceLow,
    onSurfaceVariant = JadePalette.LightOnSurfaceVariant,
    surfaceContainerLowest = JadePalette.LightSurface,
    surfaceContainerLow = JadePalette.LightSurfaceLow,
    surfaceContainer = JadePalette.LightSurfaceContainer,
    surfaceContainerHigh = JadePalette.LightSurfaceHigh,
    surfaceContainerHighest = JadePalette.LightSurfaceHighest,
    outline = JadePalette.LightOutline,
    outlineVariant = JadePalette.LightOutlineVariant,
    inverseSurface = JadePalette.LightInverseSurface,
    inverseOnSurface = JadePalette.LightInverseOnSurface,
    inversePrimary = JadePalette.LightInversePrimary,
    error = JadePalette.LightExpense,
    onError = Color.White,
    errorContainer = JadePalette.LightExpenseContainer,
    onErrorContainer = Color(0xFF5A1614),
)

val JadeDarkColorScheme = darkColorScheme(
    primary = JadePalette.DarkPrimary,
    onPrimary = JadePalette.DarkOnPrimary,
    primaryContainer = JadePalette.DarkPrimaryContainer,
    onPrimaryContainer = JadePalette.DarkOnPrimaryContainer,
    secondary = JadePalette.DarkSecondary,
    onSecondary = JadePalette.DarkOnSecondary,
    secondaryContainer = JadePalette.DarkSecondaryContainer,
    onSecondaryContainer = JadePalette.DarkOnSecondaryContainer,
    tertiary = JadePalette.DarkTertiary,
    onTertiary = JadePalette.DarkOnTertiary,
    tertiaryContainer = JadePalette.DarkTertiaryContainer,
    onTertiaryContainer = JadePalette.DarkOnTertiaryContainer,
    background = JadePalette.DarkBackground,
    onBackground = JadePalette.DarkOnSurface,
    surface = JadePalette.DarkSurface,
    onSurface = JadePalette.DarkOnSurface,
    surfaceVariant = JadePalette.DarkSurfaceLow,
    onSurfaceVariant = JadePalette.DarkOnSurfaceVariant,
    surfaceContainerLowest = JadePalette.DarkSurface,
    surfaceContainerLow = JadePalette.DarkSurfaceLow,
    surfaceContainer = JadePalette.DarkSurfaceContainer,
    surfaceContainerHigh = JadePalette.DarkSurfaceHigh,
    surfaceContainerHighest = JadePalette.DarkSurfaceHighest,
    outline = JadePalette.DarkOutline,
    outlineVariant = JadePalette.DarkOutlineVariant,
    inverseSurface = JadePalette.DarkInverseSurface,
    inverseOnSurface = JadePalette.DarkInverseOnSurface,
    inversePrimary = JadePalette.DarkInversePrimary,
    error = JadePalette.DarkExpense,
    onError = Color(0xFF4B110F),
    errorContainer = JadePalette.DarkExpenseContainer,
    onErrorContainer = Color(0xFFFFDAD7),
)
