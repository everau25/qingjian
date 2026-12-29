/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.DuplicateDetector
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.ImportPreviewRow
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import java.util.Locale

internal sealed class RefundParentRef {
    abstract val key: String
    abstract val externalTxId: String?
    abstract val source: Source
    abstract val origin: String
    abstract val occurredAtMs: Long
    abstract val knownScopes: Set<String>

    data class Persisted(
        val tx: Transaction,
        override val knownScopes: Set<String> = emptySet(),
    ) : RefundParentRef() {
        override val key: String = "db:${tx.id}"
        override val externalTxId: String? = tx.externalTxId
        override val source: Source = tx.source.toCoreSource()
        override val origin: String = tx.origin
        override val occurredAtMs: Long = tx.occurredAtMs
    }

    data class BatchOnly(
        val row: ImportPreviewRow,
        override val knownScopes: Set<String> = emptySet(),
    ) : RefundParentRef() {
        override val key: String = "batch:${row.uid}"
        override val externalTxId: String? = row.externalTxId
        override val source: Source = row.source
        override val origin: String = row.origin
        override val occurredAtMs: Long = row.occurredAtMs
    }
}

internal sealed class RefundParentLookupResult {
    data class Matched(val parents: List<RefundParentRef>) : RefundParentLookupResult()
    data class ExplicitParentMissing(val parentUid: String, val nonExpenseFound: Boolean) : RefundParentLookupResult()
    data object Unmatched : RefundParentLookupResult()
}

/** Batch-scoped parent expense index shared by preview evaluation and commit linking (SSOT). */
internal class RefundParentIndex {
    private val byUid = LinkedHashMap<String, List<RefundParentRef>>()
    private val byIdentity = LinkedHashMap<TransactionIdentity, MutableList<RefundParentRef>>()
    private val byExternalId = LinkedHashMap<String, MutableList<RefundParentRef>>()
    private val nonExpenseUids = HashSet<String>()

    fun recordNonExpenseUid(uid: String) {
        if (uid.isNotBlank()) nonExpenseUids += uid
    }

    fun hasNonExpenseUid(uid: String): Boolean = uid in nonExpenseUids

    fun register(
        uid: String,
        externalTxId: String?,
        identities: List<TransactionIdentity>,
        parents: List<RefundParentRef>,
    ) {
        if (parents.isEmpty()) return
        byUid.putIfAbsent(uid, parents)
        for (id in TransactionIdentities.dedupIdentities(identities)) {
            val canonical = TransactionIdentity(TransactionIdentities.canonicalScope(id.scope), id.value)
            addUnique(byIdentity.getOrPut(canonical) { ArrayList(2) }, parents)
        }
        externalTxId?.trim()?.ifBlank { null }?.let { extId ->
            addUnique(byExternalId.getOrPut(extId) { ArrayList(2) }, parents)
        }
    }

    fun registerPersisted(
        rowUid: String,
        tx: Transaction,
        identities: List<TransactionIdentity>,
    ) {
        val dedupIds = TransactionIdentities.dedupIdentities(identities)
        val scopes = dedupIds.mapTo(LinkedHashSet()) { TransactionIdentities.canonicalScope(it.scope) }
        val refList = listOf(RefundParentRef.Persisted(tx, scopes))
        register(rowUid, tx.externalTxId, dedupIds, refList)
        if (tx.uid != rowUid) {
            byUid.putIfAbsent(tx.uid, refList)
        }
    }

    fun findByUid(uid: String): List<RefundParentRef> = byUid[uid].orEmpty()

    fun findByCanonicalScope(canonicalScope: String, value: String): List<RefundParentRef> =
        byIdentity[TransactionIdentity(canonicalScope, value)].orEmpty()

    fun findByExternalId(externalTxId: String): List<RefundParentRef> =
        byExternalId[externalTxId].orEmpty()

    private fun addUnique(target: MutableList<RefundParentRef>, incoming: List<RefundParentRef>) {
        for (ref in incoming) {
            if (target.none { it.key == ref.key }) target += ref
        }
    }
}

/**
 * Single source of truth for refund-to-parent expense resolution across import preview and commit.
 *
 * - When `row.refundOfUid` is non-blank: strictly resolves ONLY via verified same-batch UID mapping
 *   or exact `txRepo.getByUid(parentUid)` root EXPENSE (never falling back to `externalTxId` or
 *   underscore-prefix matching).
 * - When `row.refundOfUid` is null (legacy QingJian CSV / Alipay / WeChat CSV-XLSX): prefers scoped
 *   identity lookup, enforces source/scope compatibility and unambiguous single-parent matching,
 *   and restricts underscore-prefix stripping to Alipay-scoped composite IDs without separate refund ID.
 */
internal object ImportRefundParentResolver {
    private sealed class LookupStepResult {
        data class Found(val parents: List<RefundParentRef>) : LookupStepResult()
        data object Ambiguous : LookupStepResult()
        data object None : LookupStepResult()
    }

