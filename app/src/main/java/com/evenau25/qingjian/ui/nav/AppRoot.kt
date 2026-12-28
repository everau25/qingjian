/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.nav

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.ui.add.AddTransactionSheet
import com.evenau25.qingjian.ui.assets.AccountDeleteNavTarget
import com.evenau25.qingjian.ui.assets.AccountDetailScreen
import com.evenau25.qingjian.ui.assets.AccountEditScreen
import com.evenau25.qingjian.ui.assets.AssetsScreen
import com.evenau25.qingjian.ui.calendar.CalendarScreen
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.home.HomeScreen
import com.evenau25.qingjian.ui.lock.AppLockGateDialog
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.lock.isAppLockedForGate
import com.evenau25.qingjian.ui.lock.shouldShowInAppModal
import com.evenau25.qingjian.ui.manage.BudgetManageScreen
import com.evenau25.qingjian.ui.manage.CategoryManageScreen
import com.evenau25.qingjian.ui.manage.LedgerManageScreen
import com.evenau25.qingjian.ui.manage.MerchantRuleManageScreen
import com.evenau25.qingjian.ui.manage.RecurringManageScreen
import com.evenau25.qingjian.ui.manage.TrashBinScreen
import com.evenau25.qingjian.ui.mine.AboutLicenseScreen
import com.evenau25.qingjian.ui.mine.DataBackupImportScreen
import com.evenau25.qingjian.ui.mine.MineHubScreen
import com.evenau25.qingjian.ui.mine.SecurityPrefsScreen
import com.evenau25.qingjian.ui.rootcenter.RootCenterScreen
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.stats.CategoryStatsDetailScreen
import com.evenau25.qingjian.ui.stats.StatsScreen
import com.evenau25.qingjian.ui.theme.resolveIsAppDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

private const val TAB_ANIM_MS = 220
private const val SUBPAGE_ANIM_MS = 260

internal enum class AppLockUiGate { LOADING_MASK, LOCKED, UNLOCKED }

internal fun resolveAppLockUiGate(
    lockState: AppLockState?,
    hasLockUseCase: Boolean,
    relockPending: Boolean = false,
    lockSettingEnabled: Boolean = false,
): AppLockUiGate = when {
    !hasLockUseCase -> AppLockUiGate.UNLOCKED
    lockState == null -> AppLockUiGate.LOADING_MASK
    relockPending && (lockState.isEnabled || lockSettingEnabled) -> AppLockUiGate.LOADING_MASK
    lockState.isEnabled && lockState.isLocked -> AppLockUiGate.LOCKED
    else -> AppLockUiGate.UNLOCKED
}

/**
 * Top-level Compose navigation shell hosting the 4 main tabs + floating frosted capsule bar +
 * detached `+` FAB, modal [AddTransactionSheet], cold-start/background [AppLockOverlay], and
 * unified [resolveBackAction] navigation handling.
 */
