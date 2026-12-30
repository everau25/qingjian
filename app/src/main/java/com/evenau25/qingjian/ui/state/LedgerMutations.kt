/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import android.database.sqlite.SQLiteConstraintException
import com.evenau25.qingjian.capture.CaptureFullEditSaveRequest
import com.evenau25.qingjian.capture.FullEditHandoffBridge
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainConstraintException
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.MerchantRuleRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.usecase.AccountDeleteResult
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.domain.usecase.TrashRestoreResult
import com.evenau25.qingjian.domain.usecase.restoreAccountById as domainRestoreAccountById
import com.evenau25.qingjian.domain.usecase.restoreCategoryById as domainRestoreCategoryById
import com.evenau25.qingjian.domain.usecase.saveAccountValidated as domainSaveAccountValidated
import com.evenau25.qingjian.domain.usecase.saveMerchantRuleValidated as domainSaveMerchantRuleValidated
import com.evenau25.qingjian.domain.usecase.saveTransactionWithLearning as domainSaveTransactionWithLearning
import com.evenau25.qingjian.domain.usecase.shouldLearnMerchantCategoryOnSave as domainShouldLearnMerchantCategoryOnSave
import com.evenau25.qingjian.ui.add.ClaimedDraftHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin Android-layer IO mutation bridge invoked by [LedgerViewModel]:
 * delegates all validation & business rules to `:domain` `LedgerManagementUseCase`
 * while coordinating app-only side effects (`prefsRepo`, `rescheduleAllAlarms`, SQLite error copy).
 */
internal class LedgerMutations(
    private val data: QingJianDataLayer,
    private val prefsRepo: AppPreferencesRepository,
    private val fullEditHandoff: FullEditHandoffBridge = FullEditHandoffBridge.NoOp,
) {
    suspend fun saveTransaction(
        draft: TransactionDraft,
        editTransactionId: Long?,
        fullEditSave: CaptureFullEditSaveRequest? = null,
        isSheetStillActive: () -> Boolean = { true },
    ): Transaction {
        if (editTransactionId == null && fullEditSave != null) {
            fullEditHandoff.commitFullEditSave(draft, fullEditSave, isSheetStillActive)?.let { return it }
        }
        return data.ledgerManagementUseCase.saveTransaction(draft, editTransactionId)
    }

    suspend fun deleteTransactionWithSnapshot(txId: Long): Transaction =
        data.ledgerManagementUseCase.deleteTransactionWithSnapshot(txId)

    suspend fun restoreTransaction(tx: Transaction): Transaction =
        data.ledgerManagementUseCase.restoreTransaction(tx)

    suspend fun deleteTransactionsBatch(ids: Set<Long>): Int =
        data.ledgerManagementUseCase.deleteTransactionsBatch(ids)

    suspend fun updateTransactionReviewState(
        txId: Long,
        targetState: TransactionReviewState,
    ): Transaction = data.ledgerManagementUseCase.updateTransactionReviewState(txId, targetState)

    suspend fun confirmTransactionsPostedBatch(ids: Set<Long>): Int =
        data.ledgerManagementUseCase.confirmTransactionsPostedBatch(ids)

    suspend fun restoreFromTrash(trashId: Long): TrashRestoreResult =
        data.ledgerManagementUseCase.restoreFromTrash(trashId)

    suspend fun deleteTrashedPermanently(trashId: Long) =
        data.ledgerManagementUseCase.deleteTrashedPermanently(trashId)

    suspend fun emptyTrash(): Int =
        data.ledgerManagementUseCase.emptyTrash()

    suspend fun purgeExpiredTrash(): Int =
        data.ledgerManagementUseCase.purgeExpiredTrash()

    suspend fun saveAccount(account: Account): Long =
        data.ledgerManagementUseCase.saveAccount(account)

    suspend fun restoreAccount(accountId: Long): Account =
        data.ledgerManagementUseCase.restoreAccount(accountId)

    suspend fun deleteOrArchiveAccount(accountId: Long): AccountDeleteResult {
        val result = data.ledgerManagementUseCase.deleteOrArchiveAccountDetailed(accountId)
        if (!result.deleted && result.pausedRecurringCount > 0) {
            data.rescheduleAllAlarms()
        }
        return result
    }

    suspend fun saveCategory(category: Category): Long =
        data.ledgerManagementUseCase.saveCategory(category)

    suspend fun restoreCategory(categoryId: Long): Category =
        data.ledgerManagementUseCase.restoreCategory(categoryId)

    suspend fun deleteCategory(categoryId: Long): Boolean =
        data.ledgerManagementUseCase.deleteCategory(categoryId)

    suspend fun saveLedger(ledger: Ledger): Long =
        data.ledgerManagementUseCase.saveLedger(ledger)

    suspend fun deleteLedger(ledgerId: Long) {
        val fallbackLedgerId = data.ledgerManagementUseCase.deleteLedger(ledgerId)
        cleanupLedgerPreferencesAfterDelete(
            deletedLedgerId = ledgerId,
            fallbackLedgerId = fallbackLedgerId,
            prefsRepo = prefsRepo,
        )
    }

    suspend fun saveBudget(budget: Budget): Long =
        data.ledgerManagementUseCase.saveBudget(budget)

    suspend fun saveRecurringRule(rule: RecurringRule): Long {
        val id = data.ledgerManagementUseCase.saveRecurringRule(rule)
        data.rescheduleAllAlarms()
        return id
    }

    suspend fun deleteRecurringRule(ruleId: Long) {
        data.ledgerManagementUseCase.deleteRecurringRule(ruleId)
        data.rescheduleAllAlarms()
    }

    suspend fun toggleRecurringRule(ruleId: Long, enabled: Boolean) {
        data.ledgerManagementUseCase.toggleRecurringRule(ruleId, enabled)
        data.rescheduleAllAlarms()
    }

    suspend fun saveMerchantRule(
        id: Long,
        direction: Direction,
        matchMode: MerchantMatchMode,
        pattern: String,
        categoryId: Long?,
        accountId: Long?,
    ): Long = data.ledgerManagementUseCase.saveMerchantRule(
        id = id,
        direction = direction,
        matchMode = matchMode,
        pattern = pattern,
        categoryId = categoryId,
        accountId = accountId,
    )

    suspend fun deleteMerchantRule(ruleId: Long) =
        data.ledgerManagementUseCase.deleteMerchantRule(ruleId)

    fun friendlyErrorMessage(error: Throwable): String = when (error) {
        is DomainValidationException -> error.message ?: "输入数据校验失败"
        is DomainConstraintException,
        is SQLiteConstraintException,
        -> "操作违反数据约束，可能存在重名或关联记录"
        else -> error.message?.ifBlank { null } ?: "操作失败，请稍后重试"
    }
}

