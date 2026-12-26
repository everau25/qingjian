/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.calendar

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlin.math.abs

internal const val CALENDAR_PAGER_COUNT: Int = 2401
internal const val CALENDAR_PAGER_CENTER: Int = 1200
internal const val CALENDAR_MAX_ANIMATED_PAGE_JUMP: Int = 2
internal const val CALENDAR_OFFSET_EPSILON: Float = 0.001f

/** Lossless reversible encoding of [YearMonth] into a single [Int] for `rememberSaveable`. */
internal fun encodeYearMonth(month: YearMonth): Int =
    month.year * 12 + (month.monthValue - 1)

internal fun decodeYearMonth(encoded: Int): YearMonth {
    val year = Math.floorDiv(encoded, 12)
    val monthValue = Math.floorMod(encoded, 12) + 1
    return YearMonth.of(year, monthValue)
}

internal fun calendarMonthForPage(
    anchorMonth: YearMonth,
    page: Int,
    centerPage: Int = CALENDAR_PAGER_CENTER,
): YearMonth = anchorMonth.plusMonths(page.toLong() - centerPage.toLong())

internal fun calendarPageForMonth(
    anchorMonth: YearMonth,
    targetMonth: YearMonth,
    pageCount: Int = CALENDAR_PAGER_COUNT,
    centerPage: Int = CALENDAR_PAGER_CENTER,
): Int {
    require(pageCount > 0) { "pageCount must be positive" }
    val offset = ChronoUnit.MONTHS.between(anchorMonth, targetMonth)
    val rawPage = centerPage.toLong() + offset
    return rawPage.coerceIn(0L, (pageCount - 1).toLong()).toInt()
}

internal enum class PagerScrollMode {
    NONE,
    ANIMATE,
    SNAP,
}

internal data class CalendarPagerScrollCommand(
    val targetPage: Int,
    val mode: PagerScrollMode,
)

internal data class CalendarPagerSettledOutcome(
    val state: CalendarPagerSyncState,
    val emittedMonth: YearMonth?,
)

/**
 * Pure bidirectional synchronization state between ViewModel `selectedMonth` and `HorizontalPager`:
 * - Suppresses stale restored pages on tab return / rotation until initial alignment snaps.
 * - Suppresses intermediate `settledPage` updates while rapid stepper clicks update the target.
 * - Yields immediately when the user manually drags the pager.
 */
internal data class CalendarPagerSyncState(
    val anchorMonth: YearMonth,
    val lastExternalMonth: YearMonth,
    val pageCount: Int = CALENDAR_PAGER_COUNT,
    val centerPage: Int = CALENDAR_PAGER_CENTER,
    val maxAnimatedJump: Int = CALENDAR_MAX_ANIMATED_PAGE_JUMP,
    val pendingProgrammaticPage: Int? = null,
    val userSwipeInFlight: Boolean = false,
    val initialSyncCompleted: Boolean = false,
) {
    fun targetPageFor(month: YearMonth): Int =
        calendarPageForMonth(anchorMonth, month, pageCount, centerPage)

    fun monthFor(page: Int): YearMonth =
        calendarMonthForPage(anchorMonth, page, centerPage)
}

internal fun isPagerAlignedAt(
    targetPage: Int,
    currentPage: Int,
    settledPage: Int,
    currentPageOffsetFraction: Float,
    isScrollInProgress: Boolean,
): Boolean =
    currentPage == targetPage &&
        settledPage == targetPage &&
        abs(currentPageOffsetFraction) <= CALENDAR_OFFSET_EPSILON &&
        !isScrollInProgress

internal fun createInitialCalendarPagerSyncState(
    anchorMonth: YearMonth,
    selectedMonth: YearMonth,
    currentPage: Int,
    settledPage: Int = currentPage,
    currentPageOffsetFraction: Float = 0f,
    isScrollInProgress: Boolean = false,
    pageCount: Int = CALENDAR_PAGER_COUNT,
    centerPage: Int = CALENDAR_PAGER_CENTER,
    maxAnimatedJump: Int = CALENDAR_MAX_ANIMATED_PAGE_JUMP,
): CalendarPagerSyncState {
    val targetPage = calendarPageForMonth(anchorMonth, selectedMonth, pageCount, centerPage)
    val aligned = isPagerAlignedAt(targetPage, currentPage, settledPage, currentPageOffsetFraction, isScrollInProgress)
    return CalendarPagerSyncState(
        anchorMonth = anchorMonth,
        lastExternalMonth = selectedMonth,
        pageCount = pageCount,
        centerPage = centerPage,
        maxAnimatedJump = maxAnimatedJump,
        pendingProgrammaticPage = if (aligned) null else targetPage,
        userSwipeInFlight = false,
        initialSyncCompleted = aligned,
    )
}