@Composable
fun AppRoot(
    app: QingJianApp,
    viewModel: LedgerViewModel,
    pendingDeepLink: AppDeepLink?,
    onConsumeDeepLink: (Long) -> Unit,
    canUseBiometric: () -> Boolean,
    onLaunchBiometric: (title: String, subtitle: String, onSuccess: () -> Unit, onFailure: (String?) -> Unit) -> Unit,
    onExitApp: () -> Unit,
    lockRefreshSeq: Long = 0L,
) {
    val navController = rememberNavController()
    val state by viewModel.uiState.collectAsState()
    val rootHealthy by viewModel.rootHealthy.collectAsState()
    val addSheetRequest by viewModel.addSheetRequest.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val lockUseCase = app.dataLayer?.appLockUseCase
    val lockRepo = app.dataLayer?.appLockRepository
    val lifecycleOwner = LocalLifecycleOwner.current
    var lockState by remember { mutableStateOf<AppLockState?>(null) }
    var lockHasPin by remember { mutableStateOf(false) }
    var lockBioReady by remember { mutableStateOf(canUseBiometric()) }
    var lockError by remember { mutableStateOf<String?>(null) }
    var lockErrorSeq by remember { mutableLongStateOf(0L) }
    var verifyingPin by remember { mutableStateOf(false) }
    var appliedLockRefreshSeq by remember { mutableLongStateOf(lockRefreshSeq) }
    var contentRevealed by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner, canUseBiometric) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                lockBioReady = canUseBiometric()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(lockUseCase, lockRefreshSeq) {
        lockBioReady = canUseBiometric()
        if (lockUseCase != null && lockRepo != null) {
            val (st, pin) = withContext(Dispatchers.IO) { lockUseCase.currentState() to lockRepo.hasPin() }
            lockState = st
            lockHasPin = pin
            if (st.isLocked) lockError = null
        }
        appliedLockRefreshSeq = lockRefreshSeq
    }

    val livePrefs by app.preferencesRepository.state.collectAsState()
    val isAppDark = resolveIsAppDark(livePrefs.themeMode, isSystemInDarkTheme())
    val lockGate = resolveAppLockUiGate(
        lockState = lockState,
        hasLockUseCase = lockUseCase != null,
        relockPending = lockRefreshSeq != appliedLockRefreshSeq,
        lockSettingEnabled = state.prefs.biometricLockEnabled,
    )
    val appLocked = isAppLockedForGate(lockGate)
    val showContent = contentRevealed || !appLocked
    SideEffect {
        if (lockGate == AppLockUiGate.UNLOCKED && !contentRevealed) {
            contentRevealed = true
        }
    }

    LaunchedEffect(pendingDeepLink?.id, lockGate) {
        if (lockGate != AppLockUiGate.UNLOCKED) return@LaunchedEffect
        val link = pendingDeepLink ?: return@LaunchedEffect
        when (link) {
            is AppDeepLink.OpenAdd -> viewModel.openAddSheet(
                prefill = resolveOpenAddPrefill(link, app::consumeCapturePrefill),
            )
            is AppDeepLink.EditTransaction -> viewModel.openAddSheet(editTxId = link.transactionId)
            is AppDeepLink.OpenRootCenter -> navController.navigate(RootCenterRoute) { launchSingleTop = true }
        }
        onConsumeDeepLink(link.id)
    }

    val backEntry by navController.currentBackStackEntryAsState()
    val currentDest = backEntry?.destination
    val isOnHomeTab = currentDest?.hasRoute(HomeRoute::class) == true
    val isMainTab = currentDest != null && MAIN_TABS.any { currentDest.hasRoute(it.route::class) }
    val canPopSubpage = !isMainTab && navController.previousBackStackEntry != null

    BackHandler(enabled = lockGate == AppLockUiGate.UNLOCKED && (addSheetRequest != null || canPopSubpage || !isOnHomeTab)) {
        when (resolveBackAction(addSheetRequest != null, canPopSubpage, isOnHomeTab)) {
            BackAction.CLOSE_ADD_SHEET -> viewModel.dismissAddSheet()
            BackAction.POP_BACK_STACK -> navController.popBackStack()
            BackAction.SWITCH_TO_HOME -> switchTab(navController, HomeRoute)
            BackAction.EXIT_APP -> onExitApp()
        }
    }

    val navBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val tabBottomPadding = 58.dp + 12.dp + navBottomInset + 28.dp
    val tabIn = fadeIn(tween(TAB_ANIM_MS, easing = FastOutSlowInEasing))
    val tabOut = fadeOut(tween(TAB_ANIM_MS, easing = FastOutSlowInEasing))
    val subIn = slideInHorizontally(tween(SUBPAGE_ANIM_MS, easing = FastOutSlowInEasing)) { it / 4 } + fadeIn(tween(SUBPAGE_ANIM_MS))
    val subOut = slideOutHorizontally(tween(SUBPAGE_ANIM_MS, easing = FastOutSlowInEasing)) { -it / 6 } + fadeOut(tween(SUBPAGE_ANIM_MS))
    val popIn = slideInHorizontally(tween(SUBPAGE_ANIM_MS, easing = FastOutSlowInEasing)) { -it / 6 } + fadeIn(tween(SUBPAGE_ANIM_MS))
    val popOut = slideOutHorizontally(tween(SUBPAGE_ANIM_MS, easing = FastOutSlowInEasing)) { it / 4 } + fadeOut(tween(SUBPAGE_ANIM_MS))

    CompositionLocalProvider(LocalAppLocked provides appLocked) {
        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            if (showContent) {
            NavHost(navController = navController, startDestination = HomeRoute, modifier = Modifier.fillMaxSize()) {
            composable<HomeRoute>(enterTransition = { tabIn }, exitTransition = { tabOut }) {
                HomeScreen(
                    state, viewModel, rootHealthy, tabBottomPadding,
                    onOpenMine = { navController.navigate(MineHubRoute) },
                    onOpenRootCenter = { navController.navigate(RootCenterRoute) },
                    onOpenBudgets = { navController.navigate(BudgetManageRoute) },
                    onOpenImport = { navController.navigate(DataBackupImportRoute) },
                    onOpenAdd = { viewModel.openAddSheet() },
                    onEditTx = { viewModel.openAddSheet(editTxId = it) },
                    onRefundTx = { viewModel.openAddSheet(refundOfTxId = it) },
                )
            }
            composable<AssetsRoute>(enterTransition = { tabIn }, exitTransition = { tabOut }) {
                AssetsScreen(
                    state, viewModel, rootHealthy, tabBottomPadding,
                    onOpenMine = { navController.navigate(MineHubRoute) },
                    onOpenRootCenter = { navController.navigate(RootCenterRoute) },
                    onOpenTransfer = {
                        viewModel.openAddSheet(
                            prefill = CaptureAddPrefill(
                                type = TransactionKind.TRANSFER,
                                amountCents = 0L,
                                ledgerId = state.activeLedger?.id ?: 0L,
                                categoryId = null,
                                accountId = state.accounts.firstOrNull()?.id,
                                refundOfId = null,
                                merchant = "",
                                note = "",
                                occurredAtMs = app.clock.nowMillis(),
                                source = TransactionSource.MANUAL,
                            ),
                        )
                    },
                    onAddAccount = { navController.navigate(AccountEditRoute(null)) },
                    onOpenAccount = { navController.navigate(AccountDetailRoute(it)) },
                )
            }
            composable<CalendarRoute>(enterTransition = { tabIn }, exitTransition = { tabOut }) {
                CalendarScreen(
                    state, viewModel, rootHealthy, tabBottomPadding,
                    onOpenMine = { navController.navigate(MineHubRoute) },
                    onOpenRootCenter = { navController.navigate(RootCenterRoute) },
                    onAddForDate = { viewModel.openAddSheet(presetEpochDay = it.toEpochDay()) },
                    onEditTx = { viewModel.openAddSheet(editTxId = it) },
                )
            }
            composable<StatsRoute>(enterTransition = { tabIn }, exitTransition = { tabOut }) {
                StatsScreen(
                    state, viewModel, rootHealthy, tabBottomPadding,
                    onOpenMine = { navController.navigate(MineHubRoute) },
                    onOpenRootCenter = { navController.navigate(RootCenterRoute) },
                    onOpenCategoryDetail = { item ->
                        navController.navigate(CategoryStatsDetailRoute(item.categoryId, item.categoryName, state.statsPeriodType.name, state.statsAnchorDate.toEpochDay(), state.statsIsIncome))
                    },
                    onOpenBudgets = { navController.navigate(BudgetManageRoute) },
                )
            }
            composable<AccountDetailRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) { entry ->
                val r = entry.toRoute<AccountDetailRoute>()
                AccountDetailScreen(r.accountId, state, viewModel, onBack = { navController.popBackStack() }, onEditAccount = { navController.navigate(AccountEditRoute(it)) }, onEditTx = { viewModel.openAddSheet(editTxId = it) })
            }
            composable<AccountEditRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) { entry ->
                AccountEditScreen(
                    accountId = entry.toRoute<AccountEditRoute>().accountId,
                    state = state,
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() },
                    onAccountDeletedOrArchived = { outcome ->
                        when (outcome.navTarget) {
                            AccountDeleteNavTarget.POP_TO_ASSETS -> {
                                if (!navController.popBackStack(AssetsRoute, inclusive = false)) {
                                    navController.popBackStack()
                                }
                            }
                            AccountDeleteNavTarget.POP_BACK_ONE -> navController.popBackStack()
                        }
                        scope.launch {
                            snackbar.showSnackbar(
                                message = outcome.snackbarMessage,
                                duration = if (outcome.navTarget == AccountDeleteNavTarget.POP_BACK_ONE) {
                                    SnackbarDuration.Long
                                } else {
                                    SnackbarDuration.Short
                                },
                            )
                        }
                    },
                )
            }
            composable<CategoryStatsDetailRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) { entry ->
                val r = entry.toRoute<CategoryStatsDetailRoute>()
                val period = runCatching { StatsPeriodType.valueOf(r.periodType) }.getOrDefault(StatsPeriodType.MONTH)
                CategoryStatsDetailScreen(r.categoryId, r.categoryName, period, r.anchorEpochDay, r.isIncome, state, viewModel, onBack = { navController.popBackStack() }, onEditTx = { viewModel.openAddSheet(editTxId = it) })
            }
            composable<MineHubRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                MineHubScreen(
                    app, state, rootHealthy, viewModel.zoneId,
                    onBack = { navController.popBackStack() },
                    onOpenRootCenter = { navController.navigate(RootCenterRoute) },
                    onOpenCategories = { navController.navigate(CategoryManageRoute) },
                    onOpenLedgers = { navController.navigate(LedgerManageRoute) },
                    onOpenBudgets = { navController.navigate(BudgetManageRoute) },
                    onOpenRecurring = { navController.navigate(RecurringManageRoute) },
                    onOpenMerchantRules = { navController.navigate(MerchantRuleManageRoute) },
                    onOpenTrashBin = { navController.navigate(TrashBinRoute) },
                    onOpenBackupImport = { navController.navigate(DataBackupImportRoute) },
                    onOpenSecurityPrefs = { navController.navigate(SecurityPrefsRoute) },
                    onOpenAbout = { navController.navigate(AboutLicenseRoute) },
                )
            }
            composable<RootCenterRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                RootCenterScreen(app, state, viewModel.zoneId, onBack = { navController.popBackStack() })
            }
            composable<CategoryManageRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                CategoryManageScreen(state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<LedgerManageRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                LedgerManageScreen(state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<BudgetManageRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                BudgetManageScreen(state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<RecurringManageRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                RecurringManageScreen(state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<MerchantRuleManageRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                MerchantRuleManageScreen(state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<TrashBinRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                TrashBinScreen(state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<DataBackupImportRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                DataBackupImportScreen(app, state, viewModel, viewModel.zoneId, onBack = { navController.popBackStack() })
            }
            composable<SecurityPrefsRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                SecurityPrefsScreen(app, state, canUseBiometric, onLaunchBiometric, onBack = { navController.popBackStack() })
            }
            composable<AboutLicenseRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                AboutLicenseScreen(onBack = { navController.popBackStack() })
            }
            }

            AnimatedVisibility(visible = isMainTab, enter = fadeIn(tween(180)), exit = fadeOut(tween(150)), modifier = Modifier.align(Alignment.BottomCenter)) {
                FloatingTabChrome(currentDest, { switchTab(navController, it) }, { viewModel.openAddSheet() })
            }

            QingJianSnackbarHost(
                hostState = snackbar,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (isMainTab) tabBottomPadding else navBottomInset + 12.dp),
            )
        }

            if (shouldShowInAppModal(appLocked = appLocked, requested = addSheetRequest != null)) {
                addSheetRequest?.let { req ->
                    AddTransactionSheet(
                        request = req,
                        state = state,
                        zoneId = viewModel.zoneId,
                        onLoadEditTransaction = viewModel::loadEditTransaction,
                        onLoadRefundOriginal = viewModel::loadRefundOriginal,
                        onLoadLedgerTransactions = viewModel::loadLedgerTransactions,
                        acquireController = viewModel::acquireAddSheetController,
                        isRequestActive = { viewModel.isAddSheetRequestActive(req.key) },
                        onSave = { draft, editId, onDone -> viewModel.saveTransaction(draft, editId, onDone) },
                        onManageCategories = { navController.navigate(CategoryManageRoute) },
                        onDismiss = { savedDraft ->
                            viewModel.dismissAddSheet()
                            if (savedDraft) scope.launch { snackbar.showSnackbar("已暂存草稿") }
                        },
                    )
                }
            }

            AppLockGateDialog(
                lockGate = lockGate,
                lockState = lockState,
                hasLockUseCase = lockUseCase != null,
                hasPin = lockHasPin,
                canUseBiometric = lockBioReady,
                errorText = lockError,
                errorSeq = lockErrorSeq,
                isVerifying = verifyingPin,
                isDarkTheme = isAppDark,
                onRequestBiometric = {
                    onLaunchBiometric("解锁青笺记", "验证身份以查看本地账本", {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { lockUseCase?.unlockWithBiometric() }
                            when (res) {
                                is PinVerifyResult.Unlocked -> { lockState = res.state; lockError = null }
                                is PinVerifyResult.LockedOut -> { lockState = res.state; lockError = "已临时锁定，请稍后再试"; lockErrorSeq += 1L }
                                is PinVerifyResult.WrongPin -> { lockState = res.state; lockErrorSeq += 1L }
                                null -> Unit
                            }
                        }
                    }, { err -> lockError = err; if (err != null) lockErrorSeq += 1L })
                },
                onSubmitPin = { entered ->
                    val uc = lockUseCase ?: return@AppLockGateDialog
                    if (verifyingPin) return@AppLockGateDialog
                    verifyingPin = true
                    scope.launch {
                        try {
                            when (val res = withContext(Dispatchers.IO) { uc.verifyPin(entered) }) {
                                is PinVerifyResult.Unlocked -> { lockState = res.state; lockError = null }
                                is PinVerifyResult.WrongPin -> { lockState = res.state; lockError = "PIN 码错误，还可重试 ${res.remainingAttempts} 次"; lockErrorSeq += 1L }
                                is PinVerifyResult.LockedOut -> { lockState = res.state; lockError = "已临时锁定，请稍后再试"; lockErrorSeq += 1L }
                            }
                        } finally { verifyingPin = false }
                    }
                },
                onRefreshLockState = {
                    val uc = lockUseCase ?: return@AppLockGateDialog
                    scope.launch { lockState = withContext(Dispatchers.IO) { uc.currentState() }; lockError = null }
                },
                onExitApp = onExitApp,
                onRecoverNoCredential = {
                    val uc = lockUseCase ?: return@AppLockGateDialog
                    val liveBio = canUseBiometric()
                    lockBioReady = liveBio
                    scope.launch {
                        val recovered = withContext(Dispatchers.IO) {
                            uc.recoverFromNoCredentialDeadlock(canUseBiometric = liveBio)
                        }
                        val (st, pin) = withContext(Dispatchers.IO) {
                            uc.currentState() to (lockRepo?.hasPin() ?: false)
                        }
                        lockState = st
                        lockHasPin = pin
                        if (recovered) {
                            lockError = null
                            snackbar.showSnackbar(
                                message = "未检测到可用生物识别或锁屏，已安全关闭应用锁，请前往「外观与安全」重设 4 位 PIN",
                                duration = SnackbarDuration.Long,
                            )
                        } else {
                            lockError = "检测到可用解锁凭证，请使用原凭证解锁"
                            lockErrorSeq += 1L
                        }
                    }
                },
            )
        }
    }
}

private fun switchTab(navController: NavHostController, target: AppRoute) {
    navController.navigate(target) {
        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
