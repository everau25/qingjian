/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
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
import androidx.compose.runtime.key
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
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.usecase.CorruptionRecoveryResult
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
import com.evenau25.qingjian.ui.lock.executeLockConfigRetry
import com.evenau25.qingjian.ui.lock.executeLockCorruptionRecovery
import com.evenau25.qingjian.ui.lock.formatCorruptionRecoveryError
import com.evenau25.qingjian.ui.lock.isAppLockedForGate
import com.evenau25.qingjian.ui.lock.resolvePinVerifyUiUpdate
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

private const val TAB_ANIM_MS = 220
private const val SUBPAGE_ANIM_MS = 260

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
    val lifecycleOwner = LocalLifecycleOwner.current
    var lockState by remember { mutableStateOf<AppLockState?>(null) }
    var lockBioReady by remember { mutableStateOf(canUseBiometric()) }
    var lockError by remember { mutableStateOf<String?>(null) }
    var lockErrorSeq by remember { mutableLongStateOf(0L) }
    var verifyingPin by remember { mutableStateOf(false) }
    var retryingLockConfig by remember { mutableStateOf(false) }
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
        if (lockUseCase != null) {
            val st = withContext(Dispatchers.IO) { lockUseCase.currentState() }
            if (!st.hasStorageFailure && !app.preferencesRepository.isLoaded.value) {
                withContext(Dispatchers.IO) { app.preferencesRepository.refreshFromStorage() }
            }
            lockState = st
            if (st.isLocked || st.hasStorageFailure) lockError = null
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
    LaunchedEffect(lockGate) { resolveHandoffAppLocked(lockGate)?.let(viewModel::onAppLockedChanged) }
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
            is AppDeepLink.OpenAdd -> {
                val resolved = resolveOpenAddPrefill(link, app::consumeCapturePrefill)
                if (shouldOpenAddForDeepLink(link, resolved)) viewModel.openAddSheet(prefill = resolved)
            }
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
            BackAction.CLOSE_ADD_SHEET -> viewModel.dismissAddSheet(expectedKey = addSheetRequest?.key)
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
                            prefill = buildTransferPrefill(
                                activeLedgerId = state.activeLedger?.id ?: 0L,
                                firstAccountId = state.accounts.firstOrNull()?.id,
                                nowMs = app.clock.nowMillis(),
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
                AccountDetailScreen(r.accountId, state, viewModel, onBack = { navController.popBackStack() }, onEditAccount = { navController.navigate(AccountEditRoute(it)) }, onEditTx = { viewModel.openAddSheet(editTxId = it) }, onRefundTx = { viewModel.openAddSheet(refundOfTxId = it) })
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
                    key(req.key) {
                        AddTransactionSheet(
                            request = req,
                            state = state,
                            zoneId = viewModel.zoneId,
                            onLoadEditTransaction = viewModel::loadEditTransaction,
                            onLoadRefundOriginal = viewModel::loadRefundOriginal,
                            onLoadLedgerTransactions = viewModel::loadLedgerTransactions,
                            acquireController = viewModel::acquireAddSheetController,
                            isRequestActive = { viewModel.isAddSheetRequestActive(req.key) },
                            onSave = { draft, editId, fullEditSave, claimedDraft, onDone ->
                                viewModel.saveTransaction(
                                    draft = draft, editTransactionId = editId, fullEditSave = fullEditSave,
                                    claimedDraft = claimedDraft, isSheetStillActive = { viewModel.isAddSheetRequestActive(req.key) }, onResult = onDone,
                                )
                            },
                            onManageCategories = { navController.navigate(CategoryManageRoute) },
                            onDismiss = { savedDraft, reason ->
                                if (viewModel.dismissAddSheet(expectedKey = req.key, reason = reason) && savedDraft) {
                                    scope.launch { snackbar.showSnackbar("已暂存草稿") }
                                }
                            },
                        )
                    }
                }
            }

            AppLockGateDialog(
                lockGate = lockGate,
                lockState = lockState,
                hasLockUseCase = lockUseCase != null,
                hasPin = lockState?.hasPin ?: false,
                canUseBiometric = lockBioReady,
                errorText = lockError,
                errorSeq = lockErrorSeq,
                isVerifying = verifyingPin,
                isDarkTheme = isAppDark,
                onRequestBiometric = {
                    val uc = lockUseCase ?: return@AppLockGateDialog
                    val attemptGen = uc.currentLockGeneration()
                    onLaunchBiometric("解锁青笺记", "验证身份以查看本地账本", {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { uc.unlockWithBiometric(attemptGen) }
                            resolvePinVerifyUiUpdate(res, attemptGen, uc.currentLockGeneration(), includeWrongPinMessage = false)?.let { upd ->
                                lockState = upd.nextLockState
                                lockError = upd.nextErrorText
                                if (upd.bumpErrorSeq) lockErrorSeq += 1L
                            }
                        }
                    }, { err -> lockError = err; if (err != null) lockErrorSeq += 1L })
                },
                onSubmitPin = { entered ->
                    val uc = lockUseCase ?: return@AppLockGateDialog
                    if (verifyingPin) return@AppLockGateDialog
                    val attemptGen = uc.currentLockGeneration()
                    verifyingPin = true
                    scope.launch {
                        try {
                            val res = withContext(Dispatchers.IO) { uc.verifyPin(entered, expectedLockGeneration = attemptGen) }
                            resolvePinVerifyUiUpdate(res, attemptGen, uc.currentLockGeneration())?.let { upd ->
                                lockState = upd.nextLockState
                                lockError = upd.nextErrorText
                                if (upd.bumpErrorSeq) lockErrorSeq += 1L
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
                    val attemptGen = uc.currentLockGeneration()
                    val liveBio = canUseBiometric()
                    lockBioReady = liveBio
                    scope.launch {
                        val recovered = withContext(Dispatchers.IO) {
                            uc.recoverFromNoCredentialDeadlock(canUseBiometric = liveBio, expectedLockGeneration = attemptGen)
                        }
                        val st = withContext(Dispatchers.IO) { uc.currentState() }
                        lockState = st
                        if (recovered) {
                            lockError = null
                            snackbar.showSnackbar(
                                message = "未检测到可用生物识别或锁屏，已安全关闭应用锁，请前往「外观与安全」重设 4 位 PIN",
                                duration = SnackbarDuration.Long,
                            )
                        } else if (!st.hasStorageFailure && uc.currentLockGeneration() == attemptGen) {
                            lockError = "检测到可用解锁凭证，请使用原凭证解锁"
                            lockErrorSeq += 1L
                        }
                    }
                },
                isRetryingConfig = retryingLockConfig,
                resetConfirmKey = lockRefreshSeq,
                autoBiometricKey = lockRefreshSeq,
                onRetryConfigRead = {
                    val uc = lockUseCase ?: return@AppLockGateDialog
                    if (retryingLockConfig) return@AppLockGateDialog
                    retryingLockConfig = true
                    lockBioReady = canUseBiometric()
                    scope.launch {
                        try { executeLockConfigRetry(uc, app.preferencesRepository) { st, err -> lockState = st; lockError = err } }
                        finally { retryingLockConfig = false }
                    }
                },
                onRecoverCorruptedWithBiometric = {
                    val uc = lockUseCase ?: return@AppLockGateDialog
                    if (retryingLockConfig) return@AppLockGateDialog
                    val attemptGen = uc.currentLockGeneration()
                    val liveBio = canUseBiometric().also { lockBioReady = it }
                    onLaunchBiometric("验证系统身份", "重置损坏的应用锁配置文件", {
                        if (retryingLockConfig) return@onLaunchBiometric
                        retryingLockConfig = true
                        scope.launch {
                            try { executeLockCorruptionRecovery(uc, app.preferencesRepository, snackbar, true, liveBio, attemptGen) { st, err -> lockState = st; lockError = err } }
                            finally { retryingLockConfig = false }
                        }
                    }, { err -> lockError = err })
                },
                onRecoverCorruptedNoCredential = {
                    val uc = lockUseCase ?: return@AppLockGateDialog
                    if (retryingLockConfig) return@AppLockGateDialog
                    val liveBio = canUseBiometric().also { lockBioReady = it }
                    if (liveBio) { lockError = formatCorruptionRecoveryError(CorruptionRecoveryResult.RequiresSystemAuth); return@AppLockGateDialog }
                    val attemptGen = uc.currentLockGeneration()
                    retryingLockConfig = true
                    scope.launch {
                        try { executeLockCorruptionRecovery(uc, app.preferencesRepository, snackbar, false, false, attemptGen) { st, err -> lockState = st; lockError = err } }
                        finally { retryingLockConfig = false }
                    }
                },
            )
        }
    }
}
