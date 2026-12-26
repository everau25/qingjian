/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import com.evenau25.qingjian.ui.components.AccountBrandSpec
import com.evenau25.qingjian.ui.components.shouldUseLightBrandTray
import kotlin.math.roundToInt

/** Warm Ivory Paper & Ink-Jade Velvet palette snapshot used by the lightweight overlay View tree. */
internal data class OverlayPalette(
    val isDark: Boolean,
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
    val discount: Int,
    val discountContainer: Int,
) {
    companion object {
        fun of(dark: Boolean): OverlayPalette = if (dark) {
            OverlayPalette(
                isDark = true,
                surface = 0xF51E2825.toInt(),
                surfaceLow = 0xFF1B2320.toInt(),
                hairline = 0xFF26322E.toInt(),
                onSurface = 0xFFEEF3F1.toInt(),
                onSurfaceVariant = 0xFF95A6A0.toInt(),
                primary = 0xFF4AD0BE.toInt(),
                onPrimary = 0xFF06332D.toInt(),
                primaryContainer = 0xFF133E38.toInt(),
                onPrimaryContainer = 0xFFC0F3EB.toInt(),
                expense = 0xFFF47C76.toInt(),
                expenseContainer = 0xFF3A1F1F.toInt(),
                income = 0xFF4DD89B.toInt(),
                incomeContainer = 0xFF143627.toInt(),
                refund = 0xFFEDA964.toInt(),
                refundContainer = 0xFF392817.toInt(),
                discount = 0xFF5CE0BE.toInt(),
                discountContainer = 0xFF143A32.toInt(),
            )
        } else {
            OverlayPalette(
                isDark = false,
                surface = 0xFAFFFFFF.toInt(),
                surfaceLow = 0xFFF1EFE9.toInt(),
                hairline = 0xFFE8E6DF.toInt(),
                onSurface = 0xFF191E1C.toInt(),
                onSurfaceVariant = 0xFF636C68.toInt(),
                primary = 0xFF147A6E.toInt(),
                onPrimary = 0xFFFFFFFF.toInt(),
                primaryContainer = 0xFFDCF3EE.toInt(),
                onPrimaryContainer = 0xFF0A423B.toInt(),
                expense = 0xFFD64541.toInt(),
                expenseContainer = 0xFFFDF0EF.toInt(),
                income = 0xFF158B5B.toInt(),
                incomeContainer = 0xFFE5F7EF.toInt(),
                refund = 0xFFB8621E.toInt(),
                refundContainer = 0xFFFCF2E8.toInt(),
                discount = 0xFF0F8A6C.toInt(),
                discountContainer = 0xFFE3F6F0.toInt(),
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

internal fun applyOverlayAlpha(argb: Int, alphaFraction: Float): Int {
    val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt()
    return (argb and 0x00FFFFFF) or (a shl 24)
}

internal fun Context.bindOverlayAccountIcon(
    tray: FrameLayout,
    iconView: ImageView,
    spec: AccountBrandSpec,
    palette: OverlayPalette,
) {
    iconView.setImageResource(spec.drawableRes)
    if (shouldUseLightBrandTray(spec, palette.isDark)) {
        val pad = dpPx(2f).coerceAtLeast(2)
        tray.setPadding(pad, pad, pad, pad)
        tray.background = roundedBg(Color.argb(240, 239, 244, 242), 4.5f, strokeColor = palette.hairline)
    } else {
        tray.setPadding(0, 0, 0, 0)
        tray.background = null
    }
}

internal fun Context.overlayAccountChipDrawable(
    spec: AccountBrandSpec,
    palette: OverlayPalette,
    iconDp: Float = 14f,
): Drawable? {
    val raw = ContextCompat.getDrawable(this, spec.drawableRes)?.mutate() ?: return null
    val iconPx = dpPx(iconDp)
    return if (shouldUseLightBrandTray(spec, palette.isDark)) {
        val padPx = dpPx(2f).coerceAtLeast(2)
        val totalPx = iconPx + padPx * 2
        val tray = roundedBg(Color.argb(240, 239, 244, 242), 4.5f, strokeColor = palette.hairline)
        LayerDrawable(arrayOf(tray, raw)).apply {
            setLayerInset(1, padPx, padPx, padPx, padPx)
            setBounds(0, 0, totalPx, totalPx)
        }
    } else {
        raw.apply { setBounds(0, 0, iconPx, iconPx) }
    }
}
