/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportAssessment
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.CsvImportFormat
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
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit & real-SQLite integration tests for CSV export:
 * - `P0-6`: verifies [DataBackupImportActions.buildCsvExportRows] maps each refund's `refundOfId`
 *   to its parent transaction's stable `uid` and preserves `reviewState`.
 * - `B10`: verifies [DataBackupImportActions.exportCsvBills] enforces exact 50,000-row & 16 MiB
 *   UTF-8 boundaries (including multi-byte Chinese & Room DESC linked refunds) with explicit
 *   oversized external-only warnings while import-side guards remain unweakened.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DataBackupCsvExportTest {
    private companion object {
        val dbSeq = AtomicInteger(0)
        const val BASE_TS_MS = 1_750_000_000_000L
    }

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private class FakePreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    private data class ExportTestFixture(
        val context: Context,
        val layer: QingJianDataLayer,
        val ledgerId: Long,
        val categoryId: Long,
        val accountId: Long,
        val workDir: File,
    )

    private fun withExportFixture(block: suspend (ExportTestFixture) -> Unit) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_b10_csv_export_${System.nanoTime()}_$seq.db"
        val workDir = File(context.cacheDir, "b10_csv_work_$seq").apply { mkdirs() }
        val cacheDir = File(workDir, "task_imgs").apply { mkdirs() }
        val diagDir = File(workDir, "diag").apply { mkdirs() }
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = QingJianDatabase.open(context, dbName = dbName)
        try {
            runBlocking {
                val fixedClock = object : ClockPort {
                    override fun nowMillis(): Long = BASE_TS_MS
                    override fun today(zoneId: ZoneId): LocalDate =
                        Instant.ofEpochMilli(BASE_TS_MS).atZone(zoneId).toLocalDate()
                    override fun zoneId(): ZoneId = shanghai
                    override fun elapsedRealtimeMs(): Long = 10_000L
                }
                val dataStore = FakePreferencesDataStore()
                val prefsRepo = AppPreferencesRepository(dataStore = dataStore, scope = prefsScope)
                val layer = QingJianDataLayer(
                    database = db,
                    preferencesRepository = prefsRepo,
                    appLockRepository = DataStoreAppLockRepository(dataStore),
                    alarmScheduler = AlarmScheduler(context),
                    diagnosticExporter = DiagnosticBundleExporter(outputDir = diagDir, clockMs = { BASE_TS_MS }),
                    taskImageStorage = FileTaskImageStorage(cacheDir),
                    clock = fixedClock,
                )
                val ledgerId = layer.ledgerRepository.upsert(
                    Ledger(uid = "l_b10", name = "L", isDefault = true),
                )
                val categoryId = layer.categoryRepository.upsert(
                    Category(uid = "c_b10", name = "食", direction = Direction.EXPENSE, isSystem = true),
                )
                val accountId = layer.accountRepository.upsert(
                    Account(
                        uid = "acc_b10",
                        name = "钱包",
                        nameNormalized = "钱包",
                        accountType = AccountType.ASSET,
                        balanceCents = 1_000_000L,
                    ),
                )
                block(
                    ExportTestFixture(
                        context = context,
                        layer = layer,
                        ledgerId = ledgerId,
                        categoryId = categoryId,
                        accountId = accountId,
                        workDir = workDir,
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

    private fun bulkInsertExpenses(
        db: QingJianDatabase,
        ledgerId: Long,
        categoryId: Long,
        startIndex: Int,
        count: Int,
        uidPrefix: String,
        merchant: String,
        note: String,
        baseTsMs: Long,
    ) {
        val writable = db.openHelper.writableDatabase
        writable.beginTransaction()
        try {
            val stmt = writable.compileStatement(
                """
                INSERT INTO transactions (
                    uid, ledger_id, type, amount_cents, category_id, account_id,
                    to_account_id, account_effect_cents, to_account_effect_cents,
                    refund_of_id, merchant, note, occurred_at_ms, time_explicit,
                    source, origin, external_tx_id, external_refund_id,
                    review_state, duplicate_of_id, recurring_rule_id, recurring_due_day,
                    import_batch_id, created_at_ms, updated_at_ms, discount_cents
                ) VALUES (?, ?, 'EXPENSE', 100, ?, NULL, NULL, 0, 0, NULL, ?, ?, ?, 1, 'MANUAL', '', NULL, NULL, 'POSTED', NULL, NULL, NULL, NULL, ?, ?, 0)
                """.trimIndent(),
            )
            stmt.use { s ->
                for (i in startIndex until (startIndex + count)) {
                    s.clearBindings()
                    s.bindString(1, "$uidPrefix%05d".format(Locale.ROOT, i))
                    s.bindLong(2, ledgerId)
                    s.bindLong(3, categoryId)
                    s.bindString(4, merchant)
                    s.bindString(5, note)
                    val ts = baseTsMs - i.toLong() * 1_000L
                    s.bindLong(6, ts)
                    s.bindLong(7, ts)
                    s.bindLong(8, ts)
                    s.executeInsert()
                }
            }
            writable.setTransactionSuccessful()
        } finally {
            writable.endTransaction()
        }
    }

    @Test
    fun `P0-6 buildCsvExportRows preserves refundOfUid and reviewState across CsvExporter and CsvImportParsers round-trip`() {
        val ledger = Ledger(id = 1L, uid = "ledger_main", name = "日常账本", isDefault = true)
        val wx = Account(id = 10L, uid = "acc_wx", name = "微信零钱", nameNormalized = "微信零钱", accountType = AccountType.ASSET)
        val card = Account(id = 11L, uid = "acc_card", name = "信用花销", nameNormalized = "信用花销", accountType = AccountType.LIABILITY)
        val food = Category(id = 20L, uid = "cat_food", name = "餐饮美食", direction = Direction.EXPENSE)

        val baseTs = 1_750_000_000_000L
        val expense = Transaction(
            id = 101L,
            uid = "tx-exp-101",
            ledgerId = ledger.id,
            type = TransactionKind.EXPENSE,
            amountCents = 8_000L,
            categoryId = food.id,
            accountId = wx.id,
            merchant = "示例餐馆",
            occurredAtMs = baseTs,
            source = TransactionSource.MANUAL,
            reviewState = TransactionReviewState.POSTED,
        )
        val postedRefund = Transaction(
            id = 102L,
            uid = "tx-ref-102",
            ledgerId = ledger.id,
            type = TransactionKind.REFUND,
            amountCents = 2_000L,
            categoryId = food.id,
            accountId = wx.id,
            refundOfId = expense.id,
            merchant = "示例餐馆",
            occurredAtMs = baseTs + 60_000L,
            source = TransactionSource.MANUAL,
            reviewState = TransactionReviewState.POSTED,
        )
        val reviewRefund = Transaction(
            id = 103L,
            uid = "tx-ref-103",
            ledgerId = ledger.id,
            type = TransactionKind.REFUND,
            amountCents = 1_000L,
            categoryId = food.id,
            accountId = wx.id,
            refundOfId = expense.id,
            merchant = "示例餐馆",
            occurredAtMs = baseTs + 120_000L,
            source = TransactionSource.NOTIFICATION,
            origin = "bank:cmb",
            reviewState = TransactionReviewState.REVIEW,
        )
        val reviewTransfer = Transaction(
            id = 104L,
            uid = "tx-tr-104",
            ledgerId = ledger.id,
            type = TransactionKind.TRANSFER,
            amountCents = 5_000L,
            accountId = wx.id,
            toAccountId = card.id,
            merchant = "信用卡还款",
            occurredAtMs = baseTs + 180_000L,
            source = TransactionSource.NOTIFICATION,
            origin = "bank:cmb",
            reviewState = TransactionReviewState.REVIEW,
        )

        // Room TransactionDao.getAll() returns rows in reverse chronological order (refunds before expense).
        val rows = DataBackupImportActions.buildCsvExportRows(
            txs = listOf(reviewTransfer, reviewRefund, postedRefund, expense),
            ledgersById = mapOf(ledger.id to ledger),
            accountsById = mapOf(wx.id to wx, card.id to card),
            catsById = mapOf(food.id to food),
        )
        rows shouldHaveSize 4
        rows.single { it.uid == expense.uid }.also {
            it.refundOfUid shouldBe null
            it.reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED
        }
        rows.single { it.uid == postedRefund.uid }.also {
            it.refundOfUid shouldBe expense.uid
            it.reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED
        }
        rows.single { it.uid == reviewRefund.uid }.also {
            it.refundOfUid shouldBe expense.uid
            it.reviewState shouldBe CsvCodecSupport.REVIEW_STATE_REVIEW
        }
        rows.single { it.uid == reviewTransfer.uid }.also {
            it.refundOfUid shouldBe null
            it.reviewState shouldBe CsvCodecSupport.REVIEW_STATE_REVIEW
        }

        val bytes = CsvExporter.exportToBytes(rows, shanghai)
        val parsed = CsvImportParsers.parseBytes(bytes, shanghai)
        parsed.format shouldBe CsvImportFormat.QINGJIAN
        parsed.errors.shouldBeEmpty()
        parsed.rows shouldHaveSize 4

        val parsedByUid = parsed.rows.associateBy { it.uid }
        parsedByUid.getValue(expense.uid).reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED
        parsedByUid.getValue(postedRefund.uid).refundOfUid shouldBe expense.uid
        parsedByUid.getValue(postedRefund.uid).reviewState shouldBe CsvCodecSupport.REVIEW_STATE_POSTED
        parsedByUid.getValue(reviewRefund.uid).refundOfUid shouldBe expense.uid
        parsedByUid.getValue(reviewRefund.uid).reviewState shouldBe CsvCodecSupport.REVIEW_STATE_REVIEW
        parsedByUid.getValue(reviewTransfer.uid).refundOfUid shouldBe null
        parsedByUid.getValue(reviewTransfer.uid).reviewState shouldBe CsvCodecSupport.REVIEW_STATE_REVIEW
    }

    @Test
    fun `B10 exportCsvBills distinguishes exact 50000 vs 50001 row boundary and keeps import row guard unweakened`() =
        withExportFixture { fixture ->
            // 1. Exactly 50,000 lightweight rows (< 16 MiB): normal success & full import compatibility.
            bulkInsertExpenses(
                db = fixture.layer.database,
                ledgerId = fixture.ledgerId,
                categoryId = fixture.categoryId,
                startIndex = 0,
                count = CsvCodecSupport.MAX_ROWS,
                uidPrefix = "u",
                merchant = "",
                note = "",
                baseTsMs = BASE_TS_MS,
            )
            val file50k = File(fixture.workDir, "export_50000.csv").apply { createNewFile() }
            try {
                val msg50k = DataBackupImportActions.exportCsvBills(
                    appContext = fixture.context,
                    data = fixture.layer,
                    uri = Uri.fromFile(file50k),
                    zoneId = shanghai,
                )
                file50k.length() shouldBeLessThanOrEqual CsvImportParsers.MAX_BYTES.toLong()
                msg50k shouldBe "已导出 50000 笔账单（UTF-8 BOM CSV）"

                val parsed50k = file50k.inputStream().use { CsvImportParsers.parse(it, shanghai) }
                parsed50k.format shouldBe CsvImportFormat.QINGJIAN
                parsed50k.errors.shouldBeEmpty()
                parsed50k.totalDataRows shouldBe CsvCodecSupport.MAX_ROWS
            } finally {
                file50k.delete()
            }

            // 2. 50,001 rows (still < 16 MiB): MUST warn external-only and import side MUST still reject!
            bulkInsertExpenses(
                db = fixture.layer.database,
                ledgerId = fixture.ledgerId,
                categoryId = fixture.categoryId,
                startIndex = CsvCodecSupport.MAX_ROWS,
                count = 1,
                uidPrefix = "u",
                merchant = "",
                note = "",
                baseTsMs = BASE_TS_MS,
            )
            val file50001 = File(fixture.workDir, "export_50001.csv").apply { createNewFile() }
            try {
                val msg50001 = DataBackupImportActions.exportCsvBills(
                    appContext = fixture.context,
                    data = fixture.layer,
                    uri = Uri.fromFile(file50001),
                    zoneId = shanghai,
                )
                file50001.length() shouldBeLessThanOrEqual CsvImportParsers.MAX_BYTES.toLong()
                msg50001 shouldContain "50001"
                msg50001 shouldContain "超出"
                msg50001 shouldContain "仅供外部查看"
                msg50001 shouldNotContain "关联退款"

                val err = shouldThrow<IllegalArgumentException> {
                    file50001.inputStream().use { stream ->
                        fixture.layer.importBillsUseCase.previewStream(stream, file50001.name)
                    }
                }
                err.message.orEmpty() shouldContain "50000"
            } finally {
                file50001.delete()
            }
        }

    @Test
    fun `B10 exportCsvBills detects multi-byte Chinese crossing exact 16 MiB UTF-8 limit while import byte guard stays unweakened`() =
        withExportFixture { fixture ->
            val chineseMerchant = "店".repeat(160)
            val chineseNote = "账".repeat(500)
            val headerBytes = CsvExporter.exportToBytes(emptyList(), shanghai).size
            val sampleRow = CsvExportRow(
                uid = "zh00000",
                occurredAtMs = BASE_TS_MS,
                kind = TransactionKind.EXPENSE,
                amountCents = 100L,
                category = "食",
                merchant = chineseMerchant,
                note = chineseNote,
                recordedAtMs = BASE_TS_MS,
                ledgerName = "L",
            )
            val singleRowBytes = CsvExporter.exportToBytes(listOf(sampleRow), shanghai).size - headerBytes
            val maxFittingRows = (CsvImportParsers.MAX_BYTES - headerBytes) / singleRowBytes
            (maxFittingRows in 1_000 until CsvCodecSupport.MAX_ROWS).shouldBeTrue()

            // 1. Just below / at 16 MiB (multi-byte Chinese, << 50,000 rows): normal success & imports cleanly.
            bulkInsertExpenses(
                db = fixture.layer.database,
                ledgerId = fixture.ledgerId,
                categoryId = fixture.categoryId,
                startIndex = 0,
                count = maxFittingRows,
                uidPrefix = "zh",
                merchant = chineseMerchant,
                note = chineseNote,
                baseTsMs = BASE_TS_MS,
            )
            val fileFit = File(fixture.workDir, "export_zh_fit.csv").apply { createNewFile() }
            try {
                val msgFit = DataBackupImportActions.exportCsvBills(
                    appContext = fixture.context,
                    data = fixture.layer,
                    uri = Uri.fromFile(fileFit),
                    zoneId = shanghai,
                )
                fileFit.length() shouldBeLessThanOrEqual CsvImportParsers.MAX_BYTES.toLong()
                msgFit shouldBe "已导出 $maxFittingRows 笔账单（UTF-8 BOM CSV）"

                val parsedFit = fileFit.inputStream().use { CsvImportParsers.parse(it, shanghai) }
                parsedFit.format shouldBe CsvImportFormat.QINGJIAN
                parsedFit.errors.shouldBeEmpty()
                parsedFit.totalDataRows shouldBe maxFittingRows
            } finally {
                fileFit.delete()
            }

            // 2. +1 multi-byte Chinese row crosses exact 16,777,216 UTF-8 bytes (while still << 50,000 rows).
            bulkInsertExpenses(
                db = fixture.layer.database,
                ledgerId = fixture.ledgerId,
                categoryId = fixture.categoryId,
                startIndex = maxFittingRows,
                count = 1,
                uidPrefix = "zh",
                merchant = chineseMerchant,
                note = chineseNote,
                baseTsMs = BASE_TS_MS,
            )
            val overCount = maxFittingRows + 1
            val fileOver = File(fixture.workDir, "export_zh_over.csv").apply { createNewFile() }
            try {
                val msgOver = DataBackupImportActions.exportCsvBills(
                    appContext = fixture.context,
                    data = fixture.layer,
                    uri = Uri.fromFile(fileOver),
                    zoneId = shanghai,
                )
                fileOver.length() shouldBeGreaterThan CsvImportParsers.MAX_BYTES.toLong()
                msgOver shouldContain "$overCount"
                msgOver shouldContain "超出"
                msgOver shouldContain "仅供外部查看"
                msgOver shouldNotContain "关联退款"

                val err = shouldThrow<IllegalArgumentException> {
                    fileOver.inputStream().use { stream ->
                        fixture.layer.importBillsUseCase.previewStream(stream, fileOver.name)
                    }
                }
                err.message.orEmpty() shouldContain "16 MB"
            } finally {
                fileOver.delete()
            }
        }

    @Test
    fun `B10 exportCsvBills warns about linked refunds in oversized Room DESC export while keeping import guard unweakened`() =
        withExportFixture { fixture ->
            val chineseMerchant = "店".repeat(160)
            val chineseNote = "账".repeat(500)
            val headerBytes = CsvExporter.exportToBytes(emptyList(), shanghai).size
            val sampleRow = CsvExportRow(
                uid = "rf00000",
                occurredAtMs = BASE_TS_MS,
                kind = TransactionKind.EXPENSE,
                amountCents = 100L,
                category = "食",
                merchant = chineseMerchant,
                note = chineseNote,
                recordedAtMs = BASE_TS_MS,
                ledgerName = "L",
            )
            val singleRowBytes = CsvExporter.exportToBytes(listOf(sampleRow), shanghai).size - headerBytes
            val fillerRows = (CsvImportParsers.MAX_BYTES - headerBytes) / singleRowBytes + 1

            // Parent expense + 2 linked refunds with later timestamps (Room DESC returns refunds BEFORE parent).
            val parent = fixture.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "b10-parent-exp",
                    ledgerId = fixture.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 8_000L,
                    categoryId = fixture.categoryId,
                    accountId = fixture.accountId,
                    merchant = "主消费商户",
                    occurredAtMs = BASE_TS_MS + 10_000L,
                ),
            )
            fixture.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "b10-linked-ref-1",
                    ledgerId = fixture.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 2_000L,
                    categoryId = fixture.categoryId,
                    accountId = fixture.accountId,
                    refundOfId = parent.id,
                    merchant = "主消费商户",
                    occurredAtMs = BASE_TS_MS + 70_000L,
                ),
            )
            fixture.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "b10-linked-ref-2",
                    ledgerId = fixture.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 1_000L,
                    categoryId = fixture.categoryId,
                    accountId = fixture.accountId,
                    refundOfId = parent.id,
                    merchant = "主消费商户",
                    occurredAtMs = BASE_TS_MS + 130_000L,
                ),
            )
            bulkInsertExpenses(
                db = fixture.layer.database,
                ledgerId = fixture.ledgerId,
                categoryId = fixture.categoryId,
                startIndex = 0,
                count = fillerRows,
                uidPrefix = "rf",
                merchant = chineseMerchant,
                note = chineseNote,
                baseTsMs = BASE_TS_MS - 1_000L,
            )

            val outFile = File(fixture.workDir, "export_oversized_refunds.csv").apply { createNewFile() }
            try {
                val msg = DataBackupImportActions.exportCsvBills(
                    appContext = fixture.context,
                    data = fixture.layer,
                    uri = Uri.fromFile(outFile),
                    zoneId = shanghai,
                )
                outFile.length() shouldBeGreaterThan CsvImportParsers.MAX_BYTES.toLong()

                // Verify Room DESC exported the 2 linked refunds (referencing parent UID) BEFORE the parent row.
                val headLines = outFile.bufferedReader(Charsets.UTF_8).use { reader ->
                    buildList {
                        repeat(4) { reader.readLine()?.let(::add) }
                    }
                }
                headLines shouldHaveSize 4
                headLines[1] shouldContain "b10-linked-ref-2"
                headLines[1] shouldContain "b10-parent-exp"
                headLines[2] shouldContain "b10-linked-ref-1"
                headLines[2] shouldContain "b10-parent-exp"
                headLines[3] shouldContain "b10-parent-exp"

                msg shouldContain "${fillerRows + 3}"
                msg shouldContain "超出"
                msg shouldContain "仅供外部查看"
                msg shouldContain "关联退款"
                msg shouldContain "原支出"

                val err = shouldThrow<IllegalArgumentException> {
                    outFile.inputStream().use { stream ->
                        fixture.layer.importBillsUseCase.previewStream(stream, outFile.name)
                    }
                }
                err.message.orEmpty() shouldContain "16 MB"
            } finally {
                outFile.delete()
            }
        }

    @Test
    fun `B10 assessCsvExport preflight, oversized dialog warning text, and live-race export overflow notice`() =
        withExportFixture { fixture ->
            // 1. Format checks across row-only, byte-only (1 byte over 16 MiB rounds up to 16.01 MB), dual, and linked refunds.
            val rowOnlyWarning = DataBackupImportActions.formatOversizedCsvWarningText(
                CsvExportAssessment(
                    rowCount = CsvCodecSupport.MAX_ROWS + 1,
                    utf8ByteSize = 11_000_000L,
                    linkedRefundCount = 0,
                ),
            )
            rowOnlyWarning shouldContain "50001"
            rowOnlyWarning shouldContain "50,000 行 / 16 MB"
            rowOnlyWarning shouldContain "仅供外部表格查看"
            rowOnlyWarning shouldContain "32 MB"
            rowOnlyWarning shouldNotContain "关联退款"

            val bytePlusOneWarning = DataBackupImportActions.formatOversizedCsvWarningText(
                CsvExportAssessment(
                    rowCount = 8_000,
                    utf8ByteSize = CsvImportParsers.MAX_BYTES.toLong() + 1L,
                    linkedRefundCount = 3,
                ),
            )
            bytePlusOneWarning shouldContain "16.01 MB"
            bytePlusOneWarning shouldNotContain "16.00 MB"
            bytePlusOneWarning shouldContain "仅供外部表格查看"
            bytePlusOneWarning shouldContain "32 MB"
            bytePlusOneWarning shouldContain "3 笔关联退款"
            bytePlusOneWarning shouldContain "原支出"

            // 2. Live-race test: preflight passes at maxFittingRows <= 16 MiB, then extra expense + linked refund arrive before export.
            val chineseMerchant = "店".repeat(160)
            val chineseNote = "账".repeat(500)
            val headerBytes = CsvExporter.exportToBytes(emptyList(), shanghai).size
            val sampleRow = CsvExportRow(
                uid = "lr00000",
                occurredAtMs = BASE_TS_MS,
                kind = TransactionKind.EXPENSE,
                amountCents = 100L,
                category = "食",
                merchant = chineseMerchant,
                note = chineseNote,
                recordedAtMs = BASE_TS_MS,
                ledgerName = "L",
            )
            val singleRowBytes = CsvExporter.exportToBytes(listOf(sampleRow), shanghai).size - headerBytes
            val maxFittingRows = (CsvImportParsers.MAX_BYTES - headerBytes) / singleRowBytes

            bulkInsertExpenses(
                db = fixture.layer.database,
                ledgerId = fixture.ledgerId,
                categoryId = fixture.categoryId,
                startIndex = 0,
                count = maxFittingRows,
                uidPrefix = "lr",
                merchant = chineseMerchant,
                note = chineseNote,
                baseTsMs = BASE_TS_MS - 10_000L,
            )

            val preflightBeforeRace = DataBackupImportActions.assessCsvExport(fixture.layer, shanghai)
            preflightBeforeRace.isRoundTripSafe.shouldBeTrue()
            preflightBeforeRace.rowCount shouldBe maxFittingRows
            preflightBeforeRace.linkedRefundCount shouldBe 0

            // Simulate concurrent auto-capture adding a parent + linked refund while SAF picker is open.
            val liveParent = fixture.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "lr-live-parent",
                    ledgerId = fixture.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 5_000L,
                    categoryId = fixture.categoryId,
                    accountId = fixture.accountId,
                    merchant = chineseMerchant,
                    note = chineseNote,
                    occurredAtMs = BASE_TS_MS,
                ),
            )
            fixture.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "lr-live-refund",
                    ledgerId = fixture.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 1_000L,
                    categoryId = fixture.categoryId,
                    accountId = fixture.accountId,
                    refundOfId = liveParent.id,
                    merchant = "实时退款商户",
                    occurredAtMs = BASE_TS_MS + 60_000L,
                ),
            )

            val preflightAfterRace = DataBackupImportActions.assessCsvExport(fixture.layer, shanghai)
            preflightAfterRace.isRoundTripSafe.shouldBeFalse()
            preflightAfterRace.exceedsByteLimit.shouldBeTrue()
            preflightAfterRace.linkedRefundCount shouldBe 1

            val outFile = File(fixture.workDir, "export_live_race.csv").apply { createNewFile() }
            try {
                val msg = DataBackupImportActions.exportCsvBills(
                    appContext = fixture.context,
                    data = fixture.layer,
                    uri = Uri.fromFile(outFile),
                    zoneId = shanghai,
                )
                outFile.length() shouldBe preflightAfterRace.utf8ByteSize
                msg shouldContain "${maxFittingRows + 2}"
                msg shouldContain "超出"
                msg shouldContain "仅供外部查看"
                msg shouldContain "关联退款"
                msg shouldContain "原支出"
            } finally {
                outFile.delete()
            }
        }
}
