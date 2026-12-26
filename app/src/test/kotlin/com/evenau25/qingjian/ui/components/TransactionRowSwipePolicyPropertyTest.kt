/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.material3.SwipeToDismissBoxValue
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test

/**
 * Property-based tests for `BUG-021`:
 * - Swipe actions always return `false` from `confirmValueChange` so rows never stick swiped out
 *   after triggering edit or cancelling delete.
 * - Rebinding the callback holder (as `rememberUpdatedState` does when items shift) always routes
 *   actions to the latest bound transaction ID rather than a stale earlier slot ID.
 */
class TransactionRowSwipePolicyPropertyTest {

    @Test
    fun `BUG-021 swipe dispatch routes to latest target and always returns false to snap row back`() = runBugProperty(
        bugId = "BUG-021",
        testName = "swipe_dispatch_latest_target_and_snap_back",
    ) { config ->
        checkAll(
            config,
            Arb.enum<SwipeToDismissBoxValue>(),
            Arb.long(1L..100_000L),
            Arb.long(100_001L..200_000L),
        ) { dir, oldTxId, latestTxId ->
            val editedIds = mutableListOf<Long>()
            val deletedIds = mutableListOf<Long>()
            var activeId = oldTxId
            var currentEdit: () -> Unit = { editedIds += activeId }
            var currentDelete: () -> Unit = { deletedIds += activeId }

            // Simulate item shift updating callbacks to a new transaction ID in the slot.
            activeId = latestTxId
            currentEdit = { editedIds += latestTxId }
            currentDelete = { deletedIds += latestTxId }

            val consumed = dispatchTransactionSwipeAction(
                targetValue = dir,
                onEdit = { currentEdit() },
                onDelete = { currentDelete() },
            )
            consumed.shouldBeFalse()

            when (dir) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    editedIds shouldBe listOf(latestTxId)
                    deletedIds shouldBe emptyList()
                }
                SwipeToDismissBoxValue.EndToStart -> {
                    editedIds shouldBe emptyList()
                    deletedIds shouldBe listOf(latestTxId)
                }
                SwipeToDismissBoxValue.Settled -> {
                    editedIds shouldBe emptyList()
                    deletedIds shouldBe emptyList()
                }
            }
        }
    }
}
