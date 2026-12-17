/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.CalcKey
import com.evenau25.qingjian.core.bookkeeping.CalculatorEngine
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.TransactionTemplate
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

private enum class ActiveSheetDialog { NONE, ACCOUNT, TO_ACCOUNT, LEDGER, REFUND, TEMPLATE, DATE, TIME }

/**
 * Full bookkeeping entry/edit bottom sheet with 4-way type switch (`支出`/`收入`/`转账`/`退款`),
 * exact-arithmetic [CalculatorEngine] keypad, linked-refund validation, template apply, and draft restore.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddTransactionSheet(
    request: AddSheetRequest,
    state: MainUiState,
    zoneId: ZoneId,
    onSave: (draft: TransactionDraft, editTxId: Long?, onDone: (Result<Transaction>) -> Unit) -> Unit,
    onManageCategories: () -> Unit,
    onManageTemplates: () -> Unit,
    onDismiss: (savedDraft: Boolean) -> Unit,
) {
    val jade = LocalJadeColors.current
    val focusManager = LocalFocusManager.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    val editingTx = remember(request.editTxId, state.allLedgerTransactions) {
        request.editTxId?.let { id -> state.allLedgerTransactions.firstOrNull { it.id == id } }
    }
    val initialTemplate = remember(request.templateId, state.templates) {
        request.templateId?.let { id -> state.templates.firstOrNull { it.id == id } }
    }
    val initialRefundOrig = remember(request.refundOfTxId, editingTx, state.allLedgerTransactions) {
        val targetId = editingTx?.refundOfId ?: request.refundOfTxId ?: request.prefill?.refundOfId
        targetId?.let { id -> state.allLedgerTransactions.firstOrNull { it.id == id } }
    }
    val restoredDraft = remember(request.key) {
        val isFresh = editingTx == null && initialTemplate == null && request.refundOfTxId == null && request.prefill == null
        if (isFresh) AddDraftStore.peek() else null
    }

    val initialKind = editingTx?.type ?: request.prefill?.type
        ?: if (request.refundOfTxId != null) TransactionKind.REFUND else initialTemplate?.type
        ?: restoredDraft?.kind ?: TransactionKind.EXPENSE
    val initialCents = editingTx?.amountCents ?: request.prefill?.amountCents
        ?: if (initialRefundOrig != null && request.refundOfTxId != null) {
            remainingRefundableCents(initialRefundOrig, state.allLedgerTransactions, null)
        } else {
            initialTemplate?.amountCents ?: restoredDraft?.amountCents ?: 0L
        }
    val initialOccurredMs = remember(request.key) {
        editingTx?.occurredAtMs ?: request.prefill?.occurredAtMs ?: restoredDraft?.occurredAtMs
            ?: request.presetEpochDay?.let { day ->
                val nowTime = LocalTime.now(zoneId)
                combineDateAndTime(LocalDate.ofEpochDay(day), nowTime.hour, nowTime.minute, zoneId)
            } ?: System.currentTimeMillis()
    }

    var kind by remember(request.key) { mutableStateOf(initialKind) }
    val engine = remember(request.key) { CalculatorEngine(initialCents) }
    var calcState by remember(request.key) { mutableStateOf(engine.state) }
    var categoryId by remember(request.key) {
        mutableStateOf(
            editingTx?.categoryId ?: request.prefill?.categoryId ?: initialRefundOrig?.categoryId
                ?: initialTemplate?.categoryId ?: restoredDraft?.categoryId
                ?: defaultCategoryFor(initialKind, state.categories)?.id,
        )
    }
    var accountId by remember(request.key) {
        mutableStateOf(
            editingTx?.accountId ?: request.prefill?.accountId ?: initialRefundOrig?.accountId
                ?: initialTemplate?.accountId ?: restoredDraft?.accountId ?: state.accounts.firstOrNull()?.id,
        )
    }
    var toAccountId by remember(request.key) {
        mutableStateOf(
            editingTx?.toAccountId ?: initialTemplate?.toAccountId ?: restoredDraft?.toAccountId
                ?: state.accounts.getOrNull(1)?.id,
        )
    }
    var ledgerId by remember(request.key) {
        mutableLongStateOf(
            editingTx?.ledgerId ?: request.prefill?.ledgerId?.takeIf { it > 0L }
                ?: initialTemplate?.ledgerId ?: restoredDraft?.ledgerId
                ?: state.activeLedger?.id ?: state.ledgers.firstOrNull()?.id ?: 0L,
        )
    }
    var refundOfId by remember(request.key) {
        mutableStateOf(editingTx?.refundOfId ?: request.prefill?.refundOfId ?: request.refundOfTxId ?: restoredDraft?.refundOfId)
    }
    var merchant by remember(request.key) {
        mutableStateOf(editingTx?.merchant ?: request.prefill?.merchant ?: initialRefundOrig?.merchant ?: initialTemplate?.merchant ?: restoredDraft?.merchant ?: "")
    }
    var note by remember(request.key) {
        mutableStateOf(editingTx?.note ?: request.prefill?.note ?: initialTemplate?.note ?: restoredDraft?.note ?: "")
    }
    var occurredAtMs by remember(request.key) { mutableLongStateOf(initialOccurredMs) }
    var pendingPickedDate by remember(request.key) { mutableStateOf<LocalDate?>(null) }
    var draftBannerVisible by remember(request.key) { mutableStateOf(restoredDraft != null) }
    var activeDialog by remember(request.key) { mutableStateOf(ActiveSheetDialog.NONE) }
    var validationError by remember(request.key) { mutableStateOf<String?>(null) }
    var saving by remember(request.key) { mutableStateOf(false) }

    val selectedRefundOrig = refundOfId?.let { id -> state.allLedgerTransactions.firstOrNull { it.id == id } }
    val refundableExpenses = remember(state.allLedgerTransactions, editingTx) {
        state.allLedgerTransactions
            .filter { it.type == TransactionKind.EXPENSE && it.refundOfId == null }
            .sortedByDescending { it.occurredAtMs }
            .filter { remainingRefundableCents(it, state.allLedgerTransactions, editingTx?.id) > 0L }
            .take(50)
    }

    fun closeWithDraftCheck() {
        if (editingTx == null && !saving) {
            val draft = SavedAddDraft(
                kind, calcState.valueCents ?: 0L, categoryId, accountId, toAccountId,
                ledgerId.takeIf { it > 0L }, refundOfId, merchant.trim(), note.trim(), occurredAtMs,
            )
            AddDraftStore.save(draft)
            onDismiss(draft.hasContent)
        } else {
            onDismiss(false)
        }
    }

    fun applyTemplate(tpl: TransactionTemplate) {
        kind = tpl.type
        categoryId = tpl.categoryId ?: defaultCategoryFor(tpl.type, state.categories)?.id
        tpl.accountId?.let { accountId = it }
        tpl.toAccountId?.let { toAccountId = it }
        if (tpl.ledgerId > 0L) ledgerId = tpl.ledgerId
        merchant = tpl.merchant
        note = tpl.note
        tpl.amountCents?.let { calcState = engine.reset(it) }
        validationError = null
        draftBannerVisible = false
    }

    fun submit(keepOpen: Boolean) {
        if (saving) return
        if (calcState.hasPendingOperator) {
            calcState = engine.press(CalcKey.EQUALS)
            return
        }
        val cents = calcState.valueCents ?: 0L
        val err = validateDraft(cents, ledgerId, kind, accountId, toAccountId, selectedRefundOrig, state.allLedgerTransactions, editingTx?.id, calcState.error)
        if (err != null) {
            validationError = err
            return
        }
        val draft = TransactionDraft(
            uid = editingTx?.uid ?: UUID.randomUUID().toString(),
            ledgerId = ledgerId,
            type = kind,
            amountCents = cents,
            categoryId = if (kind == TransactionKind.TRANSFER) null else categoryId,
            accountId = accountId,
            toAccountId = if (kind == TransactionKind.TRANSFER) toAccountId else null,
            refundOfId = if (kind == TransactionKind.REFUND) refundOfId else null,
            merchant = merchant.trim().ifBlank { note.trim() },
            note = note.trim(),
            occurredAtMs = occurredAtMs,
            timeExplicit = true,
            source = editingTx?.source ?: if (request.prefill != null) TransactionSource.OCR else TransactionSource.MANUAL,
        )
        saving = true
        validationError = null
        onSave(draft, editingTx?.id) { result ->
            saving = false
            result.onSuccess {
                AddDraftStore.clear()
                if (keepOpen) {
                    calcState = engine.reset(0L)
                    merchant = ""
                    note = ""
                    if (kind == TransactionKind.REFUND) refundOfId = null
                    draftBannerVisible = false
                } else {
                    onDismiss(false)
                }
            }.onFailure { validationError = it.message ?: "保存失败，请检查输入" }
        }
    }

    val amountColor = when (kind) {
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
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.sm, vertical = JadeSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = ::closeWithDraftCheck) { Icon(Icons.Rounded.Close, contentDescription = "关闭") }
                KindSegmentedPill(
                    selected = kind,
                    onSelect = { next ->
                        kind = next
                        validationError = null
                        if (next == TransactionKind.EXPENSE || next == TransactionKind.INCOME) {
                            val dir = if (next == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                            if (state.categories.none { it.id == categoryId && it.direction == dir }) {
                                categoryId = defaultCategoryFor(next, state.categories)?.id
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    onClick = { activeDialog = ActiveSheetDialog.TEMPLATE },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.padding(start = 6.dp, end = 4.dp),
                ) {
                    Text("模板", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                }
            }

            if (draftBannerVisible) {
                DraftRestoredBanner {
                    AddDraftStore.clear()
                    calcState = engine.reset(0L)
                    merchant = ""
                    note = ""
                    refundOfId = null
                    draftBannerVisible = false
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth().clickable { focusManager.clearFocus() }.padding(horizontal = JadeSpacing.xl, vertical = JadeSpacing.sm),
                horizontalAlignment = Alignment.End,
            ) {
                if (calcState.hasPendingOperator) {
                    Text(calcState.expression, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val headline = if (calcState.hasPendingOperator && calcState.valueCents != null) {
                    "= ¥${BookkeepingMath.formatCents(calcState.valueCents ?: 0L)}"
                } else {
                    "¥${calcState.displayText}"
                }
                Text(headline, style = MoneyHero.copy(fontSize = 34.sp), color = amountColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            validationError?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = jade.statusError, modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.xl, vertical = 2.dp))
            }

            Box(modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = JadeSpacing.md)) {
                when (kind) {
                    TransactionKind.EXPENSE, TransactionKind.INCOME -> {
                        val dir = if (kind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                        val visibleCats = remember(state.categories, dir) { state.categories.filter { !it.isArchived && it.direction == dir } }
                        CategoryGrid(visibleCats, categoryId, onSelect = { categoryId = it.id }, onManage = { closeWithDraftCheck(); onManageCategories() })
                    }
                    TransactionKind.TRANSFER -> TransferAccountCard(
                        from = state.accounts.firstOrNull { it.id == accountId },
                        to = state.accounts.firstOrNull { it.id == toAccountId },
                        onPickFrom = { activeDialog = ActiveSheetDialog.ACCOUNT },
                        onPickTo = { activeDialog = ActiveSheetDialog.TO_ACCOUNT },
                        onSwap = { val prev = accountId; accountId = toAccountId; toAccountId = prev },
                    )
                    TransactionKind.REFUND -> RefundLinkSection(
                        original = selectedRefundOrig,
                        allTransactions = state.allLedgerTransactions,
                        excludeRefundTxId = editingTx?.id,
                        categoriesById = state.categoriesById,
                        zoneId = zoneId,
                        onPickOriginal = { activeDialog = ActiveSheetDialog.REFUND },
                    )
                }
            }

            AddMetadataStrip(
                showAccount = kind != TransactionKind.TRANSFER,
                accountName = state.accounts.firstOrNull { it.id == accountId }?.name ?: "选择账户",
                dateLabel = formatAddSheetTimestamp(occurredAtMs, state.today, zoneId),
                showLedger = state.ledgers.size > 1,
                ledgerName = state.ledgers.firstOrNull { it.id == ledgerId }?.name ?: "账本",
                note = note,
                onNoteChange = { note = it },
                onPickAccount = { activeDialog = ActiveSheetDialog.ACCOUNT },
                onPickDate = { activeDialog = ActiveSheetDialog.DATE },
                onPickLedger = { activeDialog = ActiveSheetDialog.LEDGER },
            )

            if (!imeVisible) {
                CalculatorKeypad(
                    hasPendingOperator = calcState.hasPendingOperator,
                    isEditMode = editingTx != null,
                    onKey = { key -> calcState = engine.press(key); validationError = calcState.error },
                    onSaveAndContinue = { submit(keepOpen = true) },
                    onPrimaryDone = { submit(keepOpen = false) },
                )
            }
        }
    }

    when (activeDialog) {
        ActiveSheetDialog.ACCOUNT -> AccountPickerDialog(
            title = if (kind == TransactionKind.TRANSFER) "选择转出账户" else "选择账户",
            accounts = state.accounts,
            selectedId = accountId,
            onSelect = { accountId = it.id; activeDialog = ActiveSheetDialog.NONE },
            onDismiss = { activeDialog = ActiveSheetDialog.NONE },
        )
        ActiveSheetDialog.TO_ACCOUNT -> AccountPickerDialog(
            title = "选择转入账户",
            accounts = state.accounts,
            selectedId = toAccountId,
            onSelect = { toAccountId = it.id; activeDialog = ActiveSheetDialog.NONE },
            onDismiss = { activeDialog = ActiveSheetDialog.NONE },
        )
        ActiveSheetDialog.LEDGER -> LedgerPickerDialog(
            ledgers = state.ledgers,
            selectedId = ledgerId,
            onSelect = { ledgerId = it.id; activeDialog = ActiveSheetDialog.NONE },
            onDismiss = { activeDialog = ActiveSheetDialog.NONE },
        )
        ActiveSheetDialog.REFUND -> RefundExpensePickerDialog(
            expenses = refundableExpenses,
            allTransactions = state.allLedgerTransactions,
            excludeRefundTxId = editingTx?.id,
            categoriesById = state.categoriesById,
            zoneId = zoneId,
            onSelect = { orig, remain ->
                refundOfId = orig.id; categoryId = orig.categoryId; accountId = orig.accountId
                if (merchant.isBlank()) merchant = orig.merchant
                if (note.isBlank() && orig.merchant.isNotBlank()) note = "${orig.merchant} 退款"
                if ((calcState.valueCents ?: 0L) <= 0L) calcState = engine.reset(remain)
                activeDialog = ActiveSheetDialog.NONE
            },
            onDismiss = { activeDialog = ActiveSheetDialog.NONE },
        )
        ActiveSheetDialog.TEMPLATE -> TemplatePickerDialog(
            templates = state.templates,
            onSelect = { applyTemplate(it); activeDialog = ActiveSheetDialog.NONE },
            onManageTemplates = { closeWithDraftCheck(); onManageTemplates() },
            onDismiss = { activeDialog = ActiveSheetDialog.NONE },
        )
        ActiveSheetDialog.DATE -> SheetDatePickerDialog(
            initialDate = Instant.ofEpochMilli(occurredAtMs).atZone(zoneId).toLocalDate(),
            onConfirm = { picked -> pendingPickedDate = picked; activeDialog = ActiveSheetDialog.TIME },
            onDismiss = { activeDialog = ActiveSheetDialog.NONE },
        )
        ActiveSheetDialog.TIME -> {
            val ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(occurredAtMs), zoneId)
            val date = pendingPickedDate ?: ldt.toLocalDate()
            SheetTimePickerDialog(
                initialHour = ldt.hour,
                initialMinute = ldt.minute,
                onConfirm = { h, m -> occurredAtMs = combineDateAndTime(date, h, m, zoneId); activeDialog = ActiveSheetDialog.NONE },
                onDismiss = { occurredAtMs = combineDateAndTime(date, ldt.hour, ldt.minute, zoneId); activeDialog = ActiveSheetDialog.NONE },
            )
        }
        ActiveSheetDialog.NONE -> Unit
    }
}

private fun validateDraft(
    cents: Long,
    ledgerId: Long,
    kind: TransactionKind,
    accountId: Long?,
    toAccountId: Long?,
    refundOrig: Transaction?,
    allTxs: List<Transaction>,
    editTxId: Long?,
    calcError: String?,
): String? = when {
    cents !in 1L..Money.MAX_CENTS -> calcError ?: "请输入大于 0 的金额"
    ledgerId <= 0L -> "账本尚未就绪，请稍候重试"
    kind == TransactionKind.TRANSFER && (accountId == null || toAccountId == null) -> "转账请选择转出与转入账户"
    kind == TransactionKind.TRANSFER && accountId == toAccountId -> "转出账户与转入账户不能相同"
    kind == TransactionKind.REFUND && refundOrig == null -> "退款必须关联一笔原支出账单"
    kind == TransactionKind.REFUND && refundOrig != null -> {
        val remain = remainingRefundableCents(refundOrig, allTxs, editTxId)
        if (cents > remain) "退款金额超过还可退余额（${BookkeepingMath.formatCents(remain, true)}）" else null
    }
    else -> null
}

private fun defaultCategoryFor(kind: TransactionKind, categories: List<Category>): Category? {
    val dir = if (kind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
    return categories.firstOrNull { !it.isArchived && it.direction == dir }
}
