/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import kotlin.math.ceil

/**
 * Pure stateful coordinator preventing silent transaction drops when floating confirmation
 * overlays collide with rapid screenshots or consecutive bills.
 *
 * Invariants:
 * - Temporary screenshot hiding NEVER drops or commits the active candidate.
 * - Incoming bills while the active card is still auto-counting down (not user-edited) auto-commit
 *   the active bill immediately and display the new bill.
 * - Incoming bills while the user is actively editing/paused are queued FIFO (up to [maxQueued]);
 *   if the queue overflows, the oldest queued bill is auto-committed instead of silently discarded.
 */
internal class OverlayQueueCoordinator<T>(
    private val maxQueued: Int = MAX_QUEUED_OVERLAYS,
) {
    init {
        require(maxQueued >= 1) { "maxQueued must be >= 1" }
    }

    sealed class IncomingDecision<out T> {
        data class ShowNow<T>(val item: T) : IncomingDecision<T>()
        data class CommitActiveAndShowNew<T>(val toCommit: T, val toShow: T) : IncomingDecision<T>()
        data object Enqueued : IncomingDecision<Nothing>()
        data class CommitEvictedAndEnqueue<T>(val evictedToCommit: T) : IncomingDecision<T>()
    }

    private var active: T? = null
    private val queue = ArrayDeque<T>()
    private var hiddenForScreenshot: Boolean = false

    fun activeItem(): T? = active

    fun queuedCount(): Int = queue.size

    fun isHiddenForScreenshot(): Boolean = hiddenForScreenshot

    fun onIncoming(item: T, activeIsUserInteracting: Boolean): IncomingDecision<T> {
        val current = active
        if (current == null) {
            active = item
            return IncomingDecision.ShowNow(item)
        }
        if (!activeIsUserInteracting) {
            active = item
            return IncomingDecision.CommitActiveAndShowNew(toCommit = current, toShow = item)
        }
        return if (queue.size >= maxQueued) {
            val evicted = queue.removeFirst()
            queue.addLast(item)
            IncomingDecision.CommitEvictedAndEnqueue(evictedToCommit = evicted)
        } else {
            queue.addLast(item)
            IncomingDecision.Enqueued
        }
    }

    /** Marks the active slot settled and returns the next queued candidate to display, if any. */
    fun onActiveSettled(settledItem: T? = null): T? {
        if (settledItem != null && active !== settledItem) {
            return null
        }
        active = null
        hiddenForScreenshot = false
        val next = queue.removeFirstOrNull() ?: return null
        active = next
        return next
    }

    /** Records temporary screenshot hide/restore without altering active or queued bills. */
    fun setHiddenForScreenshot(hidden: Boolean): Boolean {
        if (active == null) {
            hiddenForScreenshot = false
            return false
        }
        if (hiddenForScreenshot == hidden) return false
        hiddenForScreenshot = hidden
        return true
    }

    /** Clears active & queued slots, returning any unsaved non-dry-run items so callers can commit safely. */
    fun drainAll(): List<T> {
        val items = ArrayList<T>(queue.size + 1)
        active?.let(items::add)
        while (queue.isNotEmpty()) {
            items.add(queue.removeFirst())
        }
        active = null
        hiddenForScreenshot = false
        return items
    }

    companion object {
        const val MAX_QUEUED_OVERLAYS: Int = 4
    }
}

/**
 * Pure monotonic-clock countdown & settlement state machine decoupled from Android `ValueAnimator`
 * (immune to 0x developer animation scale and cancel-reentrancy).
 */