    fun newParentIndex(): RefundParentIndex = RefundParentIndex()

    /** Commit-time parent expense lookup sharing [resolveRefundParent] with preview. */
    suspend fun findParentExpenseForRefund(
        row: ImportPreviewRow,
        ledgerId: Long,
        parentIndex: RefundParentIndex,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort?,
    ): Transaction? {
        val result = resolveRefundParent(
            row = row,
            targetLedgerId = ledgerId,
            parentIndex = parentIndex,
            txRepo = txRepo,
            identityRepo = identityRepo,
        )
        val matched = (result as? RefundParentLookupResult.Matched)?.parents ?: return null
        return (matched.singleOrNull() as? RefundParentRef.Persisted)?.tx
    }

    suspend fun resolveRefundParent(
        row: ImportPreviewRow,
        targetLedgerId: Long?,
        parentIndex: RefundParentIndex,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort?,
    ): RefundParentLookupResult {
        fun isRootExpense(tx: Transaction): Boolean =
            tx.type == TransactionKind.EXPENSE && tx.refundOfId == null

        fun isEligiblePersisted(tx: Transaction): Boolean =
            isRootExpense(tx) && (targetLedgerId == null || tx.ledgerId == targetLedgerId)

        fun filterEligible(refs: List<RefundParentRef>): List<RefundParentRef> =
            refs.filter { ref ->
                when (ref) {
                    is RefundParentRef.Persisted -> isEligiblePersisted(ref.tx)
                    is RefundParentRef.BatchOnly -> targetLedgerId == null
                }
            }.distinctBy { it.key }

        // Branch A: explicit refundOfUid -> exact verified match ONLY; never fall back to externalTxId or prefix.
        val parentUid = row.refundOfUid?.trim()?.ifBlank { null }
        if (parentUid != null) {
            val fromBatch = filterEligible(parentIndex.findByUid(parentUid))
            if (fromBatch.isNotEmpty()) {
                return when (val checked = resolveUnambiguous(fromBatch, targetLedgerId)) {
                    is LookupStepResult.Found -> RefundParentLookupResult.Matched(checked.parents)
                    LookupStepResult.Ambiguous, LookupStepResult.None ->
                        RefundParentLookupResult.ExplicitParentMissing(parentUid, nonExpenseFound = false)
                }
            }
            val existingByUid = txRepo.getByUid(parentUid)
            if (existingByUid != null) {
                return if (isEligiblePersisted(existingByUid)) {
                    RefundParentLookupResult.Matched(listOf(RefundParentRef.Persisted(existingByUid)))
                } else {
                    RefundParentLookupResult.ExplicitParentMissing(
                        parentUid = parentUid,
                        nonExpenseFound = !isRootExpense(existingByUid),
                    )
                }
            }
            return RefundParentLookupResult.ExplicitParentMissing(
                parentUid = parentUid,
                nonExpenseFound = parentIndex.hasNonExpenseUid(parentUid),
            )
        }

        // Branch B: legacy null-refundOfUid formats -> scoped identity first, then source-compatible unambiguous externalTxId.
        val rawId = row.externalTxId?.trim()?.ifBlank { null } ?: return RefundParentLookupResult.Unmatched
        val rowScope = resolveCanonicalScope(row.source, row.origin, row.occurredAtMs)
        val rowOriginNorm = normalizeOrigin(row.origin)
        val explicitRefundId = row.externalRefundId?.trim()?.ifBlank { null }

        suspend fun lookupCandidate(candidateId: String): LookupStepResult {
            if (rowScope != null) {
                val scopedMatches = LinkedHashMap<String, RefundParentRef>()
                for (ref in filterEligible(parentIndex.findByCanonicalScope(rowScope, candidateId))) {
                    scopedMatches.putIfAbsent(ref.key, ref)
                }
                if (identityRepo != null) {
                    for (lookupScope in TransactionIdentities.lookupScopes(rowScope)) {
                        val txId = identityRepo.findTransactionIdByIdentity(lookupScope, candidateId) ?: continue
                        val tx = txRepo.getById(txId)?.takeIf(::isEligiblePersisted) ?: continue
                        val ref = RefundParentRef.Persisted(tx, setOf(rowScope))
                        scopedMatches.putIfAbsent(ref.key, ref)
                    }
                }
                when (val scopedRes = resolveUnambiguous(scopedMatches.values.toList(), targetLedgerId)) {
                    is LookupStepResult.Found -> return scopedRes
                    LookupStepResult.Ambiguous -> return LookupStepResult.Ambiguous
                    LookupStepResult.None -> Unit
                }
            }

            val extMatches = LinkedHashMap<String, RefundParentRef>()
            for (ref in filterEligible(parentIndex.findByExternalId(candidateId))) {
                val enriched = enrichParentScopes(ref, identityRepo)
                if (isSourceCompatible(rowScope, rowOriginNorm, enriched)) {
                    extMatches.putIfAbsent(enriched.key, enriched)
                }
            }
            for (tx in txRepo.findByExternalTxId(candidateId)) {
                if (!isEligiblePersisted(tx)) continue
                val key = "db:${tx.id}"
                if (key in extMatches) continue
                val enriched = enrichParentScopes(RefundParentRef.Persisted(tx), identityRepo)
                if (isSourceCompatible(rowScope, rowOriginNorm, enriched)) {
                    extMatches[key] = enriched
                }
            }
            return resolveUnambiguous(extMatches.values.toList(), targetLedgerId)
        }

        when (val exactRes = lookupCandidate(rawId)) {
            is LookupStepResult.Found -> return RefundParentLookupResult.Matched(exactRes.parents)
            LookupStepResult.Ambiguous -> return RefundParentLookupResult.Unmatched
            LookupStepResult.None -> Unit
        }

        val allowUnderscorePrefix = rowScope == "alipay" &&
            (explicitRefundId == null || explicitRefundId == rawId) &&
            '_' in rawId
        if (allowUnderscorePrefix) {
            val prefix = rawId.substringBeforeLast('_').trim()
            val suffix = rawId.substringAfterLast('_').trim()
            if (prefix.length >= 4 && suffix.isNotEmpty() && prefix != rawId) {
                val prefixRes = lookupCandidate(prefix)
                if (prefixRes is LookupStepResult.Found) {
                    return RefundParentLookupResult.Matched(prefixRes.parents)
                }
            }
        }
        return RefundParentLookupResult.Unmatched
    }

