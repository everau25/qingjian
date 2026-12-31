/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.overlay

import com.evenau25.qingjian.buildCaptureAddPrefill
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.ScreenshotHideLease
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.util.ArrayDeque as JArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Stateful property-based tests for [OverlayQueueCoordinator] covering `BUG-OVERLAY-01`:
 * - Screenshot hide/restore NEVER drops or commits an active bill.
 * - Rapid consecutive bills auto-commit an unedited active bill instead of discarding it.
 * - While the user is actively editing, incoming bills queue FIFO up to 4 and evict-to-commit on overflow.
 * - Accounting conservation: every incoming bill ends up in exactly one of {committed, userDismissed, active, queued}.
 */
class OverlayCollisionQueuePropertyTest {

    private sealed interface Op {
        data class Incoming(val activeInteracting: Boolean) : Op
        data object ScreenshotHide : Op
        data object ScreenshotRestore : Op
        data object UserCommitActive : Op
        data object UserDismissActive : Op
    }

    @Test
    fun `BUG-OVERLAY-01 zero silent transaction loss across arbitrary screenshot hide and consecutive bill sequences`() = runBugProperty(
        bugId = "BUG-OVERLAY-01",
        testName = "overlay_collision_zero_silent_loss",
    ) { config ->
        val opArb: Arb<Op> = Arb.choice(
            Arb.boolean().map { Op.Incoming(it) },
            Arb.element(Op.ScreenshotHide),
            Arb.element(Op.ScreenshotRestore),
            Arb.element(Op.UserCommitActive),
            Arb.element(Op.UserDismissActive),
        )
        val opsArb = Arb.list(opArb, 1..50).withEdgecases(
            // Regression edgecase: bill arrives, screenshot hides/restores repeatedly, then user commits -> zero loss
            listOf(
                Op.Incoming(activeInteracting = false),
                Op.ScreenshotHide,
                Op.ScreenshotRestore,
                Op.ScreenshotHide,
                Op.ScreenshotRestore,
                Op.UserCommitActive,
            ),
            // Regression edgecase: two rapid bills without user interaction -> first auto-commits, never dismissed
            listOf(
                Op.Incoming(activeInteracting = false),
                Op.Incoming(activeInteracting = false),
                Op.UserCommitActive,
            ),
            // Regression edgecase: user is editing active card while 6 new bills arrive -> oldest queued evicts to commit
            listOf(
                Op.Incoming(activeInteracting = true),
                Op.Incoming(activeInteracting = true),
                Op.Incoming(activeInteracting = true),
                Op.Incoming(activeInteracting = true),
                Op.Incoming(activeInteracting = true),
                Op.Incoming(activeInteracting = true),
                Op.Incoming(activeInteracting = true),
                Op.UserCommitActive,
            ),
        )

        checkAll(config, opsArb) { ops ->
            val coordinator = OverlayQueueCoordinator<Int>(maxQueued = OverlayQueueCoordinator.MAX_QUEUED_OVERLAYS)
            var nextId = 1
            val allIncoming = LinkedHashSet<Int>()
            val committed = LinkedHashSet<Int>()
            val userDismissed = LinkedHashSet<Int>()

            for (op in ops) {
                when (op) {
                    is Op.Incoming -> {
                        val id = nextId++
                        allIncoming.add(id)
                        when (val d = coordinator.onIncoming(id, activeIsUserInteracting = op.activeInteracting)) {
                            is OverlayQueueCoordinator.IncomingDecision.ShowNow -> {
                                d.item shouldBe id
                                coordinator.activeItem() shouldBe id
                            }
                            is OverlayQueueCoordinator.IncomingDecision.CommitActiveAndShowNew -> {
                                committed.add(d.toCommit).shouldBeTrue()
                                d.toShow shouldBe id
                                coordinator.activeItem() shouldBe id
                            }
                            OverlayQueueCoordinator.IncomingDecision.Enqueued -> Unit
                            is OverlayQueueCoordinator.IncomingDecision.CommitEvictedAndEnqueue -> {
                                committed.add(d.evictedToCommit).shouldBeTrue()
                            }
                        }
                    }
                    Op.ScreenshotHide -> {
                        val activeBefore = coordinator.activeItem()
                        val queuedBefore = coordinator.queuedCount()
                        val committedBefore = committed.size
                        val dismissedBefore = userDismissed.size
                        coordinator.setHiddenForScreenshot(true)
                        coordinator.activeItem() shouldBe activeBefore
                        coordinator.queuedCount() shouldBe queuedBefore
                        committed.size shouldBe committedBefore
                        userDismissed.size shouldBe dismissedBefore
                    }
                    Op.ScreenshotRestore -> {
                        val activeBefore = coordinator.activeItem()
                        val queuedBefore = coordinator.queuedCount()
                        coordinator.setHiddenForScreenshot(false)
                        coordinator.activeItem() shouldBe activeBefore
                        coordinator.queuedCount() shouldBe queuedBefore
                        coordinator.isHiddenForScreenshot().shouldBeFalse()
                    }
                    Op.UserCommitActive -> {
                        val active = coordinator.activeItem()
                        if (active != null) {
                            committed.add(active).shouldBeTrue()
                            coordinator.onActiveSettled(active)
                        }
                    }
                    Op.UserDismissActive -> {
                        val active = coordinator.activeItem()
                        if (active != null) {
                            userDismissed.add(active).shouldBeTrue()
                            coordinator.onActiveSettled(active)
                        }
                    }
                }
                coordinator.queuedCount() shouldBeLessThanOrEqual OverlayQueueCoordinator.MAX_QUEUED_OVERLAYS
            }

            // Drain all remaining active/queued bills as committed -> exact conservation with zero silent drops!
            val remaining = coordinator.drainAll()
            for (id in remaining) {
                committed.add(id).shouldBeTrue()
            }
            (committed intersect userDismissed).isEmpty().shouldBeTrue()
            (committed + userDismissed) shouldBe allIncoming
        }
    }

