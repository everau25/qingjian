/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data

import android.content.Context
import android.os.SystemClock
import com.evenau25.qingjian.BuildConfig
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.alarm.RecurringRuleReceiver
import com.evenau25.qingjian.data.db.DatabaseSeeder
import com.evenau25.qingjian.data.db.DbOpenDecision
import com.evenau25.qingjian.data.db.PreUpgradeDbGuard
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.data.repo.RoomAccountRepository
import com.evenau25.qingjian.data.repo.RoomBudgetRepository
import com.evenau25.qingjian.data.repo.RoomCaptureEventRepository
import com.evenau25.qingjian.data.repo.RoomCategoryRepository
import com.evenau25.qingjian.data.repo.RoomChannelDefaultRepository
import com.evenau25.qingjian.data.repo.RoomDiagnosticRepository
import com.evenau25.qingjian.data.repo.RoomIdentityRepository
import com.evenau25.qingjian.data.repo.RoomImportBatchRepository
import com.evenau25.qingjian.data.repo.RoomLedgerRepository
import com.evenau25.qingjian.data.repo.RoomMerchantRuleRepository
import com.evenau25.qingjian.data.repo.RoomRecognitionTaskPort
import com.evenau25.qingjian.data.repo.RoomRecurringRepository
import com.evenau25.qingjian.data.repo.RoomTransactionRepository
import com.evenau25.qingjian.data.repo.RoomTransactionRunner
import com.evenau25.qingjian.data.repo.RoomTrashedTransactionRepository
import com.evenau25.qingjian.data.repo.TaskImageStorage
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import com.evenau25.qingjian.domain.usecase.BackupRestoreUseCase
import com.evenau25.qingjian.domain.usecase.CapturePipelineUseCase
import com.evenau25.qingjian.domain.usecase.CommitTransactionUseCase
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import com.evenau25.qingjian.domain.usecase.ImportBillsUseCase
import com.evenau25.qingjian.domain.usecase.LedgerManagementUseCase
import com.evenau25.qingjian.domain.usecase.ReconcileAccountUseCase
import com.evenau25.qingjian.domain.usecase.RunRecurringUseCase
import com.evenau25.qingjian.domain.util.runSuspendCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** Android wall + monotonic clock implementation backed by [SystemClock.elapsedRealtime]. */
object AndroidClockPort : ClockPort {
    override fun nowMillis(): Long = System.currentTimeMillis()
    override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(nowMillis()).atZone(zoneId).toLocalDate()
    override fun zoneId(): ZoneId = ZoneId.systemDefault()
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
}

/** Result of opening the Room-backed data graph through [PreUpgradeDbGuard]. */
sealed class DataOpenResult {
    data object Opening : DataOpenResult()

    data class Ready(
        val data: QingJianDataLayer,
        val preUpgradeSnapshot: File?,
    ) : DataOpenResult()

    data class DowngradeBlocked(
        val installedDbVersion: Int,
        val existingDbVersion: Int,
    ) : DataOpenResult()

    data class BackupFailed(
        val reason: String,
    ) : DataOpenResult()
}

/**
 * Shared offline data/domain/alarm/diagnostic container instantiated once by `QingJianApp`.
 * Keeps dependency wiring concise without reflection or annotation-based DI frameworks.
 */
