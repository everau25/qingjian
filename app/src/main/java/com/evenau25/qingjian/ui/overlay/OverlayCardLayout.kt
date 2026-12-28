/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.ui.components.resolveAccountBrandSpec
import kotlin.math.min

/** Vertical [ScrollView] capping measured height so overlay quick-edit buttons stay visible above IME / landscape. */
@SuppressLint("ViewConstructor")
internal class OverlayEditorScrollView(context: Context, var maxHeightPx: Int = Int.MAX_VALUE) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cappedSpec = if (maxHeightPx in 1 until Int.MAX_VALUE) {
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val target = if (mode == MeasureSpec.UNSPECIFIED) maxHeightPx else min(size, maxHeightPx)
            MeasureSpec.makeMeasureSpec(target, MeasureSpec.AT_MOST)
        } else {
            heightMeasureSpec
        }
        super.onMeasure(widthMeasureSpec, cappedSpec)
    }
}

internal fun computeOverlayEditorMaxHeightPx(
    windowHeightPx: Int,
    topInsetPx: Int,
    bottomInsetPx: Int,
    chromeReservePx: Int,
    minHeightPx: Int,
): Int {
    val usable = (windowHeightPx - topInsetPx - bottomInsetPx).coerceAtLeast(minHeightPx)
    return (usable - chromeReservePx).coerceAtLeast(0).coerceAtLeast(min(minHeightPx, usable))
}

internal fun updateOverlayEditorMaxHeightFromInsets(
    context: Context,
    scrollView: OverlayEditorScrollView,
    windowHeightPx: Int,
    insets: WindowInsets,
): Int {
    val top = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    val bottom = maxOf(
        insets.getInsets(WindowInsets.Type.ime()).bottom,
        insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom,
    )
    val next = computeOverlayEditorMaxHeightPx(windowHeightPx, top, bottom, context.dpPx(216f), context.dpPx(96f))
    if (scrollView.maxHeightPx != next) {
        scrollView.maxHeightPx = next
        scrollView.requestLayout()
    }
    return next
}

internal data class OverlayEditSnapshot(
    val selectedType: TransactionKind,
    val selectedCategoryId: Long?,
    val selectedAccountId: Long?,
    val noteText: String,
)

/** Holds overlay quick-edit fields and restores the pre-expand snapshot when the user taps「取消」. */
internal class OverlayQuickEditState(
    var selectedType: TransactionKind,
    var selectedCategoryId: Long?,
    var selectedAccountId: Long?,
    var noteText: String,
) {
    var expanded: Boolean = false
        private set
    private var preExpandSnapshot: OverlayEditSnapshot? = null

    fun beginEdit(): Boolean {
        if (expanded) return false
        preExpandSnapshot = OverlayEditSnapshot(selectedType, selectedCategoryId, selectedAccountId, noteText)
        expanded = true
        return true
    }

    fun cancelEdit(): Boolean {
        if (!expanded) return false
        preExpandSnapshot?.let { snap ->
            selectedType = snap.selectedType
            selectedCategoryId = snap.selectedCategoryId
            selectedAccountId = snap.selectedAccountId
            noteText = snap.noteText
        }
        preExpandSnapshot = null
        expanded = false
        return true
    }
}

internal data class OverlayEditorViews(
    val container: LinearLayout,
    val scrollView: OverlayEditorScrollView,
    val actionRow: LinearLayout,
)

/** View references returned when assembling a [FloatingConfirmOverlay] card. */
internal class OverlayCardViews(
    val card: LinearLayout, val progressFill: View, val statusPill: TextView,
    val badgeContainer: FrameLayout, val badgeImageView: ImageView, val badgeTextView: TextView,
    val titleView: TextView, val accountIconTray: FrameLayout, val accountIconView: ImageView,
    val accountChipView: TextView, val amountView: TextView, val discountBadgeView: TextView,
    val compactActions: LinearLayout, val editorContainer: LinearLayout,
    val editorScrollView: OverlayEditorScrollView, val typeRow: LinearLayout,
    val categoryRow: LinearLayout, val accountRow: LinearLayout, val noteInput: EditText,
)