internal fun CalendarPagerSyncState.onExternalMonthObserved(
    selectedMonth: YearMonth,
    currentPage: Int,
    settledPage: Int,
    currentPageOffsetFraction: Float,
    isScrollInProgress: Boolean,
): CalendarPagerSyncState {
    if (selectedMonth == lastExternalMonth) return this
    val targetPage = targetPageFor(selectedMonth)
    val aligned = isPagerAlignedAt(targetPage, currentPage, settledPage, currentPageOffsetFraction, isScrollInProgress)
    return copy(
        lastExternalMonth = selectedMonth,
        pendingProgrammaticPage = if (aligned) null else targetPage,
        userSwipeInFlight = false,
        initialSyncCompleted = initialSyncCompleted || aligned,
    )
}

internal fun CalendarPagerSyncState.planProgrammaticScroll(
    selectedMonth: YearMonth,
    currentPage: Int,
    settledPage: Int,
    currentPageOffsetFraction: Float,
    isScrollInProgress: Boolean,
): Pair<CalendarPagerSyncState, CalendarPagerScrollCommand> {
    val prepared = onExternalMonthObserved(
        selectedMonth = selectedMonth,
        currentPage = currentPage,
        settledPage = settledPage,
        currentPageOffsetFraction = currentPageOffsetFraction,
        isScrollInProgress = isScrollInProgress,
    )
    val targetPage = prepared.targetPageFor(selectedMonth)
    val aligned = isPagerAlignedAt(targetPage, currentPage, settledPage, currentPageOffsetFraction, isScrollInProgress)
    if (aligned) {
        val nextPending = if (prepared.pendingProgrammaticPage == targetPage) null else prepared.pendingProgrammaticPage
        return prepared.copy(pendingProgrammaticPage = nextPending, initialSyncCompleted = true) to
            CalendarPagerScrollCommand(targetPage, PagerScrollMode.NONE)
    }
    if (prepared.userSwipeInFlight && prepared.pendingProgrammaticPage == null) {
        return prepared to CalendarPagerScrollCommand(targetPage, PagerScrollMode.NONE)
    }
    val distance = abs(targetPage - currentPage)
    val mode = if (!prepared.initialSyncCompleted || distance > prepared.maxAnimatedJump) {
        PagerScrollMode.SNAP
    } else {
        PagerScrollMode.ANIMATE
    }
    return prepared.copy(pendingProgrammaticPage = targetPage, userSwipeInFlight = false) to
        CalendarPagerScrollCommand(targetPage, mode)
}

internal fun CalendarPagerSyncState.onProgrammaticScrollFinished(
    targetPage: Int,
    currentPage: Int,
    settledPage: Int,
    isScrollInProgress: Boolean,
): CalendarPagerSyncState {
    if (pendingProgrammaticPage != targetPage) return this
    val reached = settledPage == targetPage || (currentPage == targetPage && !isScrollInProgress)
    return if (reached) {
        copy(pendingProgrammaticPage = null, initialSyncCompleted = true)
    } else {
        this
    }
}

internal fun CalendarPagerSyncState.onProgrammaticScrollInterrupted(targetPage: Int): CalendarPagerSyncState {
    if (pendingProgrammaticPage != targetPage) return this
    return copy(pendingProgrammaticPage = null, initialSyncCompleted = true)
}

internal fun CalendarPagerSyncState.onUserDragStart(): CalendarPagerSyncState = copy(
    pendingProgrammaticPage = null,
    userSwipeInFlight = true,
    initialSyncCompleted = true,
)

internal fun CalendarPagerSyncState.onPagerSettled(
    settledPage: Int,
    currentPageOffsetFraction: Float = 0f,
): CalendarPagerSettledOutcome {
    val pending = pendingProgrammaticPage
    if (pending != null && !userSwipeInFlight) {
        val reached = settledPage == pending && abs(currentPageOffsetFraction) <= CALENDAR_OFFSET_EPSILON
        return if (reached) {
            CalendarPagerSettledOutcome(
                state = copy(pendingProgrammaticPage = null, initialSyncCompleted = true),
                emittedMonth = null,
            )
        } else {
            CalendarPagerSettledOutcome(state = this, emittedMonth = null)
        }
    }

    val expectedPage = targetPageFor(lastExternalMonth)
    if (settledPage == expectedPage) {
        return CalendarPagerSettledOutcome(
            state = copy(
                pendingProgrammaticPage = null,
                userSwipeInFlight = false,
                initialSyncCompleted = true,
            ),
            emittedMonth = null,
        )
    }

    val settledMonth = monthFor(settledPage)
    return CalendarPagerSettledOutcome(
        state = copy(
            lastExternalMonth = settledMonth,
            pendingProgrammaticPage = null,
            userSwipeInFlight = false,
            initialSyncCompleted = true,
        ),
        emittedMonth = settledMonth,
    )
}

internal class CalendarPagerSyncController(initialState: CalendarPagerSyncState) {
    var state: CalendarPagerSyncState = initialState
        private set

    fun onExternalMonthObserved(
        selectedMonth: YearMonth,
        currentPage: Int,
        settledPage: Int,
        currentPageOffsetFraction: Float,
        isScrollInProgress: Boolean,
    ) {
        state = state.onExternalMonthObserved(
            selectedMonth = selectedMonth,
            currentPage = currentPage,
            settledPage = settledPage,
            currentPageOffsetFraction = currentPageOffsetFraction,
            isScrollInProgress = isScrollInProgress,
        )
    }

