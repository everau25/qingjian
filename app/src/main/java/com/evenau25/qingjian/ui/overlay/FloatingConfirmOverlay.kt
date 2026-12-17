/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min

/**
 * Lightweight native-View `TYPE_APPLICATION_OVERLAY` deferred-commit card (<15ms attach).
 * Positioned via `Gravity.TOP or Gravity.CENTER_HORIZONTAL`, `MATCH_PARENT` width / `WRAP_CONTENT`
 * height, and `WindowMetrics` top safe-area inset applied as root container padding.
 */
internal class FloatingConfirmOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val candidate: PendingCaptureCandidate,
    private val countdownSec: Int,
    darkTheme: Boolean,
    private val isDryRun: Boolean,
    private val categories: List<Category>,
    private val accounts: List<Account>,
    private val onCommit: (CaptureUserOverrides?) -> Unit,
    private val onDismiss: () -> Unit,
    private val onOpenFullEdit: (PendingCaptureCandidate, CaptureUserOverrides?) -> Unit,
) {
    private val palette = OverlayPalette.of(darkTheme)
    private var rootContainer: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var cardViews: OverlayCardViews? = null
    private var countdownAnimator: ValueAnimator? = null

    private var selectedType: TransactionKind = candidate.type
    private var selectedCategoryId: Long? = candidate.categoryId
    private var selectedAccountId: Long? = candidate.accountId
    private var noteText: String = candidate.merchant.ifBlank { candidate.note }
    private var expanded: Boolean = false
    private var paused: Boolean = countdownSec <= 0
    private var settled: Boolean = false
    private var attached: Boolean = false
    private var dragStartY: Float = 0f
    private var dragStartX: Float = 0f
    private var dragStartTimeMs: Long = 0L
    private var draggingUp: Boolean = false

    fun show(): Boolean {
        val metrics = windowManager.currentWindowMetrics
        val topInset = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
        ).top
        val maxCardWidth = min(metrics.bounds.width() - context.dpPx(24f), context.dpPx(376f))
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        val views = buildOverlayCardViews(
            context = context,
            palette = palette,
            candidate = candidate,
            countdownSec = countdownSec,
            isDryRun = isDryRun,
            initialNote = noteText,
            maxWidthPx = maxCardWidth,
            onTapCard = { toggleExpanded(true) },
            onIgnore = { dismissWithCallback(notifyDismiss = true) },
            onExpand = { toggleExpanded(true) },
            onCollapse = { toggleExpanded(false) },
            onFullEdit = ::openFullEdit,
            onCommit = ::commitNow,
            onFocusableChange = ::updateFocusable,
        )
        cardViews = views
        refreshSummaryTexts()

        val root = object : FrameLayout(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        pauseCountdown()
                        dragStartX = ev.rawX
                        dragStartY = ev.rawY
                        dragStartTimeMs = ev.eventTime
                        draggingUp = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = ev.rawY - dragStartY
                        val dx = ev.rawX - dragStartX
                        if (!expanded && dy < -touchSlop && abs(dy) > abs(dx) * 1.2f) {
                            draggingUp = true
                            return true
                        }
                    }
                    MotionEvent.ACTION_OUTSIDE -> if (expanded) updateFocusable(false)
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (!draggingUp) return super.onTouchEvent(event)
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        views.card.translationY = (event.rawY - dragStartY).coerceAtMost(0f)
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val dy = event.rawY - dragStartY
                        val dtSec = ((event.eventTime - dragStartTimeMs).coerceAtLeast(1L)) / 1000f
                        draggingUp = false
                        if (-dy > context.dpF(48f) || (-dy / dtSec) > context.dpF(600f)) {
                            dismissWithCallback(notifyDismiss = true)
                        } else {
                            views.card.animate().translationY(0f).setDuration(140L).start()
                        }
                        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }

            override fun performClick(): Boolean = super.performClick()
        }.apply {
            setPadding(context.dpPx(12f), topInset + context.dpPx(8f), context.dpPx(12f), context.dpPx(8f))
            clipChildren = false
            clipToPadding = false
            addView(
                views.card,
                FrameLayout.LayoutParams(maxCardWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL),
            )
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }

        return runCatching {
            windowManager.addView(root, params)
            rootContainer = root
            layoutParams = params
            attached = true
            views.card.translationY = -context.dpF(24f)
            views.card.alpha = 0f
            views.card.animate().translationY(0f).alpha(1f).setDuration(180L).start()
            if (countdownSec > 0) startCountdown()
            true
        }.getOrDefault(false)
    }

    /** Tears down the overlay immediately on the caller thread (must be main thread). */
    fun dismissImmediate(notifyDismiss: Boolean): Boolean {
        val wasVisible = attached
        countdownAnimator?.cancel()
        countdownAnimator = null
        removeWindow()
        if (wasVisible && notifyDismiss && !settled) {
            settled = true
            onDismiss()
        } else {
            settled = true
        }
        return wasVisible
    }

    private fun refreshEditorChips() {
        val views = cardViews ?: return
        populateOverlayEditorChips(
            context = context,
            palette = palette,
            views = views,
            allowRefund = candidate.refundOfId != null,
            selectedType = selectedType,
            selectedCategoryId = selectedCategoryId,
            selectedAccountId = selectedAccountId,
            categories = categories,
            accounts = accounts,
            onTypeSelected = { kind ->
                selectedType = kind
                val dir = if (kind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                if (categories.none { it.id == selectedCategoryId && it.direction == dir }) {
                    selectedCategoryId = categories.firstOrNull { it.direction == dir }?.id
                }
                refreshSummaryTexts()
                refreshEditorChips()
            },
            onCategorySelected = { id ->
                selectedCategoryId = id
                refreshSummaryTexts()
                refreshEditorChips()
            },
            onAccountSelected = { id ->
                selectedAccountId = id
                refreshSummaryTexts()
                refreshEditorChips()
            },
        )
    }

    private fun refreshSummaryTexts() {
        val views = cardViews ?: return
        val cat = categories.firstOrNull { it.id == selectedCategoryId }
        val catName = cat?.name ?: candidate.categoryName.ifBlank { "其他" }
        val accName = accounts.firstOrNull { it.id == selectedAccountId }?.name
            ?: candidate.accountName.ifBlank { "默认账户" }
        val formatted = BookkeepingMath.formatCents(candidate.amountCents, includeSymbol = true)
        val (signed, amtColor, badgeBg) = when (selectedType) {
            TransactionKind.EXPENSE -> Triple("-$formatted", palette.expense, palette.expenseContainer)
            TransactionKind.INCOME -> Triple("+$formatted", palette.income, palette.incomeContainer)
            TransactionKind.REFUND -> Triple("+$formatted", palette.refund, palette.refundContainer)
            TransactionKind.TRANSFER -> Triple(formatted, palette.onSurface, palette.surfaceLow)
        }
        views.badgeView.apply {
            text = catName.take(1)
            setTextColor(safeParseColor(cat?.colorHex.orEmpty(), amtColor))
            background = context.roundedBg(badgeBg, 20f)
        }
        views.titleView.text = noteText.ifBlank { catName }
        views.accountChipView.text = context.getString(R.string.overlay_account_chip_format, catName, accName)
        views.amountView.apply {
            text = signed
            setTextColor(amtColor)
        }
    }

    private fun toggleExpanded(show: Boolean) {
        val views = cardViews ?: return
        pauseCountdown()
        expanded = show
        if (show) {
            refreshEditorChips()
            views.compactActions.visibility = View.GONE
            views.editorContainer.visibility = View.VISIBLE
            views.statusPill.text = "快速编辑"
        } else {
            noteText = views.noteInput.text?.toString().orEmpty().trim()
            updateFocusable(false)
            views.editorContainer.visibility = View.GONE
            views.compactActions.visibility = View.VISIBLE
            views.statusPill.text = "已暂停"
            refreshSummaryTexts()
        }
    }

    private fun startCountdown() {
        val views = cardViews ?: return
        countdownAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = countdownSec * 1_000L
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val frac = anim.animatedValue as Float
                views.progressFill.scaleX = frac
                val remain = ceil(frac * countdownSec.toDouble()).toInt().coerceAtLeast(1)
                views.statusPill.text = context.getString(R.string.overlay_countdown_format, remain)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!paused && !settled && attached) commitNow()
                }
            })
            start()
        }
    }

    private fun pauseCountdown() {
        if (paused) return
        paused = true
        countdownAnimator?.cancel()
        countdownAnimator = null
        if (!expanded) cardViews?.statusPill?.text = "已暂停"
    }

    private fun buildOverrides(): CaptureUserOverrides {
        val currentNote = if (expanded) cardViews?.noteInput?.text?.toString().orEmpty().trim() else noteText
        return CaptureUserOverrides(
            type = selectedType,
            categoryId = selectedCategoryId,
            accountId = selectedAccountId,
            merchant = currentNote.ifBlank { candidate.merchant },
            note = if (currentNote != candidate.merchant) currentNote else candidate.note,
            confirmPosted = true,
        )
    }

    private fun commitNow() {
        if (settled) return
        settled = true
        countdownAnimator?.cancel()
        countdownAnimator = null
        val overrides = buildOverrides()
        removeWindow()
        onCommit(overrides)
    }

    private fun openFullEdit() {
        if (settled) return
        settled = true
        countdownAnimator?.cancel()
        countdownAnimator = null
        val overrides = buildOverrides()
        removeWindow()
        onOpenFullEdit(candidate, overrides)
    }

    private fun dismissWithCallback(notifyDismiss: Boolean) {
        if (settled) return
        settled = true
        countdownAnimator?.cancel()
        countdownAnimator = null
        removeWindow()
        if (notifyDismiss) onDismiss()
    }

    private fun updateFocusable(focusable: Boolean) {
        val root = rootContainer ?: return
        val params = layoutParams ?: return
        if (!attached) return
        val notFocusable = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
        if (focusable && notFocusable) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            runCatching { windowManager.updateViewLayout(root, params) }
        } else if (!focusable && !notFocusable) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            runCatching { windowManager.updateViewLayout(root, params) }
        }
    }

    private fun removeWindow() {
        if (!attached) return
        attached = false
        val root = rootContainer
        rootContainer = null
        layoutParams = null
        cardViews = null
        if (root != null) runCatching { windowManager.removeViewImmediate(root) }
    }
}
