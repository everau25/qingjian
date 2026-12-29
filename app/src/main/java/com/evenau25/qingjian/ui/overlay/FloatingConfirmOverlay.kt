/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.ui.components.resolveAccountBrandSpec
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
import com.evenau25.qingjian.ui.state.formatKindDisplayMoney
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.toArgb
import kotlin.math.abs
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
    private val privacyMaskEnabled: Boolean = false,
    private val isDryRun: Boolean,
    private val categories: List<Category>,
    private val accounts: List<Account>,
    private val onCommit: (CaptureUserOverrides?) -> Unit,
    private val onDismiss: () -> Unit,
    private val onOpenFullEdit: (PendingCaptureCandidate, CaptureUserOverrides?) -> Unit,
) {
    private val palette = OverlayPalette.of(darkTheme)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val countdown = OverlayCountdownController(countdownSec, SystemClock::elapsedRealtime)
    private val countdownTickRunnable = object : Runnable {
        override fun run() {
            onCountdownTick()
        }
    }
    private var rootContainer: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var cardViews: OverlayCardViews? = null

    private val editState = OverlayQuickEditState(
        selectedType = initialOverlayType(candidate),
        selectedCategoryId = candidate.categoryId,
        selectedAccountId = candidate.accountId,
        noteText = candidate.merchant.ifBlank { candidate.note },
    )
    private var attached: Boolean = false
    private var dragStartY: Float = 0f
    private var dragStartX: Float = 0f
    private var dragStartTimeMs: Long = 0L
    private var draggingUp: Boolean = false

    /** True when the user has manually interacted with or expanded this card (or manual mode is on). */
    val isUserInteracting: Boolean
        get() = editState.expanded || countdown.userPaused

    /** True when this overlay is attached, unsettled, and currently hidden for a screenshot capture. */
    val isTemporarilyHidden: Boolean
        get() = attached && !countdown.settled && countdown.hiddenForScreenshot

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
            initialNote = editState.noteText,
            maxWidthPx = maxCardWidth,
            onTapCard = { toggleExpanded(true) },
            onIgnore = { dismissWithCallback(notifyDismiss = true) },
            onExpand = { toggleExpanded(true) },
            onCollapse = { toggleExpanded(false) },
            onFullEdit = ::openFullEdit,
            onCommit = { commitNow(explicitUserConfirm = true) },
            onFocusableChange = ::updateFocusable,
        )
        updateOverlayEditorMaxHeightFromInsets(context, views.editorScrollView, metrics.bounds.height(), metrics.windowInsets)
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
                        if (!editState.expanded && dy < -touchSlop && abs(dy) > abs(dx) * 1.2f) {
                            draggingUp = true
                            return true
                        }
                    }
                    MotionEvent.ACTION_OUTSIDE -> if (editState.expanded) updateFocusable(false)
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
            setOnApplyWindowInsetsListener { _, insets ->
                updateOverlayEditorMaxHeightFromInsets(context, views.editorScrollView, windowManager.currentWindowMetrics.bounds.height(), insets)
                insets
            }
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
            @Suppress("DEPRECATION")
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            fitInsetsTypes = WindowInsets.Type.ime()
        }

        return runCatching {
            windowManager.addView(root, params)
            rootContainer = root
            layoutParams = params
            attached = true
            views.card.translationY = -context.dpF(24f)
            views.card.alpha = 0f
            views.card.animate().translationY(0f).alpha(1f).setDuration(180L).start()
            if (countdownSec > 0 && !countdown.hiddenForScreenshot) startCountdown()
            true
        }.getOrDefault(false)
    }

    /** Temporarily hides or restores the overlay around `screencap` without losing edits or bill state. */
    fun setTemporarilyHidden(hidden: Boolean): Boolean {
        val root = rootContainer ?: return false
        if (!attached || countdown.settled) return false
        if (!countdown.setHiddenForScreenshot(hidden)) return false
        if (hidden) {
            stopCountdownTimer()
            root.visibility = View.INVISIBLE
        } else {
            root.visibility = View.VISIBLE
            if (!countdown.userPaused && countdownSec > 0) {
                startCountdown()
            }
        }
        return true
    }

    /** Immediately commits the active un-settled card (used when a new bill supersedes an idle countdown). */
    fun commitImmediate(): Boolean {
        if (!attached || countdown.settled) return false
        commitNow(explicitUserConfirm = false)
        return true
    }

    /** Tears down the overlay immediately on the caller thread (must be main thread). */
    fun dismissImmediate(notifyDismiss: Boolean): Boolean {
        val wasVisible = attached
        val shouldNotify = countdown.markDismissedBeforeCancel()
        stopCountdownTimer()
        removeWindow()
        if (wasVisible && notifyDismiss && shouldNotify) {
            onDismiss()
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
            selectedType = editState.selectedType,
            selectedCategoryId = editState.selectedCategoryId,
            selectedAccountId = editState.selectedAccountId,
            categories = categories,
            accounts = accounts,
            onTypeSelected = { kind ->
                val selection = applyOverlayTypeSelection(
                    candidate = candidate,
                    currentType = editState.selectedType,
                    requestedType = kind,
                    currentCategoryId = editState.selectedCategoryId,
                    categories = categories,
                )
                editState.selectedType = selection.type
                editState.selectedCategoryId = selection.categoryId
                refreshSummaryTexts()
                refreshEditorChips()
            },
            onCategorySelected = { id ->
                val dir = if (editState.selectedType == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                if (categories.any { !it.isArchived && it.id == id && it.direction == dir }) {
                    editState.selectedCategoryId = id
                    refreshSummaryTexts()
                    refreshEditorChips()
                }
            },
            onAccountSelected = { id ->
                editState.selectedAccountId = id
                refreshSummaryTexts()
                refreshEditorChips()
            },
        )
    }

    private fun refreshSummaryTexts() {
        val views = cardViews ?: return
        val selectedType = editState.selectedType
        val selectedCategoryId = editState.selectedCategoryId
        val selectedAccountId = editState.selectedAccountId
        val cat = categories.firstOrNull { it.id == selectedCategoryId }
            ?: if (selectedCategoryId == null) {
                categories.firstOrNull { !it.isArchived && it.name == candidate.categoryName }
            } else {
                null
            }
        val catName = cat?.name ?: candidate.categoryName.ifBlank { "其他" }
        val selectedAccount = accounts.firstOrNull { it.id == selectedAccountId }
        val accName = selectedAccount?.name ?: candidate.accountName.ifBlank { "默认账户" }
        val displayAmount = formatKindDisplayMoney(candidate.amountCents, selectedType, privacyMaskEnabled)
        val (amtColor, fallbackBg) = when (selectedType) {
            TransactionKind.EXPENSE -> palette.expense to palette.expenseContainer
            TransactionKind.INCOME -> palette.income to palette.incomeContainer
            TransactionKind.REFUND -> palette.refund to palette.refundContainer
            TransactionKind.TRANSFER -> palette.onSurface to palette.surfaceLow
        }
        val badgeColors = resolveBadgeColors(
            rawHex = cat?.colorHex,
            iconKey = cat?.iconKey,
            isIncome = selectedType == TransactionKind.INCOME,
            isDark = palette.isDark,
            fallback = ComposeColor(amtColor),
        )
        val badgeTint = if (selectedType == TransactionKind.REFUND) palette.refund else badgeColors.foreground.toArgb()
        val badgeBg = if (selectedType == TransactionKind.REFUND) {
            fallbackBg
        } else {
            applyOverlayAlpha(badgeColors.accent.toArgb(), if (palette.isDark) 0.24f else 0.14f)
        }
        val badgeStroke = applyOverlayAlpha(badgeTint, 0.22f)
        val artworkRes = if (selectedType == TransactionKind.EXPENSE || selectedType == TransactionKind.INCOME) {
            resolveCategoryArtworkRes(cat?.iconKey, isIncome = selectedType == TransactionKind.INCOME)
        } else {
            null
        }
        views.badgeContainer.background = context.roundedBg(badgeBg, 14f, strokeColor = badgeStroke)
        if (artworkRes != null) {
            views.badgeImageView.setImageResource(artworkRes)
            views.badgeImageView.visibility = View.VISIBLE
            views.badgeTextView.visibility = View.GONE
        } else {
            views.badgeImageView.visibility = View.GONE
            views.badgeTextView.apply {
                text = catName.take(1)
                setTextColor(badgeTint)
                visibility = View.VISIBLE
            }
        }
        val accountSpec = if (selectedAccount != null) {
            resolveAccountBrandSpec(selectedAccount)
        } else {
            resolveAccountBrandSpec(iconKey = null, kind = null, accountName = accName)
        }
        context.bindOverlayAccountIcon(views.accountIconTray, views.accountIconView, accountSpec, palette)
        views.titleView.text = editState.noteText.ifBlank { catName }
        views.accountChipView.text = context.getString(R.string.overlay_account_chip_format, catName, accName)
        views.amountView.apply {
            text = displayAmount
            setTextColor(amtColor)
        }
        val discountText = formatOverlayDiscountBadge(
            selectedType = selectedType,
            amountCents = candidate.amountCents,
            discountCents = candidate.discountCents,
            privacyMaskEnabled = privacyMaskEnabled,
        )
        views.discountBadgeView.apply {
            if (discountText != null) {
                text = discountText
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }
    }

    private fun toggleExpanded(show: Boolean) {
        val views = cardViews ?: return
        pauseCountdown()
        if (show) {
            if (!editState.beginEdit()) return
            views.noteInput.setText(editState.noteText)
            refreshEditorChips()
            views.compactActions.visibility = View.GONE
            views.editorContainer.visibility = View.VISIBLE
            views.statusPill.text = "快速编辑"
        } else {
            if (!editState.cancelEdit()) return
            views.noteInput.setText(editState.noteText)
            views.noteInput.clearFocus()
            updateFocusable(false)
            views.editorContainer.visibility = View.GONE
            views.compactActions.visibility = View.VISIBLE
            views.statusPill.text = "已暂停"
            refreshSummaryTexts()
        }
    }

    private fun startCountdown() {
        val views = cardViews ?: return
        stopCountdownTimer()
        if (!countdown.start()) return
        val initial = countdown.tick() ?: return
        views.progressFill.scaleX = initial.progressFraction
        if (initial.expired) {
            commitNow(explicitUserConfirm = false)
            return
        }
        views.statusPill.text = context.getString(R.string.overlay_countdown_format, initial.remainingSeconds)
        mainHandler.postDelayed(countdownTickRunnable, COUNTDOWN_TICK_MS)
    }

    private fun onCountdownTick() {
        val views = cardViews ?: return
        if (!attached || countdown.settled) return
        val tick = countdown.tick() ?: return
        views.progressFill.scaleX = tick.progressFraction
        if (tick.expired) {
            commitNow(explicitUserConfirm = false)
        } else {
            views.statusPill.text = context.getString(R.string.overlay_countdown_format, tick.remainingSeconds)
            mainHandler.postDelayed(countdownTickRunnable, COUNTDOWN_TICK_MS)
        }
    }

    private fun stopCountdownTimer() {
        mainHandler.removeCallbacks(countdownTickRunnable)
    }

    private fun pauseCountdown() {
        if (!countdown.pauseByUser()) return
        stopCountdownTimer()
        if (!editState.expanded) cardViews?.statusPill?.text = "已暂停"
    }

    private fun buildOverrides(explicitUserConfirm: Boolean): CaptureUserOverrides {
        val currentNote = if (editState.expanded) cardViews?.noteInput?.text?.toString().orEmpty().trim() else editState.noteText
        return buildOverlayOverrides(
            candidate = candidate,
            selectedType = editState.selectedType,
            selectedCategoryId = editState.selectedCategoryId,
            selectedAccountId = editState.selectedAccountId,
            currentNote = currentNote,
            explicitUserConfirm = explicitUserConfirm,
            categories = categories,
        )
    }

    private fun commitNow(explicitUserConfirm: Boolean) {
        if (!countdown.trySettleForCommit()) return
        stopCountdownTimer()
        val overrides = buildOverrides(explicitUserConfirm = explicitUserConfirm)
        removeWindow()
        onCommit(overrides)
    }

    private fun openFullEdit() {
        if (!countdown.trySettleForCommit()) return
        stopCountdownTimer()
        val overrides = buildOverrides(explicitUserConfirm = false)
        removeWindow()
        onOpenFullEdit(candidate, overrides)
    }

    private fun dismissWithCallback(notifyDismiss: Boolean) {
        if (!countdown.markDismissedBeforeCancel()) return
        stopCountdownTimer()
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

    companion object {
        private const val COUNTDOWN_TICK_MS = 33L
    }
}