internal fun buildOverlayEditorContainer(
    context: Context, palette: OverlayPalette, typeRow: LinearLayout, categoryRow: LinearLayout,
    accountRow: LinearLayout, noteInput: EditText, isDryRun: Boolean, initialMaxHeightPx: Int,
    onCollapse: () -> Unit, onFullEdit: () -> Unit, onCommit: () -> Unit,
): OverlayEditorViews {
    val fieldsColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(context.sectionCaption("类型", palette))
        addView(typeRow)
        addView(context.sectionCaption("分类", palette))
        addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(categoryRow) })
        addView(context.sectionCaption("账户", palette))
        addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(accountRow) })
        addView(context.sectionCaption("备注 / 商户", palette))
        addView(noteInput, matchWrapParams(topPx = context.dpPx(2f), bottomPx = context.dpPx(4f)))
    }
    val scrollView = OverlayEditorScrollView(context, maxHeightPx = initialMaxHeightPx).apply {
        isVerticalScrollBarEnabled = true
        isFillViewport = false
        addView(fieldsColumn, matchWrapParams())
    }
    val actionRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        addView(context.pillButton("取消", Color.TRANSPARENT, palette.onSurfaceVariant, minHeightDp = 48f, bold = false, onClick = onCollapse), horizontalWrapParams(marginEndPx = context.dpPx(6f)))
        addView(context.pillButton("完整编辑", palette.surfaceLow, palette.onSurface, minHeightDp = 48f, onClick = onFullEdit), horizontalWrapParams(marginEndPx = context.dpPx(8f)))
        addView(context.pillButton(if (isDryRun) "完成预览" else "保存账单", palette.primary, palette.onPrimary, minHeightDp = 48f, onClick = onCommit), horizontalWrapParams())
    }
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(scrollView, matchWrapParams())
        addView(actionRow, matchWrapParams(topPx = context.dpPx(12f)))
    }
    return OverlayEditorViews(container, scrollView, actionRow)
}

