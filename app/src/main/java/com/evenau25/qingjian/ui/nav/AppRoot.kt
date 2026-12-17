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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavDestination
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
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.ui.add.AddSheetRequest
import com.evenau25.qingjian.ui.add.AddTransactionSheet
import com.evenau25.qingjian.ui.add.TemplatePickerDialog
import com.evenau25.qingjian.ui.assets.AccountDetailScreen
import com.evenau25.qingjian.ui.assets.AccountEditScreen
import com.evenau25.qingjian.ui.assets.AssetsScreen
import com.evenau25.qingjian.ui.calendar.CalendarScreen
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.home.HomeScreen
import com.evenau25.qingjian.ui.lock.AppLockOverlay
import com.evenau25.qingjian.ui.manage.BudgetManageScreen
import com.evenau25.qingjian.ui.manage.CategoryManageScreen
import com.evenau25.qingjian.ui.manage.LedgerManageScreen
import com.evenau25.qingjian.ui.manage.RecurringManageScreen
import com.evenau25.qingjian.ui.manage.TemplateManageScreen
import com.evenau25.qingjian.ui.mine.AboutLicenseScreen
import com.evenau25.qingjian.ui.mine.DataBackupImportScreen
import com.evenau25.qingjian.ui.mine.MineHubScreen
import com.evenau25.qingjian.ui.mine.SecurityPrefsScreen
import com.evenau25.qingjian.ui.rootcenter.RootCenterScreen
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.stats.CategoryStatsDetailScreen
import com.evenau25.qingjian.ui.stats.StatsScreen
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Deep-link intents delivered from notifications, Quick Settings tile, or floating overlay. */
sealed interface AppDeepLink {
    val id: Long
    data class OpenAdd(override val id: Long, val prefill: CaptureAddPrefill? = null) : AppDeepLink
    data class EditTransaction(override val id: Long, val transactionId: Long) : AppDeepLink
    data class OpenRootCenter(override val id: Long) : AppDeepLink
}