internal class OverlayCountdownController(
    countdownSec: Int,
    private val nowElapsedMs: () -> Long,
) {
    data class TickResult(
        val progressFraction: Float,
        val remainingSeconds: Int,
        val expired: Boolean,
    )

    val totalDurationMs: Long = countdownSec.coerceAtLeast(0) * 1_000L
    var remainingMs: Long = totalDurationMs
        private set
    var userPaused: Boolean = countdownSec <= 0
        private set
    var hiddenForScreenshot: Boolean = false
        private set
    var settled: Boolean = false
        private set
    var dismissed: Boolean = false
        private set

    private var running: Boolean = false
    private var deadlineElapsedMs: Long = 0L

    fun start(): Boolean {
        if (settled || dismissed || userPaused || hiddenForScreenshot || totalDurationMs <= 0L) {
            return false
        }
        val effectiveMs = remainingMs.coerceIn(MIN_RESUME_MS, totalDurationMs)
        remainingMs = effectiveMs
        deadlineElapsedMs = nowElapsedMs() + effectiveMs
        running = true
        return true
    }

    fun tick(): TickResult? {
        if (!running || settled || dismissed || userPaused || hiddenForScreenshot || totalDurationMs <= 0L) {
            return null
        }
        val left = (deadlineElapsedMs - nowElapsedMs()).coerceAtLeast(0L)
        remainingMs = left
        if (left <= 0L) {
            running = false
            return TickResult(progressFraction = 0f, remainingSeconds = 0, expired = true)
        }
        val frac = (left.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
        val sec = ceil(left.toDouble() / 1_000.0).toInt().coerceAtLeast(1)
        return TickResult(progressFraction = frac, remainingSeconds = sec, expired = false)
    }

    fun pauseByUser(): Boolean {
        if (userPaused) return false
        if (running) {
            remainingMs = (deadlineElapsedMs - nowElapsedMs()).coerceAtLeast(0L)
            running = false
        }
        userPaused = true
        return true
    }

    fun setHiddenForScreenshot(hidden: Boolean): Boolean {
        if (settled || dismissed) return false
        if (hidden) {
            if (hiddenForScreenshot) return false
            hiddenForScreenshot = true
            if (running) {
                remainingMs = (deadlineElapsedMs - nowElapsedMs()).coerceAtLeast(MIN_RESUME_MS)
                running = false
            }
            return true
        }
        if (!hiddenForScreenshot) return false
        hiddenForScreenshot = false
        return true
    }

    /** Marks settled+dismissed BEFORE cancelling any timer/callback so cancellation can never commit. */
    fun markDismissedBeforeCancel(): Boolean {
        if (settled || dismissed) return false
        dismissed = true
        settled = true
        running = false
        return true
    }

    fun trySettleForCommit(): Boolean {
        if (settled || dismissed) return false
        settled = true
        running = false
        return true
    }

    companion object {
        private const val MIN_RESUME_MS = 150L
    }
}

/** Resolved type + direction-matched category selection for the floating quick-edit card. */
internal data class OverlayTypeSelection(
    val type: TransactionKind,
    val categoryId: Long?,
)

/**
 * Returns the quick-edit transaction types supported by [FloatingConfirmOverlay]:
 * - Linked refund candidates (`refundOfId != null`) stay locked to [TransactionKind.REFUND] in
 *   quick-edit (matching [CapturePipelineUseCase.commitCandidate]); unlinking requires full edit.
 * - Normal candidates support quick switching between [TransactionKind.EXPENSE] and [TransactionKind.INCOME].
 */
internal fun overlaySelectableTypes(isLinkedRefund: Boolean): List<TransactionKind> =
    if (isLinkedRefund) {
        listOf(TransactionKind.REFUND)
    } else {
        listOf(TransactionKind.EXPENSE, TransactionKind.INCOME)
    }

internal fun initialOverlayType(candidate: PendingCaptureCandidate): TransactionKind {
    val allowed = overlaySelectableTypes(isLinkedRefund = candidate.refundOfId != null)
    return candidate.type.takeIf { it in allowed } ?: allowed.first()
}

/**
 * Applies a type chip tap in [FloatingConfirmOverlay], clamping to [overlaySelectableTypes] and
 * ensuring the selected category always matches the effective direction and is not archived.
 */
internal fun applyOverlayTypeSelection(
    candidate: PendingCaptureCandidate,
    currentType: TransactionKind,
    requestedType: TransactionKind,
    currentCategoryId: Long?,
    categories: List<Category>,
): OverlayTypeSelection {
    val allowed = overlaySelectableTypes(isLinkedRefund = candidate.refundOfId != null)
    val effectiveType = when {
        requestedType in allowed -> requestedType
        currentType in allowed -> currentType
        else -> allowed.first()
    }
    val dir = if (effectiveType == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
    val activeCategories = categories.filterNot { it.isArchived }
    val resolvedCategoryId = when {
        currentCategoryId != null && activeCategories.any { it.id == currentCategoryId && it.direction == dir } ->
            currentCategoryId
        candidate.categoryId != null && activeCategories.any { it.id == candidate.categoryId && it.direction == dir } ->
            candidate.categoryId
        else -> activeCategories.firstOrNull { it.direction == dir }?.id
    }
    return OverlayTypeSelection(type = effectiveType, categoryId = resolvedCategoryId)
}

/**
 * Formats the floating overlay discount badge (`"原 ¥23.60 · 惠 ¥0.26"`).
 * Only shown for `EXPENSE` with `discountCents > 0L`; under [privacyMaskEnabled] returns `"已含优惠"`
 * with zero digits or currency symbols.
 */
internal fun formatOverlayDiscountBadge(
    selectedType: TransactionKind,
    amountCents: Long,
    discountCents: Long,
    privacyMaskEnabled: Boolean,
): String? {
    if (selectedType != TransactionKind.EXPENSE || discountCents <= 0L) return null
    if (privacyMaskEnabled) return "已含优惠"
    val origCents = runCatching {
        BookkeepingMath.originalAmountCents(amountCents.coerceAtLeast(0L), discountCents)
    }.getOrDefault(amountCents.coerceAtLeast(0L))
    val orig = BookkeepingMath.formatCents(origCents, includeSymbol = true)
    val disc = BookkeepingMath.formatCents(discountCents, includeSymbol = true)
    return "原 $orig · 惠 $disc"
}

/** Builds [CaptureUserOverrides] setting `confirmPosted = true` ONLY on explicit user save click. */
internal fun buildOverlayOverrides(
    candidate: PendingCaptureCandidate,
    selectedType: TransactionKind,
    selectedCategoryId: Long?,
    selectedAccountId: Long?,
    currentNote: String,
    explicitUserConfirm: Boolean,
    categories: List<Category> = emptyList(),
): CaptureUserOverrides {
    val allowed = overlaySelectableTypes(isLinkedRefund = candidate.refundOfId != null)
    val effectiveType = selectedType.takeIf { it in allowed }
        ?: candidate.type.takeIf { it in allowed }
        ?: allowed.first()
    val effectiveCategoryId = if (categories.isEmpty()) {
        selectedCategoryId
    } else {
        val dir = if (effectiveType == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
        when {
            selectedCategoryId != null &&
                categories.any { !it.isArchived && it.id == selectedCategoryId && it.direction == dir } ->
                selectedCategoryId
            candidate.categoryId != null &&
                categories.any { it.id == candidate.categoryId && it.direction == dir } ->
                candidate.categoryId
            else -> null
        }
    }
    val effectiveDiscountCents = if (effectiveType == TransactionKind.EXPENSE) {
        candidate.discountCents.coerceAtLeast(0L)
    } else {
        0L
    }
    val trimmedInput = currentNote.trim()
    val initialInput = candidate.merchant.ifBlank { candidate.note }.trim()
    val inputChanged = trimmedInput.isNotEmpty() && trimmedInput != initialInput
    val resolvedMerchant = if (inputChanged) trimmedInput else candidate.merchant
    val resolvedNote = if (inputChanged && candidate.note.trim() == trimmedInput) "" else candidate.note
    return CaptureUserOverrides(
        type = effectiveType,
        categoryId = effectiveCategoryId,
        accountId = selectedAccountId,
        merchant = resolvedMerchant,
        note = resolvedNote,
        confirmPosted = explicitUserConfirm,
        discountCents = effectiveDiscountCents,
    )
}

/**
 * Main-thread presentation & async IO load-token guard over [OverlayQueueCoordinator].
 * Protects real pending bills from being disturbed or overwritten by dry-run previews or a second
 * incoming bill while category/account metadata is still loading on `Dispatchers.IO`.
 */
internal class OverlayPresentationController<T>(
    private val isDryRun: (T) -> Boolean,
    private val isManualMode: (T) -> Boolean,
    maxQueued: Int = OverlayQueueCoordinator.MAX_QUEUED_OVERLAYS,
    private val canCommitOnDisplayFailure: (T) -> Boolean = { true },
) {
    sealed class PresentPlan<out T> {
        data object IgnoreDryRun : PresentPlan<Nothing>()
        data class StartLoad<T>(val item: T, val loadToken: Long) : PresentPlan<T>()
        data class CommitActiveAndStartLoad<T>(
            val toCommit: T,
            val toCommitWasDryRun: Boolean,
            val toShow: T,
            val loadToken: Long,
        ) : PresentPlan<T>()
        data object Enqueued : PresentPlan<Nothing>()
        data class CommitEvictedAndEnqueue<T>(val evictedToCommit: T) : PresentPlan<T>()
    }

    sealed class LoadCompleteAction<out T> {
        data object StaleIgnored : LoadCompleteAction<Nothing>()
        data class Mounted(val hiddenForScreenshot: Boolean) : LoadCompleteAction<Nothing>()
        data class ShowFailed<T>(
            val commitFallback: Boolean,
            val nextToLoad: T?,
            val nextLoadToken: Long?,
        ) : LoadCompleteAction<T>()
    }

    data class NextLoad<T>(val item: T, val loadToken: Long)
    data class DismissAllPlan<T>(val hadMounted: Boolean, val hadLoading: Boolean, val drained: List<T>)

    private val coordinator = OverlayQueueCoordinator<T>(maxQueued = maxQueued)
    private var loadTokenSeq: Long = 0L
    private var inFlightLoadToken: Long? = null
    private var inFlightLoadItem: T? = null
    private var mountedItem: T? = null

    fun activeItem(): T? = coordinator.activeItem()
    fun queuedCount(): Int = coordinator.queuedCount()
    fun isOccupiedByRealItem(): Boolean = coordinator.activeItem()?.let { !isDryRun(it) } == true
    fun isLoadCurrent(item: T, loadToken: Long): Boolean =
        inFlightLoadToken == loadToken && inFlightLoadItem === item && coordinator.activeItem() === item

    fun onPresent(request: T, activeOverlayUserInteracting: Boolean): PresentPlan<T> {
        val activeReq = coordinator.activeItem()
        if (isDryRun(request) && activeReq != null && !isDryRun(activeReq)) {
            return PresentPlan.IgnoreDryRun
        }
        val activeIsReal = activeReq != null && !isDryRun(activeReq)
        val activeIsLoading = inFlightLoadToken != null && inFlightLoadItem === activeReq
        val activeIsManual = activeReq != null && isManualMode(activeReq)
        val protectedActive = activeIsReal && (activeOverlayUserInteracting || activeIsLoading || activeIsManual)
        return when (val decision = coordinator.onIncoming(request, activeIsUserInteracting = protectedActive)) {
            is OverlayQueueCoordinator.IncomingDecision.ShowNow -> {
                PresentPlan.StartLoad(decision.item, allocateLoad(decision.item))
            }
            is OverlayQueueCoordinator.IncomingDecision.CommitActiveAndShowNew -> {
                mountedItem = null
                PresentPlan.CommitActiveAndStartLoad(
                    toCommit = decision.toCommit,
                    toCommitWasDryRun = isDryRun(decision.toCommit),
                    toShow = decision.toShow,
                    loadToken = allocateLoad(decision.toShow),
                )
            }
            OverlayQueueCoordinator.IncomingDecision.Enqueued -> PresentPlan.Enqueued
            is OverlayQueueCoordinator.IncomingDecision.CommitEvictedAndEnqueue -> {
                PresentPlan.CommitEvictedAndEnqueue(decision.evictedToCommit)
            }
        }
    }

    fun onLoadFinished(item: T, loadToken: Long, showSucceeded: Boolean): LoadCompleteAction<T> {
        if (!isLoadCurrent(item, loadToken)) return LoadCompleteAction.StaleIgnored
        inFlightLoadToken = null
        inFlightLoadItem = null
        if (showSucceeded) {
            mountedItem = item
            return LoadCompleteAction.Mounted(hiddenForScreenshot = coordinator.isHiddenForScreenshot())
        }
        mountedItem = null
        val next = coordinator.onActiveSettled(item)
        val nextToken = next?.let(::allocateLoad)
        return LoadCompleteAction.ShowFailed(
            commitFallback = !isDryRun(item) && canCommitOnDisplayFailure(item),
            nextToLoad = next,
            nextLoadToken = nextToken,
        )
    }

    fun onActiveSettled(settled: T): NextLoad<T>? {
        if (mountedItem === settled) mountedItem = null
        if (inFlightLoadItem === settled) {
            inFlightLoadItem = null
            inFlightLoadToken = null
        }
        val next = coordinator.onActiveSettled(settled) ?: return null
        return NextLoad(next, allocateLoad(next))
    }

    fun setHiddenForScreenshot(hidden: Boolean): Boolean = coordinator.setHiddenForScreenshot(hidden)

    fun onDismissAll(): DismissAllPlan<T> {
        val hadMounted = mountedItem != null
        val hadLoading = inFlightLoadItem != null
        mountedItem = null
        inFlightLoadItem = null
        inFlightLoadToken = null
        loadTokenSeq += 1L
        return DismissAllPlan(hadMounted = hadMounted, hadLoading = hadLoading, drained = coordinator.drainAll())
    }

    private fun allocateLoad(item: T): Long {
        val token = ++loadTokenSeq
        inFlightLoadToken = token
        inFlightLoadItem = item
        return token
    }
}
