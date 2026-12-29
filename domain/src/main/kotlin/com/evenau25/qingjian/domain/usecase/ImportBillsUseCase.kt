/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.TransactionIdentities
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
import java.io.InputStream
import java.util.UUID

/**
 * Two-step migration importer (`preview` -> `commit`) plus atomic `undoBatch` across all 4 CSV formats
 * (QingJian, WeChat, Alipay, Qianji V10) and QingJian plaintext JSON backups.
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

    /**
     * Streams [input] (without closing it) to compute SHA-256 and parse either QingJian JSON
     * (up to 32 MB via streaming decode) or supported CSV formats (up to 16 MB via bounded chunks).
     */
    suspend fun previewStream(input: InputStream, fileName: String): ImportPreview =
        ImportPreviewSupport.buildPreviewStream(
            input = input,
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

        val existingAccounts = accountRepo.getAll(includeArchived = true)
        val accountCache = existingAccounts
            .associateBy { it.nameNormalized }
            .toMutableMap()
        val usedAccountUids = existingAccounts
            .mapTo(HashSet(existingAccounts.size)) { it.uid }
        val categoryCache = categoryRepo.getAll(includeArchived = true)
            .associateBy { it.direction to it.name }
            .toMutableMap()
        val backupAccountsByName = preview.backupSnapshot?.accounts
            ?.associateBy { normalizeAccountName(it.name) }
            .orEmpty()

        val seenUids = HashSet<String>()
        val seenIdentities = HashSet<TransactionIdentity>()
        val seenRefundKeysByParent = HashMap<Long, MutableSet<String>>()
        val importedByUid = LinkedHashMap<String, Transaction>()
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
            val candidateUid = meta?.id?.trim()?.ifBlank { null }
            val safeUid = if (
                candidateUid != null &&
                candidateUid !in usedAccountUids &&
                accountRepo.getByUid(candidateUid) == null
            ) {
                candidateUid
            } else {
                UUID.randomUUID().toString()
            }
            val created = Account(
                id = 0L,
                uid = safeUid,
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
            usedAccountUids += safeUid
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
            val rowIdentities = ImportPreviewSupport.resolveRowIdentities(row, preview.backupSnapshot)
            val rowDedupIdentities = TransactionIdentities.dedupIdentities(rowIdentities)
            val dup = ImportPreviewSupport.isDuplicateRow(
                uid = row.uid,
                identities = rowDedupIdentities,
                seenUids = seenUids,
                seenIdentities = seenIdentities,
                txRepo = txRepo,
                identityRepo = identityRepo,
            )
            if (dup && skipDuplicates) {
                duplicateCount += 1
                if (row.kind == TransactionKind.EXPENSE) {
                    ImportPreviewSupport.findExistingExpenseForDuplicate(
                        row = row,
                        ledgerId = ledgerId,
                        identities = rowDedupIdentities,
                        txRepo = txRepo,
                        identityRepo = identityRepo,
                    )?.let { existing ->
                        importedByUid[row.uid] = existing
                        row.externalTxId?.trim()?.ifBlank { null }?.let { importedByExternalId.putIfAbsent(it, existing) }
                    } ?: row.externalTxId?.trim()?.ifBlank { null }?.let { extId ->
                        importedByExternalId[extId]?.let { existing ->
                            importedByUid[row.uid] = existing
                        }
                    }
                }
                continue
            }
            val effectiveUid = if (dup) UUID.randomUUID().toString() else row.uid
            val effectiveIdentities = if (dup) emptyList() else rowIdentities
            val effectiveDedupIdentities = if (dup) emptyList() else rowDedupIdentities

            when {
                row.kind == TransactionKind.TRANSFER -> {
                    val fromNorm = normalizeAccountName(row.accountName)
                    val toNorm = normalizeAccountName(row.toAccountName)
                    if (fromNorm.isEmpty() || toNorm.isEmpty() || fromNorm == toNorm) {
                        skippedCount += 1
                        continue
                    }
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
                            reviewState = row.reviewState,
                            importBatchId = batchId,
                            identities = effectiveIdentities,
                        ),
                    )
                    importedIds += created.id
                    seenUids += effectiveUid
                    seenIdentities += effectiveDedupIdentities
                }

                row.kind == TransactionKind.REFUND -> {
                    val parent = ImportPreviewSupport.findParentExpenseForRefund(
                        row = row,
                        ledgerId = ledgerId,
                        importedByUid = importedByUid,
                        importedByExternalId = importedByExternalId,
                        txRepo = txRepo,
                        identityRepo = identityRepo,
                    )
                    if (parent == null) {
                        skippedCount += 1
                        continue
                    }
                    val distinctRefundKeys = ImportPreviewSupport.resolveDistinctRefundIdKeys(row, parent.externalTxId)
                    val existingLinkedRefunds = txRepo.getLinkedRefunds(parent.id)
                    val refundIdDup = distinctRefundKeys.isNotEmpty() && (
                        seenRefundKeysByParent[parent.id].orEmpty().any { it in distinctRefundKeys } ||
                            existingLinkedRefunds.any { child ->
                                ImportPreviewSupport.resolvePersistedDistinctRefundIdKeys(child, parent.externalTxId)
                                    .any { it in distinctRefundKeys }
                            }
                        )
                    if (refundIdDup && skipDuplicates) {
                        duplicateCount += 1
                        continue
                    }
                    val existingRefundSum = existingLinkedRefunds.sumOf { it.amountCents }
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
                            externalRefundId = ImportPreviewSupport.resolveEffectiveExternalRefundId(row, parent.externalTxId),
                            reviewState = if (parent.reviewState == TransactionReviewState.REVIEW) {
                                TransactionReviewState.REVIEW
                            } else {
                                row.reviewState
                            },
                            importBatchId = batchId,
                            identities = effectiveIdentities,
                        ),
                    )
                    importedIds += created.id
                    linkedRefundCount += 1
                    seenUids += effectiveUid
                    seenIdentities += effectiveDedupIdentities
                    if (distinctRefundKeys.isNotEmpty()) {
                        seenRefundKeysByParent.getOrPut(parent.id) { HashSet() } += distinctRefundKeys
                    }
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
                            reviewState = row.reviewState,
                            importBatchId = batchId,
                            identities = effectiveIdentities,
                            discountCents = row.discountCents,
                        ),
                    )
                    importedIds += origTx.id
                    importedByUid[row.uid] = origTx
                    importedByUid[origTx.uid] = origTx
                    row.externalTxId?.let { importedByExternalId[it] = origTx }
                    seenUids += effectiveUid
                    seenIdentities += effectiveDedupIdentities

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
                            reviewState = row.reviewState,
                            importBatchId = batchId,
                        ),
                    )
                    importedIds += childRefund.id
                    linkedRefundCount += 1
                    seenUids += refundUid
                    val inlineRefundKeys = ImportPreviewSupport.resolvePersistedDistinctRefundIdKeys(childRefund, origTx.externalTxId)
                    if (inlineRefundKeys.isNotEmpty()) {
                        seenRefundKeysByParent.getOrPut(origTx.id) { HashSet() } += inlineRefundKeys
                    }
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
                            reviewState = row.reviewState,
                            importBatchId = batchId,
                            identities = effectiveIdentities,
                            discountCents = if (row.kind == TransactionKind.EXPENSE) row.discountCents else 0L,
                        ),
                    )
                    importedIds += created.id
                    if (created.type == TransactionKind.EXPENSE) {
                        importedByUid[row.uid] = created
                        importedByUid[created.uid] = created
                        row.externalTxId?.let { importedByExternalId[it] = created }
                    }
                    seenUids += effectiveUid
                    seenIdentities += effectiveDedupIdentities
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
        val batchRefunds = batchTxs.filter { it.type == TransactionKind.REFUND }
        val batchRoots = batchTxs.filter { it.type != TransactionKind.REFUND }
        val externalRefundCount = batchRoots.sumOf { root ->
            txRepo.getLinkedRefunds(root.id).count { child -> child.importBatchId != batchId }
        }
        if (externalRefundCount > 0) {
            throw DomainValidationException(
                "该导入批次的支出存在 $externalRefundCount 笔非本批次关联退款，请先删除或处理这些退款后再撤销导入",
            )
        }
        var deleted = 0
        for (tx in batchRefunds + batchRoots) {
            if (commitTransaction.deleteInTransaction(tx.id, cascadeRefunds = false)) {
                deleted += 1
            }
        }
        importBatchRepo.deleteById(batchId)
        ImportUndoSummary(batchId = batchId, found = true, deletedTransactionCount = deleted)
    }
}