internal fun buildOverlayCardViews(
    context: Context,
    palette: OverlayPalette,
    candidate: PendingCaptureCandidate,
    countdownSec: Int,
    isDryRun: Boolean,
    initialNote: String,
    maxWidthPx: Int,
    initialEditorMaxHeightPx: Int = Int.MAX_VALUE,
    onTapCard: () -> Unit,
    onIgnore: () -> Unit,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onFullEdit: () -> Unit,
    onCommit: () -> Unit,
    onFocusableChange: (Boolean) -> Unit,
): OverlayCardViews {
    val card = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.roundedBg(palette.surface, 22f, strokeColor = palette.hairline)
        elevation = context.dpF(8f)
        clipToOutline = true
    }

    val barTrack = FrameLayout(context).apply {
        setBackgroundColor(palette.primaryContainer)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dpPx(2.5f).coerceAtLeast(3))
    }
    val progressFill = View(context).apply {
        setBackgroundColor(palette.primary)
        layoutParams = FrameLayout.LayoutParams(maxWidthPx, ViewGroup.LayoutParams.MATCH_PARENT)
        pivotX = 0f
        visibility = if (countdownSec > 0) View.VISIBLE else View.GONE
    }
    barTrack.addView(progressFill)
    card.addView(barTrack)

    val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dpPx(14f), context.dpPx(8f), context.dpPx(14f), context.dpPx(12f))
    }
    body.addView(
        View(context).apply {
            background = context.roundedBg(palette.hairline, 2f)
            layoutParams = LinearLayout.LayoutParams(context.dpPx(32f), context.dpPx(3f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        },
    )

    val pkg = candidate.capture.origin.substringAfter(':', candidate.capture.origin)
    val appLabel = PaymentApps.byPackage(pkg)?.label
        ?: BankNotificationApp.byPackage(pkg)?.label
        ?: "自动记账"
    val statusPill = TextView(context).apply {
        text = if (countdownSec > 0) {
            context.getString(R.string.overlay_countdown_format, countdownSec)
        } else {
            "待手动保存"
        }
        setTextColor(palette.onPrimaryContainer)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.DEFAULT_BOLD
        background = context.roundedBg(palette.primaryContainer, 12f)
        setPadding(context.dpPx(8f), context.dpPx(2f), context.dpPx(8f), context.dpPx(2f))
    }
    val metaRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            TextView(context).apply {
                text = if (isDryRun) {
                    context.getString(R.string.overlay_meta_preview_format, appLabel)
                } else {
                    context.getString(R.string.overlay_meta_auto_format, appLabel)
                }
                setTextColor(palette.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            },
            horizontalWrapParams(weight = 1f, marginEndPx = context.dpPx(8f)),
        )
        addView(statusPill, horizontalWrapParams())
    }
    body.addView(metaRow, matchWrapParams(topPx = context.dpPx(4f)))

    val badgeImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = View.GONE
        layoutParams = FrameLayout.LayoutParams(context.dpPx(31f), context.dpPx(31f), Gravity.CENTER)
    }
    val badgeTextView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        includeFontPadding = false
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
    val badgeContainer = FrameLayout(context).apply {
        layoutParams = LinearLayout.LayoutParams(context.dpPx(42f), context.dpPx(42f)).apply {
            marginEnd = context.dpPx(10f)
        }
        addView(badgeImageView)
        addView(badgeTextView)
    }
    val titleView = TextView(context).apply {
        setTextColor(palette.onSurface)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.DEFAULT_BOLD
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    val accountIconView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = FrameLayout.LayoutParams(context.dpPx(15f), context.dpPx(15f), Gravity.CENTER)
    }
    val accountIconTray = FrameLayout(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            marginEnd = context.dpPx(5f)
        }
        addView(accountIconView)
    }
    val accountChipView = TextView(context).apply {
        setTextColor(palette.onSurfaceVariant)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    val accountChipRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(accountIconTray)
        addView(accountChipView, horizontalWrapParams(weight = 1f))
    }
    val amountView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
        typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = "tnum"
        isSingleLine = true
    }
    val discountBadgeView = TextView(context).apply {
        setTextColor(palette.discount)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = "tnum"
        background = context.roundedBg(palette.discountContainer, 8f)
        setPadding(context.dpPx(6f), context.dpPx(1.5f), context.dpPx(6f), context.dpPx(1.5f))
        isSingleLine = true
        visibility = View.GONE
    }
    val amountColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.END
        addView(amountView, horizontalWrapParams())
        addView(
            discountBadgeView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dpPx(2f)
            },
        )
    }
    val coreRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setOnClickListener { onTapCard() }
        addView(badgeContainer)
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleView)
                addView(accountChipRow, matchWrapParams(topPx = context.dpPx(2f)))
            },
            horizontalWrapParams(weight = 1f, marginEndPx = context.dpPx(8f)),
        )
        addView(amountColumn, horizontalWrapParams())
    }
    body.addView(coreRow, matchWrapParams(topPx = context.dpPx(10f)))

    val compactActions = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        addView(context.pillButton("忽略", Color.TRANSPARENT, palette.onSurfaceVariant, bold = false, onClick = onIgnore), horizontalWrapParams(marginEndPx = context.dpPx(6f)))
        addView(context.pillButton("改一下", palette.surfaceLow, palette.onSurface, onClick = onExpand), horizontalWrapParams(marginEndPx = context.dpPx(8f)))
        addView(context.pillButton(if (isDryRun) "关闭预览" else "立即保存", palette.primary, palette.onPrimary, onClick = onCommit), horizontalWrapParams())
    }
    body.addView(compactActions, matchWrapParams(topPx = context.dpPx(10f)))

    val typeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    val categoryRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    val accountRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    val noteInput = object : EditText(context) {
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) onFocusableChange(true)
            return super.onTouchEvent(event)
        }

        override fun performClick(): Boolean = super.performClick()
    }.apply {
        setText(initialNote)
        hint = "输入商户或备注"
        setHintTextColor(palette.onSurfaceVariant)
        setTextColor(palette.onSurface)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        inputType = InputType.TYPE_CLASS_TEXT
        minHeight = context.dpPx(48f)
        setPadding(context.dpPx(12f), context.dpPx(8f), context.dpPx(12f), context.dpPx(8f))
        background = context.roundedBg(palette.surfaceLow, 12f, strokeColor = palette.hairline)
        setOnFocusChangeListener { _, hasFocus -> onFocusableChange(hasFocus) }
    }
    val editorViews = buildOverlayEditorContainer(
        context = context,
        palette = palette,
        typeRow = typeRow,
        categoryRow = categoryRow,
        accountRow = accountRow,
        noteInput = noteInput,
        isDryRun = isDryRun,
        initialMaxHeightPx = initialEditorMaxHeightPx,
        onCollapse = onCollapse,
        onFullEdit = onFullEdit,
        onCommit = onCommit,
    )
    body.addView(editorViews.container, matchWrapParams(topPx = context.dpPx(8f)))
    card.addView(body)

    return OverlayCardViews(
        card, progressFill, statusPill, badgeContainer, badgeImageView, badgeTextView,
        titleView, accountIconTray, accountIconView, accountChipView,
        amountView, discountBadgeView, compactActions, editorViews.container, editorViews.scrollView,
        typeRow, categoryRow, accountRow, noteInput,
    )
}

