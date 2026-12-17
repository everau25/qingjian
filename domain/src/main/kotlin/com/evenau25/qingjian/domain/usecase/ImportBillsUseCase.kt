/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.ImportCommitSummary
import com.evenau25.qingjian.domain.model.ImportPreview
import com.evenau25.qingjian.domain.model.ImportUndoSummary
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.ImportBatchRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import java.util.UUID

/**
 * Two-step migration importer (`preview` -> `commit`) plus atomic `undoBatch` across all 5 CSV formats
 * (QingJian, Legacy 逸谱记账 19-21 col, WeChat, Alipay, Qianji V10) and legacy 逸谱记账 JSON backups.
 */
class ImportBillsUseCase(
    private val txRunner: TransactionRunner,
    private val ledgerRepo: LedgerRepositoryPort,
    private val accountRepo: AccountRepositoryPort,
    private val categoryRepo: CategoryRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val identityRepo: IdentityRepositoryPort,
    private val importBatchRepo: ImportBatchRepositoryPort,
    private val commitTransaction: CommitTransactionUseCase,
    private val clock: ClockPort = SystemClockPort,
) {
    suspend fun preview(bytes: ByteArray, fileName: String): ImportPreview =
        ImportPreviewSupport.buildPreview(
            bytes = bytes,
            fileName = fileName,
            zoneId = clock.zoneId(),
            txRepo = txRepo,
            identityRepo = identityRepo,
        )

    suspend fun commit(
        preview: ImportPreview,
        ledgerId: Long,
        skipDuplicates: Boolean = true,
    ): ImportCommitSummary = txRunner.inTransaction {
        val nowMs = clock.nowMillis()
        if (ledgerRepo.getById(ledgerId) == null) {
            throw DomainValidationException("目标导入账本不存在：$ledgerId")
        }

        val batchId = importBatchRepo.insert(
            ImportBatch(
                id = 0L,
                format = preview.format,
                fileName = preview.fileName,
                fileSha256 = preview.fileSha256,
                totalRows = preview.totalRows,
                importedCount = 0,
                duplicateCount = 0,
                skippedCount = 0,
                errorCount = preview.errorCount,
                createdAtMs = nowMs,
            ),
        )

        val accountCache = accountRepo.getAll(includeArchived = true)
            .associateBy { it.nameNormalized }
            .toMutableMap()
        val categoryCache = categoryRepo.getAll(includeArchived = true)
            .associateBy { it.direction to it.name }
            .toMutableMap()
        val backupAccountsByName = preview.legacySnapshot?.accounts
            ?.associateBy { normalizeAccountName(it.name) }
            .orEmpty()

        val seenUids = HashSet<String>()
        val seenIdentities = HashSet<TransactionIdentity>()
        val importedByExternalId = LinkedHashMap<String, Transaction>()
        val importedIds = mutableListOf<Long>()
        var duplicateCount = 0
        var skippedCount = 0
        var linkedRefundCount = 0
        var createdAccountCount = 0
        var createdCategoryCount = 0

        suspend fun resolveAccountId(rawName: String): Long? {
            val trimmed = rawName.trim()
            if (trimmed.isEmpty()) return null
            val norm = normalizeAccountName(trimmed)
            accountCache[norm]?.let { return it.id }
            val meta = backupAccountsByName[norm]
            val created = Account(
                id = 0L,
                uid = meta?.id ?: UUID.randomUUID().toString(),
                name = trimmed,
                nameNormalized = norm,
                accountType = meta?.type ?: AccountType.ASSET,
                kind = "custom",
                iconKey = meta?.iconKey ?: "wallet",
                includeInNetWorth = meta?.includedInAssets ?: true,
                note = meta?.description ?: "",
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            )
            val newId = accountRepo.upsert(created)
            accountCache[norm] = created.copy(id = newId)
            createdAccountCount += 1
            return newId
        }

        suspend fun resolveCategoryId(kind: TransactionKind, rawName: String): Long? {
            if (kind == TransactionKind.TRANSFER) return null
            val direction = if (kind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
            val clean = rawName.trim().ifBlank { "其他" }
            categoryCache[direction to clean]?.let { return it.id }
            if (clean == "其他") {
                categoryRepo.getFallbackCategory(direction)?.let {
                    categoryCache[direction to it.name] = it
                    return it.id
                }
            }
            val created = Category(
                id = 0L,
                uid = UUID.randomUUID().toString(),
                name = clean,
                direction = direction,
                iconKey = "category_other",
            )
            val newId = categoryRepo.upsert(created)
            categoryCache[direction to clean] = created.copy(id = newId)
            createdCategoryCount += 1
            return newId
        }

        // Import root EXPENSE/INCOME/TRANSFER rows before standalone REFUND rows so refunds link cleanly.
        val orderedRows = preview.rows.filter { it.kind != TransactionKind.REFUND } +
            preview.rows.filter { it.kind == TransactionKind.REFUND }

        for (row in orderedRows) {
            val rowIdentities = ImportPreviewSupport.buildScopedIdentities(row)
            val dup = ImportPreviewSupport.isDuplicateRow(
                uid = row.uid,
                identities = rowIdentities,
                seenUids = seenUids,
                seenIdentities = seenIdentities,
                txRepo = txRepo,
                identityRepo = identityRepo,
            )
            if (dup && skipDuplicates) {
                duplicateCount += 1
                continue
            }
            val effectiveUid = if (dup) UUID.randomUUID().toString() else row.uid
            val effectiveIdentities = if (dup) emptyList() else rowIdentities

            when {
                row.kind == TransactionKind.TRANSFER -> {
                    val fromId = resolveAccountId(row.accountName)
                    val toId = resolveAccountId(row.toAccountName)
                    if (fromId == null || toId == null || fromId == toId) {
                        skippedCount += 1
                        continue
                    }
                    val created = commitTransaction.addInTransaction(
                        TransactionDraft(
                            uid = effectiveUid,
                            ledgerId = ledgerId,
                            type = TransactionKind.TRANSFER,
                            amountCents = row.amountCents,
                            accountId = fromId,
                            toAccountId = toId,
                            merchant = row.merchant,
                            note = row.note,
                            occurredAtMs = row.occurredAtMs,
                            timeExplicit = row.timeExplicit,
                            source = TransactionSource.IMPORT,
                            origin = row.origin,
                            externalTxId = row.externalTxId,
                            reviewState = TransactionReviewState.POSTED,
                            importBatchId = batchId,
                            identities = effectiveIdentities,
                        ),
                    )
                    importedIds += created.id
                    seenUids += effectiveUid
                    seenIdentities += effectiveIdentities
                }

                row.kind == TransactionKind.REFUND -> {
                    val parent = ImportPreviewSupport.findParentExpenseForRefund(row, importedByExternalId, txRepo)
                    if (parent == null) {
                        skippedCount += 1
                        continue
                    }
                    val existingRefundSum = txRepo.sumLinkedRefunds(parent.id)
                    if (existingRefundSum + row.amountCents > parent.amountCents) {
                        skippedCount += 1
                        continue
                    }
                    val accountId = resolveAccountId(row.accountName) ?: parent.accountId
                    val created = commitTransaction.addInTransaction(
                        TransactionDraft(
                            uid = effectiveUid,
                            ledgerId = ledgerId,
                            type = TransactionKind.REFUND,
                            amountCents = row.amountCents,
                            categoryId = parent.categoryId,
                            accountId = accountId,
                            refundOfId = parent.id,
                            merchant = row.merchant.ifBlank { parent.merchant },
                            note = row.note,
                            occurredAtMs = row.occurredAtMs,
                            timeExplicit = row.timeExplicit,
                            source = TransactionSource.IMPORT,
                            origin = row.origin,
                            externalTxId = row.externalTxId,
                            externalRefundId = row.refund?.refundId ?: row.externalTxId,
                            reviewState = TransactionReviewState.POSTED,
                            importBatchId = batchId,
                            identities = effectiveIdentities,
                        ),
                    )
                    importedIds += created.id
                    linkedRefundCount += 1
                    seenUids += effectiveUid
                    seenIdentities += effectiveIdentities
                }

                row.kind == TransactionKind.EXPENSE && row.refund != null -> {
                    val refund = row.refund
                    val accountId = resolveAccountId(row.accountName)
                    val categoryId = resolveCategoryId(TransactionKind.EXPENSE, row.categoryName)
                    val origTx = commitTransaction.addInTransaction(
                        TransactionDraft(
                            uid = effectiveUid,
                            ledgerId = ledgerId,
                            type = TransactionKind.EXPENSE,
                            amountCents = refund.originalAmountCents,
                            categoryId = categoryId,
                            accountId = accountId,
                            merchant = row.merchant,
                            note = row.note,
                            occurredAtMs = row.occurredAtMs,
                            timeExplicit = row.timeExplicit,
                            source = TransactionSource.IMPORT,
                            origin = row.origin,
                            externalTxId = row.externalTxId,
                            reviewState = TransactionReviewState.POSTED,
                            importBatchId = batchId,
                            identities = effectiveIdentities,
                        ),
                    )
                    importedIds += origTx.id
                    row.externalTxId?.let { importedByExternalId[it] = origTx }
                    seenUids += effectiveUid
                    seenIdentities += effectiveIdentities

                    val refundUid = UUID.nameUUIDFromBytes(
                        "qingjian:import-refund:$effectiveUid".toByteArray(Charsets.UTF_8),
                    ).toString()
                    val childRefund = commitTransaction.addInTransaction(
                        TransactionDraft(
                            uid = refundUid,
                            ledgerId = ledgerId,
                            type = TransactionKind.REFUND,
                            amountCents = refund.refundedCents,
                            categoryId = categoryId,
                            accountId = accountId,
                            refundOfId = origTx.id,
                            merchant = row.merchant,
                            note = row.note,
                            occurredAtMs = row.occurredAtMs,
                            timeExplicit = row.timeExplicit,
                            source = TransactionSource.IMPORT,
                            origin = row.origin,
                            externalRefundId = refund.refundId,
                            reviewState = TransactionReviewState.POSTED,
                            importBatchId = batchId,
                        ),
                    )
                    importedIds += childRefund.id
                    linkedRefundCount += 1
                    seenUids += refundUid
                }

                else -> {
                    val accountId = resolveAccountId(row.accountName)
                    val categoryId = resolveCategoryId(row.kind, row.categoryName)
                    val created = commitTransaction.addInTransaction(
                        TransactionDraft(
                            uid = effectiveUid,
                            ledgerId = ledgerId,
                            type = row.kind,
                            amountCents = row.amountCents,
                            categoryId = categoryId,
                            accountId = accountId,
                            merchant = row.merchant,
                            note = row.note,
                            occurredAtMs = row.occurredAtMs,
                            timeExplicit = row.timeExplicit,
                            source = TransactionSource.IMPORT,
                            origin = row.origin,
                            externalTxId = row.externalTxId,
                            reviewState = TransactionReviewState.POSTED,
                            importBatchId = batchId,
                            identities = effectiveIdentities,
                        ),
                    )
                    importedIds += created.id
                    if (created.type == TransactionKind.EXPENSE) {
                        row.externalTxId?.let { importedByExternalId[it] = created }
                    }
                    seenUids += effectiveUid
                    seenIdentities += effectiveIdentities
                }
            }
        }

        val finalBatch = ImportBatch(
            id = batchId,
            format = preview.format,
            fileName = preview.fileName,
            fileSha256 = preview.fileSha256,
            totalRows = preview.totalRows,
            importedCount = importedIds.size,
            duplicateCount = duplicateCount,
            skippedCount = skippedCount,
            errorCount = preview.errorCount,
            createdAtMs = nowMs,
        )
        importBatchRepo.update(finalBatch)

        ImportCommitSummary(
            batch = finalBatch,
            importedTransactionIds = importedIds,
            linkedRefundCount = linkedRefundCount,
            createdAccountCount = createdAccountCount,
            createdCategoryCount = createdCategoryCount,
        )
    }

    suspend fun undoBatch(batchId: Long): ImportUndoSummary = txRunner.inTransaction {
        if (importBatchRepo.getById(batchId) == null) {
            return@inTransaction ImportUndoSummary(batchId = batchId, found = false, deletedTransactionCount = 0)
        }
        val batchTxs = txRepo.getByImportBatch(batchId)
        val ordered = batchTxs.filter { it.type == TransactionKind.REFUND } +
            batchTxs.filter { it.type != TransactionKind.REFUND }
        var deleted = 0
        for (tx in ordered) {
            if (commitTransaction.deleteInTransaction(tx.id, cascadeRefunds = true)) {
                deleted += 1
            }
        }
        importBatchRepo.deleteById(batchId)
        ImportUndoSummary(batchId = batchId, found = true, deletedTransactionCount = deleted)
    }
}
