/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.evenau25.qingjian.BuildConfig
import com.evenau25.qingjian.capture.RestoreCaptureCoordinator
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportAssessment
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.ImportPreview
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.util.runSuspendCatching
import com.evenau25.qingjian.formatSanitizedErrorJson
import com.evenau25.qingjian.ui.add.AddDraftStore
import com.evenau25.qingjian.ui.add.AddSheetDraftStorage
import com.evenau25.qingjian.ui.components.DurableOperationGate
import com.evenau25.qingjian.ui.components.openTruncatingOutputStream
import kotlinx.coroutines.CancellationException
import java.io.OutputStreamWriter
import java.time.ZoneId
import java.util.Locale
import kotlin.math.ceil

/**
 * Non-round-trip CSV export risks already explicitly confirmed by the user before launching SAF.
 * Any newly crossed limit, new overlong field label, increased overlong row count, or newly
 * appearing linked refund on an oversized export triggers fresh confirmation before writing.
 */
internal data class ConfirmedCsvExportRisks(
    val rowLimitConfirmed: Boolean = false,
    val byteLimitConfirmed: Boolean = false,
    val overlongFieldRowCountConfirmed: Int = 0,
    val overlongFieldLabelsConfirmed: Set<String> = emptySet(),
    val linkedRefundsConfirmed: Boolean = false,
) {
    fun covers(assessment: CsvExportAssessment): Boolean {
        if (assessment.isRoundTripSafe) return true
        if (assessment.exceedsRowLimit && !rowLimitConfirmed) return false
        if (assessment.exceedsByteLimit && !byteLimitConfirmed) return false
        if (assessment.hasOverlongFields) {
            if (assessment.overlongFieldRowCount > overlongFieldRowCountConfirmed) return false
            if (!overlongFieldLabelsConfirmed.containsAll(assessment.overlongFieldLabels)) return false
        }
        val exceedsFileLimits = assessment.exceedsRowLimit || assessment.exceedsByteLimit
        if (exceedsFileLimits && assessment.linkedRefundCount > 0 && !linkedRefundsConfirmed) return false
        return true
    }

    companion object {
        val NONE = ConfirmedCsvExportRisks()

        fun from(assessment: CsvExportAssessment): ConfirmedCsvExportRisks = ConfirmedCsvExportRisks(
            rowLimitConfirmed = assessment.exceedsRowLimit,
            byteLimitConfirmed = assessment.exceedsByteLimit,
            overlongFieldRowCountConfirmed = assessment.overlongFieldRowCount,
            overlongFieldLabelsConfirmed = assessment.overlongFieldLabels.toSet(),
            linkedRefundsConfirmed = (assessment.exceedsRowLimit || assessment.exceedsByteLimit) &&
                assessment.linkedRefundCount > 0,
        )
    }
}

/** Pending CSV round-trip warning shown either pre-picker or pre-write with an immutable row snapshot. */
internal sealed interface PendingCsvExportWarning {
    val assessment: CsvExportAssessment

    data class BeforePicker(
        override val assessment: CsvExportAssessment,
    ) : PendingCsvExportWarning

    data class BeforeWrite(
        val uri: Uri,
        val rows: List<CsvExportRow>,
        override val assessment: CsvExportAssessment,
    ) : PendingCsvExportWarning
}

internal sealed interface CsvExportAttemptResult {
    data class Exported(val message: String) : CsvExportAttemptResult
    data class NeedsConfirmation(val pending: PendingCsvExportWarning.BeforeWrite) : CsvExportAttemptResult
}

/**
 * Durable IO helpers and process-lifetime concurrency gate for [DataBackupImportScreen].
 * All output streams explicitly use `"wt"` truncation mode and operate on `applicationContext`
 * inside `applicationScope` so back navigation / rotation never truncates files or leaks UI state.
 */
internal object DataBackupImportActions {
    const val RESTORE_PARTIAL_CLEANUP_MESSAGE: String =
        "恢复已完成，但部分后续清理未完成（建议重试或检查配置）"

    val gate = DurableOperationGate()

    suspend fun exportJsonBackup(appContext: Context, data: QingJianDataLayer, uri: Uri): String {
        val json = data.backupRestoreUseCase.exportJson(BuildConfig.VERSION_NAME)
        appContext.contentResolver.openTruncatingOutputStream(uri)?.use { out ->
            val writer = OutputStreamWriter(out, Charsets.UTF_8)
            writer.write(json)
            writer.flush()
        } ?: error("无法写入所选文件")
        return "已导出明文全量 JSON 备份"
    }