private data class MainTabSpec(
    val route: AppRoute,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

private val MAIN_TABS = listOf(
    MainTabSpec(HomeRoute, "明细", Icons.AutoMirrored.Rounded.ReceiptLong, Icons.AutoMirrored.Outlined.ReceiptLong),
    MainTabSpec(AssetsRoute, "资产", Icons.Rounded.AccountBalanceWallet, Icons.Outlined.AccountBalanceWallet),
    MainTabSpec(CalendarRoute, "日历", Icons.Rounded.CalendarMonth, Icons.Outlined.CalendarMonth),
    MainTabSpec(StatsRoute, "统计", Icons.Rounded.BarChart, Icons.Outlined.BarChart),
)

private const val TAB_ANIM_MS = 220
private const val SUBPAGE_ANIM_MS = 260

/**
 * Top-level Compose navigation shell hosting the 4 main tabs + floating frosted capsule bar +
 * detached `+` FAB (long-press quick templates), modal [AddTransactionSheet], cold-start
 * [AppLockOverlay], and unified [resolveBackAction] navigation handling.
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
) {
    val navController = rememberNavController()
    val state by viewModel.uiState.collectAsState()
    val rootHealthy by viewModel.rootHealthy.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var requestSeq by remember { mutableLongStateOf(0L) }
    var addSheetRequest by remember { mutableStateOf<AddSheetRequest?>(null) }
    var showQuickTemplates by remember { mutableStateOf(false) }

    val lockUseCase = app.dataLayer?.appLockUseCase
    val lockRepo = app.dataLayer?.appLockRepository
    var lockState by remember { mutableStateOf<AppLockState?>(null) }
    var lockHasPin by remember { mutableStateOf(false) }
    var lockError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(lockUseCase) {
        if (lockUseCase != null && lockRepo != null) {
            val (st, pin) = withContext(Dispatchers.IO) { lockUseCase.currentState() to lockRepo.hasPin() }
            lockState = st
            lockHasPin = pin
        }
    }

    fun openAddSheet(
        editTxId: Long? = null,
        refundOfTxId: Long? = null,
        presetEpochDay: Long? = null,
        templateId: Long? = null,
        prefill: CaptureAddPrefill? = null,
    ) {
        requestSeq += 1L
        addSheetRequest = AddSheetRequest(requestSeq, editTxId, refundOfTxId, presetEpochDay, templateId, prefill)
    }

    LaunchedEffect(pendingDeepLink?.id) {
        val link = pendingDeepLink ?: return@LaunchedEffect
        when (link) {
            is AppDeepLink.OpenAdd -> openAddSheet(prefill = link.prefill)
            is AppDeepLink.EditTransaction -> openAddSheet(editTxId = link.transactionId)
            is AppDeepLink.OpenRootCenter -> navController.navigate(RootCenterRoute) { launchSingleTop = true }
        }
        onConsumeDeepLink(link.id)
    }

    val backEntry by navController.currentBackStackEntryAsState()
    val currentDest = backEntry?.destination
    val isOnHomeTab = currentDest?.hasRoute(HomeRoute::class) == true
    val isMainTab = currentDest != null && MAIN_TABS.any { currentDest.hasRoute(it.route::class) }
    val canPopSubpage = !isMainTab && navController.previousBackStackEntry != null

    BackHandler(enabled = showQuickTemplates || addSheetRequest != null || canPopSubpage || !isOnHomeTab) {
        when (resolveBackAction(showQuickTemplates, false, addSheetRequest != null, false, canPopSubpage, isOnHomeTab)) {
            BackAction.DISMISS_DIALOG -> showQuickTemplates = false
            BackAction.CLOSE_ADD_SHEET -> addSheetRequest = null
            BackAction.POP_BACK_STACK -> navController.popBackStack()
            BackAction.SWITCH_TO_HOME -> switchTab(navController, HomeRoute)
            BackAction.EXIT_APP -> onExitApp()
            else -> Unit
        }
    }

    val navBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val tabBottomPadding = 60.dp + 12.dp + navBottomInset + 16.dp
    val tabIn = fadeIn(tween(TAB_ANIM_MS, easing = FastOutSlowInEasing))
    val tabOut = fadeOut(tween(TAB_ANIM_MS, easing = FastOutSlowInEasing))
    val subIn = slideInHorizontally(tween(SUBPAGE_ANIM_MS, easing = FastOutSlowInEasing)) { it / 4 } + fadeIn(tween(SUBPAGE_ANIM_MS))
    val subOut = slideOutHorizontally(tween(SUBPAGE_ANIM_MS, easing = FastOutSlowInEasing)) { -it / 6 } + fadeOut(tween(SUBPAGE_ANIM_MS))
    val popIn = slideInHorizontally(tween(SUBPAGE_ANIM_MS, easing = FastOutSlowInEasing)) { -it / 6 } + fadeIn(tween(SUBPAGE_ANIM_MS))
    val popOut = slideOutHorizontally(tween(SUBPAGE_ANIM_MS, easing = FastOutSlowInEasing)) { it / 4 } + fadeOut(tween(SUBPAGE_ANIM_MS))

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        NavHost(navController = navController, startDestination = HomeRoute, modifier = Modifier.fillMaxSize()) {
            composable<HomeRoute>(enterTransition = { tabIn }, exitTransition = { tabOut }) {
                HomeScreen(
                    state, viewModel, rootHealthy, tabBottomPadding,
                    onOpenMine = { navController.navigate(MineHubRoute) },
                    onOpenRootCenter = { navController.navigate(RootCenterRoute) },
                    onOpenImport = { navController.navigate(DataBackupImportRoute) },
                    onOpenAdd = { openAddSheet() },
                    onEditTx = { openAddSheet(editTxId = it) },
                    onRefundTx = { openAddSheet(refundOfTxId = it) },
                )
            }
            composable<AssetsRoute>(enterTransition = { tabIn }, exitTransition = { tabOut }) {
                AssetsScreen(
                    state, viewModel, rootHealthy, tabBottomPadding,
                    onOpenMine = { navController.navigate(MineHubRoute) },
                    onAddAccount = { navController.navigate(AccountEditRoute(null)) },
                    onOpenAccount = { navController.navigate(AccountDetailRoute(it)) },
                )
            }
            composable<CalendarRoute>(enterTransition = { tabIn }, exitTransition = { tabOut }) {
                CalendarScreen(
                    state, viewModel, rootHealthy, tabBottomPadding,
                    onOpenMine = { navController.navigate(MineHubRoute) },
                    onAddForDate = { openAddSheet(presetEpochDay = it.toEpochDay()) },
                    onEditTx = { openAddSheet(editTxId = it) },
                )
            }
            composable<StatsRoute>(enterTransition = { tabIn }, exitTransition = { tabOut }) {
                StatsScreen(
                    state, viewModel, rootHealthy, tabBottomPadding,
                    onOpenMine = { navController.navigate(MineHubRoute) },
                    onOpenCategoryDetail = { item ->
                        navController.navigate(CategoryStatsDetailRoute(item.categoryId, item.categoryName, state.statsPeriodType.name, state.statsAnchorDate.toEpochDay(), state.statsIsIncome))
                    },
                    onOpenBudgets = { navController.navigate(BudgetManageRoute) },
                )
            }
            composable<AccountDetailRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) { entry ->
                val r = entry.toRoute<AccountDetailRoute>()
                AccountDetailScreen(r.accountId, state, viewModel, onBack = { navController.popBackStack() }, onEditAccount = { navController.navigate(AccountEditRoute(it)) }, onEditTx = { openAddSheet(editTxId = it) })
            }
            composable<AccountEditRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) { entry ->
                AccountEditScreen(entry.toRoute<AccountEditRoute>().accountId, state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<CategoryStatsDetailRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) { entry ->
                val r = entry.toRoute<CategoryStatsDetailRoute>()
                val period = runCatching { StatsPeriodType.valueOf(r.periodType) }.getOrDefault(StatsPeriodType.MONTH)
                CategoryStatsDetailScreen(r.categoryId, r.categoryName, period, r.anchorEpochDay, r.isIncome, state, viewModel, onBack = { navController.popBackStack() }, onEditTx = { openAddSheet(editTxId = it) })
            }
            composable<MineHubRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                MineHubScreen(
                    app, state, rootHealthy, viewModel.zoneId,
                    onBack = { navController.popBackStack() },
                    onOpenRootCenter = { navController.navigate(RootCenterRoute) },
                    onOpenCategories = { navController.navigate(CategoryManageRoute) },
                    onOpenLedgers = { navController.navigate(LedgerManageRoute) },
                    onOpenTemplates = { navController.navigate(TemplateManageRoute) },
                    onOpenBudgets = { navController.navigate(BudgetManageRoute) },
                    onOpenRecurring = { navController.navigate(RecurringManageRoute) },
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
            composable<TemplateManageRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                TemplateManageScreen(state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<BudgetManageRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                BudgetManageScreen(state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<RecurringManageRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                RecurringManageScreen(state, viewModel, onBack = { navController.popBackStack() })
            }
            composable<DataBackupImportRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                DataBackupImportScreen(app, state, viewModel, viewModel.zoneId, onBack = { navController.popBackStack() })
            }
            composable<SecurityPrefsRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                SecurityPrefsScreen(app, state, canUseBiometric, onBack = { navController.popBackStack() })
            }
            composable<AboutLicenseRoute>(enterTransition = { subIn }, exitTransition = { subOut }, popEnterTransition = { popIn }, popExitTransition = { popOut }) {
                AboutLicenseScreen(onBack = { navController.popBackStack() })
            }
        }

        AnimatedVisibility(visible = isMainTab, enter = fadeIn(tween(180)), exit = fadeOut(tween(150)), modifier = Modifier.align(Alignment.BottomCenter)) {
            FloatingTabChrome(currentDest, { switchTab(navController, it) }, { openAddSheet() }, { showQuickTemplates = true })
        }

        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (isMainTab) tabBottomPadding else navBottomInset + 12.dp),
        )

        addSheetRequest?.let { req ->
            AddTransactionSheet(
                request = req,
                state = state,
                zoneId = viewModel.zoneId,
                onSave = { draft, editId, onDone -> viewModel.saveTransaction(draft, editId, onDone) },
                onManageCategories = { navController.navigate(CategoryManageRoute) },
                onManageTemplates = { navController.navigate(TemplateManageRoute) },
                onDismiss = { savedDraft ->
                    addSheetRequest = null
                    if (savedDraft) scope.launch { snackbar.showSnackbar("已暂存草稿") }
                },
            )
        }

        if (showQuickTemplates) {
            TemplatePickerDialog(
                templates = state.templates,
                onSelect = { showQuickTemplates = false; openAddSheet(templateId = it.id) },
                onManageTemplates = { showQuickTemplates = false; navController.navigate(TemplateManageRoute) },
                onDismiss = { showQuickTemplates = false },
            )
        }

        val activeLock = lockState
        if (activeLock != null && activeLock.isEnabled && activeLock.isLocked && lockUseCase != null) {
            AppLockOverlay(
                lockState = activeLock,
                hasPin = lockHasPin,
                canUseBiometric = canUseBiometric(),
                errorText = lockError,
                onRequestBiometric = {
                    onLaunchBiometric("解锁青笺记", "验证身份以查看本地账本", {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { lockUseCase.unlockWithBiometric() }
                            lockState = when (res) {
                                is PinVerifyResult.Unlocked -> res.state
                                is PinVerifyResult.LockedOut -> res.state
                                is PinVerifyResult.WrongPin -> res.state
                            }
                            lockError = null
                        }
                    }, { lockError = it })
                },
                onSubmitPin = { entered ->
                    scope.launch {
                        when (val res = withContext(Dispatchers.IO) { lockUseCase.verifyPin(entered) }) {
                            is PinVerifyResult.Unlocked -> { lockState = res.state; lockError = null }
                            is PinVerifyResult.WrongPin -> { lockState = res.state; lockError = "PIN 码错误，还可重试 ${res.remainingAttempts} 次" }
                            is PinVerifyResult.LockedOut -> { lockState = res.state; lockError = "已临时锁定，请稍后再试" }
                        }
                    }
                },
                onRefreshLockState = { scope.launch { lockState = withContext(Dispatchers.IO) { lockUseCase.currentState() }; lockError = null } },
                onExitApp = onExitApp,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FloatingTabChrome(
    currentDest: NavDestination?,
    onSelectTab: (AppRoute) -> Unit,
    onTapAdd: () -> Unit,
    onLongPressAdd: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(start = JadeSpacing.lg, end = JadeSpacing.lg, bottom = JadeSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(JadeSpacing.md),
    ) {
        Surface(
            modifier = Modifier.weight(1f).height(60.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
            border = BorderStroke(0.5.dp, jade.hairline),
            shadowElevation = 6.dp,
        ) {
            ClampedFontScale(maxScale = 1.15f) {
                Row(modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    MAIN_TABS.forEach { tab ->
                        val selected = currentDest?.hasRoute(tab.route::class) == true
                        Box(
                            modifier = Modifier.weight(1f).fillMaxSize().clip(CircleShape)
                                .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                .clickable { onSelectTab(tab.route) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                Icon(
                                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                    contentDescription = tab.label,
                                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(21.dp),
                                )
                                Text(
                                    text = tab.label,
                                    fontSize = 11.sp,
                                    lineHeight = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            shadowElevation = 6.dp,
            modifier = Modifier.size(56.dp).clip(CircleShape).combinedClickable(
                onClick = onTapAdd,
                onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onLongPressAdd() },
            ),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Add, contentDescription = "记一笔", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(28.dp))
            }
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