    @Test
    fun `BUG-OVERLAY-01 FIFO order preserved while user edits active card`() {
        val coordinator = OverlayQueueCoordinator<String>(maxQueued = 4)
        coordinator.onIncoming("bill-1", activeIsUserInteracting = false)
        coordinator.onIncoming("bill-2", activeIsUserInteracting = true) shouldBe
            OverlayQueueCoordinator.IncomingDecision.Enqueued
        coordinator.onIncoming("bill-3", activeIsUserInteracting = true) shouldBe
            OverlayQueueCoordinator.IncomingDecision.Enqueued
        coordinator.onIncoming("bill-4", activeIsUserInteracting = true) shouldBe
            OverlayQueueCoordinator.IncomingDecision.Enqueued
        coordinator.onIncoming("bill-5", activeIsUserInteracting = true) shouldBe
            OverlayQueueCoordinator.IncomingDecision.Enqueued

        // 6th bill evicts oldest queued ("bill-2") to commit, preserving FIFO for bill-3..bill-6.
        val overflow = coordinator.onIncoming("bill-6", activeIsUserInteracting = true)
        overflow shouldBe OverlayQueueCoordinator.IncomingDecision.CommitEvictedAndEnqueue("bill-2")

        val shownOrder = mutableListOf<String>()
        while (true) {
            val active = coordinator.activeItem() ?: break
            shownOrder.add(active)
            coordinator.onActiveSettled(active)
        }
        shownOrder shouldContainExactly listOf("bill-1", "bill-3", "bill-4", "bill-5", "bill-6")
    }

    @Test
    fun `BUG-022 monotonic countdown ignores zero-scale animations, blocks commit after dismiss, and disables auto-commit in manual mode`() = runBugProperty(
        bugId = "BUG-022",
        testName = "overlay_countdown_monotonic_and_dismiss_guard",
    ) { config ->
        val secArb = Arb.int(0..10).withEdgecases(0, 3, 5, 8)
        checkAll(config, secArb, Arb.long(1_000L..100_000L), Arb.boolean()) { countdownSec, startElapsed, dismissBeforeExpiry ->
            var nowElapsed = startElapsed
            val ctrl = OverlayCountdownController(countdownSec) { nowElapsed }

            if (countdownSec == 0) {
                ctrl.userPaused.shouldBeTrue()
                ctrl.start().shouldBeFalse()
                nowElapsed += 600_000L
                ctrl.tick().shouldBeNull()
                ctrl.settled.shouldBeFalse()
                return@checkAll
            }

            ctrl.start().shouldBeTrue()
            val totalMs = countdownSec * 1_000L
            // Midway tick must NOT expire prematurely.
            nowElapsed += totalMs / 2L
            val mid = ctrl.tick().shouldNotBeNull()
            mid.expired.shouldBeFalse()

            // Screenshot hide/restore preserves remaining time without expiring while hidden.
            ctrl.setHiddenForScreenshot(true).shouldBeTrue()
            nowElapsed += 60_000L
            ctrl.tick().shouldBeNull()
            ctrl.setHiddenForScreenshot(false).shouldBeTrue()
            ctrl.start().shouldBeTrue()

            if (dismissBeforeExpiry) {
                // dismissImmediate marks settled+dismissed BEFORE timer stop; any late tick or commit attempt MUST fail.
                ctrl.markDismissedBeforeCancel().shouldBeTrue()
                ctrl.settled.shouldBeTrue()
                ctrl.dismissed.shouldBeTrue()
                nowElapsed += totalMs * 2L
                ctrl.tick().shouldBeNull()
                ctrl.trySettleForCommit().shouldBeFalse()
                ctrl.markDismissedBeforeCancel().shouldBeFalse()
            } else {
                // Advance to exact remaining deadline -> expires cleanly.
                val rem = ctrl.remainingMs
                nowElapsed += (rem - 1L).coerceAtLeast(0L)
                if (rem > 1L) {
                    ctrl.tick().shouldNotBeNull().expired.shouldBeFalse()
                }
                nowElapsed += 1L
                val end = ctrl.tick().shouldNotBeNull()
                end.expired.shouldBeTrue()
                end.progressFraction shouldBe 0f
                ctrl.trySettleForCommit().shouldBeTrue()
                // Double commit or post-commit dismiss must be blocked.
                ctrl.trySettleForCommit().shouldBeFalse()
                ctrl.markDismissedBeforeCancel().shouldBeFalse()
            }
        }
    }