internal fun populateOverlayEditorChips(
    context: Context,
    palette: OverlayPalette,
    views: OverlayCardViews,
    allowRefund: Boolean,
    selectedType: TransactionKind,
    selectedCategoryId: Long?,
    selectedAccountId: Long?,
    categories: List<Category>,
    accounts: List<Account>,
    onTypeSelected: (TransactionKind) -> Unit,
    onCategorySelected: (Long) -> Unit,
    onAccountSelected: (Long) -> Unit,
) {
    val types = overlaySelectableTypes(isLinkedRefund = allowRefund).map { kind ->
        kind to when (kind) {
            TransactionKind.EXPENSE -> "支出"
            TransactionKind.INCOME -> "收入"
            TransactionKind.REFUND -> "退款"
            TransactionKind.TRANSFER -> "转账"
        }
    }
    views.typeRow.removeAllViews()
    types.forEach { (kind, label) ->
        val selected = kind == selectedType
        views.typeRow.addView(
            context.pillButton(label, if (selected) palette.primary else palette.surfaceLow, if (selected) palette.onPrimary else palette.onSurface, minHeightDp = 48f, bold = selected) {
                onTypeSelected(kind)
            },
            horizontalWrapParams(marginEndPx = context.dpPx(8f)),
        )
    }

    val dir = if (selectedType == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
    views.categoryRow.removeAllViews()
    var selectedCategoryChip: View? = null
    categories.filter { !it.isArchived && it.direction == dir }.forEach { cat ->
        val selected = cat.id == selectedCategoryId
        val chip = context.pillButton(
            label = cat.name,
            bgColor = if (selected) palette.primaryContainer else palette.surfaceLow,
            textColor = if (selected) palette.onPrimaryContainer else palette.onSurface,
            minHeightDp = 48f,
            bold = selected,
            strokeColor = if (selected) palette.primary else null,
        ) {
            onCategorySelected(cat.id)
        }
        if (selected) selectedCategoryChip = chip
        views.categoryRow.addView(chip, horizontalWrapParams(marginEndPx = context.dpPx(8f)))
    }
    val categoryScroller = views.categoryRow.parent as? HorizontalScrollView
    val targetCategoryChip = selectedCategoryChip
    if (categoryScroller != null && targetCategoryChip != null) {
        categoryScroller.post {
            val viewWidth = categoryScroller.width
            val scrollX = categoryScroller.scrollX
            if (viewWidth <= 0 || targetCategoryChip.left < scrollX || targetCategoryChip.right > scrollX + viewWidth) {
                categoryScroller.scrollTo((targetCategoryChip.left - context.dpPx(12f)).coerceAtLeast(0), 0)
            }
        }
    }

    views.accountRow.removeAllViews()
    accounts.filter { !it.isArchived }.forEach { acc ->
        val selected = acc.id == selectedAccountId
        val brandDrawable = context.overlayAccountChipDrawable(resolveAccountBrandSpec(acc), palette, iconDp = 14f)
        val chip = context.pillButton(
            label = acc.name,
            bgColor = if (selected) palette.primaryContainer else palette.surfaceLow,
            textColor = if (selected) palette.onPrimaryContainer else palette.onSurface,
            minHeightDp = 48f,
            bold = selected,
            strokeColor = if (selected) palette.primary else null,
        ) {
            onAccountSelected(acc.id)
        }.apply {
            setCompoundDrawablesRelative(brandDrawable, null, null, null)
            compoundDrawablePadding = context.dpPx(6f)
        }
        views.accountRow.addView(chip, horizontalWrapParams(marginEndPx = context.dpPx(8f)))
    }
}
