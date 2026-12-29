/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.DuplicateDetector
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.ImportPreviewRow
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort

internal data class PreviewEvaluation(
    val rows: List<ImportPreviewRow>,
    val duplicateCount: Int,
    val errorMessages: List<String>,
)

/**
 * Row identity derivation, duplicate detection, distinct refund ID key matching, and 2-pass DESC-safe
 * preview row evaluation shared by [ImportPreviewSupport].
 */
internal object ImportRefundDedupMatcher {
    suspend fun isDuplicateRow(
        uid: String,
        identities: List<TransactionIdentity>,
        seenUids: Set<String>,
        seenIdentities: Set<TransactionIdentity>,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): Boolean {
        if (uid in seenUids || txRepo.getByUid(uid) != null) return true
        for (id in TransactionIdentities.dedupIdentities(identities)) {
            val lookupScopes = TransactionIdentities.lookupScopes(id.scope)
            if (lookupScopes.any { scope -> TransactionIdentity(scope, id.value) in seenIdentities }) {
                return true
            }
            if (lookupScopes.any { scope -> identityRepo.findTransactionIdByIdentity(scope, id.value) != null }) {
                return true
            }
        }
        return false
    }

    fun resolveRowIdentities(
        row: ImportPreviewRow,
        backupSnapshot: QingJianBackupSnapshot?,
    ): List<TransactionIdentity> {
        if (row.kind == TransactionKind.REFUND) return emptyList()
        val snapshotIds = backupSnapshot?.transactionIdentities?.get(row.uid).orEmpty()
        return TransactionIdentities.mergeNonConflictingIdentities(snapshotIds, buildScopedIdentities(row))
    }

    fun buildScopedIdentities(row: ImportPreviewRow): List<TransactionIdentity> {
        if (row.kind == TransactionKind.REFUND) return emptyList()
        val txId = row.externalTxId?.trim()?.ifBlank { null } ?: return emptyList()
        val scope = DuplicateDetector.identityScope(Capture(row.source, row.origin, "", row.occurredAtMs))
            ?: return emptyList()
        val id = TransactionIdentity(scope, txId)
        return if (TransactionIdentities.valid(id)) listOf(id) else emptyList()
    }

    fun resolveEffectiveExternalRefundId(
        row: ImportPreviewRow,
        parentExternalTxId: String?,
    ): String? {
        val explicit = row.externalRefundId?.trim()?.ifBlank { null }
            ?: row.refund?.refundId?.trim()?.ifBlank { null }
        if (explicit != null) return explicit
        val parentTxId = parentExternalTxId?.trim()?.ifBlank { null }
        return row.externalTxId?.trim()?.ifBlank { null }
            ?.takeIf { parentTxId == null || it != parentTxId }
    }

    /**
     * Returns dedup keys for a standalone [TransactionKind.REFUND] row that carries a distinct refund ID
     * (non-blank and `!= parentExternalTxId`, or any non-blank refund ID when `parentExternalTxId` is blank/null).
     * Returns an empty set when the refund only shares the parent's `externalTxId` (preserving REG-07 multi-partial refunds).
     */
    fun resolveDistinctRefundIdKeys(
        row: ImportPreviewRow,
        parentExternalTxId: String?,
    ): Set<String> {
        val distinctId = resolveDistinctRefundId(
            explicitRefundId = row.externalRefundId?.trim()?.ifBlank { null }
                ?: row.refund?.refundId?.trim()?.ifBlank { null },
            fallbackExternalTxId = row.externalTxId?.trim()?.ifBlank { null },
            parentExternalTxId = parentExternalTxId,
        ) ?: return emptySet()
        return expandDistinctRefundIdKeys(distinctId, parentExternalTxId)
    }

    /** Returns dedup keys for an already-persisted linked refund [Transaction] under its parent expense. */
    fun resolvePersistedDistinctRefundIdKeys(
        refundTx: Transaction,
        parentExternalTxId: String?,
    ): Set<String> {
        val distinctId = resolveDistinctRefundId(
            explicitRefundId = refundTx.externalRefundId?.trim()?.ifBlank { null },
            fallbackExternalTxId = refundTx.externalTxId?.trim()?.ifBlank { null },
            parentExternalTxId = parentExternalTxId,
        ) ?: return emptySet()
        return expandDistinctRefundIdKeys(distinctId, parentExternalTxId)
    }

