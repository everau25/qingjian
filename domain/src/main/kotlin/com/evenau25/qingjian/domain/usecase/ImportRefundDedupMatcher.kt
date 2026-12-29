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
    ): Pair<List<ImportPreviewRow>, Int> {
        val seenUids = HashSet<String>()
        val seenIdentities = HashSet<TransactionIdentity>()
        val dupFlags = BooleanArray(rawRows.size)
        var dupCount = 0

        val parentsByUid = LinkedHashMap<String, List<PreviewParent>>()
        val parentsByExternalId = LinkedHashMap<String, List<PreviewParent>>()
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

        fun registerParent(uid: String, externalTxId: String?, parents: List<PreviewParent>) {
            if (parents.isEmpty()) return
            parentsByUid.putIfAbsent(uid, parents)
            externalTxId?.trim()?.ifBlank { null }?.let { extId ->
                parentsByExternalId.putIfAbsent(extId, parents)
            }
        }

        // Pass 1: evaluate non-REFUND rows first (mirroring commit ordering) so DESC exports index parents before refunds.
        for (idx in rawRows.indices) {
            val row = rawRows[idx]
            if (row.kind == TransactionKind.REFUND) continue
            val ids = resolveRowIdentities(row, backupSnapshot)
            val dedupIds = TransactionIdentities.dedupIdentities(ids)
            val dup = isDuplicateRow(row.uid, dedupIds, seenUids, seenIdentities, txRepo, identityRepo)
            if (dup) {
                dupFlags[idx] = true
                dupCount += 1
                if (row.kind == TransactionKind.EXPENSE) {
                    val existingParents = findExistingExpensesForDuplicatePreview(
                        row = row,
                        identities = dedupIds,
                        txRepo = txRepo,
                        identityRepo = identityRepo,
                    ).map(PreviewParent::Persisted).ifEmpty {
                        row.externalTxId?.trim()?.ifBlank { null }?.let { parentsByExternalId[it] }.orEmpty()
                    }
                    registerParent(row.uid, row.externalTxId, existingParents)
                }
            } else {
                seenUids += row.uid
                seenIdentities += dedupIds
                if (row.kind == TransactionKind.EXPENSE) {
                    val batchParent = PreviewParent.BatchOnly(row)
                    registerParent(row.uid, row.externalTxId, listOf(batchParent))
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
                }
            }
        }

        // Pass 2: evaluate standalone REFUND rows (uid dedup + distinct refund ID dedup against persisted & same-batch refunds).
        for (idx in rawRows.indices) {
            val row = rawRows[idx]
            if (row.kind != TransactionKind.REFUND) continue
            val uidDup = isDuplicateRow(row.uid, emptyList(), seenUids, seenIdentities, txRepo, identityRepo)
            if (uidDup) {
                dupFlags[idx] = true
                dupCount += 1
                continue
            }
            val parents = resolvePreviewParentsForRefund(
                row = row,
                parentsByUid = parentsByUid,
                parentsByExternalId = parentsByExternalId,
                txRepo = txRepo,
                identityRepo = identityRepo,
            )
            val refundIdDup = parents.isNotEmpty() && parents.all { parent ->
                val rowKeys = resolveDistinctRefundIdKeys(row, parent.externalTxId)
                if (rowKeys.isEmpty()) {
                    false
                } else {
                    val inBatchKeys = seenRefundKeysByParent[parent.key].orEmpty()
                    val persistedKeys = when (parent) {
                        is PreviewParent.Persisted -> persistedRefundKeysFor(parent.tx)
                        is PreviewParent.BatchOnly -> emptySet()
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

        val evaluatedRows = rawRows.mapIndexed { idx, row -> row.copy(isDuplicate = dupFlags[idx]) }
        return evaluatedRows to dupCount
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

    private sealed class PreviewParent {
        abstract val key: String
        abstract val externalTxId: String?

        data class Persisted(val tx: Transaction) : PreviewParent() {
            override val key: String = "db:${tx.id}"
            override val externalTxId: String? = tx.externalTxId
        }

        data class BatchOnly(val row: ImportPreviewRow) : PreviewParent() {
            override val key: String = "batch:${row.uid}"
            override val externalTxId: String? = row.externalTxId
        }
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

    private suspend fun resolvePreviewParentsForRefund(
        row: ImportPreviewRow,
        parentsByUid: Map<String, List<PreviewParent>>,
        parentsByExternalId: Map<String, List<PreviewParent>>,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): List<PreviewParent> {
        fun isRootExpense(tx: Transaction): Boolean =
            tx.type == TransactionKind.EXPENSE && tx.refundOfId == null

        val parentUid = row.refundOfUid?.trim()?.ifBlank { null }
        if (parentUid != null) {
            parentsByUid[parentUid]?.let { if (it.isNotEmpty()) return it }
            val existingByUid = txRepo.getByUid(parentUid)
            if (existingByUid != null) {
                return existingByUid.takeIf(::isRootExpense)?.let { listOf(PreviewParent.Persisted(it)) }.orEmpty()
            }
        }
        val rawId = row.externalTxId?.trim()?.ifBlank { null } ?: return emptyList()
        val candidates = linkedSetOf(rawId, rawId.substringBefore('_')).filter { it.isNotBlank() }
        val scope = DuplicateDetector.identityScope(Capture(row.source, row.origin, "", row.occurredAtMs))
        for (candidateId in candidates) {
            parentsByExternalId[candidateId]?.let { if (it.isNotEmpty()) return it }
            val existingByExt = txRepo.findByExternalTxId(candidateId).filter(::isRootExpense)
            if (existingByExt.isNotEmpty()) {
                return existingByExt.map(PreviewParent::Persisted)
            }
            if (scope != null) {
                val existingByIdentity = TransactionIdentities.lookupScopes(scope)
                    .mapNotNull { lookupScope -> identityRepo.findTransactionIdByIdentity(lookupScope, candidateId) }
                    .distinct()
                    .mapNotNull { txId -> txRepo.getById(txId)?.takeIf(::isRootExpense) }
                if (existingByIdentity.isNotEmpty()) {
                    return existingByIdentity.map(PreviewParent::Persisted)
                }
            }
        }
        return emptyList()
    }
}
