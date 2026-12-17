/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.CategoryStatItem
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TrendPoint
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyLarge
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Clean-room Compose Canvas trend visualization:
 * - `WEEK` (7 buckets) & `YEAR` (12 buckets): rounded vertical bars.
 * - `MONTH` (28–31 buckets): smooth cubic Bézier area + line curve.
 * Supports tap and horizontal drag scrubbing with safe zero-division guards.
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
) {
    val jade = LocalJadeColors.current
    val accent = if (isIncome) jade.income else MaterialTheme.colorScheme.primary
    val accentMuted = accent.copy(alpha = 0.28f)
    val gridColor = jade.hairline
    val surfaceColor = MaterialTheme.colorScheme.surface
    val values = points.map { (if (isIncome) it.incomeCents else it.expenseCents).coerceAtLeast(0L) }
    val maxVal = values.maxOrNull()?.coerceAtLeast(0L) ?: 0L
    val activeIdx = selectedIndex?.takeIf { it in points.indices }
    val activePoint = activeIdx?.let { points[it] }
    val activeValue = activeIdx?.let { values[it] }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp),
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
                text = if (maxVal == 0L || privacyMask) "" else "峰值 ${formatAxisLabel(maxVal)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(JadeSpacing.sm))
        val scrubModifier = Modifier
            .fillMaxWidth()
            .height(156.dp)
            .pointerInput(points.size) {
                if (points.isEmpty()) return@pointerInput
                detectTapGestures { offset ->
                    val idx = xToBucketIndex(offset.x, size.width.toFloat(), points.size)
                    onSelectIndex(if (idx == activeIdx) null else idx)
                }
            }
            .pointerInput(points.size) {
                if (points.isEmpty()) return@pointerInput
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    onSelectIndex(xToBucketIndex(change.position.x, size.width.toFloat(), points.size))
                }
            }

        Canvas(modifier = scrubModifier) {
            val topPad = 10.dp.toPx()
            val bottomPad = 6.dp.toPx()
            val chartHeight = (size.height - topPad - bottomPad).coerceAtLeast(1f)
            val baselineY = topPad + chartHeight
            val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)
            for (step in 0..2) {
                val y = topPad + chartHeight * (step / 2f)
                drawLine(
                    color = gridColor,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1f,
                    pathEffect = if (step < 2) dash else null,
                )
            }
            if (points.isEmpty()) return@Canvas
            val safeMax = if (maxVal <= 0L) 1.0 else maxVal.toDouble()
            if (periodType == StatsPeriodType.MONTH && points.size >= 2) {
                drawSmoothAreaLine(
                    values = values,
                    safeMax = safeMax,
                    width = size.width,
                    topPad = topPad,
                    chartHeight = chartHeight,
                    baselineY = baselineY,
                    accent = accent,
                    surfaceColor = surfaceColor,
                    activeIdx = activeIdx,
                )
            } else {
                drawRoundedBars(
                    values = values,
                    safeMax = safeMax,
                    width = size.width,
                    topPad = topPad,
                    chartHeight = chartHeight,
                    baselineY = baselineY,
                    accent = accent,
                    accentMuted = accentMuted,
                    activeIdx = activeIdx,
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val labels = pickAxisLabels(points, periodType)
            for (label in labels) {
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

/** Interactive Compose Canvas donut ring with centered summary and tap-to-highlight slices. */
@Composable
fun CategoryDonutChart(
    items: List<CategoryStatItem>,
    totalCents: Long,
    isIncome: Boolean,
    privacyMask: Boolean,
    selectedIndex: Int?,
    onSelectIndex: (Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeIdx = selectedIndex?.takeIf { it in items.indices }
    val activeItem = activeIdx?.let { items[it] }
    val trackColor = MaterialTheme.colorScheme.surfaceContainer
    val primaryFallback = MaterialTheme.colorScheme.primary
    val safeTotal = totalCents.coerceAtLeast(0L)
    val sliceColors = items.map { parseColorHex(it.colorHex, primaryFallback) }
    val sweepAngles = if (safeTotal <= 0L || items.isEmpty()) {
        emptyList()
    } else {
        items.map { (it.amountCents.coerceAtLeast(0L).toFloat() / safeTotal.toFloat()) * 360f }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = JadeSpacing.xs),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(196.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(
                modifier = Modifier
                    .size(196.dp)
                    .pointerInput(sweepAngles) {
                        if (sweepAngles.isEmpty()) return@pointerInput
                        detectTapGestures { offset ->
                            val cx = size.width / 2f
                            val cy = size.height / 2f
                            val dx = offset.x - cx
                            val dy = offset.y - cy
                            val dist = hypot(dx, dy)
                            val outerR = size.width / 2f
                            val innerR = outerR * 0.48f
                            if (dist < innerR || dist > outerR) {
                                onSelectIndex(null)
                                return@detectTapGestures
                            }
                            var angle = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat() + 90f
                            if (angle < 0f) angle += 360f
                            var cursor = 0f
                            var hit: Int? = null
                            for (i in sweepAngles.indices) {
                                val next = cursor + sweepAngles[i]
                                if (angle in cursor..next) {
                                    hit = i
                                    break
                                }
                                cursor = next
                            }
                            onSelectIndex(if (hit == activeIdx) null else hit)
                        }
                    },
            ) {
                val baseStroke = 24.dp.toPx()
                val pad = 16.dp.toPx()
                val arcSize = Size(size.width - pad * 2f, size.height - pad * 2f)
                val topLeft = Offset(pad, pad)
                if (sweepAngles.isEmpty()) {
                    drawArc(
                        color = trackColor,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = baseStroke),
                    )
                    return@Canvas
                }
                val gap = if (sweepAngles.count { it > 1f } > 1) 1.5f else 0f
                var start = -90f
                for (i in sweepAngles.indices) {
                    val rawSweep = sweepAngles[i]
                    val drawSweep = (rawSweep - gap).coerceAtLeast(0f)
                    val isSelected = activeIdx == i
                    val alpha = if (activeIdx == null || isSelected) 1f else 0.35f
                    val strokeW = if (isSelected) baseStroke + 5.dp.toPx() else baseStroke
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
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 28.dp),
            ) {
                if (activeItem != null) {
                    val pctText = formatPercent(activeItem.ratio)
                    Text(
                        text = activeItem.categoryName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    ClampedFontScale(1.1f) {
                        Text(
                            text = formatDisplayMoney(activeItem.amountCents, privacyMask),
                            style = MoneyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = "$pctText · ${activeItem.transactionCount} 笔",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                } else {
                    Text(
                        text = if (isIncome) "总收入" else "净支出",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    ClampedFontScale(1.1f) {
                        Text(
                            text = formatDisplayMoney(safeTotal, privacyMask),
                            style = MoneyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = if (items.isEmpty()) "暂无分类" else "${items.size} 个分类",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRoundedBars(
    values: List<Long>,
    safeMax: Double,
    width: Float,
    topPad: Float,
    chartHeight: Float,
    baselineY: Float,
    accent: Color,
    accentMuted: Color,
    activeIdx: Int?,
) {
    val count = values.size.coerceAtLeast(1)
    val slot = width / count
    val barWidth = (slot * 0.56f).coerceIn(6.dp.toPx(), 24.dp.toPx())
    val radius = CornerRadius(barWidth / 2f, barWidth / 2f)
    for (i in values.indices) {
        val ratio = (values[i].toDouble() / safeMax).toFloat().coerceIn(0f, 1f)
        val rawH = chartHeight * ratio
        val h = if (values[i] > 0L) rawH.coerceAtLeast(4.dp.toPx()) else 2.dp.toPx()
        val x = i * slot + (slot - barWidth) / 2f
        val y = (baselineY - h).coerceAtLeast(topPad)
        val color = when {
            values[i] == 0L -> accentMuted.copy(alpha = 0.35f)
            activeIdx == null || activeIdx == i -> accent
            else -> accentMuted
        }
        drawRoundRect(
            color = color,
            topLeft = Offset(x, y),
            size = Size(barWidth, baselineY - y),
            cornerRadius = radius,
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSmoothAreaLine(
    values: List<Long>,
    safeMax: Double,
    width: Float,
    topPad: Float,
    chartHeight: Float,
    baselineY: Float,
    accent: Color,
    surfaceColor: Color,
    activeIdx: Int?,
) {
    val stepX = width / (values.size - 1).coerceAtLeast(1)
    val coords = values.mapIndexed { i, v ->
        Offset(i * stepX, baselineY - chartHeight * (v.toDouble() / safeMax).toFloat().coerceIn(0f, 1f))
    }
    val linePath = Path().apply {
        moveTo(coords.first().x, coords.first().y)
        for (i in 1 until coords.size) {
            val prev = coords[i - 1]
            val curr = coords[i]
            val midX = (prev.x + curr.x) / 2f
            cubicTo(midX, prev.y, midX, curr.y, curr.x, curr.y)
        }
    }
    val fillPath = Path().apply {
        addPath(linePath)
        lineTo(coords.last().x, baselineY)
        lineTo(coords.first().x, baselineY)
        close()
    }
    drawPath(
        path = fillPath,
        brush = Brush.verticalGradient(listOf(accent.copy(alpha = 0.24f), accent.copy(alpha = 0.01f)), topPad, baselineY),
    )
    drawPath(path = linePath, color = accent, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round))
    if (activeIdx != null && activeIdx in coords.indices) {
        val pt = coords[activeIdx]
        drawLine(accent.copy(alpha = 0.35f), Offset(pt.x, topPad), Offset(pt.x, baselineY), 1.dp.toPx())
        drawCircle(color = surfaceColor, radius = 5.5.dp.toPx(), center = pt)
        drawCircle(color = accent, radius = 3.8.dp.toPx(), center = pt)
    }
}

private fun xToBucketIndex(x: Float, width: Float, count: Int): Int {
    if (count <= 1 || width <= 0f) return 0
    val normalized = (x / width).coerceIn(0f, 1f)
    return (normalized * (count - 1)).roundToInt().coerceIn(0, count - 1)
}

private fun pickAxisLabels(points: List<TrendPoint>, periodType: StatsPeriodType): List<String> {
    if (points.isEmpty()) return emptyList()
    return when (periodType) {
        StatsPeriodType.WEEK -> points.map { it.label }
        StatsPeriodType.YEAR -> points.mapIndexedNotNull { idx, pt ->
            if (idx % 2 == 0 || idx == points.lastIndex) pt.label else null
        }
        StatsPeriodType.MONTH -> {
            val indices = listOf(0, points.size / 4, points.size / 2, (points.size * 3) / 4, points.lastIndex)
                .distinct()
                .filter { it in points.indices }
            indices.map { points[it].label }
        }
    }
}

private fun formatAxisLabel(cents: Long): String {
    val yuan = BigDecimal.valueOf(cents, 2)
    return when {
        cents >= 1_000_000L -> "¥" + yuan.divide(BigDecimal(1_000), 1, RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString() + "k"
        cents % 100L == 0L -> "¥${cents / 100L}"
        else -> "¥" + yuan.setScale(0, RoundingMode.HALF_UP).toPlainString()
    }
}

fun formatPercent(ratio: Double): String {
    val safe = if (ratio.isFinite()) ratio.coerceIn(0.0, 1.0) else 0.0
    val pct = safe * 100.0
    return BigDecimal.valueOf(pct).setScale(1, RoundingMode.HALF_UP).toPlainString() + "%"
}