class QingJianDataLayer(
    val database: QingJianDatabase,
    val preferencesRepository: AppPreferencesRepository,
    val appLockRepository: DataStoreAppLockRepository,
    val alarmScheduler: AlarmScheduler,
    val diagnosticExporter: DiagnosticBundleExporter,
    val taskImageStorage: TaskImageStorage,
    val clock: ClockPort = AndroidClockPort,
    private val dbGuard: PreUpgradeDbGuard? = null,
    private val appVersionCode: Int = BuildConfig.VERSION_CODE,
    val captureGenerationPort: CaptureGenerationPort = CaptureGenerationPort.Unfenced,
) {
    val txRunner = RoomTransactionRunner(database)
    val ledgerRepository = RoomLedgerRepository(database)
    val accountRepository = RoomAccountRepository(database)
    val categoryRepository = RoomCategoryRepository(database)
    val transactionRepository = RoomTransactionRepository(database)
    val budgetRepository = RoomBudgetRepository(database)
    val recurringRepository = RoomRecurringRepository(database)
    val importBatchRepository = RoomImportBatchRepository(database)
    val channelDefaultRepository = RoomChannelDefaultRepository(database)
    val identityRepository = RoomIdentityRepository(database)
    val captureEventRepository = RoomCaptureEventRepository(database)
    val diagnosticRepository = RoomDiagnosticRepository(database)
    val merchantRuleRepository = RoomMerchantRuleRepository(database)
    val trashedTransactionRepository = RoomTrashedTransactionRepository(database)
    val recognitionTaskPort = RoomRecognitionTaskPort(database, taskImageStorage, clock = clock)

    val commitTransactionUseCase = CommitTransactionUseCase(
        txRunner = txRunner,
        ledgerRepo = ledgerRepository,
        accountRepo = accountRepository,
        txRepo = transactionRepository,
        identityRepo = identityRepository,
        clock = clock,
        categoryRepo = categoryRepository,
    )
    val reconcileAccountUseCase = ReconcileAccountUseCase(
        txRunner = txRunner,
        accountRepo = accountRepository,
        ledgerRepo = ledgerRepository,
        categoryRepo = categoryRepository,
        commitTransaction = commitTransactionUseCase,
        clock = clock,
    )
    val computeStatsUseCase = ComputeStatsUseCase(
        txRepo = transactionRepository,
        categoryRepo = categoryRepository,
        budgetRepo = budgetRepository,
        clock = clock,
    )
    val runRecurringUseCase = RunRecurringUseCase(
        txRunner = txRunner,
        recurringRepo = recurringRepository,
        txRepo = transactionRepository,
        commitTransaction = commitTransactionUseCase,
        clock = clock,
        accountRepo = accountRepository,
    )
    val importBillsUseCase = ImportBillsUseCase(
        txRunner = txRunner,
        ledgerRepo = ledgerRepository,
        accountRepo = accountRepository,
        categoryRepo = categoryRepository,
        txRepo = transactionRepository,
        identityRepo = identityRepository,
        importBatchRepo = importBatchRepository,
        commitTransaction = commitTransactionUseCase,
        clock = clock,
    )
    val backupRestoreUseCase = BackupRestoreUseCase(
        txRunner = txRunner,
        ledgerRepo = ledgerRepository,
        accountRepo = accountRepository,
        categoryRepo = categoryRepository,
        channelDefaultRepo = channelDefaultRepository,
        budgetRepo = budgetRepository,
        recurringRepo = recurringRepository,
        txRepo = transactionRepository,
        identityRepo = identityRepository,
        clock = clock,
        merchantRuleRepo = merchantRuleRepository,
        importBatchRepo = importBatchRepository,
        captureEventRepo = captureEventRepository,
        clearRecognitionTasks = { database.recognitionTaskDao().clearAll() },
        clearTrashedTransactions = { database.trashedTransactionDao().clearAll() },
    )
    val appLockUseCase = AppLockUseCase(repo = appLockRepository, clock = clock)
    val capturePipelineUseCase = CapturePipelineUseCase(
        txRunner = txRunner,
        ledgerRepo = ledgerRepository,
        accountRepo = accountRepository,
        categoryRepo = categoryRepository,
        channelDefaultRepo = channelDefaultRepository,
        txRepo = transactionRepository,
        identityRepo = identityRepository,
        captureEventRepo = captureEventRepository,
        commitTransaction = commitTransactionUseCase,
        clock = clock,
        merchantRuleRepo = merchantRuleRepository,
        trashRepo = trashedTransactionRepository,
        captureGenerationPort = captureGenerationPort,
    )
    val ledgerManagementUseCase = LedgerManagementUseCase(
        txRunner = txRunner,
        ledgerRepo = ledgerRepository,
        accountRepo = accountRepository,
        categoryRepo = categoryRepository,
        channelDefaultRepo = channelDefaultRepository,
        txRepo = transactionRepository,
        budgetRepo = budgetRepository,
        recurringRepo = recurringRepository,
        merchantRuleRepo = merchantRuleRepository,
        commitTransaction = commitTransactionUseCase,
        capturePipeline = capturePipelineUseCase,
        clock = clock,
        identityRepo = identityRepository,
        importBatchRepo = importBatchRepository,
        trashRepo = trashedTransactionRepository,
    )

    /**
     * Runs one-shot startup housekeeping on IO: seeds an empty database, records the opened
     * version metadata (only after Room succeeds), recovers interrupted OCR tasks, purges
     * `capture_events` older than 7 days, runs overdue recurring rules, and reschedules alarms.
     */
    suspend fun runStartupHousekeeping(skipTaskRecovery: Boolean = false) {
        DatabaseSeeder.seedIfEmpty(database, clock)
        withContext(Dispatchers.IO) {
            dbGuard?.recordOpened(QingJianDatabase.SCHEMA_VERSION, appVersionCode)
        }
        if (!skipTaskRecovery) {
            recognitionTaskPort.recoverInterrupted(sessionMinTaskId = null)
        }
        recognitionTaskPort.pruneTerminalTasks(
            cutoffMs = clock.nowMillis() - RECOGNITION_TASK_RETENTION_MS,
            maxRows = RECOGNITION_TASK_MAX_TERMINAL_ROWS,
        )
        captureEventRepository.purgeOlderThan(clock.nowMillis() - CAPTURE_EVENT_RETENTION_MS)
        ledgerManagementUseCase.purgeExpiredTrash()
        val recurringSummary = runRecurringUseCase.runDue()
        if (recurringSummary.failedRules.isNotEmpty()) {
            runSuspendCatching {
                diagnosticRepository.append(
                    DiagnosticEvent(
                        atMs = clock.nowMillis(),
                        channel = "recurring",
                        stage = "startup_run_due",
                        outcome = "partial_failure",
                        detailsJson = RecurringRuleReceiver.formatFailuresJson(recurringSummary.failedRules),
                    ),
                )
            }
        }
        rescheduleAllAlarms(excludedRecurringRuleIds = recurringSummary.failedRuleIds)
    }

    /** Re-registers recurring rule alarms and non-waking root piggyback check from persisted state. */
    suspend fun rescheduleAllAlarms(excludedRecurringRuleIds: Set<Long> = emptySet()) {
        val nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock.nowMillis()), clock.zoneId())
        alarmScheduler.rescheduleRecurring(
            rules = recurringRepository.getAll(),
            nowZdt = nowZdt,
            excludedRuleIds = excludedRecurringRuleIds,
        )
        val prefs = preferencesRepository.current
        val anyCapture = prefs.autoBookkeepingEnabled ||
            (prefs.bankNotifyEnabled && prefs.enabledBankNotifyIds.isNotEmpty())
        if (anyCapture) {
            alarmScheduler.scheduleRootGuardPiggybackCheck()
        } else {
            alarmScheduler.cancelRootGuardPiggybackCheck()
        }
    }

    companion object {
        const val CAPTURE_EVENT_RETENTION_MS: Long = 7L * 24L * 60L * 60L * 1_000L
        const val RECOGNITION_TASK_RETENTION_MS: Long = 30L * 24L * 60L * 60L * 1_000L
        const val RECOGNITION_TASK_MAX_TERMINAL_ROWS: Int = 200

        /** Evaluates [PreUpgradeDbGuard] and opens [QingJianDatabase] strictly when safe. */
        fun openGuarded(
            context: Context,
            preferencesRepository: AppPreferencesRepository,
            taskImageStorage: TaskImageStorage = FileTaskImageStorage(context.applicationContext.cacheDir),
            versionCode: Int = BuildConfig.VERSION_CODE,
            dbName: String = QingJianDatabase.DB_NAME,
            captureGenerationPort: CaptureGenerationPort = CaptureGenerationPort.Unfenced,
        ): DataOpenResult {
            val appContext = context.applicationContext
            val guard = PreUpgradeDbGuard.forContext(appContext, dbName = dbName)
            return when (val decision = guard.evaluate(QingJianDatabase.SCHEMA_VERSION, versionCode)) {
                is DbOpenDecision.DowngradeBlocked -> DataOpenResult.DowngradeBlocked(
                    installedDbVersion = decision.installedDbVersion,
                    existingDbVersion = decision.existingDbVersion,
                )
                is DbOpenDecision.BackupFailed -> DataOpenResult.BackupFailed(
                    reason = decision.reason,
                )
                is DbOpenDecision.AllowOpen -> {
                    val database = QingJianDatabase.open(appContext, dbName = dbName)
                    val data = QingJianDataLayer(
                        database = database,
                        preferencesRepository = preferencesRepository,
                        appLockRepository = DataStoreAppLockRepository(
                            dataStore = preferencesRepository.dataStore,
                            corruptionRecoveryGate = preferencesRepository.corruptionRecoveryGate,
                        ),
                        alarmScheduler = AlarmScheduler(appContext),
                        diagnosticExporter = DiagnosticBundleExporter.forContext(appContext),
                        taskImageStorage = taskImageStorage,
                        dbGuard = guard,
                        appVersionCode = versionCode,
                        captureGenerationPort = captureGenerationPort,
                    )
                    DataOpenResult.Ready(data = data, preUpgradeSnapshot = decision.snapshotFile)
                }
            }
        }
    }
}