    fun formatMissingExplicitParentError(
        refundUid: String,
        missing: RefundParentLookupResult.ExplicitParentMissing,
    ): String = if (missing.nonExpenseFound) {
        "退款账单（UID：$refundUid）指定的关联原单（UID：${missing.parentUid}）不是有效支出账单，已跳过"
    } else {
        "退款账单（UID：$refundUid）指定的关联原单（UID：${missing.parentUid}）不存在，请先导入原支出账单"
    }

    private fun resolveUnambiguous(
        candidates: List<RefundParentRef>,
        targetLedgerId: Long?,
    ): LookupStepResult {
        if (candidates.isEmpty()) return LookupStepResult.None
        if (targetLedgerId != null) {
            return if (candidates.size == 1) LookupStepResult.Found(candidates) else LookupStepResult.Ambiguous
        }
        val batchOnly = candidates.filterIsInstance<RefundParentRef.BatchOnly>()
        if (batchOnly.size > 1) return LookupStepResult.Ambiguous
        val unambiguousPersisted = candidates.filterIsInstance<RefundParentRef.Persisted>()
            .groupBy { it.tx.ledgerId }
            .values
            .filter { it.size == 1 }
            .map { it.single() }
        val combined = batchOnly + unambiguousPersisted
        return if (combined.isEmpty()) LookupStepResult.Ambiguous else LookupStepResult.Found(combined)
    }

    private suspend fun enrichParentScopes(
        ref: RefundParentRef,
        identityRepo: IdentityRepositoryPort?,
    ): RefundParentRef {
        if (ref !is RefundParentRef.Persisted || identityRepo == null) return ref
        val persistedScopes = TransactionIdentities.dedupIdentities(identityRepo.getByTransactionId(ref.tx.id))
            .mapTo(LinkedHashSet()) { TransactionIdentities.canonicalScope(it.scope) }
        return if (persistedScopes.isEmpty()) ref else ref.copy(knownScopes = ref.knownScopes + persistedScopes)
    }

    private fun isSourceCompatible(
        rowScope: String?,
        rowOriginNorm: String?,
        parent: RefundParentRef,
    ): Boolean {
        val parentScopes = buildSet {
            resolveCanonicalScope(parent.source, parent.origin, parent.occurredAtMs)?.let(::add)
            addAll(parent.knownScopes)
        }
        val parentOriginNorm = normalizeOrigin(parent.origin)
        return when {
            rowScope != null && parentScopes.isNotEmpty() -> rowScope in parentScopes
            rowScope != null -> parentOriginNorm == null
            parentScopes.isNotEmpty() -> rowOriginNorm == null
            rowOriginNorm != null && parentOriginNorm != null -> rowOriginNorm == parentOriginNorm
            else -> true
        }
    }

    private fun resolveCanonicalScope(source: Source, origin: String, occurredAtMs: Long): String? =
        DuplicateDetector.identityScope(Capture(source, origin, "", occurredAtMs))
            ?.let(TransactionIdentities::canonicalScope)

    private fun normalizeOrigin(origin: String): String? =
        origin.trim().lowercase(Locale.ROOT).ifBlank { null }
}
