/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.nav

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import com.evenau25.qingjian.R
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

internal data class MainTabSpec(
    val route: AppRoute,
    val label: String,
    @DrawableRes val artRes: Int,
)

internal val MAIN_TABS: List<MainTabSpec> = listOf(
    MainTabSpec(HomeRoute, "明细", R.drawable.ic_nav_bills),
    MainTabSpec(AssetsRoute, "资产", R.drawable.ic_nav_assets),
    MainTabSpec(CalendarRoute, "日历", R.drawable.ic_nav_calendar),
    MainTabSpec(StatsRoute, "统计", R.drawable.ic_nav_stats),
)

/**
 * Warm frosted capsule navigation bar with bespoke illustrated tab icons + detached jade-gradient
 * `+` FAB nestled inside a soft bottom gradient scrim and capped at 460dp on wide/landscape screens.
 */
@Composable
internal fun FloatingTabChrome(
    currentDest: NavDestination?,
    onSelectTab: (AppRoute) -> Unit,
    onTapAdd: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val bg = MaterialTheme.colorScheme.background
    val bottomScrim = Brush.verticalGradient(
        colorStops = arrayOf(
            0.00f to Color.Transparent,
            0.34f to bg.copy(alpha = 0.70f),
            0.72f to bg.copy(alpha = 0.94f),
            1.00f to bg,
        ),
    )
    val fabGradient = Brush.linearGradient(
        colors = listOf(jade.heroGradientStart, jade.heroGradientEnd),
        start = Offset(0f, 0f),
        end = Offset(140f, 140f),
    )
    val inactiveColorFilter = remember {
        ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0.18f) })
    }
    val inactiveAlpha = if (jade.isDark) 0.62f else 0.56f
    val activeBorder = MaterialTheme.colorScheme.primary.copy(
        alpha = if (jade.isDark) 0.30f else 0.22f,
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(bottomScrim)
            .padding(top = 20.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = JadeSpacing.lg, end = JadeSpacing.lg, bottom = JadeSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(58.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (jade.isDark) 0.95f else 0.97f),
                border = BorderStroke(0.75.dp, jade.hairline),
                shadowElevation = if (jade.isDark) 4.dp else 6.dp,
            ) {
                ClampedFontScale(maxScale = 1.15f) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 5.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MAIN_TABS.forEach { tab ->
                            val selected = currentDest?.hasRoute(tab.route::class) == true
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxSize()
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                    )
                                    .then(
                                        if (selected) {
                                            Modifier.border(0.5.dp, activeBorder, CircleShape)
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .clickable { onSelectTab(tab.route) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    Box(
                                        modifier = Modifier.size(24.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Image(
                                            painter = painterResource(id = tab.artRes),
                                            contentDescription = tab.label,
                                            contentScale = ContentScale.Fit,
                                            colorFilter = if (selected) null else inactiveColorFilter,
                                            modifier = Modifier
                                                .size(if (selected) 24.dp else 22.dp)
                                                .alpha(if (selected) 1f else inactiveAlpha),
                                        )
                                    }
                                    Text(
                                        text = tab.label,
                                        fontSize = 11.sp,
                                        lineHeight = 13.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Surface(
                shape = CircleShape,
                color = jade.heroCard,
                border = if (jade.isDark) BorderStroke(1.dp, jade.heroBorder) else null,
                shadowElevation = if (jade.isDark) 4.dp else 7.dp,
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onTapAdd),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(fabGradient),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "记一笔",
                        tint = jade.onHeroCard,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
        }
    }
}
