/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TrendPoint
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.hypot

/**
 * Computes Fritsch-Carlson monotone cubic Hermite slopes for uniformly spaced [values].
 * Every output slope is finite, zero-clamped on flat segments and local extrema, and constrained
 * within the monotonicity circle (`alpha^2 + beta^2 <= 9`) so sparse or single-expense months
 * render smoothly without negative undershoot or needle-like overshoot spikes.
 */
fun computeMonotoneCubicSlopes(values: List<Float>): List<Float> {
    val n = values.size
    if (n == 0) return emptyList()
    if (n == 1) return listOf(0f)

    val safe = DoubleArray(n) { i ->
        val v = values[i]
        if (v.isFinite()) v.toDouble() else 0.0
    }
    val delta = DoubleArray(n - 1) { k ->
        val d = safe[k + 1] - safe[k]
        if (d.isFinite()) d else 0.0
    }

    val slopes = DoubleArray(n)
    slopes[0] = delta[0]
    slopes[n - 1] = delta[n - 2]

    for (i in 1 until n - 1) {
        val prev = delta[i - 1]
        val next = delta[i]
        slopes[i] = if (prev == 0.0 || next == 0.0 || (prev > 0.0) != (next > 0.0)) {
            0.0
        } else {
            0.5 * (prev + next)
        }
    }

    for (k in 0 until n - 1) {
        val d = delta[k]
        if (d == 0.0) {
            slopes[k] = 0.0
            slopes[k + 1] = 0.0
            continue
        }
        val alpha = slopes[k] / d
        val beta = slopes[k + 1] / d
        if (!alpha.isFinite() || alpha < 0.0) {
            slopes[k] = 0.0
        }
        if (!beta.isFinite() || beta < 0.0) {
            slopes[k + 1] = 0.0
        }
        val clampedAlpha = slopes[k] / d
        val clampedBeta = slopes[k + 1] / d
        val norm = hypot(clampedAlpha, clampedBeta)
        if (norm > 3.0 && norm.isFinite()) {
            val scale = 3.0 / norm
            slopes[k] = scale * clampedAlpha * d
            slopes[k + 1] = scale * clampedBeta * d
        }
    }

    return List(n) { i ->
        val s = slopes[i]
        if (s.isFinite()) s.coerceIn(-1e30, 1e30).toFloat() else 0f
    }
}

internal fun DrawScope.drawTrendGridLines(
    gridColor: Color,
    topPad: Float,
    chartHeight: Float,
) {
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
}

internal fun DrawScope.drawDailyAverageLine(
    avgRatio: Float,
    topPad: Float,
    chartHeight: Float,
    baselineY: Float,
    accent: Color,
) {
    val y = (baselineY - chartHeight * avgRatio.coerceIn(0f, 1f)).coerceIn(topPad, baselineY)
    drawLine(
        color = accent.copy(alpha = 0.44f),
        start = Offset(0f, y),
        end = Offset(size.width, y),
        strokeWidth = 1.2.dp.toPx(),
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 7f), 0f),
    )
    drawCircle(
        color = accent.copy(alpha = 0.65f),
        radius = 2.2.dp.toPx(),
        center = Offset(2.5.dp.toPx(), y),
    )
}

internal fun DrawScope.drawRoundedTrendBars(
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
    val barWidth = (slot * 0.54f).coerceIn(6.dp.toPx(), 24.dp.toPx())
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

internal fun DrawScope.drawMonotoneAreaLine(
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
    val normalized = values.map { (it.toDouble() / safeMax).toFloat().coerceIn(0f, 1f) }
    val slopes = computeMonotoneCubicSlopes(normalized)
    val stepX = width / (values.size - 1).coerceAtLeast(1)
    val coords = normalized.mapIndexed { i, v ->
        Offset(i * stepX, baselineY - chartHeight * v)
    }

    val linePath = Path().apply {
        moveTo(coords.first().x, coords.first().y)
        for (k in 0 until normalized.lastIndex) {
            val v0 = normalized[k]
            val v1 = normalized[k + 1]
            val lo = minOf(v0, v1)
            val hi = maxOf(v0, v1)
            val c1Val = (v0 + slopes[k] / 3f).coerceIn(lo, hi).coerceIn(0f, 1f)
            val c2Val = (v1 - slopes[k + 1] / 3f).coerceIn(lo, hi).coerceIn(0f, 1f)
            val x0 = coords[k].x
            val x1 = coords[k + 1].x
            cubicTo(
                x0 + stepX / 3f,
                baselineY - chartHeight * c1Val,
                x1 - stepX / 3f,
                baselineY - chartHeight * c2Val,
                x1,
                coords[k + 1].y,
            )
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
        brush = Brush.verticalGradient(
            listOf(accent.copy(alpha = 0.24f), accent.copy(alpha = 0.01f)),
            topPad,
            baselineY,
        ),
    )
    drawPath(
        path = linePath,
        color = accent,
        style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
    )

    // Highlight sparse non-zero points softly so single/few-spend months read clearly.
    val nonZeroIndices = values.indices.filter { values[it] > 0L }
    val peakIdx = nonZeroIndices.maxByOrNull { values[it] }
    if (nonZeroIndices.size in 1..6) {
        for (idx in nonZeroIndices) {
            if (idx == activeIdx || idx == peakIdx) continue
            val pt = coords[idx]
            drawCircle(color = surfaceColor, radius = 3.5.dp.toPx(), center = pt)
            drawCircle(color = accent.copy(alpha = 0.72f), radius = 2.2.dp.toPx(), center = pt)
        }
    }
    if (activeIdx != null && activeIdx in coords.indices) {
        val pt = coords[activeIdx]
        drawLine(accent.copy(alpha = 0.34f), Offset(pt.x, topPad), Offset(pt.x, baselineY), 1.dp.toPx())
        drawCircle(color = accent.copy(alpha = 0.20f), radius = 9.dp.toPx(), center = pt)
        drawCircle(color = surfaceColor, radius = 5.4.dp.toPx(), center = pt)
        drawCircle(color = accent, radius = 3.6.dp.toPx(), center = pt)
    } else if (peakIdx != null) {
        val pt = coords[peakIdx]
        drawCircle(color = accent.copy(alpha = 0.18f), radius = 7.5.dp.toPx(), center = pt)
        drawCircle(color = surfaceColor, radius = 4.6.dp.toPx(), center = pt)
        drawCircle(color = accent, radius = 3.0.dp.toPx(), center = pt)
    }
}

internal fun pickTrendAxisLabels(points: List<TrendPoint>, periodType: StatsPeriodType): List<String> {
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

internal fun formatTrendAxisLabel(cents: Long): String {
    val yuan = BigDecimal.valueOf(cents, 2)
    return when {
        cents >= 1_000_000L -> "¥" + yuan.divide(BigDecimal(1_000), 1, RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString() + "k"
        cents % 100L == 0L -> "¥${cents / 100L}"
        else -> "¥" + yuan.setScale(0, RoundingMode.HALF_UP).toPlainString()
    }
}
