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
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvImportFormat
import com.evenau25.qingjian.core.bookkeeping.CsvImportParsers
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.ImportPreview
import com.evenau25.qingjian.domain.model.ImportPreviewRow
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import java.security.MessageDigest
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
        val sha256 = sha256Hex(bytes)
        return if (looksLikeJson(bytes, fileName)) {
            previewJson(bytes, fileName, sha256, txRepo, identityRepo)
        } else {
            previewCsv(bytes, fileName, sha256, zoneId, txRepo, identityRepo)
        }
    }

    suspend fun isDuplicateRow(
        uid: String,
        identities: List<TransactionIdentity>,
        seenUids: Set<String>,
        seenIdentities: Set<TransactionIdentity>,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): Boolean {
        if (uid in seenUids || txRepo.getByUid(uid) != null) return true
        for (id in identities) {
            if (id in seenIdentities) return true
            if (identityRepo.findTransactionIdByIdentity(id.scope, id.value) != null) return true
        }
        return false
    }

    suspend fun findParentExpenseForRefund(
        row: ImportPreviewRow,
        importedByExternalId: Map<String, Transaction>,
        txRepo: TransactionRepositoryPort,
    ): Transaction? {
        val rawId = row.externalTxId?.trim()?.ifBlank { null } ?: return null
        val candidates = linkedSetOf(rawId, rawId.substringBefore('_')).filter { it.isNotBlank() }
        for (candidateId in candidates) {
            importedByExternalId[candidateId]
                ?.takeIf { it.type == TransactionKind.EXPENSE && it.refundOfId == null }
                ?.let { return it }
            txRepo.findByExternalTxId(candidateId)
                .firstOrNull { it.type == TransactionKind.EXPENSE && it.refundOfId == null }
                ?.let { return it }
        }
        return null
    }

    fun buildScopedIdentities(row: ImportPreviewRow): List<TransactionIdentity> {
        val txId = row.externalTxId?.trim()?.ifBlank { null } ?: return emptyList()
        val scope = DuplicateDetector.identityScope(Capture(row.source, row.origin, "", row.occurredAtMs))
            ?: return emptyList()
        val id = TransactionIdentity(scope, txId)
        return if (TransactionIdentities.valid(id)) listOf(id) else emptyList()
    }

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
            CsvImportFormat.LEGACY_YIPU -> ImportBatchFormat.YIPU_CSV
            CsvImportFormat.WECHAT_OFFICIAL -> ImportBatchFormat.WECHAT_CSV
            CsvImportFormat.ALIPAY_OFFICIAL -> ImportBatchFormat.ALIPAY_CSV
            CsvImportFormat.QIANJI_V10 -> ImportBatchFormat.QIANJI_CSV
        }
        val seenUids = HashSet<String>()
        val seenIdentities = HashSet<TransactionIdentity>()
        var dupCount = 0
        val rows = result.rows.map { row ->
            val previewRow = ImportPreviewRow(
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
            )
            val ids = buildScopedIdentities(previewRow)
            val dup = isDuplicateRow(previewRow.uid, ids, seenUids, seenIdentities, txRepo, identityRepo)
            if (dup) {
                dupCount += 1
            } else {
                seenUids += previewRow.uid
                seenIdentities += ids
            }
            previewRow.copy(isDuplicate = dup)
        }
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
        val rawText = bytes.toString(Charsets.UTF_8)
        val decoded = PlainBackupCodec.decode(rawText)
        val snapshot = decoded.snapshot
        val format = when (decoded) {
            is DecodedBackup.LegacyYipu -> ImportBatchFormat.YIPU_BACKUP_JSON
            is DecodedBackup.QingJian -> ImportBatchFormat.QINGJIAN_BACKUP_JSON
        }
        val accountsById = snapshot.accounts.associateBy { it.id }
        val seenUids = HashSet<String>()
        val seenIdentities = HashSet<TransactionIdentity>()
        var dupCount = 0
        val rows = snapshot.transactions.map { tx ->
            val previewRow = ImportPreviewRow(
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
            )
            val ids = (snapshot.transactionIdentities[tx.uid].orEmpty() + buildScopedIdentities(previewRow)).distinct()
            val dup = isDuplicateRow(previewRow.uid, ids, seenUids, seenIdentities, txRepo, identityRepo)
            if (dup) {
                dupCount += 1
            } else {
                seenUids += previewRow.uid
                seenIdentities += ids
            }
            previewRow.copy(isDuplicate = dup)
        }
        return ImportPreview(
            format = format,
            fileName = fileName,
            fileSha256 = sha256,
            totalRows = snapshot.transactions.size,
            rows = rows,
            duplicateCount = dupCount,
            errorMessages = emptyList(),
            legacySnapshot = snapshot,
        )
    }

    private fun looksLikeJson(bytes: ByteArray, fileName: String): Boolean {
        if (fileName.endsWith(".json", ignoreCase = true)) return true
        val prefix = bytes.copyOfRange(0, minOf(bytes.size, 64)).toString(Charsets.UTF_8)
            .removePrefix(CsvCodecSupport.UTF8_BOM)
            .trimStart()
        return prefix.startsWith("{")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
