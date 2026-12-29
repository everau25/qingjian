/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.CsvImportParsers
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real-SQLite (Room + Robolectric NATIVE SQLite) end-to-end regression tests for R16:
 * Export QingJian CSV from Source SQLite -> import into fresh empty Target SQLite at a later
 * fixture clock & different timezone -> re-export from Target SQLite -> assert BOTH `时间ISO`
 * and `录入时间ISO` preserve exact millisecond epoch timestamps across all 4 kinds and DST.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CsvRecordedAtEndToEndR2Test {

    private companion object {
        val dbSeq = AtomicInteger(0)
    }

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val utc: ZoneId = ZoneId.of("UTC")
    private val newYork: ZoneId = ZoneId.of("America/New_York")

    private class MutableTestClock(
        private var nowMs: Long,
        private var zone: ZoneId,
    ) : ClockPort {
        fun setNow(epochMs: Long) {
            nowMs = epochMs
        }

        override fun nowMillis(): Long = nowMs

        override fun today(zoneId: ZoneId): LocalDate =
            Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()

        override fun zoneId(): ZoneId = zone

        override fun elapsedRealtimeMs(): Long = 10_000L
    }

    private class FakePreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    private data class SqliteFixture(
        val layer: QingJianDataLayer,
        val clock: MutableTestClock,
        val ledgerId: Long,
        val expenseCatId: Long,
        val incomeCatId: Long,
        val wechatAccId: Long,
        val cardAccId: Long,
    )

    private fun withSqliteFixture(
        initialNowMs: Long,
        zone: ZoneId,
        seedAccounts: Boolean = true,
        block: suspend (SqliteFixture) -> Unit,
    ) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_r16_recorded_at_${System.nanoTime()}_$seq.db"
        val workDir = File(context.cacheDir, "r16_work_$seq").apply { mkdirs() }
        val cacheDir = File(workDir, "task_imgs").apply { mkdirs() }
        val diagDir = File(workDir, "diag").apply { mkdirs() }
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = QingJianDatabase.open(context, dbName = dbName)
        try {
            runBlocking {
                val clock = MutableTestClock(initialNowMs, zone)
                val dataStore = FakePreferencesDataStore()
                val prefsRepo = AppPreferencesRepository(dataStore = dataStore, scope = prefsScope)
                val layer = QingJianDataLayer(
                    database = db,
                    preferencesRepository = prefsRepo,
                    appLockRepository = DataStoreAppLockRepository(dataStore),
                    alarmScheduler = AlarmScheduler(context),
                    diagnosticExporter = DiagnosticBundleExporter(outputDir = diagDir, clockMs = { clock.nowMillis() }),
                    taskImageStorage = FileTaskImageStorage(cacheDir),
                    clock = clock,
                )
                val ledgerId = layer.ledgerRepository.upsert(
                    Ledger(uid = "l_r16_$seq", name = "日常账本", isDefault = true),
                )
                val expenseCatId = layer.categoryRepository.upsert(
                    Category(uid = "c_exp_$seq", name = "餐饮美食", direction = Direction.EXPENSE, isSystem = true),
                )
                val incomeCatId = layer.categoryRepository.upsert(
                    Category(uid = "c_inc_$seq", name = "工资", direction = Direction.INCOME, isSystem = true),
                )
                val wechatAccId = if (seedAccounts) {
                    layer.accountRepository.upsert(
                        Account(
                            uid = "acc_wx_$seq",
                            name = "微信零钱",
                            nameNormalized = "微信零钱",
                            accountType = AccountType.ASSET,
                            balanceCents = 500_000L,
                        ),
                    )
                } else {
                    0L
                }
                val cardAccId = if (seedAccounts) {
                    layer.accountRepository.upsert(
                        Account(
                            uid = "acc_card_$seq",
                            name = "招商银行",
                            nameNormalized = "招商银行",
                            accountType = AccountType.ASSET,
                            balanceCents = 500_000L,
                        ),
                    )
                } else {
                    0L
                }
                block(
                    SqliteFixture(
                        layer = layer,
                        clock = clock,
                        ledgerId = ledgerId,
                        expenseCatId = expenseCatId,
                        incomeCatId = incomeCatId,
                        wechatAccId = wechatAccId,
                        cardAccId = cardAccId,
                    ),
                )
            }
        } finally {
            prefsScope.cancel()
            db.close()
            context.deleteDatabase(dbName)
            workDir.deleteRecursively()
        }
    }

    private suspend fun exportAllCsvBytes(layer: QingJianDataLayer, zone: ZoneId): ByteArray {
        val rows = DataBackupImportActions.buildCsvExportRows(
            txs = layer.transactionRepository.getAll(),
            ledgersById = layer.ledgerRepository.getAll().associateBy { it.id },
            accountsById = layer.accountRepository.getAll(includeArchived = true).associateBy { it.id },
            catsById = layer.categoryRepository.getAll(includeArchived = true).associateBy { it.id },
        )
        return CsvExporter.exportToBytes(rows, zone)
    }

    private fun parseIsoColumnsByUid(csvBytes: ByteArray): Map<String, Pair<Long, Long>> {
        val text = csvBytes.toString(Charsets.UTF_8).removePrefix(CsvCodecSupport.UTF8_BOM)
        val rows = CsvCodecSupport.parseRfc4180Rows(text)
        val header = rows.first()
        val uidIdx = header.indexOf("账单UID")
        val occurredIsoIdx = header.indexOf("时间ISO")
        val recordedIsoIdx = header.indexOf("录入时间ISO")
        return rows.drop(1).associate { row ->
            val uid = CsvCodecSupport.unescapeCell(row[uidIdx])
            val occurredMs = CsvCodecSupport.parseIsoOffsetTimestamp(CsvCodecSupport.unescapeCell(row[occurredIsoIdx]))
            val recordedMs = CsvCodecSupport.parseIsoOffsetTimestamp(CsvCodecSupport.unescapeCell(row[recordedIsoIdx]))
            uid to (occurredMs to recordedMs)
        }
    }

    @Test
    fun `R16 real SQLite export, import into empty ledger, and re-export preserve both occurredAt and recordedAt ISO epoch ms`() {
        val expOccurred = ZonedDateTime.of(2025, 1, 1, 0, 10, 5, 123_000_000, shanghai).toInstant().toEpochMilli()
        val expRecorded = expOccurred + 2_333L
        val incOccurred = expOccurred + 1_800_000L + 456L
        val incRecorded = incOccurred + 5_111L
        val trfOccurred = expOccurred + 3_600_000L + 789L
        val trfRecorded = trfOccurred + 4_222L
        val refOccurred = expOccurred + 5_400_000L + 321L
        val refRecorded = refOccurred + 6_543L
        val edtOccurred = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 123_000_000, ZoneOffset.ofHours(-4)).toInstant().toEpochMilli()
        val edtRecorded = ZonedDateTime.of(2026, 11, 1, 1, 35, 10, 456_000_000, ZoneOffset.ofHours(-4)).toInstant().toEpochMilli()
        val estOccurred = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 123_000_000, ZoneOffset.ofHours(-5)).toInstant().toEpochMilli()
        val estRecorded = ZonedDateTime.of(2026, 11, 1, 1, 35, 10, 456_000_000, ZoneOffset.ofHours(-5)).toInstant().toEpochMilli()

        lateinit var firstExportBytes: ByteArray
        lateinit var firstExportIso: Map<String, Pair<Long, Long>>

        // 1. Seed Source SQLite DB with all 4 kinds + DST fall-back pair, then export CSV in Asia/Shanghai.
        withSqliteFixture(initialNowMs = expRecorded, zone = shanghai) { src ->
            src.clock.setNow(expRecorded)
            val expTx = src.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "e2e-r16-exp",
                    ledgerId = src.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 9_000L,
                    categoryId = src.expenseCatId,
                    accountId = src.wechatAccId,
                    merchant = "瑞幸咖啡",
                    note = "主单",
                    occurredAtMs = expOccurred,
                ),
            )
            src.clock.setNow(incRecorded)
            src.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "e2e-r16-inc",
                    ledgerId = src.ledgerId,
                    type = TransactionKind.INCOME,
                    amountCents = 30_000L,
                    categoryId = src.incomeCatId,
                    accountId = src.cardAccId,
                    merchant = "工资发放",
                    occurredAtMs = incOccurred,
                ),
            )
            src.clock.setNow(trfRecorded)
            src.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "e2e-r16-trf",
                    ledgerId = src.ledgerId,
                    type = TransactionKind.TRANSFER,
                    amountCents = 15_000L,
                    accountId = src.cardAccId,
                    toAccountId = src.wechatAccId,
                    note = "转账",
                    occurredAtMs = trfOccurred,
                ),
            )
            src.clock.setNow(refRecorded)
            src.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "e2e-r16-ref",
                    ledgerId = src.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 2_500L,
                    categoryId = src.expenseCatId,
                    accountId = src.wechatAccId,
                    refundOfId = expTx.id,
                    merchant = "瑞幸咖啡",
                    note = "退差价",
                    occurredAtMs = refOccurred,
                ),
            )
            src.clock.setNow(edtRecorded)
            src.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "e2e-r16-edt",
                    ledgerId = src.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 1_200L,
                    categoryId = src.expenseCatId,
                    accountId = src.wechatAccId,
                    merchant = "DST-EDT",
                    occurredAtMs = edtOccurred,
                ),
            )
            src.clock.setNow(estRecorded)
            src.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "e2e-r16-est",
                    ledgerId = src.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2_200L,
                    categoryId = src.expenseCatId,
                    accountId = src.wechatAccId,
                    merchant = "DST-EST",
                    occurredAtMs = estOccurred,
                ),
            )

            firstExportBytes = exportAllCsvBytes(src.layer, shanghai)
            firstExportIso = parseIsoColumnsByUid(firstExportBytes)
        }

        val expectedByUid = mapOf(
            "e2e-r16-exp" to (expOccurred to expRecorded),
            "e2e-r16-inc" to (incOccurred to incRecorded),
            "e2e-r16-trf" to (trfOccurred to trfRecorded),
            "e2e-r16-ref" to (refOccurred to refRecorded),
            "e2e-r16-edt" to (edtOccurred to edtRecorded),
            "e2e-r16-est" to (estOccurred to estRecorded),
        )
        firstExportIso shouldBe expectedByUid

        // 2. Import into a fresh empty Target SQLite DB running in America/New_York at a much later fixture clock,
        //    then re-export in UTC and verify bit-for-bit identical epoch ms for BOTH ISO columns.
        val importClockMs = 1_780_000_000_000L
        withSqliteFixture(initialNowMs = importClockMs, zone = newYork, seedAccounts = false) { dst ->
            val preview = dst.layer.importBillsUseCase.previewStream(
                ByteArrayInputStream(firstExportBytes),
                "qingjian-export.csv",
            )
            preview.format shouldBe ImportBatchFormat.QINGJIAN_CSV
            preview.errorCount shouldBe 0
            preview.rows.size shouldBe 6

            val commit = dst.layer.importBillsUseCase.commit(preview, dst.ledgerId, skipDuplicates = true)
            commit.batch.importedCount shouldBe 6
            commit.linkedRefundCount shouldBe 1

            for ((uid, expectedPair) in expectedByUid) {
                val persisted = dst.layer.transactionRepository.getByUid(uid).shouldNotBeNull()
                persisted.occurredAtMs shouldBe expectedPair.first
                persisted.createdAtMs shouldBe expectedPair.second
                persisted.updatedAtMs shouldBe importClockMs
            }

            val reExportBytes = exportAllCsvBytes(dst.layer, utc)
            val reExportIso = parseIsoColumnsByUid(reExportBytes)
            reExportIso shouldBe firstExportIso

            val reparsed = CsvImportParsers.parseBytes(reExportBytes, utc)
            reparsed.errors.shouldBeEmpty()
            reparsed.rows.associate { it.uid to (it.occurredAtMs to it.recordedAtMs) } shouldBe expectedByUid
        }
    }

    @Test
    fun `R16 real SQLite manual update after CSV import keeps historical createdAtMs intact while advancing updatedAtMs`() {
        val occurredMs = 1_735_704_000_123L
        val recordedMs = 1_735_704_002_456L
        val importClockMs = 1_780_000_000_000L
        val editClockMs = importClockMs + 60_000L

        val csvBytes = CsvExporter.exportToBytes(
            rows = listOf(
                CsvExportRow(
                    uid = "e2e-r16-edit-keep",
                    occurredAtMs = occurredMs,
                    kind = TransactionKind.EXPENSE,
                    amountCents = 4_500L,
                    category = "餐饮美食",
                    accountName = "微信零钱",
                    merchant = "原商户",
                    note = "原备注",
                    recordedAtMs = recordedMs,
                ),
            ),
            zoneId = shanghai,
        )

        withSqliteFixture(initialNowMs = importClockMs, zone = shanghai) { dst ->
            val preview = dst.layer.importBillsUseCase.previewStream(ByteArrayInputStream(csvBytes), "one.csv")
            dst.layer.importBillsUseCase.commit(preview, dst.ledgerId, skipDuplicates = true).batch.importedCount shouldBe 1

            val imported = dst.layer.transactionRepository.getByUid("e2e-r16-edit-keep").shouldNotBeNull()
            imported.createdAtMs shouldBe recordedMs
            imported.updatedAtMs shouldBe importClockMs

            dst.clock.setNow(editClockMs)
            val edited = dst.layer.commitTransactionUseCase.update(
                imported.id,
                TransactionDraft(
                    uid = imported.uid,
                    ledgerId = imported.ledgerId,
                    type = imported.type,
                    amountCents = imported.amountCents,
                    categoryId = imported.categoryId,
                    accountId = imported.accountId,
                    merchant = imported.merchant,
                    note = "修改后的备注",
                    occurredAtMs = imported.occurredAtMs,
                    reviewState = TransactionReviewState.POSTED,
                ),
            )
            edited.createdAtMs shouldBe recordedMs
            edited.updatedAtMs shouldBe editClockMs
        }
    }
}
