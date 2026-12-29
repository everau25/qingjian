/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.DuplicateDetector
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.CsvImportFormat
import com.evenau25.qingjian.core.bookkeeping.CsvImportParsers
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.ImportPreview
import com.evenau25.qingjian.domain.model.ImportPreviewRow
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.ZoneId

/**
 * Internal format detection, CSV/JSON preview parsing, duplicate matching, and refund parent lookup
 * shared by [ImportBillsUseCase].
 */
internal object ImportPreviewSupport {
    suspend fun buildPreview(
        bytes: ByteArray,
        fileName: String,
        zoneId: ZoneId,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): ImportPreview {
        val sha256 = ImportStreamReader.sha256Hex(bytes)
        return if (ImportStreamReader.looksLikeJson(bytes, bytes.size, fileName)) {
            previewJson(bytes, fileName, sha256, txRepo, identityRepo)
        } else {
            previewCsv(bytes, fileName, sha256, zoneId, txRepo, identityRepo)
        }
    }

    suspend fun buildPreviewStream(
        input: InputStream,
        fileName: String,
        zoneId: ZoneId,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): ImportPreview = when (val payload = ImportStreamReader.readStreamPayload(input, fileName)) {
        is ImportStreamReader.StreamPayload.Json ->
            buildJsonPreviewFromSnapshot(payload.snapshot, fileName, payload.sha256, txRepo, identityRepo)
        is ImportStreamReader.StreamPayload.Csv ->
            previewCsv(payload.bytes, fileName, payload.sha256, zoneId, txRepo, identityRepo)
    }

    suspend fun isDuplicateRow(
        uid: String,
        identities: List<TransactionIdentity>,
        seenUids: Set<String>,
        seenIdentities: Set<TransactionIdentity>,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): Boolean = ImportRefundDedupMatcher.isDuplicateRow(
        uid = uid,
        identities = identities,
        seenUids = seenUids,
        seenIdentities = seenIdentities,
        txRepo = txRepo,
        identityRepo = identityRepo,
    )

    suspend fun findParentExpenseForRefund(
        row: ImportPreviewRow,
        ledgerId: Long,
        importedByUid: Map<String, Transaction>,
        importedByExternalId: Map<String, Transaction>,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort? = null,
    ): Transaction? {
        fun isMatchingParent(tx: Transaction): Boolean =
            tx.ledgerId == ledgerId && tx.type == TransactionKind.EXPENSE && tx.refundOfId == null

        val parentUid = row.refundOfUid?.trim()?.ifBlank { null }
        if (parentUid != null) {
            importedByUid[parentUid]
                ?.takeIf(::isMatchingParent)
                ?.let { return it }
            val existingByUid = txRepo.getByUid(parentUid)
            if (existingByUid != null) {
                return existingByUid.takeIf(::isMatchingParent)
            }
        }
        val rawId = row.externalTxId?.trim()?.ifBlank { null } ?: return null
        val candidates = linkedSetOf(rawId, rawId.substringBefore('_')).filter { it.isNotBlank() }
        val scope = if (identityRepo != null) {
            DuplicateDetector.identityScope(Capture(row.source, row.origin, "", row.occurredAtMs))
        } else {
            null
        }
        for (candidateId in candidates) {
            importedByExternalId[candidateId]
                ?.takeIf(::isMatchingParent)
                ?.let { return it }
            txRepo.findByExternalTxId(candidateId)
                .firstOrNull(::isMatchingParent)
                ?.let { return it }
            if (identityRepo != null && scope != null) {
                for (lookupScope in TransactionIdentities.lookupScopes(scope)) {
                    val txId = identityRepo.findTransactionIdByIdentity(lookupScope, candidateId) ?: continue
                    txRepo.getById(txId)
                        ?.takeIf(::isMatchingParent)
                        ?.let { return it }
                }
            }
        }
        return null
    }

    suspend fun findExistingExpenseForDuplicate(
        row: ImportPreviewRow,
        ledgerId: Long,
        identities: List<TransactionIdentity>,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): Transaction? {
        fun isMatchingParent(tx: Transaction): Boolean =
            tx.ledgerId == ledgerId && tx.type == TransactionKind.EXPENSE && tx.refundOfId == null

        txRepo.getByUid(row.uid)
            ?.takeIf(::isMatchingParent)
            ?.let { return it }
        for (id in TransactionIdentities.dedupIdentities(identities)) {
            val txId = TransactionIdentities.lookupScopes(id.scope).firstNotNullOfOrNull { scope ->
                identityRepo.findTransactionIdByIdentity(scope, id.value)
            } ?: continue
            txRepo.getById(txId)
                ?.takeIf(::isMatchingParent)
                ?.let { return it }
        }
        return null
    }

    fun resolveRowIdentities(
        row: ImportPreviewRow,
        backupSnapshot: QingJianBackupSnapshot?,
    ): List<TransactionIdentity> = ImportRefundDedupMatcher.resolveRowIdentities(row, backupSnapshot)

    fun buildScopedIdentities(row: ImportPreviewRow): List<TransactionIdentity> =
        ImportRefundDedupMatcher.buildScopedIdentities(row)