    fun planProgrammaticScroll(
        selectedMonth: YearMonth,
        currentPage: Int,
        settledPage: Int,
        currentPageOffsetFraction: Float,
        isScrollInProgress: Boolean,
    ): CalendarPagerScrollCommand {
        val (nextState, command) = state.planProgrammaticScroll(
            selectedMonth = selectedMonth,
            currentPage = currentPage,
            settledPage = settledPage,
            currentPageOffsetFraction = currentPageOffsetFraction,
            isScrollInProgress = isScrollInProgress,
        )
        state = nextState
        return command
    }

    fun onProgrammaticScrollFinished(
        targetPage: Int,
        currentPage: Int,
        settledPage: Int,
        isScrollInProgress: Boolean,
    ) {
        state = state.onProgrammaticScrollFinished(targetPage, currentPage, settledPage, isScrollInProgress)
    }

    fun onProgrammaticScrollInterrupted(targetPage: Int) {
        state = state.onProgrammaticScrollInterrupted(targetPage)
    }

    fun onUserDragStart() {
        state = state.onUserDragStart()
    }

    fun onPagerSettled(settledPage: Int, currentPageOffsetFraction: Float = 0f): YearMonth? {
        val outcome = state.onPagerSettled(settledPage, currentPageOffsetFraction)
        state = outcome.state
        return outcome.emittedMonth
    }
}

internal data class CalendarPagerBinding(
    val anchorMonth: YearMonth,
    val pagerState: PagerState,
)

/**
 * Persists `anchorMonth` alongside `rememberPagerState` across tab switches and configuration
 * changes, and synchronizes pager settles with external `selectedMonth` updates without bounce-back.
 */
@Composable
internal fun rememberCalendarPagerSync(
    selectedMonth: YearMonth,
    onMonthSettledByPager: (YearMonth) -> Unit,
): CalendarPagerBinding {
    val anchorMonthEncoded = rememberSaveable { encodeYearMonth(selectedMonth) }
    val anchorMonth = remember(anchorMonthEncoded) { decodeYearMonth(anchorMonthEncoded) }
    val initialPage = remember(anchorMonth) { calendarPageForMonth(anchorMonth, selectedMonth) }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { CALENDAR_PAGER_COUNT })
    val syncController = remember(anchorMonth, pagerState) {
        CalendarPagerSyncController(
            createInitialCalendarPagerSyncState(
                anchorMonth = anchorMonth,
                selectedMonth = selectedMonth,
                currentPage = pagerState.currentPage,
                settledPage = pagerState.settledPage,
                currentPageOffsetFraction = pagerState.currentPageOffsetFraction,
                isScrollInProgress = pagerState.isScrollInProgress,
            ),
        )
    }
    val latestOnMonthSettled by rememberUpdatedState(onMonthSettledByPager)

    SideEffect {
        syncController.onExternalMonthObserved(
            selectedMonth = selectedMonth,
            currentPage = pagerState.currentPage,
            settledPage = pagerState.settledPage,
            currentPageOffsetFraction = pagerState.currentPageOffsetFraction,
            isScrollInProgress = pagerState.isScrollInProgress,
        )
    }

    LaunchedEffect(pagerState) {
        pagerState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                syncController.onUserDragStart()
            }
        }
    }

    LaunchedEffect(anchorMonth, pagerState) {
        snapshotFlow { pagerState.isScrollInProgress to pagerState.settledPage }
            .distinctUntilChanged()
            .collect { (inProgress, settledPage) ->
                if (!inProgress) {
                    val settledMonth = syncController.onPagerSettled(
                        settledPage = settledPage,
                        currentPageOffsetFraction = pagerState.currentPageOffsetFraction,
                    )
                    if (settledMonth != null) {
                        latestOnMonthSettled(settledMonth)
                    }
                }
            }
    }

    LaunchedEffect(anchorMonth, pagerState, selectedMonth) {
        val command = syncController.planProgrammaticScroll(
            selectedMonth = selectedMonth,
            currentPage = pagerState.currentPage,
            settledPage = pagerState.settledPage,
            currentPageOffsetFraction = pagerState.currentPageOffsetFraction,
            isScrollInProgress = pagerState.isScrollInProgress,
        )
        if (command.mode == PagerScrollMode.NONE) return@LaunchedEffect
        try {
            when (command.mode) {
                PagerScrollMode.SNAP -> pagerState.scrollToPage(command.targetPage)
                PagerScrollMode.ANIMATE -> pagerState.animateScrollToPage(command.targetPage)
                PagerScrollMode.NONE -> Unit
            }
            syncController.onProgrammaticScrollFinished(
                targetPage = command.targetPage,
                currentPage = pagerState.currentPage,
                settledPage = pagerState.settledPage,
                isScrollInProgress = pagerState.isScrollInProgress,
            )
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            syncController.onProgrammaticScrollInterrupted(command.targetPage)
        }
    }

    return remember(anchorMonth, pagerState) { CalendarPagerBinding(anchorMonth, pagerState) }
}
