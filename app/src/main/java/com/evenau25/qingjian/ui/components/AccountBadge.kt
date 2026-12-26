/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.ui.theme.LocalJadeColors

private val DarkBrandFrostTray = Color(0xFFEFF4F2).copy(alpha = 0.94f)
private val DarkBrandFrostBorder = Color.White.copy(alpha = 0.28f)

/** Unified squircle account badge displaying authentic brand/bank vectors or illustrated WebPs. */
@Composable
fun AccountBadge(
    account: Account?,
    size: Dp = 42.dp,
    modifier: Modifier = Modifier,
) {
    AccountBadge(
        iconKey = account?.iconKey,
        kind = account?.kind,
        name = account?.name,
        colorHex = account?.colorHex,
        size = size,
        modifier = modifier,
    )
}

/** Overload accepting raw account fields for live previews, pickers, and Root Center chips. */
@Composable
fun AccountBadge(
    iconKey: String?,
    kind: String? = null,
    name: String? = null,
    colorHex: String? = null,
    size: Dp = 42.dp,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    val spec = resolveAccountBrandSpec(iconKey = iconKey, kind = kind, accountName = name)
    if (spec.isIllustratedWebp) {
        val effectiveHex = colorHex?.takeIf { it.isNotBlank() } ?: spec.defaultColorHex
        val colors = resolveBadgeColors(
            rawHex = effectiveHex,
            iconKey = spec.iconKey,
            isIncome = false,
            isDark = jade.isDark,
        )
        GlyphBadge(
            icon = iconForKey(spec.iconKey),
            tint = colors.foreground,
            containerColor = colors.container,
            containerBottomColor = colors.containerBottom,
            borderColor = colors.border,
            artworkRes = spec.drawableRes,
            size = size,
            modifier = modifier,
        )
        return
    }

    val cornerRadius = (size.value * 0.34f).coerceIn(8f, 20f).dp
    val shape = RoundedCornerShape(cornerRadius)
    val useLightTray = shouldUseLightBrandTray(spec, jade.isDark)
    val brandAccent = parseColorHex(spec.defaultColorHex)
    val iconSize = (size.value * 0.68f).coerceIn(14f, 42f).dp

    val trayModifier = if (useLightTray) {
        Modifier
            .background(DarkBrandFrostTray)
            .border(width = 0.5.dp, color = DarkBrandFrostBorder, shape = shape)
    } else {
        Modifier
            .background(
                Brush.verticalGradient(
                    listOf(
                        brandAccent.copy(alpha = 0.09f),
                        brandAccent.copy(alpha = 0.04f),
                    ),
                ),
            )
            .border(width = 0.5.dp, color = brandAccent.copy(alpha = 0.16f), shape = shape)
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .then(trayModifier),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = spec.drawableRes),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(iconSize),
        )
    }
}

/** Compact inline brand/account icon for transaction rows, metadata chips, and detail sheets. */
@Composable
fun AccountMiniIcon(
    account: Account?,
    size: Dp = 15.dp,
    modifier: Modifier = Modifier,
) {
    AccountMiniIcon(
        iconKey = account?.iconKey,
        kind = account?.kind,
        name = account?.name,
        size = size,
        modifier = modifier,
    )
}

/** Overload accepting raw account fields for Root Center bank/payment chips and pickers. */
@Composable
fun AccountMiniIcon(
    iconKey: String?,
    kind: String? = null,
    name: String? = null,
    size: Dp = 15.dp,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    val spec = resolveAccountBrandSpec(iconKey = iconKey, kind = kind, accountName = name)
    if (spec.isIllustratedWebp) {
        Image(
            painter = painterResource(id = spec.drawableRes),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = modifier.size(size),
        )
        return
    }

    val corner = (size.value * 0.28f).coerceIn(3f, 6f).dp
    val shape = RoundedCornerShape(corner)
    val useLightTray = shouldUseLightBrandTray(spec, jade.isDark)
    val innerSize = if (useLightTray) (size.value * 0.80f).dp else (size.value * 0.92f).dp
    val boxModifier = if (useLightTray) {
        Modifier
            .background(DarkBrandFrostTray)
            .border(width = 0.5.dp, color = DarkBrandFrostBorder, shape = shape)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .then(boxModifier),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = spec.drawableRes),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(innerSize),
        )
    }
}

/** Illustrated ledger cover badge scaling cleanly from 20dp top-bar pills to 42dp management cards. */
@Composable
fun LedgerCoverBadge(
    iconKey: String?,
    name: String? = null,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    val artRes = resolveLedgerArtworkRes(iconKey = iconKey, name = name)
    if (size <= 24.dp) {
        Image(
            painter = painterResource(id = artRes),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = modifier.size(size),
        )
        return
    }

    val jade = LocalJadeColors.current
    val cornerRadius = (size.value * 0.30f).coerceIn(8f, 16f).dp
    val shape = RoundedCornerShape(cornerRadius)
    val container = MaterialTheme.colorScheme.primaryContainer
    val topAlpha = if (jade.isDark) 0.58f else 0.72f
    val bottomAlpha = if (jade.isDark) 0.32f else 0.38f
    val borderColor = MaterialTheme.colorScheme.primary.copy(alpha = if (jade.isDark) 0.28f else 0.16f)

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(container.copy(alpha = topAlpha), container.copy(alpha = bottomAlpha)),
                ),
            )
            .border(width = 0.5.dp, color = borderColor, shape = shape),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = artRes),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size((size.value * 0.78f).dp),
        )
    }
}
