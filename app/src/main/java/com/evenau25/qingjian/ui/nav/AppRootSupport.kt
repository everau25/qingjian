/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.nav

import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.model.TransactionSource

/** Deep-link intents delivered from notifications or floating overlay. */
sealed interface AppDeepLink {
    val id: Long
    data class OpenAdd(
        override val id: Long,
        val prefill: CaptureAddPrefill? = null,
        val prefillToken: Long? = null,
    ) : AppDeepLink
    data class EditTransaction(override val id: Long, val transactionId: Long) : AppDeepLink
    data class OpenRootCenter(override val id: Long) : AppDeepLink
}

internal fun resolveOpenAddPrefill(
    link: AppDeepLink.OpenAdd,
    consumeToken: (Long) -> CaptureAddPrefill?,
): CaptureAddPrefill? = link.prefill ?: link.prefillToken?.let(consumeToken)

/**
 * Returns `false` when an [AppDeepLink.OpenAdd] carried an explicit [AppDeepLink.OpenAdd.prefillToken]
 * whose in-process payload was already consumed, overwritten, expired, or lost across process restart,
 * preventing dead full-edit deep links from accidentally opening standalone manual mode or touching drafts.
 */
internal fun shouldOpenAddForDeepLink(
    link: AppDeepLink.OpenAdd,
    resolvedPrefill: CaptureAddPrefill?,
): Boolean = resolvedPrefill != null || (link.prefill == null && link.prefillToken == null)

internal fun buildTransferPrefill(
    activeLedgerId: Long,
    firstAccountId: Long?,
    nowMs: Long,
): CaptureAddPrefill = CaptureAddPrefill(
    type = TransactionKind.TRANSFER,
    amountCents = 0L,
    ledgerId = activeLedgerId,
    categoryId = null,
    accountId = firstAccountId,
    refundOfId = null,
    merchant = "",
    note = "",
    occurredAtMs = nowMs,
    source = TransactionSource.MANUAL,
)

internal enum class AppLockUiGate { LOADING_MASK, LOCKED, CONFIG_ERROR, UNLOCKED }

/**
 * Maps [AppLockUiGate] to full-edit handoff lock state while ignoring transient [AppLockUiGate.LOADING_MASK]
 * emitted on frame 1 of Activity recreation (screen rotation / theme change / font scale) so active
 * `EDITING` reservations are never prematurely abandoned during configuration changes.
 */
internal fun resolveHandoffAppLocked(gate: AppLockUiGate): Boolean? = when (gate) {
    AppLockUiGate.LOADING_MASK -> null
    AppLockUiGate.UNLOCKED -> false
    AppLockUiGate.LOCKED, AppLockUiGate.CONFIG_ERROR -> true
}

internal fun resolveAppLockUiGate(
    lockState: AppLockState?,
    hasLockUseCase: Boolean,
    relockPending: Boolean = false,
    lockSettingEnabled: Boolean = false,
): AppLockUiGate = when {
    !hasLockUseCase -> AppLockUiGate.UNLOCKED
    lockState == null -> AppLockUiGate.LOADING_MASK
    lockState.storageFailure != null -> AppLockUiGate.CONFIG_ERROR
    relockPending && (lockState.isEnabled || lockSettingEnabled) -> AppLockUiGate.LOADING_MASK
    lockState.isEnabled && lockState.isLocked -> AppLockUiGate.LOCKED
    else -> AppLockUiGate.UNLOCKED
}

internal fun switchTab(navController: NavHostController, target: AppRoute) {
    navController.navigate(target) {
        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
