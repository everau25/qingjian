/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.nav

import kotlinx.serialization.Serializable

/** Type-safe root and subpage navigation destinations for Compose Navigation. */
sealed interface AppRoute

// Primary 4 bottom-capsule tabs
@Serializable
data object HomeRoute : AppRoute

@Serializable
data object AssetsRoute : AppRoute

@Serializable
data object CalendarRoute : AppRoute

@Serializable
data object StatsRoute : AppRoute

// Subpages (bottom capsule hidden)
@Serializable
data object MineHubRoute : AppRoute

@Serializable
data object RootCenterRoute : AppRoute

@Serializable
data class AccountDetailRoute(val accountId: Long) : AppRoute

@Serializable
data class AccountEditRoute(val accountId: Long? = null) : AppRoute

@Serializable
data class CategoryStatsDetailRoute(
    val categoryId: Long?,
    val categoryName: String,
    val periodType: String,
    val anchorEpochDay: Long,
    val isIncome: Boolean,
) : AppRoute

@Serializable
data object CategoryManageRoute : AppRoute

@Serializable
data object LedgerManageRoute : AppRoute

@Serializable
data object TemplateManageRoute : AppRoute

@Serializable
data object BudgetManageRoute : AppRoute

@Serializable
data object RecurringManageRoute : AppRoute

@Serializable
data object DataBackupImportRoute : AppRoute

@Serializable
data object SecurityPrefsRoute : AppRoute

@Serializable
data object AboutLicenseRoute : AppRoute

/** Deterministic back-press priority stack shared between AppRoot and predictive-back handling. */
enum class BackAction {
    DISMISS_DIALOG,
    CLOSE_OVERLAY_EDITOR,
    CLOSE_ADD_SHEET,
    EXIT_IN_PAGE_MODE,
    POP_BACK_STACK,
    SWITCH_TO_HOME,
    EXIT_APP,
}

/**
 * Resolves the highest-priority back action from current transient UI flags:
 * Dialog -> Overlay Editor -> Add Sheet -> In-Page Mode -> Pop Subpage -> Return Home -> Exit.
 */
fun resolveBackAction(
    hasDialog: Boolean,
    hasOverlayEditor: Boolean,
    hasAddSheet: Boolean,
    hasInPageMode: Boolean,
    canPopBackStack: Boolean,
    isOnHomeTab: Boolean,
): BackAction = when {
    hasDialog -> BackAction.DISMISS_DIALOG
    hasOverlayEditor -> BackAction.CLOSE_OVERLAY_EDITOR
    hasAddSheet -> BackAction.CLOSE_ADD_SHEET
    hasInPageMode -> BackAction.EXIT_IN_PAGE_MODE
    canPopBackStack -> BackAction.POP_BACK_STACK
    !isOnHomeTab -> BackAction.SWITCH_TO_HOME
    else -> BackAction.EXIT_APP
}