    fun decodeJsonBackup(appContext: Context, uri: Uri): DecodedBackup =
        appContext.contentResolver.openInputStream(uri)?.use { PlainBackupCodec.decodeStream(it) }
            ?: error("无法读取备份文件")

    suspend fun assessCsvExport(
        data: QingJianDataLayer,
        zoneId: ZoneId,
    ): CsvExportAssessment {
        val rows = loadCsvExportRows(data)
        return CsvExporter.assessExport(rows, zoneId)
    }

    /**
     * Loads ONE immutable [CsvExportRow] snapshot and evaluates import round-trip limits BEFORE
     * opening [uri]. Writes immediately only when [confirmedRisks] covers the evaluated assessment;
     * otherwise returns [CsvExportAttemptResult.NeedsConfirmation] without touching [uri].
     */
    suspend fun prepareOrExportCsvBills(
        appContext: Context,
        data: QingJianDataLayer,
        uri: Uri,
        zoneId: ZoneId,
        confirmedRisks: ConfirmedCsvExportRisks = ConfirmedCsvExportRisks.NONE,
    ): CsvExportAttemptResult {
        val rows = loadCsvExportRows(data)
        val assessment = CsvExporter.assessExport(rows, zoneId)
        if (!confirmedRisks.covers(assessment)) {
            return CsvExportAttemptResult.NeedsConfirmation(
                PendingCsvExportWarning.BeforeWrite(
                    uri = uri,
                    rows = rows,
                    assessment = assessment,
                ),
            )
        }
        return CsvExportAttemptResult.Exported(
            writeCsvSnapshot(appContext, uri, rows, zoneId),
        )
    }

    /** Writes an already-snapshotted immutable [rows] list to [uri] in `"wt"` truncation mode. */
    fun writeCsvSnapshot(
        appContext: Context,
        uri: Uri,
        rows: List<CsvExportRow>,
        zoneId: ZoneId,
    ): String {
        val metrics = appContext.contentResolver.openTruncatingOutputStream(uri)?.use { out ->
            CsvExporter.exportStreamingWithMetrics(rows, out, zoneId)
        } ?: error("无法写入 CSV 文件")
        return formatCsvExportResultMessage(metrics)
    }

    suspend fun exportCsvBills(
        appContext: Context,
        data: QingJianDataLayer,
        uri: Uri,
        zoneId: ZoneId,
    ): String {
        val rows = loadCsvExportRows(data)
        return writeCsvSnapshot(appContext, uri, rows, zoneId)
    }

    private suspend fun loadCsvExportRows(data: QingJianDataLayer): List<CsvExportRow> {
        val ledgersById = data.ledgerRepository.getAll().associateBy { it.id }
        val accountsById = data.accountRepository.getAll(includeArchived = true).associateBy { it.id }
        val catsById = data.categoryRepository.getAll(includeArchived = true).associateBy { it.id }
        val txs = data.transactionRepository.getAll()
        return buildCsvExportRows(
            txs = txs,
            ledgersById = ledgersById,
            accountsById = accountsById,
            catsById = catsById,
        )
    }

    internal fun formatCsvExportResultMessage(assessment: CsvExportAssessment): String {
        if (assessment.isRoundTripSafe) {
            return "已导出 ${assessment.rowCount} 笔账单（UTF-8 BOM CSV）"
        }
        val exceedsFileLimits = assessment.exceedsRowLimit || assessment.exceedsByteLimit
        val reasons = buildList {
            if (assessment.exceedsRowLimit) add("${assessment.rowCount} 行超过 ${assessment.maxRows} 行")
            if (assessment.exceedsByteLimit) {
                add("约 ${formatMiB(assessment.utf8ByteSize, roundUp = true)} MB 超过 16 MB")
            }
            if (assessment.hasOverlongFields) {
                add(formatOverlongFieldsBrief(assessment))
            }
        }.joinToString("、")
        val refundSuffix = if (exceedsFileLimits && assessment.linkedRefundCount > 0) {
            "；含 ${assessment.linkedRefundCount} 笔关联退款，手动拆分须将退款与原支出同批或在其后导入"
        } else {
            ""
        }
        val prefix = if (exceedsFileLimits) "超出单文件导入上限" else "含超长字段"
        val impact = if (exceedsFileLimits) {
            "仅供外部查看、无法直接原样导回"
        } else {
            "已保留原文，但超长行无法直接原样导回"
        }
        return "已导出 ${assessment.rowCount} 笔账单（$prefix：$reasons，$impact$refundSuffix）"
    }