    fun resolveEffectiveExternalRefundId(
        row: ImportPreviewRow,
        parentExternalTxId: String?,
    ): String? = ImportRefundDedupMatcher.resolveEffectiveExternalRefundId(row, parentExternalTxId)

    fun resolveDistinctRefundIdKeys(
        row: ImportPreviewRow,
        parentExternalTxId: String?,
    ): Set<String> = ImportRefundDedupMatcher.resolveDistinctRefundIdKeys(row, parentExternalTxId)

    fun resolvePersistedDistinctRefundIdKeys(
        refundTx: Transaction,
        parentExternalTxId: String?,
    ): Set<String> = ImportRefundDedupMatcher.resolvePersistedDistinctRefundIdKeys(refundTx, parentExternalTxId)

    private suspend fun previewCsv(
        bytes: ByteArray,
        fileName: String,
        sha256: String,
        zoneId: ZoneId,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): ImportPreview {
        val result = CsvImportParsers.parseBytes(bytes, zoneId)
        val format = when (result.format) {
            CsvImportFormat.QINGJIAN -> ImportBatchFormat.QINGJIAN_CSV
            CsvImportFormat.WECHAT_OFFICIAL -> ImportBatchFormat.WECHAT_CSV
            CsvImportFormat.ALIPAY_OFFICIAL -> ImportBatchFormat.ALIPAY_CSV
            CsvImportFormat.QIANJI_V10 -> ImportBatchFormat.QIANJI_CSV
        }
        val rawRows = result.rows.map { row ->
            ImportPreviewRow(
                uid = row.uid,
                occurredAtMs = row.occurredAtMs,
                kind = row.kind,
                amountCents = row.amountCents,
                categoryName = row.category,
                accountName = row.accountName,
                toAccountName = row.toAccountName,
                merchant = row.merchant,
                note = row.note,
                source = row.source,
                origin = row.origin,
                externalTxId = row.transactionId,
                recordedAtMs = row.recordedAtMs,
                timeExplicit = row.timeExplicit,
                refund = row.refund,
                refundOfUid = row.refundOfUid,
                externalRefundId = row.externalRefundId,
                discountCents = row.discountCents,
                reviewState = parseReviewState(row.reviewState),
            )
        }
        val (rows, dupCount) = ImportRefundDedupMatcher.evaluatePreviewRows(
            rawRows = rawRows,
            backupSnapshot = null,
            txRepo = txRepo,
            identityRepo = identityRepo,
        )
        return ImportPreview(
            format = format,
            fileName = fileName,
            fileSha256 = sha256,
            totalRows = result.totalDataRows,
            rows = rows,
            duplicateCount = dupCount,
            errorMessages = result.errors.map { "第 ${it.rowNumber} 行：${it.message}" },
        )
    }

    private suspend fun previewJson(
        bytes: ByteArray,
        fileName: String,
        sha256: String,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): ImportPreview {
        val decoded = PlainBackupCodec.decodeStream(ByteArrayInputStream(bytes))
        return buildJsonPreviewFromSnapshot(decoded.snapshot, fileName, sha256, txRepo, identityRepo)
    }

    private suspend fun buildJsonPreviewFromSnapshot(
        snapshot: QingJianBackupSnapshot,
        fileName: String,
        sha256: String,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): ImportPreview {
        val format = ImportBatchFormat.QINGJIAN_BACKUP_JSON
        val accountsById = snapshot.accounts.associateBy { it.id }
        val rawRows = snapshot.transactions.map { tx ->
            ImportPreviewRow(
                uid = tx.uid,
                occurredAtMs = tx.occurredAtMs,
                kind = tx.kind,
                amountCents = tx.amountCents,
                categoryName = tx.categoryName,
                accountName = tx.accountId?.let { accountsById[it]?.name }.orEmpty(),
                toAccountName = tx.toAccountId?.let { accountsById[it]?.name }.orEmpty(),
                merchant = tx.merchant,
                note = tx.note,
                source = tx.source,
                origin = tx.origin,
                externalTxId = tx.transactionId,
                recordedAtMs = tx.recordedAtMs,
                timeExplicit = tx.timeExplicit,
                refund = tx.refund?.let {
                    RefundInfo(it.provider, it.originalAmountCents, it.refundedCents, it.mode, it.refundId)
                },
                refundOfUid = tx.refundOfUid,
                externalRefundId = tx.externalRefundId?.trim()?.ifBlank { null },
                discountCents = if (tx.kind == TransactionKind.EXPENSE) tx.discountCents else 0L,
                reviewState = parseReviewState(tx.reviewState),
            )
        }
        val (rows, dupCount) = ImportRefundDedupMatcher.evaluatePreviewRows(
            rawRows = rawRows,
            backupSnapshot = snapshot,
            txRepo = txRepo,
            identityRepo = identityRepo,
        )
        return ImportPreview(
            format = format,
            fileName = fileName,
            fileSha256 = sha256,
            totalRows = snapshot.transactions.size,
            rows = rows,
            duplicateCount = dupCount,
            errorMessages = emptyList(),
            backupSnapshot = snapshot,
        )
    }

    private fun parseReviewState(raw: String): TransactionReviewState =
        if (raw == TransactionReviewState.REVIEW.name) TransactionReviewState.REVIEW else TransactionReviewState.POSTED
}
