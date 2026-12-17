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

/** Warm Paper & Deep Jade ("温润纸感 · 翡翠墨绿") raw color palette. */
object JadePalette {
    // Light — Warm Paper
    val LightBackground = Color(0xFFF6F7F5)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceLow = Color(0xFFF0F2EF)
    val LightSurfaceContainer = Color(0xFFE9ECE8)
    val LightSurfaceHigh = Color(0xFFFFFFFF)
    val LightSurfaceHighest = Color(0xFFE2E7E4)
    val LightPrimary = Color(0xFF1A7F72)
    val LightOnPrimary = Color(0xFFFFFFFF)
    val LightPrimaryContainer = Color(0xFFDDF2EE)
    val LightOnPrimaryContainer = Color(0xFF0B433C)
    val LightSecondary = Color(0xFF4A635E)
    val LightOnSecondary = Color(0xFFFFFFFF)
    val LightSecondaryContainer = Color(0xFFE4ECE9)
    val LightOnSecondaryContainer = Color(0xFF1E322E)
    val LightTertiary = Color(0xFFB26D1F)
    val LightOnTertiary = Color(0xFFFFFFFF)
    val LightTertiaryContainer = Color(0xFFFBEEDB)
    val LightOnTertiaryContainer = Color(0xFF4A2B08)
    val LightOnSurface = Color(0xFF181E1C)
    val LightOnSurfaceVariant = Color(0xFF5B6864)
    val LightOutline = Color(0xFFBCC7C2)
    val LightOutlineVariant = Color(0xFFE2E7E4)
    val LightExpense = Color(0xFFC9443F)
    val LightExpenseContainer = Color(0xFFFDECEC)
    val LightIncome = Color(0xFF168557)
    val LightIncomeContainer = Color(0xFFE4F6EE)
    val LightTransfer = Color(0xFF42688C)
    val LightTransferContainer = Color(0xFFE9F0F7)
    val LightRefund = Color(0xFFA85B24)
    val LightRefundContainer = Color(0xFFFBF0E6)
    val LightHeroCard = Color(0xFF1A7F72)
    val LightOnHeroCard = Color(0xFFFFFFFF)

    // Dark — Ink Jade
    val DarkBackground = Color(0xFF0E1110)
    val DarkSurface = Color(0xFF161B19)
    val DarkSurfaceLow = Color(0xFF1C2220)
    val DarkSurfaceContainer = Color(0xFF222A27)
    val DarkSurfaceHigh = Color(0xFF252E2B)
    val DarkSurfaceHighest = Color(0xFF2C3633)
    val DarkPrimary = Color(0xFF4CC5B5)
    val DarkOnPrimary = Color(0xFF06332D)
    val DarkPrimaryContainer = Color(0xFF123C36)
    val DarkOnPrimaryContainer = Color(0xFFB7EFE7)
    val DarkSecondary = Color(0xFF9DB5AF)
    val DarkOnSecondary = Color(0xFF0F2320)
    val DarkSecondaryContainer = Color(0xFF233330)
    val DarkOnSecondaryContainer = Color(0xFFD3E4DF)
    val DarkTertiary = Color(0xFFE5A95C)
    val DarkOnTertiary = Color(0xFF3A2306)
    val DarkTertiaryContainer = Color(0xFF3B2B15)
    val DarkOnTertiaryContainer = Color(0xFFF8DFC0)
    val DarkOnSurface = Color(0xFFECF1EF)
    val DarkOnSurfaceVariant = Color(0xFF99A8A3)
    val DarkOutline = Color(0xFF3D4945)
    val DarkOutlineVariant = Color(0xFF27312E)
    val DarkExpense = Color(0xFFF27A74)
    val DarkExpenseContainer = Color(0xFF3A1E1E)
    val DarkIncome = Color(0xFF4CD495)
    val DarkIncomeContainer = Color(0xFF143526)
    val DarkTransfer = Color(0xFF8AB2D6)
    val DarkTransferContainer = Color(0xFF1C2B38)
    val DarkRefund = Color(0xFFE8A866)
    val DarkRefundContainer = Color(0xFF382716)
    val DarkHeroCard = Color(0xFF132925)
    val DarkOnHeroCard = Color(0xFFECF1EF)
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
    error = JadePalette.DarkExpense,
    onError = Color(0xFF4B110F),
    errorContainer = JadePalette.DarkExpenseContainer,
    onErrorContainer = Color(0xFFFFDAD7),
)
