/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.float
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test

/**
 * Property-based tests for `U-6` (preventing accidental delete on slight left swipe via explicit
 * reveal-then-tap tray) while preserving `BUG-021` (callbacks always target the latest bound tx ID):
 * 1. Dragging/settling left NEVER triggers delete or edit on its own; slight drags (< 20% width)
 *    always snap closed regardless of flick velocity.
 * 2. Delete and edit fire ONLY when the tray is already [TransactionSwipeRevealState.REVEALED] AND
 *    the user explicitly taps the corresponding button, always closing the tray afterward.
 * 3. Tapping row content while revealed closes the tray instead of opening detail; entering
 *    selection mode or losing the revealed row clears the active revealed ID.
 */
class TransactionRowSwipePolicyPropertyTest {

    @Test
    fun `U-6 slight left swipe snaps closed and swipe settle alone never deletes`() = runBugProperty(
        bugId = "U-6",
        testName = "swipe_reveal_threshold_and_never_auto_delete",
    ) { config ->
        checkAll(
            config,
            Arb.float(100f..500f),
            Arb.float(-3000f..3000f),
        ) { revealWidthPx, velocityPxPerSec ->
            // Tiny accidental leftward drag (< 20% of tray width) MUST snap CLOSED even with fast flick!
            val slightDrag = -(revealWidthPx * 0.19f)
            resolveSwipeSettleTarget(
                offsetPx = slightDrag,
                velocityPxPerSec = velocityPxPerSec,
                revealWidthPx = revealWidthPx,
            ) shouldBe TransactionSwipeRevealState.CLOSED

            // Rightward drag or zero offset always snaps CLOSED.
            resolveSwipeSettleTarget(
                offsetPx = 0f,
                velocityPxPerSec = velocityPxPerSec,
                revealWidthPx = revealWidthPx,
            ) shouldBe TransactionSwipeRevealState.CLOSED

            // Deliberate drag >= 45% of tray width settles to REVEALED (still does NOT delete!).
            val deliberateDrag = -(revealWidthPx * 0.50f)
            resolveSwipeSettleTarget(
                offsetPx = deliberateDrag,
                velocityPxPerSec = 0f,
                revealWidthPx = revealWidthPx,
            ) shouldBe TransactionSwipeRevealState.REVEALED

            // Moderate drag (>= 20%) paired with deliberate leftward flick settles to REVEALED.
            resolveSwipeSettleTarget(
                offsetPx = -(revealWidthPx * 0.25f),
                velocityPxPerSec = -800f,
                revealWidthPx = revealWidthPx,
            ) shouldBe TransactionSwipeRevealState.REVEALED

            // Moderate drag (>= 20% but < 45%) with rightward/slow velocity snaps CLOSED.
            resolveSwipeSettleTarget(
                offsetPx = -(revealWidthPx * 0.25f),
                velocityPxPerSec = 100f,
                revealWidthPx = revealWidthPx,
            ) shouldBe TransactionSwipeRevealState.CLOSED

            // Clamped drag offset stays strictly within [-revealWidthPx, 0f].
            clampSwipeRevealOffset(-revealWidthPx * 2f, revealWidthPx) shouldBe -revealWidthPx
            clampSwipeRevealOffset(50f, revealWidthPx) shouldBe 0f
        }
    }