    @Test
    fun `BUG-022 buildOverlayOverrides promotes REVIEW to POSTED only on explicit user save`() = runBugProperty(
        bugId = "BUG-022",
        testName = "overlay_overrides_preserve_review_on_auto_commit",
    ) { config ->
        checkAll(config, Arb.enum<TransactionReviewState>(), Arb.boolean()) { initialReview, explicitUserConfirm ->
            val now = 1_760_000_000_000L
            val candidate = PendingCaptureCandidate(
                eventKey = "ev-review",
                capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "raw", now),
                bill = ParsedBill(1500L, Direction.EXPENSE, "测试店", "餐饮美食", now, null, initialReview == TransactionReviewState.POSTED, "ok", true),
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 1500L,
                categoryId = 1L,
                categoryName = "餐饮美食",
                accountId = 1L,
                accountName = "微信零钱",
                merchant = "测试店",
                note = "",
                occurredAtMs = now,
                timeExplicit = true,
                reviewState = initialReview,
            )
            val overrides = buildOverlayOverrides(
                candidate = candidate,
                selectedType = candidate.type,
                selectedCategoryId = candidate.categoryId,
                selectedAccountId = candidate.accountId,
                currentNote = candidate.merchant,
                explicitUserConfirm = explicitUserConfirm,
            )
            overrides.confirmPosted shouldBe explicitUserConfirm
            val resultingReview = if (overrides.confirmPosted) TransactionReviewState.POSTED else candidate.reviewState
            if (explicitUserConfirm) {
                resultingReview shouldBe TransactionReviewState.POSTED
            } else {
                resultingReview shouldBe initialReview
            }
        }
    }

    private data class FakeOverlayReq(
        val id: Int,
        val isDryRun: Boolean,
        val countdownSec: Int,
    )

    @Test
    fun `BUG-022 async IO loading token protects real pending bills from dry-run preview and second-bill race`() = runBugProperty(
        bugId = "BUG-022",
        testName = "overlay_async_io_load_token_protection",
    ) { config ->
        val countdownArb = Arb.element(0, 3, 5, 8)
        checkAll(config, countdownArb, countdownArb, Arb.boolean()) { firstCountdown, secondCountdown, secondArrivesWhileLoading ->
            val ctrl = OverlayPresentationController<FakeOverlayReq>(
                isDryRun = { it.isDryRun },
                isManualMode = { it.countdownSec <= 0 },
            )
            val bill1 = FakeOverlayReq(id = 1, isDryRun = false, countdownSec = firstCountdown)
            val dryRun = FakeOverlayReq(id = 2, isDryRun = true, countdownSec = 5)
            val bill2 = FakeOverlayReq(id = 3, isDryRun = false, countdownSec = secondCountdown)

            // 1. Bill 1 enters IO loading phase (activeOverlay is still null!).
            val start1 = ctrl.onPresent(bill1, activeOverlayUserInteracting = false)
                .shouldBeInstanceOf<OverlayPresentationController.PresentPlan.StartLoad<FakeOverlayReq>>()
            ctrl.isOccupiedByRealItem().shouldBeTrue()
            ctrl.isLoadCurrent(bill1, start1.loadToken).shouldBeTrue()

            // 2. Dry-run preview arrives during IO load -> MUST be ignored and MUST NOT commit or replace bill1!
            ctrl.onPresent(dryRun, activeOverlayUserInteracting = false) shouldBe
                OverlayPresentationController.PresentPlan.IgnoreDryRun
            ctrl.activeItem() shouldBe bill1
            ctrl.isLoadCurrent(bill1, start1.loadToken).shouldBeTrue()

            if (secondArrivesWhileLoading) {
                // 3a. Second real bill arrives during bill1's IO load -> MUST queue FIFO instead of overwriting bill1!
                ctrl.onPresent(bill2, activeOverlayUserInteracting = false) shouldBe
                    OverlayPresentationController.PresentPlan.Enqueued
                ctrl.activeItem() shouldBe bill1
                ctrl.queuedCount() shouldBe 1

                // Bill 1 finishes IO and mounts cleanly.
                ctrl.onLoadFinished(bill1, start1.loadToken, showSucceeded = true)
                    .shouldBeInstanceOf<OverlayPresentationController.LoadCompleteAction.Mounted>()
                // Stale duplicate completion for bill 1 must be ignored.
                ctrl.onLoadFinished(bill1, start1.loadToken, showSucceeded = true) shouldBe
                    OverlayPresentationController.LoadCompleteAction.StaleIgnored

                // Once bill 1 settles, bill 2 receives a fresh load token and mounts.
                val next = ctrl.onActiveSettled(bill1).shouldNotBeNull()
                next.item shouldBe bill2
                (next.loadToken > start1.loadToken).shouldBeTrue()
                ctrl.onLoadFinished(bill2, next.loadToken, showSucceeded = true)
                    .shouldBeInstanceOf<OverlayPresentationController.LoadCompleteAction.Mounted>()
            } else {
                // 3b. Bill 1 finishes IO first; dry-run while mounted is still ignored.
                ctrl.onLoadFinished(bill1, start1.loadToken, showSucceeded = true)
                    .shouldBeInstanceOf<OverlayPresentationController.LoadCompleteAction.Mounted>()
                ctrl.onPresent(dryRun, activeOverlayUserInteracting = false) shouldBe
                    OverlayPresentationController.PresentPlan.IgnoreDryRun

                val secondPlan = ctrl.onPresent(bill2, activeOverlayUserInteracting = false)
                if (firstCountdown == 0) {
                    // Manual mode bill 1 is never auto-committed by incoming bill 2.
                    secondPlan shouldBe OverlayPresentationController.PresentPlan.Enqueued
                } else {
                    val commitPlan = secondPlan
                        .shouldBeInstanceOf<OverlayPresentationController.PresentPlan.CommitActiveAndStartLoad<FakeOverlayReq>>()
                    commitPlan.toCommit shouldBe bill1
                    commitPlan.toCommitWasDryRun.shouldBeFalse()
                    commitPlan.toShow shouldBe bill2
                }
            }
        }
    }

    @Test
    fun `BUG-022 real bill arriving during dry-run IO load invalidates stale dry-run token`() {
        val ctrl = OverlayPresentationController<FakeOverlayReq>(
            isDryRun = { it.isDryRun },
            isManualMode = { it.countdownSec <= 0 },
        )
        val dryRun = FakeOverlayReq(id = 10, isDryRun = true, countdownSec = 0)
        val realBill = FakeOverlayReq(id = 11, isDryRun = false, countdownSec = 5)

        val dryLoad = ctrl.onPresent(dryRun, activeOverlayUserInteracting = false)
            .shouldBeInstanceOf<OverlayPresentationController.PresentPlan.StartLoad<FakeOverlayReq>>()
        val supersede = ctrl.onPresent(realBill, activeOverlayUserInteracting = false)
            .shouldBeInstanceOf<OverlayPresentationController.PresentPlan.CommitActiveAndStartLoad<FakeOverlayReq>>()
        supersede.toCommit shouldBe dryRun
        supersede.toCommitWasDryRun.shouldBeTrue()
        supersede.toShow shouldBe realBill

        // Stale dry-run IO completion must be ignored so it never mounts over the real bill!
        ctrl.isLoadCurrent(dryRun, dryLoad.loadToken).shouldBeFalse()
        ctrl.onLoadFinished(dryRun, dryLoad.loadToken, showSucceeded = true) shouldBe
            OverlayPresentationController.LoadCompleteAction.StaleIgnored

        // Real bill's load token is still valid and mounts cleanly.
        ctrl.isLoadCurrent(realBill, supersede.loadToken).shouldBeTrue()
        ctrl.onLoadFinished(realBill, supersede.loadToken, showSucceeded = true)
            .shouldBeInstanceOf<OverlayPresentationController.LoadCompleteAction.Mounted>()
    }

    @Test
    fun `REG-10 overlay quick-edit locks linked REFUND type and enforces category direction across all type transitions`() =
        runBugProperty(
            bugId = "REG-10",
            testName = "overlay_type_selection_and_overrides_direction_guard",
        ) { config ->
            val categories = listOf(
                Category(id = 1L, uid = "c_arch_exp", name = "旧餐饮", direction = Direction.EXPENSE, isArchived = true),
                Category(id = 2L, uid = "c_food", name = "餐饮美食", direction = Direction.EXPENSE, isArchived = false),
                Category(id = 3L, uid = "c_shop", name = "购物消费", direction = Direction.EXPENSE, isArchived = false),
                Category(id = 10L, uid = "c_arch_inc", name = "旧兼职", direction = Direction.INCOME, isArchived = true),
                Category(id = 11L, uid = "c_salary", name = "工资薪酬", direction = Direction.INCOME, isArchived = false),
                Category(id = 12L, uid = "c_bonus", name = "奖金补贴", direction = Direction.INCOME, isArchived = false),
            )
            val now = 1_760_000_000_000L

            checkAll(
                config,
                Arb.enum<TransactionKind>(),
                Arb.boolean(),
            ) { requestedKind, explicitConfirm ->
                // 1. Linked REFUND candidate (`refundOfId != null`):
                overlaySelectableTypes(isLinkedRefund = true) shouldContainExactly listOf(TransactionKind.REFUND)
                val refundCandidate = PendingCaptureCandidate(
                    eventKey = "ev-ref",
                    capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "已退款", now),
                    bill = ParsedBill(1500L, Direction.EXPENSE, "测试店", "餐饮美食", now, null, true, "ok", true),
                    ledgerId = 2L,
                    type = TransactionKind.REFUND,
                    amountCents = 1500L,
                    categoryId = 3L,
                    categoryName = "购物消费",
                    accountId = 1L,
                    accountName = "微信零钱",
                    merchant = "测试店",
                    note = "自动关联退款",
                    occurredAtMs = now,
                    timeExplicit = true,
                    reviewState = TransactionReviewState.POSTED,
                    refundOfId = 99L,
                )
                initialOverlayType(refundCandidate) shouldBe TransactionKind.REFUND

                // Even if INCOME/EXPENSE/TRANSFER is requested on a linked refund, type stays REFUND and category stays EXPENSE.
                val refundSel = applyOverlayTypeSelection(
                    candidate = refundCandidate,
                    currentType = TransactionKind.REFUND,
                    requestedType = requestedKind,
                    currentCategoryId = 11L, // deliberately pass an INCOME category to verify auto-correction
                    categories = categories,
                )
                refundSel.type shouldBe TransactionKind.REFUND
                refundSel.categoryId shouldBe 3L
                categories.first { it.id == refundSel.categoryId }.let { cat ->
                    cat.direction shouldBe Direction.EXPENSE
                    cat.isArchived.shouldBeFalse()
                }

                // buildOverlayOverrides also clamps type to REFUND and strips wrong-direction INCOME categoryId.
                val refundOverrides = buildOverlayOverrides(
                    candidate = refundCandidate,
                    selectedType = requestedKind,
                    selectedCategoryId = 11L, // INCOME category
                    selectedAccountId = 1L,
                    currentNote = "测试店",
                    explicitUserConfirm = explicitConfirm,
                    categories = categories,
                )
                refundOverrides.type shouldBe TransactionKind.REFUND
                refundOverrides.categoryId shouldBe 3L
                refundOverrides.confirmPosted shouldBe explicitConfirm

                // 2. Normal EXPENSE candidate (`refundOfId == null`): supports EXPENSE <-> INCOME only.
                overlaySelectableTypes(isLinkedRefund = false) shouldContainExactly listOf(
                    TransactionKind.EXPENSE,
                    TransactionKind.INCOME,
                )
                val expenseCandidate = refundCandidate.copy(
                    type = TransactionKind.EXPENSE,
                    refundOfId = null,
                    categoryId = 3L,
                    note = "",
                )
                initialOverlayType(expenseCandidate) shouldBe TransactionKind.EXPENSE

                val flipToIncome = applyOverlayTypeSelection(
                    candidate = expenseCandidate,
                    currentType = TransactionKind.EXPENSE,
                    requestedType = TransactionKind.INCOME,
                    currentCategoryId = 3L,
                    categories = categories,
                )
                flipToIncome.type shouldBe TransactionKind.INCOME
                flipToIncome.categoryId shouldBe 11L
                categories.first { it.id == flipToIncome.categoryId }.let { cat ->
                    cat.direction shouldBe Direction.INCOME
                    cat.isArchived.shouldBeFalse()
                }

                // Flipping back to EXPENSE restores candidate's original active EXPENSE category (3L).
                val flipBackExpense = applyOverlayTypeSelection(
                    candidate = expenseCandidate,
                    currentType = flipToIncome.type,
                    requestedType = TransactionKind.EXPENSE,
                    currentCategoryId = flipToIncome.categoryId,
                    categories = categories,
                )
                flipBackExpense.type shouldBe TransactionKind.EXPENSE
                flipBackExpense.categoryId shouldBe 3L

                // Requesting unsupported REFUND/TRANSFER on a non-refund candidate stays on current valid type.
                val rejectedKind = applyOverlayTypeSelection(
                    candidate = expenseCandidate,
                    currentType = TransactionKind.INCOME,
                    requestedType = TransactionKind.REFUND,
                    currentCategoryId = 12L,
                    categories = categories,
                )
                rejectedKind.type shouldBe TransactionKind.INCOME
                rejectedKind.categoryId shouldBe 12L

                // buildOverlayOverrides rejects stale EXPENSE categoryId when committing INCOME.
                val incomeOverrides = buildOverlayOverrides(
                    candidate = expenseCandidate,
                    selectedType = TransactionKind.INCOME,
                    selectedCategoryId = 3L, // stale EXPENSE category
                    selectedAccountId = 1L,
                    currentNote = "测试店",
                    explicitUserConfirm = explicitConfirm,
                    categories = categories,
                )
                incomeOverrides.type shouldBe TransactionKind.INCOME
                incomeOverrides.categoryId.shouldBeNull()
                incomeOverrides.confirmPosted shouldBe explicitConfirm

                // Full-edit handoff MUST NOT fall back to candidate's old-direction categoryId after a type flip,
                // and non-refund candidates always hand off as POSTED for explicit full-edit save (REG-16).
                val reviewExpenseCandidate = expenseCandidate.copy(reviewState = TransactionReviewState.REVIEW)
                val flippedPrefill = buildCaptureAddPrefill(reviewExpenseCandidate, incomeOverrides)
                flippedPrefill.type shouldBe TransactionKind.INCOME
                flippedPrefill.categoryId.shouldBeNull()
                flippedPrefill.refundOfId.shouldBeNull()
                flippedPrefill.reviewState shouldBe TransactionReviewState.POSTED

                // Same-type refund handoff preserves refundOfId, ledgerId (REG-06), EXPENSE categoryId,
                // and candidate.reviewState (REG-16) for both POSTED and REVIEW linked refunds.
                val refundPrefill = buildCaptureAddPrefill(refundCandidate, refundOverrides)
                refundPrefill.type shouldBe TransactionKind.REFUND
                refundPrefill.refundOfId shouldBe 99L
                refundPrefill.ledgerId shouldBe 2L
                refundPrefill.categoryId shouldBe 3L
                refundPrefill.reviewState shouldBe TransactionReviewState.POSTED

                val reviewRefundCandidate = refundCandidate.copy(reviewState = TransactionReviewState.REVIEW)
                val reviewRefundPrefill = buildCaptureAddPrefill(reviewRefundCandidate, refundOverrides)
                reviewRefundPrefill.type shouldBe TransactionKind.REFUND
                reviewRefundPrefill.refundOfId shouldBe 99L
                reviewRefundPrefill.ledgerId shouldBe 2L
                reviewRefundPrefill.categoryId shouldBe 3L
                reviewRefundPrefill.reviewState shouldBe TransactionReviewState.REVIEW

                // Hypothetical cross-type override on refund handoff clears refundOfId, old categoryId,
                // and falls back reviewState to POSTED (REG-16).
                val unlinkedPrefill = buildCaptureAddPrefill(
                    reviewRefundCandidate,
                    CaptureUserOverrides(type = TransactionKind.INCOME, categoryId = null),
                )
                unlinkedPrefill.type shouldBe TransactionKind.INCOME
                unlinkedPrefill.refundOfId.shouldBeNull()
                unlinkedPrefill.categoryId.shouldBeNull()
                unlinkedPrefill.reviewState shouldBe TransactionReviewState.POSTED
            }
        }

    @Test
    fun `P1-22 buildOverlayOverrides never leaks system note into merchant and never double-writes edited input`() =
        runBugProperty(
            bugId = "P1-22",
            testName = "overlay_overrides_merchant_note_no_pollution_or_double_write",
        ) { config ->
            val now = 1_760_000_000_000L
            fun candidateOf(merchant: String, note: String) = PendingCaptureCandidate(
                eventKey = "ev-p1-22",
                capture = Capture(Source.NOTIFICATION, "bank_notify:cmb", "raw", now),
                bill = ParsedBill(2850L, Direction.EXPENSE, merchant, "餐饮美食", now, null, true, "ok", true),
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 2850L,
                categoryId = 1L,
                categoryName = "餐饮美食",
                accountId = 1L,
                accountName = "招商银行",
                merchant = merchant,
                note = note,
                occurredAtMs = now,
                timeExplicit = true,
                reviewState = TransactionReviewState.POSTED,
            )

            // 1. Pinned regression: blank merchant + system note ("尾号1234"), untouched on save -> merchant MUST stay blank!
            val sysNoteCand = candidateOf(merchant = "", note = "尾号1234")
            val untouchedSys = buildOverlayOverrides(
                candidate = sysNoteCand,
                selectedType = TransactionKind.EXPENSE,
                selectedCategoryId = 1L,
                selectedAccountId = 1L,
                currentNote = sysNoteCand.merchant.ifBlank { sysNoteCand.note },
                explicitUserConfirm = true,
            )
            untouchedSys.merchant shouldBe ""
            untouchedSys.note shouldBe "尾号1234"

            // 2. Pinned regression: user edits "星巴克" -> "星巴克请客" -> updates merchant ONLY, never duplicates into note!
            val starbucksCand = candidateOf(merchant = "星巴克", note = "")
            val editedStarbucks = buildOverlayOverrides(
                candidate = starbucksCand,
                selectedType = TransactionKind.EXPENSE,
                selectedCategoryId = 1L,
                selectedAccountId = 1L,
                currentNote = "星巴克请客",
                explicitUserConfirm = true,
            )
            editedStarbucks.merchant shouldBe "星巴克请客"
            editedStarbucks.note shouldBe ""

            // 3. Pinned regression: blank merchant + system note ("尾号1234"), user edits to "楼下菜市场" -> preserves distinct note.
            val editedSys = buildOverlayOverrides(
                candidate = sysNoteCand,
                selectedType = TransactionKind.EXPENSE,
                selectedCategoryId = 1L,
                selectedAccountId = 1L,
                currentNote = "楼下菜市场",
                explicitUserConfirm = true,
            )
            editedSys.merchant shouldBe "楼下菜市场"
            editedSys.note shouldBe "尾号1234"

            // 4. Property check across arbitrary (merchant, note, editedText) pairs.
            val textArb = Arb.element("", "星巴克", "尾号1234", "疑似账户互转", "星巴克请客", "楼下买菜", "  瑞幸咖啡  ")
            checkAll(config, textArb, textArb, textArb, Arb.boolean()) { merchant, note, edited, userEdited ->
                val cand = candidateOf(merchant = merchant, note = note)
                val initialInput = cand.merchant.ifBlank { cand.note }
                val input = if (userEdited) edited else initialInput
                val ov = buildOverlayOverrides(
                    candidate = cand,
                    selectedType = TransactionKind.EXPENSE,
                    selectedCategoryId = 1L,
                    selectedAccountId = 1L,
                    currentNote = input,
                    explicitUserConfirm = true,
                )
                val trimmedInput = input.trim()
                val changed = trimmedInput.isNotEmpty() && trimmedInput != initialInput.trim()
                if (!changed) {
                    ov.merchant shouldBe merchant
                    ov.note shouldBe note
                } else {
                    ov.merchant shouldBe trimmedInput
                    if (ov.note.orEmpty().isNotBlank()) {
                        (ov.note?.trim() != ov.merchant?.trim()).shouldBeTrue()
                    }
                }
            }

            // 5. LIVE_ONLY dry-run preview must never show floating overlay across all permission/WM combinations.
            for (style in FeedbackStyle.entries) {
                for (canDraw in listOf(false, true)) {
                    for (hasWm in listOf(false, true)) {
                        val expected = style != FeedbackStyle.LIVE_ONLY && canDraw && hasWm
                        shouldShowDryRunOverlay(style, canDraw, hasWm) shouldBe expected
                    }
                }
            }
            val controllerSrc = locateOverlayFeedbackControllerFile().readText(Charsets.UTF_8)
            val showDryRunBody = controllerSrc.substringAfter("fun showDryRunPreview(").substringBefore("private fun presentOverlay(")
            showDryRunBody.contains("shouldShowDryRunOverlay(").shouldBeTrue()
            showDryRunBody.contains("FeedbackStyle.LIVE_ONLY").shouldBeTrue()
        }

    private fun locateOverlayFeedbackControllerFile(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            val direct = File(current, "app/src/main/java/com/evenau25/qingjian/ui/overlay/OverlayFeedbackController.kt")
            if (direct.isFile) return direct
            val nested = File(current, "qingjian/app/src/main/java/com/evenau25/qingjian/ui/overlay/OverlayFeedbackController.kt")
            if (nested.isFile) return nested
            current = current.parentFile
        }
        error("Unable to locate OverlayFeedbackController.kt")
    }

    private class FakeMainThreadScheduler(
        private val ignoreRemoveCallbacks: Boolean = false,
    ) : OverlayMainThreadScheduler {
        private val queueLock = Any()
        private val queue = JArrayDeque<Runnable>()
        private val mainThreadFlag = ThreadLocal.withInitial { false }

        override fun isMainThread(): Boolean = mainThreadFlag.get() == true

        override fun post(task: Runnable): Boolean {
            synchronized(queueLock) { queue.addLast(task) }
            return true
        }

        override fun removeCallbacks(task: Runnable) {
            if (ignoreRemoveCallbacks) return
            synchronized(queueLock) { queue.remove(task) }
        }

        fun pendingCount(): Int = synchronized(queueLock) { queue.size }

        fun drainOne(): Boolean {
            val next = synchronized(queueLock) { queue.pollFirst() } ?: return false
            val prev = mainThreadFlag.get()
            mainThreadFlag.set(true)
            try {
                next.run()
            } finally {
                mainThreadFlag.set(prev)
            }
            return true
        }

        fun drainAll() {
            while (drainOne()) {
                // drain FIFO queue completely
            }
        }
    }

    @Test
    fun `B08 T7 boundary race where hideTask applies hide right as timeout fires still restores via reconcile`(): Unit =
        runBlocking {
            val scheduler = FakeMainThreadScheduler()
            val enteredHide = CountDownLatch(1)
            val allowHideFinish = CountDownLatch(1)
            var viewHidden = false

            val coordinator = OverlayScreenshotHideCoordinator(
                mainScheduler = scheduler,
                applyHiddenOnMain = { shouldHide ->
                    viewHidden = shouldHide
                    if (shouldHide && enteredHide.count > 0L) {
                        enteredHide.countDown()
                        allowHideFinish.await(2L, TimeUnit.SECONDS)
                    }
                    shouldHide
                },
                waitTimeoutMs = 40L,
            )

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val acquireDeferred = scope.async { coordinator.acquireLease(timeoutMs = 40L) }
                // Wait until hideTask is posted to the fake main scheduler.
                val deadline = System.currentTimeMillis() + 1_000L
                while (scheduler.pendingCount() == 0 && System.currentTimeMillis() < deadline) {
                    delay(2L)
                }
                scheduler.pendingCount() shouldBe 1

                // Start executing hideTask on a simulated main thread, pausing INSIDE applyHiddenOnMain(true)
                // after setting viewHidden = true while acquireLease times out!
                val mainRunner = scope.launch(Dispatchers.IO) { scheduler.drainOne() }
                enteredHide.await(1L, TimeUnit.SECONDS).shouldBeTrue()

                // acquireLease times out -> revokes token & enqueues reconcile task.
                val lease = acquireDeferred.await()
                lease.overlayHidden.shouldBeFalse()
                coordinator.activeLeaseCount() shouldBe 0
                coordinator.isHidden().shouldBeFalse()

                // Unblock hideTask so it completes, then drain the posted reconcile task on main thread.
                allowHideFinish.countDown()
                mainRunner.join()
                scheduler.drainAll()

                viewHidden.shouldBeFalse()
                coordinator.activeLeaseCount() shouldBe 0
            } finally {
                allowHideFinish.countDown()
                scope.cancel()
            }
        }

    @Test
    fun `B08 T8 coroutine cancellation mid-hide-wait immediately revokes token and propagates CancellationException`(): Unit =
        runBlocking {
            // Even if removeCallbacks fails/races, late hideTask MUST NOT hide overlay because token was revoked!
            val scheduler = FakeMainThreadScheduler(ignoreRemoveCallbacks = true)
            var viewHidden = false
            val coordinator = OverlayScreenshotHideCoordinator(
                mainScheduler = scheduler,
                applyHiddenOnMain = { shouldHide ->
                    viewHidden = shouldHide
                    shouldHide
                },
                waitTimeoutMs = 5_000L,
            )

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                var caughtCancel = false
                val startMs = System.currentTimeMillis()
                val job = scope.launch {
                    try {
                        coordinator.acquireLease(timeoutMs = 5_000L)
                    } catch (_: CancellationException) {
                        caughtCancel = true
                    }
                }
                val deadline = System.currentTimeMillis() + 1_000L
                while (scheduler.pendingCount() == 0 && System.currentTimeMillis() < deadline) {
                    delay(2L)
                }
                scheduler.pendingCount() shouldBe 1

                job.cancel()
                job.join()
                val elapsedMs = System.currentTimeMillis() - startMs

                caughtCancel.shouldBeTrue()
                (elapsedMs < 1_000L).shouldBeTrue()
                coordinator.activeLeaseCount() shouldBe 0
                coordinator.isHidden().shouldBeFalse()

                // Drain delayed queue (including the unremoved hideTask + reconcileTask): overlay NEVER stays hidden!
                scheduler.drainAll()
                viewHidden.shouldBeFalse()
            } finally {
                scope.cancel()
            }
        }

    private sealed interface HideOp {
        data object AcquireFast : HideOp
        data object AcquireTimeout : HideOp
        data object AcquireCancelMidWait : HideOp
        data class Release(val index: Int) : HideOp
        data class DoubleRelease(val index: Int) : HideOp
        data object DrainOne : HideOp
        data object DrainAll : HideOp
        data class SetOverlayAttached(val attached: Boolean) : HideOp
    }

    @Test
    fun `B08 T9 arbitrary acquire, timeout, mid-wait cancel, overlapping release, and drains converge strictly`() =
        runBugProperty(
            bugId = "B08",
            testName = "screenshot_hide_lease_set_convergence",
            iterations = 35,
        ) { config ->
            val opArb: Arb<HideOp> = Arb.choice(
                Arb.element(HideOp.AcquireFast),
                Arb.element(HideOp.AcquireTimeout),
                Arb.element(HideOp.AcquireCancelMidWait),
                Arb.int(0..5).map { HideOp.Release(it) },
                Arb.int(0..5).map { HideOp.DoubleRelease(it) },
                Arb.element(HideOp.DrainOne),
                Arb.element(HideOp.DrainAll),
                Arb.boolean().map { HideOp.SetOverlayAttached(it) },
            )
            val opsArb = Arb.list(opArb, 1..20).withEdgecases(
                listOf(
                    listOf(
                        HideOp.AcquireFast,
                        HideOp.AcquireTimeout,
                        HideOp.AcquireFast,
                        HideOp.DoubleRelease(0),
                        HideOp.DrainAll,
                        HideOp.Release(1),
                        HideOp.DrainAll,
                    ),
                    listOf(
                        HideOp.AcquireTimeout,
                        HideOp.AcquireCancelMidWait,
                        HideOp.DrainAll,
                        HideOp.AcquireFast,
                        HideOp.Release(0),
                        HideOp.DrainAll,
                    ),
                    listOf(
                        HideOp.AcquireFast,
                        HideOp.SetOverlayAttached(false),
                        HideOp.SetOverlayAttached(true),
                        HideOp.DrainAll,
                    ),
                ),
            )

            checkAll(config, opsArb) { ops ->
                val scheduler = FakeMainThreadScheduler()
                var overlayAttached = true
                var viewHidden = false
                val coordinator = OverlayScreenshotHideCoordinator(
                    mainScheduler = scheduler,
                    applyHiddenOnMain = { shouldHide ->
                        if (!overlayAttached) {
                            viewHidden = false
                            false
                        } else {
                            viewHidden = shouldHide
                            shouldHide
                        }
                    },
                    waitTimeoutMs = 15L,
                )
                val heldLeases = ArrayList<ScreenshotHideLease>()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    for (op in ops) {
                        when (op) {
                            HideOp.AcquireFast -> {
                                val deferred = scope.async { coordinator.acquireLease(timeoutMs = 500L) }
                                val deadline = System.currentTimeMillis() + 500L
                                while (!deferred.isCompleted && System.currentTimeMillis() < deadline) {
                                    scheduler.drainAll()
                                    delay(1L)
                                }
                                heldLeases.add(deferred.await())
                            }
                            HideOp.AcquireTimeout -> {
                                val lease = coordinator.acquireLease(timeoutMs = 5L)
                                lease.overlayHidden.shouldBeFalse()
                            }
                            HideOp.AcquireCancelMidWait -> {
                                val job = scope.launch { coordinator.acquireLease(timeoutMs = 500L) }
                                delay(2L)
                                job.cancel()
                                job.join()
                            }
                            is HideOp.Release -> {
                                if (heldLeases.isNotEmpty()) {
                                    heldLeases.removeAt(op.index % heldLeases.size).release()
                                }
                            }
                            is HideOp.DoubleRelease -> {
                                if (heldLeases.isNotEmpty()) {
                                    val lease = heldLeases.removeAt(op.index % heldLeases.size)
                                    lease.release()
                                    lease.release()
                                }
                            }
                            HideOp.DrainOne -> {
                                scheduler.drainOne()
                            }
                            HideOp.DrainAll -> {
                                scheduler.drainAll()
                                viewHidden shouldBe (overlayAttached && heldLeases.isNotEmpty())
                                coordinator.activeLeaseCount() shouldBe heldLeases.size
                            }
                            is HideOp.SetOverlayAttached -> {
                                val wasAttached = overlayAttached
                                overlayAttached = op.attached
                                if (!overlayAttached) {
                                    viewHidden = false
                                } else if (!wasAttached) {
                                    // Mirrors OverlayFeedbackController LoadCompleteAction.Mounted syncing live hide state on mount.
                                    coordinator.syncOnMain()
                                }
                            }
                        }
                    }

                    // Final quiescence invariant: releasing all leases + draining always restores visibility!
                    heldLeases.forEach { it.release() }
                    heldLeases.clear()
                    scheduler.drainAll()
                    coordinator.activeLeaseCount() shouldBe 0
                    coordinator.isHidden().shouldBeFalse()
                    viewHidden.shouldBeFalse()
                } finally {
                    heldLeases.forEach { it.release() }
                    scope.cancel()
                }
            }
        }
}