    internal fun formatCsvWarningTitle(assessment: CsvExportAssessment): String {
        val exceedsFileLimits = assessment.exceedsRowLimit || assessment.exceedsByteLimit
        return when {
            exceedsFileLimits && assessment.hasOverlongFields -> "CSV 超出导入上限且含超长字段"
            assessment.hasOverlongFields -> "CSV 含超长字段，无法直接原样导回"
            else -> "CSV 超出单文件导入上限"
        }
    }

    internal fun formatCsvWarningConfirmLabel(assessment: CsvExportAssessment): String =
        if (assessment.exceedsRowLimit || assessment.exceedsByteLimit) {
            "仍导出单文件（仅外部查看）"
        } else {
            "仍保留原文导出"
        }

    internal fun formatOversizedCsvWarningText(assessment: CsvExportAssessment): String {
        val sizeText = formatMiB(assessment.utf8ByteSize, roundUp = assessment.exceedsByteLimit)
        val exceedsFileLimits = assessment.exceedsRowLimit || assessment.exceedsByteLimit
        val limitReasons = buildList {
            if (assessment.exceedsRowLimit) add("行数 ${assessment.rowCount} 笔超过 ${assessment.maxRows} 行")
            if (assessment.exceedsByteLimit) add("体积约 $sizeText MB 超过 16 MB")
            if (assessment.hasOverlongFields) add(formatOverlongFieldsBrief(assessment))
        }.joinToString("，且")
        return buildString {
            if (exceedsFileLimits) {
                append("当前待导出账单共 ${assessment.rowCount} 笔（约 $sizeText MB），$limitReasons。")
                append("\n\n青笺记单文件 CSV 导入上限为 50,000 行 / 16 MB。若继续导出单文件，该 CSV 仅供外部表格查看，无法直接原样导回青笺记。")
            } else {
                append("当前待导出账单共 ${assessment.rowCount} 笔，$limitReasons。")
            }
            if (assessment.hasOverlongFields) {
                val fields = assessment.overlongFieldLabels.joinToString("、").ifEmpty { "部分字段" }
                append(
                    "\n\n字段长度限制：青笺记 CSV 导入要求商户 ≤ ${CsvCodecSupport.MAX_MERCHANT_LENGTH} 字、" +
                        "备注 ≤ ${CsvCodecSupport.MAX_NOTE_LENGTH} 字等。本次共有 ${assessment.overlongFieldRowCount} 笔" +
                        "涉及超长字段（$fields）。继续导出将完整保留原始文本（绝不静默截断），但这些超长行在原样导回 CSV 时会被拒收。",
                )
            }
            append("\n\n如需完整备份迁移，可尝试「导出 JSON」全量备份（注意：全量 JSON 亦有 32 MB 单文件上限，超大账本同样可能受限）。")
            if (exceedsFileLimits && assessment.linkedRefundCount > 0) {
                append("\n\n关联退款提醒：当前包含 ${assessment.linkedRefundCount} 笔关联退款。如手动拆分 CSV 后分批导入，务必保证每笔关联退款与对应原支出在同一批次，或在原支出之后导入，否则退款将被跳过。")
            }
        }
    }

    private fun formatOverlongFieldsBrief(assessment: CsvExportAssessment): String {
        val fields = assessment.overlongFieldLabels.joinToString("、")
        return if (fields.isNotEmpty()) {
            "${assessment.overlongFieldRowCount} 笔含超长字段（$fields）"
        } else {
            "${assessment.overlongFieldRowCount} 笔含超长字段"
        }
    }

    private fun formatMiB(bytes: Long, roundUp: Boolean): String {
        val mib = bytes.toDouble() / (1024.0 * 1024.0)
        val display = if (roundUp) ceil(mib * 100.0) / 100.0 else mib
        return String.format(Locale.ROOT, "%.2f", display)
    }

