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
import com.evenau25.qingjian.ui.add.applySoftMaxLengthInput
import com.evenau25.qingjian.ui.add.buildAddSheetTransactionDraft
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * R11 app-layer round-trip regression tests:
 * 1. Blank merchant auto-fill from a >160-char note in [buildAddSheetTransactionDraft] caps the
 *    auto-filled merchant cleanly to 160 chars while preserving the full note (and never truncating
 *    pre-existing legacy overlong merchants on edit).
 * 2. [DataBackupImportActions.assessCsvExport], [DataBackupImportActions.formatOversizedCsvWarningText],
 *    and [DataBackupImportActions.formatCsvExportResultMessage] explicitly report legacy overlong
 *    merchant/note rows & field names without silently truncating stored or exported data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CsvFieldLengthRoundTripR2Test {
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
        val dbName = "qj_r11_csv_len_${System.nanoTime()}_$seq.db"
        val workDir = File(context.cacheDir, "r11_csv_work_$seq").apply { mkdirs() }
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
                    Ledger(uid = "l_r11", name = "日常账本", isDefault = true),
                )
                val categoryId = layer.categoryRepository.upsert(
                    Category(uid = "c_r11", name = "餐饮美食", direction = Direction.EXPENSE, isSystem = true),
                )
                val accountId = layer.accountRepository.upsert(
                    Account(
                        uid = "acc_r11",
                        name = "微信零钱",
                        nameNormalized = "微信零钱",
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

    @Test
    fun `R11 buildAddSheetTransactionDraft caps blank-merchant auto-fill from 161-char note while preserving full note and legacy edits`() {
        val note161 = "订".repeat(161)
        val draft161 = buildAddSheetTransactionDraft(
            editingTx = null,
            ledgerId = 1L,
            kind = TransactionKind.EXPENSE,
            amountCents = 2_800L,
            categoryId = 1L,
            accountId = 1L,
            toAccountId = null,
            refundOfId = null,
            merchantInput = "",
            noteInput = note161,
            occurredAtMs = BASE_TS_MS,
            timeWasEditedByUser = false,
            newUidProvider = { "r11-note-autofill-161" },
        )

        draft161.merchant.length shouldBeLessThanOrEqual 160
        draft161.merchant shouldBe "订".repeat(160)
        draft161.note shouldBe note161

        // Resulting row must be 100% CSV round-trip safe.
        val row = CsvExportRow(
            uid = draft161.uid,
            occurredAtMs = draft161.occurredAtMs,
            kind = draft161.type,
            amountCents = draft161.amountCents,
            category = "餐饮美食",
            accountName = "微信零钱",
            merchant = draft161.merchant,
            note = draft161.note,
            recordedAtMs = BASE_TS_MS,
        )
        CsvExporter.assessExport(listOf(row), shanghai).isRoundTripSafe.shouldBeTrue()
        val parsed = CsvImportParsers.parseBytes(CsvExporter.exportToBytes(listOf(row), shanghai), shanghai)
        parsed.format shouldBe CsvImportFormat.QINGJIAN
        parsed.errors.shouldBeEmpty()
        parsed.rows.single().merchant shouldBe "订".repeat(160)
        parsed.rows.single().note shouldBe note161

        // Surrogate pair (emoji) straddling the 160-char boundary must not be cut in half.
        val emojiBoundaryNote = "a".repeat(159) + "\uD83D\uDE00" + "尾"
        val emojiDraft = buildAddSheetTransactionDraft(
            editingTx = null,
            ledgerId = 1L,
            kind = TransactionKind.EXPENSE,
            amountCents = 1_000L,
            categoryId = 1L,
            accountId = 1L,
            toAccountId = null,
            refundOfId = null,
            merchantInput = "   ",
            noteInput = emojiBoundaryNote,
            occurredAtMs = BASE_TS_MS,
            timeWasEditedByUser = false,
            newUidProvider = { "r11-note-autofill-emoji" },
        )
        emojiDraft.merchant.length shouldBeLessThanOrEqual 160
        emojiDraft.merchant.last().isHighSurrogate().shouldBeFalse()
        emojiDraft.merchant shouldBe "a".repeat(159)
        emojiDraft.note shouldBe emojiBoundaryNote

        // Editing a legacy transaction with an existing >160-char merchant must NOT silently truncate it.
        val legacyMerchant = "旧".repeat(165)
        val existingLegacy = Transaction(
            id = 42L,
            uid = "r11-legacy-edit",
            ledgerId = 1L,
            type = TransactionKind.EXPENSE,
            amountCents = 3_500L,
            categoryId = 1L,
            accountId = 1L,
            merchant = legacyMerchant,
            note = "历史备注",
            occurredAtMs = BASE_TS_MS,
            source = TransactionSource.MANUAL,
            reviewState = TransactionReviewState.POSTED,
        )
        val editedLegacy = buildAddSheetTransactionDraft(
            editingTx = existingLegacy,
            ledgerId = existingLegacy.ledgerId,
            kind = existingLegacy.type,
            amountCents = 3_600L,
            categoryId = existingLegacy.categoryId,
            accountId = existingLegacy.accountId,
            toAccountId = null,
            refundOfId = null,
            merchantInput = legacyMerchant,
            noteInput = "历史备注",
            occurredAtMs = existingLegacy.occurredAtMs,
            timeWasEditedByUser = false,
        )
        editedLegacy.merchant shouldBe legacyMerchant
    }

    @Test
    fun `R11 assessCsvExport warning text and exportCsvBills report legacy overlong merchant and note rows without silent truncation`() =
        withExportFixture { fixture ->
            val overlongMerchant = "测".repeat(161)
            val overlongNote = "备".repeat(501)

            fixture.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "r11-normal",
                    ledgerId = fixture.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 1_200L,
                    categoryId = fixture.categoryId,
                    accountId = fixture.accountId,
                    merchant = "正常商户",
                    note = "正常备注",
                    occurredAtMs = BASE_TS_MS,
                ),
            )
            fixture.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "r11-legacy-merchant",
                    ledgerId = fixture.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2_300L,
                    categoryId = fixture.categoryId,
                    accountId = fixture.accountId,
                    merchant = overlongMerchant,
                    note = "普通备注",
                    occurredAtMs = BASE_TS_MS + 1_000L,
                ),
            )
            fixture.layer.commitTransactionUseCase.add(
                TransactionDraft(
                    uid = "r11-legacy-note",
                    ledgerId = fixture.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 3_400L,
                    categoryId = fixture.categoryId,
                    accountId = fixture.accountId,
                    merchant = "普通商户",
                    note = overlongNote,
                    occurredAtMs = BASE_TS_MS + 2_000L,
                ),
            )

            val assessment = DataBackupImportActions.assessCsvExport(fixture.layer, shanghai)
            assessment.rowCount shouldBe 3
            assessment.exceedsRowLimit.shouldBeFalse()
            assessment.exceedsByteLimit.shouldBeFalse()
            assessment.hasOverlongFields.shouldBeTrue()
            assessment.overlongFieldRowCount shouldBe 2
            assessment.overlongFieldLabels shouldBe listOf("商户", "备注")
            assessment.isRoundTripSafe.shouldBeFalse()

            val dialogTitle = DataBackupImportActions.formatCsvWarningTitle(assessment)
            dialogTitle shouldContain "超长字段"
            val confirmLabel = DataBackupImportActions.formatCsvWarningConfirmLabel(assessment)
            confirmLabel shouldContain "保留原文"

            val warningText = DataBackupImportActions.formatOversizedCsvWarningText(assessment)
            warningText shouldContain "2 笔"
            warningText shouldContain "商户"
            warningText shouldContain "备注"
            warningText shouldContain "超长"
            warningText shouldContain "原样导回"
            warningText shouldContain "保留"

            val outFile = File(fixture.workDir, "r11_overlong_export.csv").apply { createNewFile() }
            try {
                val resultMsg = DataBackupImportActions.exportCsvBills(
                    appContext = fixture.context,
                    data = fixture.layer,
                    uri = Uri.fromFile(outFile),
                    zoneId = shanghai,
                )
                resultMsg shouldContain "3"
                resultMsg shouldContain "2 笔"
                resultMsg shouldContain "商户"
                resultMsg shouldContain "备注"
                resultMsg shouldContain "超长"
                resultMsg shouldContain "原样导回"

                // Exported CSV bytes MUST preserve original legacy overlong text without truncation.
                val exportedBytes = outFile.readBytes()
                val rawRows = CsvCodecSupport.parseRfc4180Rows(
                    exportedBytes.toString(Charsets.UTF_8).removePrefix(CsvCodecSupport.UTF8_BOM),
                )
                val header = rawRows.first()
                val uidIdx = header.indexOf("账单UID")
                val merchantIdx = header.indexOf("商户")
                val noteIdx = header.indexOf("备注")
                val byUid = rawRows.drop(1).associateBy { CsvCodecSupport.unescapeCell(it[uidIdx]) }
                CsvCodecSupport.unescapeCell(byUid.getValue("r11-legacy-merchant")[merchantIdx]) shouldBe overlongMerchant
                CsvCodecSupport.unescapeCell(byUid.getValue("r11-legacy-note")[noteIdx]) shouldBe overlongNote

                // Importer rejects the exact 2 overlong rows while importing the 1 normal row.
                val parsed = CsvImportParsers.parseBytes(exportedBytes, shanghai)
                parsed.format shouldBe CsvImportFormat.QINGJIAN
                parsed.rows shouldHaveSize 1
                parsed.rows.single().uid shouldBe "r11-normal"
                parsed.errors shouldHaveSize 2

                // Stored database rows remain completely untouched (no silent truncation).
                val stored = fixture.layer.transactionRepository.getAll().associateBy { it.uid }
                stored.getValue("r11-legacy-merchant").merchant shouldBe overlongMerchant
                stored.getValue("r11-legacy-note").note shouldBe overlongNote
            } finally {
                outFile.delete()
            }
        }

    @Test
    fun `R11 applySoftMaxLengthInput and combined oversized-plus-overlong CSV messages behave cleanly`() {
        val maxMerchant = CsvCodecSupport.MAX_MERCHANT_LENGTH
        val maxNote = CsvCodecSupport.MAX_NOTE_LENGTH

        // 1. Normal typing within limit passes through untouched.
        applySoftMaxLengthInput("瑞幸", "瑞幸咖啡", maxMerchant) shouldBe "瑞幸咖啡"
        applySoftMaxLengthInput("", "备".repeat(maxNote), maxNote) shouldBe "备".repeat(maxNote)

        // 2. Typing 1 extra char when already at limit preserves current text (never drops trailing char).
        val fullMerchant = "商".repeat(maxMerchant)
        applySoftMaxLengthInput(fullMerchant, fullMerchant + "多", maxMerchant) shouldBe fullMerchant
        applySoftMaxLengthInput(fullMerchant, "插" + fullMerchant, maxMerchant) shouldBe fullMerchant

        // 3. Pasting >limit text into empty or under-limit field clamps surrogate-safely to limit.
        applySoftMaxLengthInput("", "粘".repeat(maxMerchant + 25), maxMerchant) shouldBe "粘".repeat(maxMerchant)
        val pastedEmoji = "a".repeat(maxMerchant - 1) + "\uD83D\uDE00" + "尾"
        applySoftMaxLengthInput("", pastedEmoji, maxMerchant) shouldBe "a".repeat(maxMerchant - 1)
        applySoftMaxLengthInput(fullMerchant, "换".repeat(maxMerchant + 40), maxMerchant) shouldBe "换".repeat(maxMerchant)

        // 4. Pre-existing legacy >limit value can be viewed, shortened, or edited in place without truncation,
        //    but cannot be lengthened further.
        val legacy180 = "旧".repeat(maxMerchant + 20)
        applySoftMaxLengthInput(legacy180, legacy180.dropLast(1), maxMerchant) shouldBe legacy180.dropLast(1)
        applySoftMaxLengthInput(legacy180, "新".repeat(120), maxMerchant) shouldBe "新".repeat(120)
        applySoftMaxLengthInput(legacy180, "改" + legacy180.drop(1), maxMerchant) shouldBe ("改" + legacy180.drop(1))
        applySoftMaxLengthInput(legacy180, legacy180 + "增", maxMerchant) shouldBe legacy180

        // 5. Combined oversized (row + byte + linked refunds) + overlong fields dialog/result messages.
        val combined = CsvExportAssessment(
            rowCount = CsvCodecSupport.MAX_ROWS + 1,
            utf8ByteSize = CsvImportParsers.MAX_BYTES.toLong() + 1L,
            linkedRefundCount = 2,
            overlongFieldRowCount = 3,
            overlongFieldLabels = listOf("商户", "分类"),
        )
        DataBackupImportActions.formatCsvWarningTitle(combined).also {
            it shouldContain "超出导入上限"
            it shouldContain "超长字段"
        }
        DataBackupImportActions.formatCsvWarningConfirmLabel(combined) shouldContain "仅外部查看"
        DataBackupImportActions.formatOversizedCsvWarningText(combined).also {
            it shouldContain "50001"
            it shouldContain "16.01 MB"
            it shouldContain "3 笔"
            it shouldContain "商户"
            it shouldContain "分类"
            it shouldContain "2 笔关联退款"
            it shouldContain "32 MB"
        }
        DataBackupImportActions.formatCsvExportResultMessage(combined).also {
            it shouldContain "50001"
            it shouldContain "超出"
            it shouldContain "3 笔"
            it shouldContain "商户"
            it shouldContain "分类"
            it shouldContain "关联退款"
        }
    }
}
