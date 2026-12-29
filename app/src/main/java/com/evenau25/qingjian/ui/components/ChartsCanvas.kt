/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.domain.model.CategoryStatItem
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TrendPoint
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyLarge
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Clean-room Compose Canvas trend visualization:
 * - `WEEK` (7 buckets) & `YEAR` (12 buckets): rounded vertical bars.
 * - `MONTH` (28–31 buckets): Fritsch-Carlson monotone cubic area + line curve (zero overshoot).
 * Supports optional dashed daily-average reference line, tap/drag scrubbing, and privacy masking.
 */
@Composable
fun TrendBarOrLineChart(
    points: List<TrendPoint>,
    periodType: StatsPeriodType,
    isIncome: Boolean,
    privacyMask: Boolean,
    selectedIndex: Int?,
    onSelectIndex: (Int?) -> Unit,
    modifier: Modifier = Modifier,
    dailyAvgCents: Long? = null,
    avgLabelPrefix: String = defaultTrendAverageLabelPrefix(periodType),
) {
    val jade = LocalJadeColors.current
    val accent = if (isIncome) jade.income else MaterialTheme.colorScheme.primary
    val accentMuted = accent.copy(alpha = 0.28f)
    val gridColor = jade.hairline
    val surfaceColor = MaterialTheme.colorScheme.surface
    val values = points.map { (if (isIncome) it.incomeCents else it.expenseCents).coerceAtLeast(0L) }
    val maxVal = values.maxOrNull()?.coerceAtLeast(0L) ?: 0L
    val safeAvg = dailyAvgCents?.takeIf { it > 0L && maxVal > 0L }
    val scaleMax = maxOf(maxVal, safeAvg ?: 0L)
    val avgRatio = safeAvg?.takeIf { scaleMax > 0L }?.let { (it.toDouble() / scaleMax.toDouble()).toFloat().coerceIn(0f, 1f) }
    val activeIdx = selectedIndex?.takeIf { it in points.indices }
    val activePoint = activeIdx?.let { points[it] }
    val activeValue = activeIdx?.let { values[it] }
    val latestPoints by rememberUpdatedState(points)
    val latestActiveIdx by rememberUpdatedState(activeIdx)
    val latestOnSelectIndex by rememberUpdatedState(onSelectIndex)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().height(24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (activePoint != null && activeValue != null) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.14f))
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "${activePoint.label} · ${formatDisplayMoney(activeValue, privacyMask)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                        maxLines = 1,
                    )
                }
            } else {
                Text(
                    text = "轻点或滑动查看明细",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = if (maxVal == 0L || privacyMask) "" else "峰值 ${formatTrendAxisLabel(maxVal)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(JadeSpacing.sm))

        val scrubModifier = Modifier
            .fillMaxSize()
            .pointerInput(periodType, isIncome, points) {
                if (points.isEmpty()) return@pointerInput
                detectTapGestures { offset ->
                    dispatchTrendTap(
                        tapX = offset.x,
                        chartWidth = size.width.toFloat(),
                        bucketCountProvider = { latestPoints.size },
                        activeIndexProvider = { latestActiveIdx },
                        onSelectProvider = { latestOnSelectIndex },
                    )
                }
            }
            .pointerInput(periodType, isIncome, points) {
                if (points.isEmpty()) return@pointerInput
                detectHorizontalDragGestures { change, _ ->
                    if (
                        dispatchTrendDrag(
                            dragX = change.position.x,
                            chartWidth = size.width.toFloat(),
                            bucketCountProvider = { latestPoints.size },
                            onSelectProvider = { latestOnSelectIndex },
                        )
                    ) {
                        change.consume()
                    }
                }
            }

        Box(modifier = Modifier.fillMaxWidth().height(156.dp)) {
            Canvas(modifier = scrubModifier) {
                val topPad = 10.dp.toPx()
                val bottomPad = 6.dp.toPx()
                val chartHeight = (size.height - topPad - bottomPad).coerceAtLeast(1f)
                val baselineY = topPad + chartHeight
                drawTrendGridLines(gridColor = gridColor, topPad = topPad, chartHeight = chartHeight)
                if (points.isEmpty()) return@Canvas
                val safeMax = if (scaleMax <= 0L) 1.0 else scaleMax.toDouble()
                if (avgRatio != null) {
                    drawDailyAverageLine(avgRatio, topPad, chartHeight, baselineY, accent)
                }
                if (periodType == StatsPeriodType.MONTH && points.size >= 2) {
                    drawMonotoneAreaLine(values, safeMax, size.width, topPad, chartHeight, baselineY, accent, surfaceColor, activeIdx)
                } else {
                    drawRoundedTrendBars(values, safeMax, size.width, topPad, chartHeight, baselineY, accent, accentMuted, activeIdx)
                }
            }
            if (safeAvg != null && avgRatio != null && !privacyMask) {
                val offsetY = (10f + 140f * (1f - avgRatio) - 10f).coerceIn(0f, 134f).dp
                ClampedFontScale(1.05f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(y = offsetY)
                            .clip(RoundedCornerShape(6.dp))
                            .background(surfaceColor.copy(alpha = 0.90f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = formatTrendAverageBadgeText(safeAvg, avgLabelPrefix),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 12.sp, fontWeight = FontWeight.Medium),
                            color = accent,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (label in pickTrendAxisLabels(points, periodType)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Interactive Compose Canvas donut ring (184dp) with centered summary, tap-to-highlight slices,
 * and an optional top-5 interactive pill legend strip below the ring.
 */
@Composable
fun CategoryDonutChart(
    items: List<CategoryStatItem>,
    totalCents: Long,
    isIncome: Boolean,
    privacyMask: Boolean,
    selectedIndex: Int?,
    onSelectIndex: (Int?) -> Unit,
    modifier: Modifier = Modifier,
    showLegend: Boolean = false,
    centerLabel: String? = null,
) {
    val jade = LocalJadeColors.current
    val activeIdx = selectedIndex?.takeIf { it in items.indices }
    val activeItem = activeIdx?.let { items[it] }
    val trackColor = MaterialTheme.colorScheme.surfaceContainer
    val primaryFallback = MaterialTheme.colorScheme.primary
    val safeTotal = totalCents.coerceAtLeast(0L)
    val sliceColors = items.map {
        resolveBadgeColors(it.colorHex, it.iconKey, isIncome, jade.isDark, primaryFallback).foreground
    }
    val sweepAngles = computeDonutSweepAngles(items.map { it.amountCents }, safeTotal)
    val latestSweepAngles by rememberUpdatedState(sweepAngles)
    val latestActiveIdx by rememberUpdatedState(activeIdx)
    val latestOnSelectIndex by rememberUpdatedState(onSelectIndex)

    Column(
        modifier = modifier.fillMaxWidth().padding(vertical = JadeSpacing.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(modifier = Modifier.size(184.dp), contentAlignment = Alignment.Center) {
            Canvas(
                modifier = Modifier
                    .size(184.dp)
                    .pointerInput(isIncome, items, sweepAngles) {
                        if (sweepAngles.isEmpty()) return@pointerInput
                        detectTapGestures { offset ->
                            dispatchDonutTap(
                                tapX = offset.x,
                                tapY = offset.y,
                                canvasWidth = size.width.toFloat(),
                                canvasHeight = size.height.toFloat(),
                                sweepAnglesProvider = { latestSweepAngles },
                                activeIndexProvider = { latestActiveIdx },
                                onSelectProvider = { latestOnSelectIndex },
                            )
                        }
                    },
            ) {
                val baseStroke = 21.dp.toPx()
                val pad = 14.dp.toPx()
                val arcSize = Size(size.width - pad * 2f, size.height - pad * 2f)
                val topLeft = Offset(pad, pad)
                if (sweepAngles.isEmpty()) {
                    drawArc(trackColor, 0f, 360f, false, topLeft, arcSize, style = Stroke(width = baseStroke))
                    return@Canvas
                }
                val gap = if (sweepAngles.count { it > 1f } > 1) 1.8f else 0f
                var start = -90f
                for (i in sweepAngles.indices) {
                    val rawSweep = sweepAngles[i]
                    val drawSweep = (rawSweep - gap).coerceAtLeast(0f)
                    val isSelected = activeIdx == i
                    val alpha = if (activeIdx == null || isSelected) 1f else 0.34f
                    val strokeW = if (isSelected) baseStroke + 4.5.dp.toPx() else baseStroke
                    if (drawSweep > 0f) {
                        drawArc(
                            color = sliceColors[i].copy(alpha = alpha),
                            startAngle = start,
                            sweepAngle = drawSweep,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokeW, cap = StrokeCap.Butt),
                        )
                    }
                    start += rawSweep
                }
            }
            DonutCenterLabel(
                activeItem = activeItem,
                safeTotal = safeTotal,
                itemCount = items.size,
                isIncome = isIncome,
                privacyMask = privacyMask,
                centerLabel = centerLabel,
            )
        }
        if (showLegend && items.isNotEmpty()) {
            Spacer(modifier = Modifier.height(JadeSpacing.sm))
            DonutTopLegendStrip(
                items = items,
                sliceColors = sliceColors,
                activeIdx = activeIdx,
                onSelectIndex = onSelectIndex,
            )
        }
    }
}

@Composable
private fun DonutCenterLabel(
    activeItem: CategoryStatItem?,
    safeTotal: Long,
    itemCount: Int,
    isIncome: Boolean,
    privacyMask: Boolean,
    centerLabel: String? = null,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 26.dp)) {
        Text(
            text = activeItem?.categoryName ?: centerLabel ?: if (isIncome) "总收入" else "支出",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        ClampedFontScale(1.1f) {
            Text(
                text = formatDisplayMoney(activeItem?.amountCents ?: safeTotal, privacyMask),
                style = MoneyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (activeItem != null) {
            Text(
                text = "${formatPercent(activeItem.ratio)} · ${activeItem.transactionCount} 笔",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
            )
        } else {
            Text(
                text = if (itemCount == 0) "暂无分类" else "$itemCount 个分类",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DonutTopLegendStrip(
    items: List<CategoryStatItem>,
    sliceColors: List<Color>,
    activeIdx: Int?,
    onSelectIndex: (Int?) -> Unit,
) {
    val jade = LocalJadeColors.current
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items.take(5).forEachIndexed { idx, item ->
            val color = sliceColors[idx]
            val isSelected = activeIdx == idx
            Surface(
                shape = CircleShape,
                color = if (isSelected) color.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(JadeRadii.hairline, if (isSelected) color.copy(alpha = 0.50f) else jade.hairline),
                modifier = Modifier.clip(CircleShape).clickable { onSelectIndex(if (isSelected) null else idx) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(color))
                    Text(
                        text = "${item.categoryName} ${formatPercent(item.ratio)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isSelected) color else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

internal fun defaultTrendAverageLabelPrefix(periodType: StatsPeriodType): String =
    if (periodType == StatsPeriodType.YEAR) "月均" else "均"

internal fun formatTrendAverageBadgeText(
    averageCents: Long,
    labelPrefix: String,
): String = "$labelPrefix ${formatTrendAxisLabel(averageCents)}"

fun formatPercent(ratio: Double): String {
    val safe = if (ratio.isFinite()) ratio.coerceIn(0.0, 1.0) else 0.0
    val pct = safe * 100.0
    return BigDecimal.valueOf(pct).setScale(1, RoundingMode.HALF_UP).toPlainString() + "%"
}