internal suspend fun cleanupLedgerPreferencesAfterDelete(
    deletedLedgerId: Long,
    fallbackLedgerId: Long?,
    prefsRepo: AppPreferencesRepository,
) {
    val prefs = prefsRepo.awaitLoaded()
    if (prefs.activeLedgerId == deletedLedgerId && fallbackLedgerId != null) {
        prefsRepo.setActiveLedgerId(fallbackLedgerId)
    }
    if (prefs.autoCaptureLedgerId == deletedLedgerId) {
        prefsRepo.setAutoCaptureLedgerId(0L)
    }
}

internal suspend fun saveAccountValidated(
    account: Account,
    txRunner: TransactionRunner,
    accountRepository: AccountRepositoryPort,
    transactionRepository: TransactionRepositoryPort,
    nowMs: Long,
): Long = domainSaveAccountValidated(account, txRunner, accountRepository, transactionRepository, nowMs)

internal suspend fun restoreAccountById(
    accountId: Long,
    accountRepository: AccountRepositoryPort,
    nowMs: Long,
): Account = domainRestoreAccountById(accountId, accountRepository, nowMs)

internal suspend fun restoreCategoryById(
    categoryId: Long,
    categoryRepository: CategoryRepositoryPort,
): Category = domainRestoreCategoryById(categoryId, categoryRepository)

internal fun shouldLearnMerchantCategoryOnSave(
    previous: Transaction?,
    saved: Transaction,
    editTransactionId: Long?,
): Boolean = domainShouldLearnMerchantCategoryOnSave(previous, saved, editTransactionId)