    internal fun buildCsvExportRows(
        txs: List<Transaction>,
        ledgersById: Map<Long, Ledger>,
        accountsById: Map<Long, Account>,
        catsById: Map<Long, Category>,
    ): List<CsvExportRow> {
        val txUidById = txs.associate { it.id to it.uid }
        return txs.map { tx ->
            CsvExportRow(
                uid = tx.uid,
                occurredAtMs = tx.occurredAtMs,
                kind = tx.type,
                amountCents = tx.amountCents,
                category = tx.categoryId?.let { catsById[it]?.name } ?: "其他",
                accountName = tx.accountId?.let { accountsById[it]?.name }.orEmpty(),
                toAccountName = tx.toAccountId?.let { accountsById[it]?.name }.orEmpty(),
                merchant = tx.merchant,
                note = tx.note,
                source = tx.source.toCoreSource(),
                origin = tx.origin,
                transactionId = tx.externalTxId,
                recordedAtMs = tx.createdAtMs,
                timeExplicit = tx.timeExplicit,
                ledgerName = ledgersById[tx.ledgerId]?.name ?: "日常账本",
                externalRefundId = if (tx.type == TransactionKind.REFUND) tx.externalRefundId else null,
                discountCents = tx.discountCents,
                refundOfUid = if (tx.type == TransactionKind.REFUND) tx.refundOfId?.let(txUidById::get) else null,
                reviewState = tx.reviewState.name,
            )
        }
    }

    suspend fun previewImportFile(appContext: Context, data: QingJianDataLayer, uri: Uri): ImportPreview {
        val fileName = queryDisplayName(appContext, uri) ?: "import.csv"
        val input = appContext.contentResolver.openInputStream(uri) ?: error("无法打开所选文件")
        return input.use { stream ->
            data.importBillsUseCase.previewStream(stream, fileName)
        }
    }

    suspend fun restoreBackup(
        data: QingJianDataLayer?,
        decoded: DecodedBackup,
        draftStorage: AddSheetDraftStorage = AddDraftStore,
        restoreCoordinator: RestoreCaptureCoordinator? = null,
        onClearFilters: () -> Unit = {},
        onRefreshUi: () -> Unit = {},
        onPartialCleanupNotice: (String) -> Unit = {},
    ): String {
        val layer = data ?: error("数据库未就绪")
        // Pre-validate & capture prior ledger UIDs strictly outside restore fence & NonCancellable DB commit.
        PlainBackupCodec.validateSnapshot(decoded.snapshot)
        val prefsBefore = layer.preferencesRepository.awaitLoaded()
        val prevActiveUid = prefsBefore.activeLedgerId
            .takeIf { it > 0L }
            ?.let { layer.ledgerRepository.getById(it)?.uid }
        val prevAutoCaptureUid = prefsBefore.autoCaptureLedgerId
            .takeIf { it > 0L }
            ?.let { layer.ledgerRepository.getById(it)?.uid }

        var dbCommitted = false
        var postCleanupCompleted = false
        val cleanupFailures = mutableListOf<String>()

        suspend fun runCleanupStep(step: String, block: suspend () -> Unit) {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Exception) {
                cleanupFailures += step
                runSuspendCatching {
                    layer.diagnosticRepository.append(
                        DiagnosticEvent(
                            atMs = layer.clock.nowMillis(),
                            channel = "backup_restore",
                            stage = step,
                            outcome = "partial_cleanup_error",
                            detailsJson = formatSanitizedErrorJson(error, step),
                        ),
                    )
                }
            }
        }

        suspend fun runPostRestoreCleanup() {
            layer.capturePipelineUseCase.clearInMemoryDedupCaches()
            runCleanupStep("purge_images") { layer.recognitionTaskPort.purgeImagesAfterRestore() }
            runCleanupStep("remap_prefs") {
                remapLedgerPreferencesAfterRestore(
                    preferencesRepository = layer.preferencesRepository,
                    ledgerRepository = layer.ledgerRepository,
                    previousActiveLedgerUid = prevActiveUid,
                    previousAutoCaptureLedgerUid = prevAutoCaptureUid,
                )
            }
            runCleanupStep("reschedule_alarms") { layer.rescheduleAllAlarms() }
            runCleanupStep("clear_transient_ui") {
                clearTransientStateAfterRestore(
                    draftStorage = draftStorage,
                    onClearFilters = onClearFilters,
                    onRefreshUi = onRefreshUi,
                )
            }
            postCleanupCompleted = true
        }

