/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.toColorInt
import kotlin.math.roundToInt

/** Warm Paper & Deep Jade palette snapshot used by the lightweight overlay View tree. */
internal data class OverlayPalette(
    val surface: Int,
    val surfaceLow: Int,
    val hairline: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val primary: Int,
    val onPrimary: Int,
    val primaryContainer: Int,
    val onPrimaryContainer: Int,
    val expense: Int,
    val expenseContainer: Int,
    val income: Int,
    val incomeContainer: Int,
    val refund: Int,
    val refundContainer: Int,
) {
    companion object {
        fun of(dark: Boolean): OverlayPalette = if (dark) {
            OverlayPalette(
                surface = 0xF5252E2B.toInt(),
                surfaceLow = 0xFF1C2220.toInt(),
                hairline = 0xFF27312E.toInt(),
                onSurface = 0xFFECF1EF.toInt(),
                onSurfaceVariant = 0xFF99A8A3.toInt(),
                primary = 0xFF4CC5B5.toInt(),
                onPrimary = 0xFF06332D.toInt(),
                primaryContainer = 0xFF123C36.toInt(),
                onPrimaryContainer = 0xFFB7EFE7.toInt(),
                expense = 0xFFF27A74.toInt(),
                expenseContainer = 0xFF3A1E1E.toInt(),
                income = 0xFF4CD495.toInt(),
                incomeContainer = 0xFF143526.toInt(),
                refund = 0xFFE8A866.toInt(),
                refundContainer = 0xFF382716.toInt(),
            )
        } else {
            OverlayPalette(
                surface = 0xFAFFFFFF.toInt(),
                surfaceLow = 0xFFF0F2EF.toInt(),
                hairline = 0xFFE2E7E4.toInt(),
                onSurface = 0xFF181E1C.toInt(),
                onSurfaceVariant = 0xFF5B6864.toInt(),
                primary = 0xFF1A7F72.toInt(),
                onPrimary = 0xFFFFFFFF.toInt(),
                primaryContainer = 0xFFDDF2EE.toInt(),
                onPrimaryContainer = 0xFF0B433C.toInt(),
                expense = 0xFFC9443F.toInt(),
                expenseContainer = 0xFFFDECEC.toInt(),
                income = 0xFF168557.toInt(),
                incomeContainer = 0xFFE4F6EE.toInt(),
                refund = 0xFFA85B24.toInt(),
                refundContainer = 0xFFFBF0E6.toInt(),
            )
        }
    }
}

internal fun Context.dpPx(dp: Float): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics).roundToInt()

internal fun Context.dpF(dp: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)

internal fun Context.roundedBg(
    fillColor: Int,
    radiusDp: Float,
    strokeColor: Int? = null,
    strokeDp: Float = 0.5f,
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = dpF(radiusDp)
    setColor(fillColor)
    if (strokeColor != null) {
        setStroke(dpPx(strokeDp).coerceAtLeast(1), strokeColor)
    }
}

internal fun Context.pillButton(
    label: String,
    bgColor: Int,
    textColor: Int,
    minHeightDp: Float = 40f,
    horizontalPadDp: Float = 14f,
    bold: Boolean = true,
    strokeColor: Int? = null,
    onClick: () -> Unit,
): TextView = TextView(this).apply {
    text = label
    setTextColor(textColor)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
    typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    gravity = Gravity.CENTER
    minHeight = dpPx(minHeightDp)
    minWidth = dpPx(48f)
    setPadding(dpPx(horizontalPadDp), dpPx(6f), dpPx(horizontalPadDp), dpPx(6f))
    background = roundedBg(bgColor, 18f, strokeColor = strokeColor)
    isClickable = true
    isFocusable = true
    isSingleLine = true
    ellipsize = TextUtils.TruncateAt.END
    setOnClickListener { onClick() }
}

internal fun Context.spacerView(widthDp: Float = 0f, heightDp: Float = 0f): View = View(this).apply {
    layoutParams = LinearLayout.LayoutParams(
        if (widthDp > 0f) dpPx(widthDp) else 0,
        if (heightDp > 0f) dpPx(heightDp) else 0,
    )
}

internal fun Context.sectionCaption(label: String, palette: OverlayPalette): TextView = TextView(this).apply {
    text = label
    setTextColor(palette.onSurfaceVariant)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
    setPadding(0, dpPx(8f), 0, dpPx(4f))
}

internal fun horizontalWrapParams(
    weight: Float = 0f,
    marginEndPx: Int = 0,
): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
    if (weight > 0f) 0 else ViewGroup.LayoutParams.WRAP_CONTENT,
    ViewGroup.LayoutParams.WRAP_CONTENT,
    weight,
).apply {
    marginEnd = marginEndPx
}

internal fun matchWrapParams(
    topPx: Int = 0,
    bottomPx: Int = 0,
): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
    ViewGroup.LayoutParams.MATCH_PARENT,
    ViewGroup.LayoutParams.WRAP_CONTENT,
).apply {
    topMargin = topPx
    bottomMargin = bottomPx
}

internal fun safeParseColor(hex: String, fallback: Int): Int =
    runCatching { hex.toColorInt() }.getOrDefault(fallback)