    suspend fun evaluatePreviewRows(
        rawRows: List<ImportPreviewRow>,
        backupSnapshot: QingJianBackupSnapshot?,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): PreviewEvaluation {
        val seenUids = HashSet<String>()
        val seenIdentities = HashSet<TransactionIdentity>()
        val dupFlags = BooleanArray(rawRows.size)
        val excludedFlags = BooleanArray(rawRows.size)
        val errorMessages = mutableListOf<String>()
        var dupCount = 0

        val parentIndex = ImportRefundParentResolver.newParentIndex()
        val seenRefundKeysByParent = HashMap<String, MutableSet<String>>()
        val persistedRefundKeysCache = HashMap<Long, Set<String>>()

        suspend fun persistedRefundKeysFor(parentTx: Transaction): Set<String> =
            persistedRefundKeysCache.getOrPut(parentTx.id) {
                val keys = HashSet<String>()
                for (child in txRepo.getLinkedRefunds(parentTx.id)) {
                    keys += resolvePersistedDistinctRefundIdKeys(child, parentTx.externalTxId)
                }
                keys
            }

        // Pass 1: evaluate non-REFUND rows first (mirroring commit ordering) so DESC exports index parents before refunds.
        for (idx in rawRows.indices) {
            val row = rawRows[idx]
            if (row.kind == TransactionKind.REFUND) {
                parentIndex.recordNonExpenseUid(row.uid)
                continue
            }
            val ids = resolveRowIdentities(row, backupSnapshot)
            val dedupIds = TransactionIdentities.dedupIdentities(ids)
            val dup = isDuplicateRow(row.uid, dedupIds, seenUids, seenIdentities, txRepo, identityRepo)
            if (dup) {
                dupFlags[idx] = true
                dupCount += 1
                if (row.kind == TransactionKind.EXPENSE) {
                    val scopes = dedupIds.mapTo(LinkedHashSet()) { TransactionIdentities.canonicalScope(it.scope) }
                    val existingParents = findExistingExpensesForDuplicatePreview(
                        row = row,
                        identities = dedupIds,
                        txRepo = txRepo,
                        identityRepo = identityRepo,
                    ).map { RefundParentRef.Persisted(it, scopes) }.ifEmpty {
                        findInBatchDuplicateParents(row.uid, dedupIds, parentIndex)
                    }
                    parentIndex.register(row.uid, row.externalTxId, dedupIds, existingParents)
                } else {
                    parentIndex.recordNonExpenseUid(row.uid)
                }
            } else {
                seenUids += row.uid
                seenIdentities += dedupIds
                if (row.kind == TransactionKind.EXPENSE) {
                    val scopes = dedupIds.mapTo(LinkedHashSet()) { TransactionIdentities.canonicalScope(it.scope) }
                    val batchParent = RefundParentRef.BatchOnly(row, scopes)
                    parentIndex.register(row.uid, row.externalTxId, dedupIds, listOf(batchParent))
                    row.refund?.refundId?.let { inlineRefundId ->
                        val inlineKeys = resolveDistinctRefundId(
                            explicitRefundId = inlineRefundId,
                            fallbackExternalTxId = null,
                            parentExternalTxId = row.externalTxId,
                        )?.let { expandDistinctRefundIdKeys(it, row.externalTxId) }.orEmpty()
                        if (inlineKeys.isNotEmpty()) {
                            seenRefundKeysByParent.getOrPut(batchParent.key) { HashSet() } += inlineKeys
                        }
                    }
                } else {
                    parentIndex.recordNonExpenseUid(row.uid)
                }
            }
        }

        // Pass 2: evaluate standalone REFUND rows (uid dedup + explicit parent check + distinct refund ID dedup).
        for (idx in rawRows.indices) {
            val row = rawRows[idx]
            if (row.kind != TransactionKind.REFUND) continue
            val uidDup = isDuplicateRow(row.uid, emptyList(), seenUids, seenIdentities, txRepo, identityRepo)
            if (uidDup) {
                dupFlags[idx] = true
                dupCount += 1
                continue
            }
            val lookup = ImportRefundParentResolver.resolveRefundParent(
                row = row,
                targetLedgerId = null,
                parentIndex = parentIndex,
                txRepo = txRepo,
                identityRepo = identityRepo,
            )
            if (lookup is RefundParentLookupResult.ExplicitParentMissing) {
                excludedFlags[idx] = true
                errorMessages += ImportRefundParentResolver.formatMissingExplicitParentError(row.uid, lookup)
                continue
            }
            val parents = (lookup as? RefundParentLookupResult.Matched)?.parents.orEmpty()
            val refundIdDup = parents.isNotEmpty() && parents.all { parent ->
                val rowKeys = resolveDistinctRefundIdKeys(row, parent.externalTxId)
                if (rowKeys.isEmpty()) {
                    false
                } else {
                    val inBatchKeys = seenRefundKeysByParent[parent.key].orEmpty()
                    val persistedKeys = when (parent) {
                        is RefundParentRef.Persisted -> persistedRefundKeysFor(parent.tx)
                        is RefundParentRef.BatchOnly -> emptySet()
                    }
                    rowKeys.any { it in inBatchKeys || it in persistedKeys }
                }
            }
            if (refundIdDup) {
                dupFlags[idx] = true
                dupCount += 1
                continue
            }
            seenUids += row.uid
            for (parent in parents) {
                val rowKeys = resolveDistinctRefundIdKeys(row, parent.externalTxId)
                if (rowKeys.isNotEmpty()) {
                    seenRefundKeysByParent.getOrPut(parent.key) { HashSet() } += rowKeys
                }
            }
        }

        val evaluatedRows = buildList(rawRows.size) {
            for (idx in rawRows.indices) {
                if (!excludedFlags[idx]) {
                    add(rawRows[idx].copy(isDuplicate = dupFlags[idx]))
                }
            }
        }
        return PreviewEvaluation(evaluatedRows, dupCount, errorMessages)
    }