        val summary = try {
            if (restoreCoordinator != null) {
                restoreCoordinator.runFencedRestore(
                    restoreDb = {
                        layer.backupRestoreUseCase.restoreSnapshot(snapshot = decoded.snapshot).also {
                            dbCommitted = true
                        }
                    },
                    postRestoreInsideFence = { runPostRestoreCleanup() },
                )
            } else {
                layer.backupRestoreUseCase.restoreSnapshot(snapshot = decoded.snapshot).also {
                    dbCommitted = true
                    runPostRestoreCleanup()
                }
            }
        } finally {
            if (dbCommitted && !postCleanupCompleted) {
                layer.capturePipelineUseCase.clearInMemoryDedupCaches()
                runSuspendCatching { draftStorage.clear() }
                runSuspendCatching { onPartialCleanupNotice(RESTORE_PARTIAL_CLEANUP_MESSAGE) }
            }
        }
        return if (cleanupFailures.isNotEmpty()) {
            onPartialCleanupNotice(RESTORE_PARTIAL_CLEANUP_MESSAGE)
            RESTORE_PARTIAL_CLEANUP_MESSAGE
        } else {
            "恢复完成：${summary.transactionCount} 笔账单、${summary.accountCount} 个账户"
        }
    }

    /** Clears stale in-memory entry draft and active Home filters once full restore commits. */
    internal fun clearTransientStateAfterRestore(
        draftStorage: AddSheetDraftStorage = AddDraftStore,
        onClearFilters: () -> Unit = {},
        onRefreshUi: () -> Unit = {},
    ) {
        draftStorage.clear()
        onClearFilters()
        onRefreshUi()
    }

    /**
     * Remaps `activeLedgerId` and `autoCaptureLedgerId` after a full backup restore reassigns
     * SQLite AUTOINCREMENT ledger IDs. Matches each previously selected ledger by its stable
     * `uid`, or resets to `0L` (default-ledger fallback) if that UID is absent from the snapshot.
     */
    internal suspend fun remapLedgerPreferencesAfterRestore(
        preferencesRepository: AppPreferencesRepository,
        ledgerRepository: LedgerRepositoryPort,
        previousActiveLedgerUid: String?,
        previousAutoCaptureLedgerUid: String?,
    ) {
        val prefs = preferencesRepository.awaitLoaded()
        val newActiveId = previousActiveLedgerUid
            ?.let { ledgerRepository.getByUid(it)?.id }
            ?: 0L
        if (prefs.activeLedgerId != newActiveId) {
            preferencesRepository.setActiveLedgerId(newActiveId)
        }
        val newAutoCaptureId = previousAutoCaptureLedgerUid
            ?.let { ledgerRepository.getByUid(it)?.id }
            ?: 0L
        if (prefs.autoCaptureLedgerId != newAutoCaptureId) {
            preferencesRepository.setAutoCaptureLedgerId(newAutoCaptureId)
        }
    }

    suspend fun commitImport(data: QingJianDataLayer?, preview: ImportPreview, ledgerId: Long): String {
        val layer = data ?: error("数据库未就绪")
        val res = layer.importBillsUseCase.commit(preview, ledgerId, skipDuplicates = true)
        return "已导入 ${res.batch.importedCount} 笔账单（重复跳过 ${res.batch.duplicateCount}）"
    }

    suspend fun undoBatch(data: QingJianDataLayer?, batchId: Long): String {
        val layer = data ?: error("数据库未就绪")
        val summary = layer.importBillsUseCase.undoBatch(batchId)
        return "已撤销该批次，删除 ${summary.deletedTransactionCount} 笔账单"
    }

    fun formatBatchLabel(format: ImportBatchFormat): String = when (format) {
        ImportBatchFormat.QINGJIAN_CSV -> "青笺记 CSV"
        ImportBatchFormat.WECHAT_CSV -> "微信账单 CSV"
        ImportBatchFormat.ALIPAY_CSV -> "支付宝账单 CSV"
        ImportBatchFormat.QIANJI_CSV -> "钱迹 CSV"
        ImportBatchFormat.QINGJIAN_BACKUP_JSON -> "青笺记 JSON"
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
}