internal suspend fun saveTransactionWithLearning(
    draft: TransactionDraft,
    editTransactionId: Long?,
    transactionRepository: TransactionRepositoryPort,
    commitAdd: suspend (TransactionDraft) -> Transaction,
    commitUpdate: suspend (Long, TransactionDraft) -> Transaction,
    learnMerchantCategory: suspend (Direction, String, Long) -> Unit,
): Transaction = domainSaveTransactionWithLearning(
    draft = draft,
    editTransactionId = editTransactionId,
    transactionRepository = transactionRepository,
    commitAdd = commitAdd,
    commitUpdate = commitUpdate,
    learnMerchantCategory = learnMerchantCategory,
)

internal suspend fun saveMerchantRuleValidated(
    id: Long,
    direction: Direction,
    matchMode: MerchantMatchMode,
    pattern: String,
    categoryId: Long?,
    accountId: Long?,
    txRunner: TransactionRunner,
    merchantRuleRepository: MerchantRuleRepositoryPort,
    nowMs: Long,
): Long = domainSaveMerchantRuleValidated(
    id = id,
    direction = direction,
    matchMode = matchMode,
    pattern = pattern,
    categoryId = categoryId,
    accountId = accountId,
    txRunner = txRunner,
    merchantRuleRepository = merchantRuleRepository,
    nowMs = nowMs,
)

/**
 * Executes a transaction save together with its claimed standalone draft settlement (F04).
 * Binds DB commit outcome and [ClaimedDraftHandle] settlement to the same non-UI IO execution
 * block so cancelling the ViewModel/UI coroutine before `onResult` reaches Main never strands
 * a claimed draft or resurrects an already-committed draft:
 * - Normal completion calls [ClaimedDraftHandle.commit] synchronously BEFORE exiting IO.
 * - Non-cancellation error calls [ClaimedDraftHandle.release] (when `!dbCommitted`) before rethrow.
 * - [CancellationException] runs [NonCancellable] on [ioDispatcher] and ONLY calls
 *   [ClaimedDraftHandle.release] when DB write is confirmed NOT committed (`!enteredSave` or
 *   `isCommittedInDb(draft.uid) == false`); committed or unconfirmed saves call `commit()`.
 */
internal suspend fun executeSaveTransactionWithDraftSettlement(
    draft: TransactionDraft,
    editTransactionId: Long?,
    claimedDraft: ClaimedDraftHandle?,
    enteredSave: AtomicBoolean,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    saveBlock: suspend () -> Transaction,
    isCommittedInDb: suspend (String) -> Boolean,
): Transaction {
    var dbCommitted = false
    var settled = false
    try {
        if (claimedDraft != null) {
            currentCoroutineContext().ensureActive()
        }
        enteredSave.set(true)
        val saved = saveBlock()
        dbCommitted = true
        claimedDraft?.commit()
        settled = true
        return saved
    } catch (cancel: CancellationException) {
        if (claimedDraft != null && !settled) {
            withContext(NonCancellable + ioDispatcher) {
                settleClaimAfterCancellation(
                    claimedDraft = claimedDraft,
                    dbCommitted = dbCommitted,
                    enteredSave = enteredSave.get(),
                    editTransactionId = editTransactionId,
                    draftUid = draft.uid,
                    isCommittedInDb = isCommittedInDb,
                )
            }
            settled = true
        }
        throw cancel
    } catch (error: Throwable) {
        if (claimedDraft != null && !settled) {
            if (dbCommitted) claimedDraft.commit() else claimedDraft.release()
            settled = true
        }
        throw error
    } finally {
        if (claimedDraft != null && !settled && !enteredSave.get()) {
            claimedDraft.release()
            settled = true
        }
    }
}

private suspend fun settleClaimAfterCancellation(
    claimedDraft: ClaimedDraftHandle,
    dbCommitted: Boolean,
    enteredSave: Boolean,
    editTransactionId: Long?,
    draftUid: String,
    isCommittedInDb: suspend (String) -> Boolean,
) {
    when {
        dbCommitted -> claimedDraft.commit()
        !enteredSave -> claimedDraft.release()
        editTransactionId == null && draftUid.isNotBlank() -> {
            val committed = try {
                isCommittedInDb(draftUid)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (committed == false) {
                claimedDraft.release()
            } else {
                claimedDraft.commit()
            }
        }
        else -> claimedDraft.commit()
    }
}
