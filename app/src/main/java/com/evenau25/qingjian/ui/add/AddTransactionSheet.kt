/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.capture.CaptureFullEditSaveRequest
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import java.time.ZoneId

/**
 * Full bookkeeping entry/edit bottom sheet with 4-way type switch (`支出`/`收入`/`转账`/`退款`),
 * exact-arithmetic [com.evenau25.qingjian.core.bookkeeping.CalculatorEngine] keypad, linked-refund
 * validation, and draft restore. Form transitions are owned by [AddSheetStateController].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AddTransactionSheet(
    request: AddSheetRequest,
    state: MainUiState,
    zoneId: ZoneId,
    onSave: (draft: TransactionDraft, editTxId: Long?, fullEditSave: CaptureFullEditSaveRequest?, onDone: (Result<Transaction>) -> Unit) -> Unit,
    onManageCategories: () -> Unit,
    onDismiss: (savedDraft: Boolean, reason: AddSheetDismissReason) -> Unit,
    onLoadEditTransaction: suspend (Long) -> LoadedEditTransaction? = { null },
    onLoadRefundOriginal: suspend (Long, Long?) -> LoadedRefundOriginal? = { _, _ -> null },
    onLoadLedgerTransactions: suspend (Long) -> List<Transaction> = { emptyList() },
    acquireController: (AddSheetRequest, MainUiState, ZoneId) -> AddSheetStateController = { r, s, z ->
        AddSheetStateController.create(request = r, mainState = s, zoneId = z)
    },
    isRequestActive: () -> Boolean = { false },
) {
    if (LocalAppLocked.current) return
    val jade = LocalJadeColors.current
    val focusManager = LocalFocusManager.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val latestRequestKey by rememberUpdatedState(request.key)
    val latestEditTxId by rememberUpdatedState(request.editTxId)
    val latestPrivacyMask by rememberUpdatedState(state.prefs.privacyMaskEnabled)
    val latestIsRequestActive by rememberUpdatedState(isRequestActive)

    val (controller, formState) = remember(request.key, request.editTxId) {
        val ctrl = acquireController(request, state, zoneId)
        val uiState = mutableStateOf(ctrl.state)
        ctrl.setStateObserver { uiState.value = it }
        ctrl to uiState
    }
    val form = formState.value
    val isEditRequest = controller.isEditRequest

    LaunchedEffect(request.key, request.editTxId) {
        val targetId = request.editTxId ?: return@LaunchedEffect
        if (!controller.needsEditLoad(targetId)) return@LaunchedEffect
        controller.markEditLoading(targetId)
        val loaded = onLoadEditTransaction(targetId)
        if (latestRequestKey != request.key || latestEditTxId != targetId) return@LaunchedEffect
        controller.onEditLoaded(targetId, loaded)
    }

    LaunchedEffect(isEditRequest, state.activeLedger?.id, state.ledgers) {
        controller.syncInitialLedgerIfUnset(
            activeLedgerId = state.activeLedger?.id,
            firstLedgerId = state.ledgers.firstOrNull()?.id,
        )
    }

    DisposableEffect(controller) {
        onDispose {
            controller.clearStateObserver()
            controller.onDispose(retainInSession = latestIsRequestActive())
        }
    }

    val refundBindings = rememberRefundCrossLedgerBindings(
        requestKey = request.key,
        kind = form.kind,
        ledgerId = form.ledgerId,
        activeLedgerId = state.activeLedger?.id,
        activeLedgerTxs = state.allLedgerTransactions,
        refundOfId = form.refundOfId,
        editLoadState = form.editLoadState,
        selectionEpoch = form.refundSelectionEpoch,
        ledgerTxsReloadSeq = form.ledgerTxsReloadSeq,
        onLoadRefundOriginal = onLoadRefundOriginal,
        onLoadLedgerTransactions = onLoadLedgerTransactions,
        onRefundOriginalResolved = { controller.onRefundOriginalResolved(it, state.categoriesById) },
    )
    val selectedAccount = resolveAccountById(form.accountId, state.accountsById, state.allAccounts)
    val selectedToAccount = resolveAccountById(form.toAccountId, state.accountsById, state.allAccounts)

    fun closeWithDraftCheck() {
        onDismiss(controller.closeWithDraftCheck(), AddSheetDismissReason.USER_CANCEL)
    }

    fun submit(keepOpen: Boolean) {
        val decision = controller.prepareSubmit(
            selectedRefundOrig = refundBindings.selectedRefundOrig,
            effectiveLedgerTxs = refundBindings.effectiveLedgerTxs,
            loadedRefundOriginal = refundBindings.loadedRefundOriginal,
            isLoadingRefundOrig = refundBindings.isLoadingOriginal,
            privacyMask = state.prefs.privacyMaskEnabled,
            categoriesById = state.categoriesById,
        )
        if (decision is AddSheetSubmitDecision.ReadyToSave) {
            val submittedController = controller
            val checkStillActive = isRequestActive
            val dismissThisRequest = onDismiss
            onSave(decision.draft, decision.editTxId, decision.fullEditSave) { result ->
                if (submittedController.onSaveResult(
                        result = result,
                        keepOpen = keepOpen,
                        privacyMask = latestPrivacyMask,
                        isRequestActive = checkStillActive(),
                    )
                ) {
                    dismissThisRequest(false, AddSheetDismissReason.SAVE_COMPLETED)
                }
            }
        }
    }

    val amountColor = when (form.kind) {
        TransactionKind.EXPENSE -> jade.expense
        TransactionKind.INCOME -> jade.income
        TransactionKind.TRANSFER -> jade.transfer
        TransactionKind.REFUND -> jade.refund
    }

    ModalBottomSheet(
        onDismissRequest = ::closeWithDraftCheck,
        sheetState = sheetState,
        dragHandle = null,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
    ) {
        Column(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.92f).navigationBarsPadding().imePadding()) {
            if (form.editLoadState is EditLoadState.Loading || form.editLoadState is EditLoadState.NotFound) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = JadeSpacing.sm, end = JadeSpacing.md, top = JadeSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = ::closeWithDraftCheck) { Icon(Icons.Rounded.Close, contentDescription = "关闭") }
                    Text("编辑账单", style = MaterialTheme.typography.titleMedium)
                }
                Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (form.editLoadState is EditLoadState.Loading) {
                            CircularProgressIndicator()
                            Text("正在加载账单…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Text("该账单不存在或已被删除", style = MaterialTheme.typography.bodyMedium, color = jade.statusError)
                            TextButton(onClick = ::closeWithDraftCheck) { Text("关闭") }
                        }
                    }
                }
                return@ModalBottomSheet
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = JadeSpacing.sm, end = JadeSpacing.md, top = JadeSpacing.sm, bottom = JadeSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = ::closeWithDraftCheck) { Icon(Icons.Rounded.Close, contentDescription = "关闭") }
                KindSegmentedPill(
                    selected = form.kind,
                    onSelect = { next ->
                        controller.onSelectKind(
                            next,
                            refundBindings.selectedRefundOrig,
                            state.categoriesById,
                            state.categories,
                            state.accounts,
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            if (form.draftBannerVisible) {
                DraftRestoredBanner(onClear = controller::onClearDraftBanner)
            }
            val editEffectiveReview = form.effectiveEditReviewState
            if (form.editingTx?.reviewState == TransactionReviewState.REVIEW && editEffectiveReview != null) {
                EditReviewStateBanner(
                    effectiveState = editEffectiveReview,
                    onToggleTarget = controller::onToggleEditReviewState,
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth().clickable { focusManager.clearFocus() }.padding(horizontal = JadeSpacing.xl, vertical = JadeSpacing.sm),
                horizontalAlignment = Alignment.End,
            ) {
                if (form.kind == TransactionKind.EXPENSE && form.discountCents > 0L) {
                    val actualForOrig = (form.calcState.valueCents ?: 0L).coerceAtLeast(0L)
                    val origCents = runCatching {
                        BookkeepingMath.originalAmountCents(actualForOrig, form.discountCents)
                    }.getOrDefault(actualForOrig)
                    val bannerText = if (actualForOrig > 0L) {
                        "原价 ${BookkeepingMath.formatCents(origCents, includeSymbol = true)} · 惠 ${BookkeepingMath.formatCents(form.discountCents, includeSymbol = true)}"
                    } else {
                        "惠 ${BookkeepingMath.formatCents(form.discountCents, includeSymbol = true)}"
                    }
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(jade.discountContainer)
                            .padding(start = 9.dp, end = 6.dp, top = 2.5.dp, bottom = 2.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = bannerText,
                            style = MaterialTheme.typography.labelSmall,
                            color = jade.discount,
                            maxLines = 1,
                        )
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "清除优惠",
                            tint = jade.discount,
                            modifier = Modifier
                                .size(14.dp)
                                .clip(CircleShape)
                                .clickable(onClick = controller::onClearDiscount),
                        )
                    }
                }
                if (form.calcState.hasPendingOperator) {
                    Text(form.calcState.expression, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val previewCents = form.calcState.valueCents
                val headline = if (form.calcState.hasPendingOperator && previewCents != null) {
                    "= ¥${BookkeepingMath.formatCents(previewCents)}"
                } else {
                    "¥${form.calcState.displayText}"
                }
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (form.kind == TransactionKind.EXPENSE && form.discountCents > 0L) {
                        Text(
                            text = "实付",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                    Text(headline, style = MoneyHero.copy(fontSize = 34.sp), color = amountColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            form.validationError?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = jade.statusError, modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.xl, vertical = 2.dp))
            }

            Box(modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = JadeSpacing.md)) {
                when (form.kind) {
                    TransactionKind.EXPENSE, TransactionKind.INCOME -> {
                        val dir = if (form.kind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                        val visibleCats = remember(state.categories, dir) { state.categories.filter { !it.isArchived && it.direction == dir } }
                        CategoryGrid(visibleCats, form.categoryId, onSelect = { controller.onSelectCategory(it.id) }, onManage = { closeWithDraftCheck(); onManageCategories() })
                    }
                    TransactionKind.TRANSFER -> TransferAccountCard(
                        from = selectedAccount,
                        to = selectedToAccount,
                        privacyMask = state.prefs.privacyMaskEnabled,
                        onPickFrom = { controller.openDialog(ActiveSheetDialog.ACCOUNT) },
                        onPickTo = { controller.openDialog(ActiveSheetDialog.TO_ACCOUNT) },
                        onSwap = controller::onSwapTransferAccounts,
                    )
                    TransactionKind.REFUND -> RefundLinkSection(
                        original = refundBindings.selectedRefundOrig,
                        allTransactions = refundBindings.effectiveLedgerTxs,
                        loadedEdit = form.loadedEdit,
                        loadedRefundOriginal = refundBindings.loadedRefundOriginal,
                        isLoadingOriginal = refundBindings.isLoadingOriginal,
                        categoriesById = state.categoriesById,
                        zoneId = zoneId,
                        privacyMask = state.prefs.privacyMaskEnabled,
                        onPickOriginal = { controller.openDialog(ActiveSheetDialog.REFUND) },
                    )
                }
            }

            AddMetadataStrip(
                showAccount = form.kind != TransactionKind.TRANSFER,
                selectedAccount = selectedAccount,
                accountName = formatAddSheetAccountLabel(selectedAccount, fallback = "选择账户"),
                dateLabel = formatAddSheetTimestamp(form.occurredAtMs, state.today, zoneId),
                showLedger = state.ledgers.size > 1,
                ledgerName = state.ledgers.firstOrNull { it.id == form.ledgerId }?.name ?: "账本",
                showDiscount = form.kind == TransactionKind.EXPENSE,
                discountCents = form.discountCents,
                showMerchant = form.kind != TransactionKind.TRANSFER,
                merchant = form.merchant,
                onMerchantChange = controller::onMerchantChange,
                note = form.note,
                onNoteChange = controller::onNoteChange,
                onPickAccount = { controller.openDialog(ActiveSheetDialog.ACCOUNT) },
                onPickDate = { controller.openDialog(ActiveSheetDialog.DATE) },
                onPickLedger = { controller.openDialog(ActiveSheetDialog.LEDGER) },
                onPickDiscount = { controller.openDialog(ActiveSheetDialog.DISCOUNT) },
                trailingChips = editEffectiveReview?.let { currentReview ->
                    {
                        EditReviewStateChip(
                            effectiveState = currentReview,
                            onToggleTarget = controller::onToggleEditReviewState,
                        )
                    }
                },
            )

            if (!imeVisible) {
                CalculatorKeypad(
                    hasPendingOperator = form.calcState.hasPendingOperator,
                    isEditMode = isEditRequest,
                    onKey = controller::onCalcKey,
                    onSaveAndContinue = { submit(keepOpen = true) },
                    onPrimaryDone = { submit(keepOpen = false) },
                )
            }
        }
    }

    AddSheetDialogHost(
        activeDialog = form.activeDialog,
        kind = form.kind,
        state = state,
        accountId = form.accountId,
        toAccountId = form.toAccountId,
        ledgerId = form.ledgerId,
        occurredAtMs = form.occurredAtMs,
        pendingPickedDate = form.pendingPickedDate,
        editingTxId = form.editingTx?.id,
        refundBindings = refundBindings,
        zoneId = zoneId,
        onSelectAccount = controller::onSelectAccount,
        onSelectToAccount = controller::onSelectToAccount,
        onSelectLedger = { controller.onSelectLedger(it, refundBindings.selectedRefundOrig) },
        onSelectRefundOriginal = controller::onSelectRefundOriginal,
        onDatePicked = controller::onDatePicked,
        onTimeSettled = controller::onTimeSettled,
        onDismiss = controller::dismissDialog,
    )
    if (form.activeDialog == ActiveSheetDialog.DISCOUNT) {
        AddSheetDiscountDialog(
            initialDiscountCents = form.discountCents,
            actualAmountCents = form.calcState.valueCents ?: 0L,
            onConfirm = controller::onDiscountConfirmed,
            onDismiss = controller::dismissDialog,
        )
    }
}