    private fun findInBatchDuplicateParents(
        uid: String,
        dedupIds: List<TransactionIdentity>,
        parentIndex: RefundParentIndex,
    ): List<RefundParentRef> {
        val found = LinkedHashMap<String, RefundParentRef>()
        for (ref in parentIndex.findByUid(uid)) found.putIfAbsent(ref.key, ref)
        for (id in dedupIds) {
            val canonical = TransactionIdentities.canonicalScope(id.scope)
            for (ref in parentIndex.findByCanonicalScope(canonical, id.value)) {
                found.putIfAbsent(ref.key, ref)
            }
        }
        return found.values.toList()
    }

    private fun resolveDistinctRefundId(
        explicitRefundId: String?,
        fallbackExternalTxId: String?,
        parentExternalTxId: String?,
    ): String? {
        val parentTxId = parentExternalTxId?.trim()?.ifBlank { null }
        fun distinctOrNull(raw: String?): String? =
            raw?.trim()?.ifBlank { null }?.takeIf { parentTxId == null || it != parentTxId }
        return distinctOrNull(explicitRefundId) ?: distinctOrNull(fallbackExternalTxId)
    }

    private fun expandDistinctRefundIdKeys(
        distinctId: String,
        parentExternalTxId: String?,
    ): Set<String> {
        val parentTxId = parentExternalTxId?.trim()?.ifBlank { null } ?: return setOf(distinctId)
        val prefix = "${parentTxId}_"
        if (!distinctId.startsWith(prefix)) return setOf(distinctId)
        val suffix = distinctId.removePrefix(prefix).trim()
        if (suffix.isEmpty() || suffix == parentTxId) return setOf(distinctId)
        return setOf(distinctId, suffix)
    }

    private suspend fun findExistingExpensesForDuplicatePreview(
        row: ImportPreviewRow,
        identities: List<TransactionIdentity>,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): List<Transaction> {
        fun isRootExpense(tx: Transaction): Boolean =
            tx.type == TransactionKind.EXPENSE && tx.refundOfId == null

        val found = LinkedHashMap<Long, Transaction>()
        txRepo.getByUid(row.uid)
            ?.takeIf(::isRootExpense)
            ?.let { found[it.id] = it }
        for (id in TransactionIdentities.dedupIdentities(identities)) {
            for (scope in TransactionIdentities.lookupScopes(id.scope)) {
                val txId = identityRepo.findTransactionIdByIdentity(scope, id.value) ?: continue
                txRepo.getById(txId)
                    ?.takeIf(::isRootExpense)
                    ?.let { found[it.id] = it }
            }
        }
        return found.values.toList()
    }
}