    @Test
    fun `U-6 and BUG-021 explicit button tap dispatches to latest tx ID only when revealed and closes tray`() =
        runBugProperty(
            bugId = "U-6",
            testName = "explicit_button_tap_latest_target_and_tray_reconciliation",
        ) { config ->
            checkAll(
                config,
                Arb.enum<TransactionSwipeRevealState>(),
                Arb.enum<TransactionSwipeButton>(),
                Arb.long(1L..100_000L),
                Arb.long(100_001L..200_000L),
                Arb.boolean(),
            ) { revealState, button, oldTxId, latestTxId, selectionMode ->
                val editedIds = mutableListOf<Long>()
                val deletedIds = mutableListOf<Long>()
                var activeId = oldTxId
                var currentEdit: () -> Unit = { editedIds += activeId }
                var currentDelete: () -> Unit = { deletedIds += activeId }

                // Simulate list item shift rebinding callbacks to latestTxId (BUG-021).
                activeId = latestTxId
                currentEdit = { editedIds += latestTxId }
                currentDelete = { deletedIds += latestTxId }

                var closedTray = false
                val dispatched = dispatchRevealedSwipeButton(
                    revealState = revealState,
                    button = button,
                    onCloseTray = { closedTray = true },
                    onEdit = { currentEdit() },
                    onDelete = { currentDelete() },
                )

                if (revealState == TransactionSwipeRevealState.CLOSED) {
                    dispatched.shouldBeFalse()
                    closedTray.shouldBeFalse()
                    editedIds shouldBe emptyList()
                    deletedIds shouldBe emptyList()
                    resolveSwipeRowTap(isRevealed = false, hasOtherRevealedRow = false) shouldBe SwipeRowTapAction.OPEN_DETAIL
                    resolveSwipeRowTap(isRevealed = false, hasOtherRevealedRow = true) shouldBe SwipeRowTapAction.CLOSE_TRAY
                } else {
                    dispatched.shouldBeTrue()
                    closedTray.shouldBeTrue()
                    resolveSwipeRowTap(isRevealed = true, hasOtherRevealedRow = false) shouldBe SwipeRowTapAction.CLOSE_TRAY
                    when (button) {
                        TransactionSwipeButton.EDIT -> {
                            editedIds shouldBe listOf(latestTxId)
                            deletedIds shouldBe emptyList()
                        }
                        TransactionSwipeButton.DELETE -> {
                            editedIds shouldBe emptyList()
                            deletedIds shouldBe listOf(latestTxId)
                        }
                    }
                }

                // Reconcile revealed row ID across selection mode and row visibility changes.
                val reconciled = reconcileRevealedRowId(
                    currentRevealedId = latestTxId,
                    visibleTxIds = setOf(latestTxId),
                    selectionMode = selectionMode,
                )
                if (selectionMode) {
                    reconciled.shouldBeNull()
                } else {
                    reconciled shouldBe latestTxId
                }
                reconcileRevealedRowId(
                    currentRevealedId = oldTxId,
                    visibleTxIds = setOf(latestTxId),
                    selectionMode = false,
                ).shouldBeNull()
            }
        }

    @Test
    fun `P2-3 vertical list scroll collapses revealed tray and remounted revealed row initializes without replay`() =
        runBugProperty(
            bugId = "P2-3",
            testName = "swipe_tray_scroll_collapse_and_initial_offset_policy",
        ) { config ->
            checkAll(
                config,
                Arb.boolean(),
                Arb.boolean(),
                Arb.float(0f..500f),
            ) { scrolling, hasRevealed, revealWidthPx ->
                shouldCollapseRevealedRowOnScroll(scrolling, hasRevealed) shouldBe (scrolling && hasRevealed)

                val expectedInitial = if (hasRevealed && revealWidthPx > 0f) -revealWidthPx else 0f
                initialSwipeRevealOffsetPx(hasRevealed, revealWidthPx) shouldBe expectedInitial
            }

            // Negative width clamps safely to 0f.
            initialSwipeRevealOffsetPx(isRevealed = true, revealWidthPx = -100f) shouldBe 0f

            // Structural guard: SwipeableTransactionRow initializes Animatable via initialSwipeRevealOffsetPx.
            val start = java.io.File(System.getProperty("user.dir") ?: ".").canonicalFile
            val repoRoot = generateSequence(start) { it.parentFile }.firstNotNullOfOrNull { dir ->
                when {
                    java.io.File(dir, "settings.gradle.kts").isFile &&
                        java.io.File(dir, "app/build.gradle.kts").isFile -> dir
                    java.io.File(dir, "qingjian/settings.gradle.kts").isFile &&
                        java.io.File(dir, "qingjian/app/build.gradle.kts").isFile -> java.io.File(dir, "qingjian")
                    else -> null
                }
            } ?: error("Unable to locate qingjian repository root")
            val rowSrc = java.io.File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/components/TransactionRow.kt",
            ).readText(Charsets.UTF_8)
            rowSrc.contains("initialSwipeRevealOffsetPx(isRevealed, revealWidthPx)").shouldBeTrue()
        }
}
