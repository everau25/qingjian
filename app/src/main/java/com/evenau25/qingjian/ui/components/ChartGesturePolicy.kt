/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Inner hole radius ratio relative to outer donut radius for tap hit-testing. */
internal const val DONUT_INNER_RADIUS_RATIO: Float = 0.48f

/** Maps a horizontal canvas coordinate [x] within [width] to a bucket index in `0 until count`. */
internal fun xToBucketIndex(x: Float, width: Float, count: Int): Int {
    if (count <= 1 || width <= 0f || !x.isFinite() || !width.isFinite()) return 0
    val normalized = (x / width).coerceIn(0f, 1f)
    return (normalized * (count - 1)).roundToInt().coerceIn(0, count - 1)
}

/**
 * Resolves the next selection index after tapping the trend chart.
 * Tapping the currently active bucket deselects it (`null`); tapping another bucket selects it.
 */
internal fun resolveTrendTapSelection(
    tapX: Float,
    chartWidth: Float,
    bucketCount: Int,
    currentSelectedIndex: Int?,
): Int? {
    if (bucketCount <= 0) return null
    val validActive = currentSelectedIndex?.takeIf { it in 0 until bucketCount }
    val hit = xToBucketIndex(tapX, chartWidth, bucketCount)
    return if (hit == validActive) null else hit
}

/** Resolves the bucket index while horizontally scrubbing the trend chart. */
internal fun resolveTrendDragSelection(
    dragX: Float,
    chartWidth: Float,
    bucketCount: Int,
): Int? {
    if (bucketCount <= 0) return null
    return xToBucketIndex(dragX, chartWidth, bucketCount)
}

/**
 * Dispatches a trend tap using supplier lambdas (backed by `rememberUpdatedState` in Compose)
 * so long-lived `pointerInput` coroutines always target the latest bucket count, active index,
 * and selection callback across same-length month switches and Expense <-> Income toggles.
 */
internal fun dispatchTrendTap(
    tapX: Float,
    chartWidth: Float,
    bucketCountProvider: () -> Int,
    activeIndexProvider: () -> Int?,
    onSelectProvider: () -> ((Int?) -> Unit),
): Boolean {
    val count = bucketCountProvider()
    if (count <= 0) return false
    val next = resolveTrendTapSelection(
        tapX = tapX,
        chartWidth = chartWidth,
        bucketCount = count,
        currentSelectedIndex = activeIndexProvider(),
    )
    onSelectProvider().invoke(next)
    return true
}

/**
 * Dispatches a horizontal trend drag using supplier lambdas (backed by `rememberUpdatedState`)
 * so scrubbing always targets the latest bucket count and selection callback.
 */
internal fun dispatchTrendDrag(
    dragX: Float,
    chartWidth: Float,
    bucketCountProvider: () -> Int,
    onSelectProvider: () -> ((Int?) -> Unit),
): Boolean {
    val count = bucketCountProvider()
    if (count <= 0) return false
    val next = resolveTrendDragSelection(
        dragX = dragX,
        chartWidth = chartWidth,
        bucketCount = count,
    )
    onSelectProvider().invoke(next)
    return true
}

/** Computes slice sweep angles in degrees `[0f, 360f]` proportional to [totalCents]. */
internal fun computeDonutSweepAngles(
    amountCentsList: List<Long>,
    totalCents: Long,
): List<Float> {
    val safeTotal = totalCents.coerceAtLeast(0L)
    if (safeTotal <= 0L || amountCentsList.isEmpty()) return emptyList()
    return amountCentsList.map { amount ->
        ((amount.coerceAtLeast(0L).toDouble() / safeTotal.toDouble()) * 360.0)
            .toFloat()
            .coerceIn(0f, 360f)
    }
}

/**
 * Hit-tests a tap point ([tapX], [tapY]) against a centered donut ring whose angles start
 * at 12 o'clock (`-90°`) and proceed clockwise.
 * Returns the hit positive-sweep slice index, or `null` if inside the hole or outside the ring.
 */
internal fun hitTestDonutSlice(
    tapX: Float,
    tapY: Float,
    canvasWidth: Float,
    canvasHeight: Float,
    sweepAngles: List<Float>,
): Int? {
    if (sweepAngles.isEmpty() || canvasWidth <= 0f || canvasHeight <= 0f) return null
    if (!tapX.isFinite() || !tapY.isFinite() || !canvasWidth.isFinite() || !canvasHeight.isFinite()) return null
    val cx = canvasWidth / 2f
    val cy = canvasHeight / 2f
    val dx = tapX - cx
    val dy = tapY - cy
    val dist = hypot(dx, dy)
    val outerR = minOf(canvasWidth, canvasHeight) / 2f
    val innerR = outerR * DONUT_INNER_RADIUS_RATIO
    if (dist < innerR || dist > outerR) return null

    var angle = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI) + 90.0
    if (angle < 0.0) angle += 360.0
    if (angle >= 360.0) angle %= 360.0

    var cursor = 0.0
    var lastPositiveIdx: Int? = null
    for (i in sweepAngles.indices) {
        val sweep = sweepAngles[i].toDouble()
        if (!sweep.isFinite() || sweep <= 0.0) continue
        lastPositiveIdx = i
        val next = cursor + sweep
        if (angle >= cursor && angle < next) {
            return i
        }
        cursor = next
    }
    // Guard IEEE-754 rounding near 360° when positive slices sum to a full circle.
    if (lastPositiveIdx != null && cursor > 0.0 && angle <= cursor + 1e-3) {
        return lastPositiveIdx
    }
    return null
}

/**
 * Resolves the next selected slice index after tapping the donut chart.
 * Tapping an already-selected slice deselects it (`null`); tapping outside the ring clears selection.
 */
internal fun resolveDonutTapSelection(
    tapX: Float,
    tapY: Float,
    canvasWidth: Float,
    canvasHeight: Float,
    sweepAngles: List<Float>,
    currentSelectedIndex: Int?,
): Int? {
    val hit = hitTestDonutSlice(
        tapX = tapX,
        tapY = tapY,
        canvasWidth = canvasWidth,
        canvasHeight = canvasHeight,
        sweepAngles = sweepAngles,
    ) ?: return null
    val validActive = currentSelectedIndex?.takeIf { it in sweepAngles.indices }
    return if (hit == validActive) null else hit
}

/**
 * Dispatches a donut tap using supplier lambdas (backed by `rememberUpdatedState` in Compose)
 * so `pointerInput` always hit-tests against the latest sweep geometry, active index, and callback.
 */
internal fun dispatchDonutTap(
    tapX: Float,
    tapY: Float,
    canvasWidth: Float,
    canvasHeight: Float,
    sweepAnglesProvider: () -> List<Float>,
    activeIndexProvider: () -> Int?,
    onSelectProvider: () -> ((Int?) -> Unit),
): Boolean {
    val sweeps = sweepAnglesProvider()
    if (sweeps.isEmpty()) return false
    val next = resolveDonutTapSelection(
        tapX = tapX,
        tapY = tapY,
        canvasWidth = canvasWidth,
        canvasHeight = canvasHeight,
        sweepAngles = sweeps,
        currentSelectedIndex = activeIndexProvider(),
    )
    onSelectProvider().invoke(next)
    return true
}
