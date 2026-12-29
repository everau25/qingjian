/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportAssessment
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.CsvImportFormat
import com.evenau25.qingjian.core.bookkeeping.CsvImportParsers
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.QingJianTheme
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit

internal class CsvPreWriteGateHostActivity : ComponentActivity() {
    private var wrappedResources: Resources? = null

    override fun getResources(): Resources {
        if (baseContext == null) return super.getResources()
        val existing = wrappedResources
        if (existing != null) return existing
        return CsvGateFallbackResources(super.getResources()).also {
            wrappedResources = it
        }
    }
}

@Suppress("DEPRECATION")
private class CsvGateFallbackResources(
    base: Resources,
) : Resources(
    base.assets,
    DisplayMetrics().apply { setTo(base.displayMetrics) },
    Configuration(base.configuration),
) {
    private val stubDrawable: BitmapDrawable by lazy {
        BitmapDrawable(this, Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
    }

    override fun getString(id: Int): String =
        runCatching { super.getString(id) }.getOrDefault("")

    override fun getString(id: Int, vararg formatArgs: Any?): String =
        runCatching { super.getString(id, *formatArgs) }.getOrDefault("")

    override fun getText(id: Int): CharSequence =
        runCatching { super.getText(id) }.getOrDefault("")

    override fun getValue(id: Int, outValue: TypedValue, resolveRefs: Boolean) {
        try {
            super.getValue(id, outValue, resolveRefs)
        } catch (_: NotFoundException) {
            outValue.type = TypedValue.TYPE_STRING
            outValue.string = "res/drawable/stub_$id.png"
            outValue.assetCookie = 1
        }
    }

    override fun getDrawable(id: Int, theme: Theme?): Drawable =
        runCatching { super.getDrawable(id, theme) }.getOrNull() ?: stubDrawable

    @Deprecated("Deprecated in Java")
    override fun getDrawable(id: Int): Drawable = getDrawable(id, null)

    override fun getDrawableForDensity(id: Int, density: Int, theme: Theme?): Drawable =
        runCatching { super.getDrawableForDensity(id, density, theme) }.getOrNull() ?: stubDrawable
}

/**
 * End-to-end Robolectric + Compose + real-SQLite regression tests for R15:
 * When CSV export preflight passes, but concurrent writes during SAF picker selection cross the
 * 50,000-row limit, 16 MiB UTF-8 byte limit, or R11 field-length limit, [DataBackupImportScreen]
 * MUST NOT open/truncate/write the chosen target URI before obtaining explicit user confirmation,
 * MUST gate the confirmation modal on [LocalAppLocked], MUST leave the target untouched on cancel,
 * and MUST write the exact confirmed immutable snapshot on confirm.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = QingJianApp::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CsvExportPreWriteGateR2Test {

    private companion object {
        const val BASE_TS_MS = 1_750_000_000_000L
        const val WIDTH_DP = 411
        const val HEIGHT_DP = 800
    }

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private class CapturingSafRegistry : ActivityResultRegistry() {
        var pendingRequestCode: Int? = null
            private set
        var launchCount: Int = 0
            private set

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            pendingRequestCode = requestCode
            launchCount += 1
        }

        fun deliverUri(uri: Uri?) {
            val code = pendingRequestCode ?: error("Expected pending SAF picker launch before deliverUri")
            pendingRequestCode = null
            dispatchResult(code, uri)
        }
    }

    private data class ScreenFixture(
        val app: QingJianApp,
        val ledgerId: Long,
        val categoryId: Long,
        val accountId: Long,
        val workDir: File,
        val registry: CapturingSafRegistry,
        val appLocked: MutableState<Boolean>,
        val host: ScreenComposeHost,
    )

    @After
    fun cleanupDialogs() {
        ShadowDialog.getShownDialogs().forEach { dialog ->
            runCatching { if (dialog.isShowing) dialog.dismiss() }
        }
        ShadowDialog.reset()
        ShadowLooper.idleMainLooper()
    }

    private fun withScreenFixture(block: (ScreenFixture) -> Unit) {
        ShadowDialog.reset()
        Settings.Global.putFloat(
            RuntimeEnvironment.getApplication().contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            0f,
        )
        RuntimeEnvironment.setQualifiers("w${WIDTH_DP}dp-h${HEIGHT_DP}dp-port-mdpi")
        RuntimeEnvironment.setFontScale(1.0f)

        val app = ApplicationProvider.getApplicationContext<QingJianApp>()
        val workDir = File(app.cacheDir, "r15_prewrite_${System.nanoTime()}").apply { mkdirs() }
        val registry = CapturingSafRegistry()
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val appLocked = mutableStateOf(false)
        var host: ScreenComposeHost? = null
        try {
            val (ledgerId, categoryId, accountId, uiState) = runBlocking {
                app.awaitDatabaseReady().shouldBeTrue()
                app.taskRecovery.await()
                app.awaitPreferencesLoaded()
                val layer = app.dataLayer.shouldNotBeNull()
                val ledger = Ledger(uid = "l_r15", name = "L", isDefault = true)
                val lId = layer.ledgerRepository.upsert(ledger)
                val category = Category(uid = "c_r15", name = "食", direction = Direction.EXPENSE, isSystem = true)
                val cId = layer.categoryRepository.upsert(category)
                val account = Account(
                    uid = "acc_r15",
                    name = "钱包",
                    nameNormalized = "钱包",
                    accountType = AccountType.ASSET,
                    balanceCents = 1_000_000L,
                )
                val aId = layer.accountRepository.upsert(account)
                val state = MainUiState(
                    ledgers = listOf(ledger.copy(id = lId)),
                    activeLedger = ledger.copy(id = lId),
                    accounts = listOf(account.copy(id = aId)),
                    allAccounts = listOf(account.copy(id = aId)),
                    categories = listOf(category.copy(id = cId)),
                    allCategories = listOf(category.copy(id = cId)),
                )
                SetupIds(lId, cId, aId, state)
            }

            val layer = app.dataLayer.shouldNotBeNull()
            val viewModel = LedgerViewModel(layer, app.preferencesRepository, app.rootHealthy)
            val builtController = Robolectric.buildActivity(CsvPreWriteGateHostActivity::class.java).setup()
            val screenHost = ScreenComposeHost(builtController)
            host = screenHost
            screenHost.setContent {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registryOwner,
                    LocalAppLocked provides appLocked.value,
                ) {
                    DataBackupImportScreen(
                        app = app,
                        state = uiState,
                        viewModel = viewModel,
                        zoneId = shanghai,
                        onBack = {},
                    )
                }
            }

            block(
                ScreenFixture(
                    app = app,
                    ledgerId = ledgerId,
                    categoryId = categoryId,
                    accountId = accountId,
                    workDir = workDir,
                    registry = registry,
                    appLocked = appLocked,
                    host = screenHost,
                ),
            )
        } finally {
            host?.awaitGateIdleAndSettle()
            host?.dispose()
            runCatching { app.screenOffRelockMonitor.unregister(app) }
            runCatching { app.applicationScope.cancel() }
            runCatching { app.dataLayer?.database?.close() }
            workDir.deleteRecursively()
        }
    }

    private data class SetupIds(
        val ledgerId: Long,
        val categoryId: Long,
        val accountId: Long,
        val uiState: MainUiState,
    )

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
    fun `R15 crossing 50000 row limit during SAF picker holds file untouched until confirmed, respects LocalAppLocked, and writes exact snapshot`() =
        withScreenFixture { fx ->
            val layer = fx.app.dataLayer.shouldNotBeNull()
            // 1. Preflight at exactly 50,000 rows (< 16 MiB): round-trip safe -> launches SAF picker directly.
            bulkInsertExpenses(
                db = layer.database,
                ledgerId = fx.ledgerId,
                categoryId = fx.categoryId,
                startIndex = 0,
                count = CsvCodecSupport.MAX_ROWS,
                uidPrefix = "r",
                merchant = "",
                note = "",
                baseTsMs = BASE_TS_MS,
            )

            fx.host.clickActivityButton("导出 CSV")
            fx.host.awaitGateIdleAndSettle()
            fx.registry.launchCount shouldBe 1
            fx.host.showingDialogRoot() shouldBe null

            // 2. Concurrent write pushes count to 50,001 rows while SAF picker is open.
            bulkInsertExpenses(
                db = layer.database,
                ledgerId = fx.ledgerId,
                categoryId = fx.categoryId,
                startIndex = CsvCodecSupport.MAX_ROWS,
                count = 1,
                uidPrefix = "r",
                merchant = "",
                note = "",
                baseTsMs = BASE_TS_MS,
            )

            val sentinel = "SENTINEL_ROW_LIMIT_UNTOUCHED"
            val targetFile = File(fx.workDir, "r15_row_race.csv").apply { writeText(sentinel, Charsets.UTF_8) }
            fx.registry.deliverUri(Uri.fromFile(targetFile))
            fx.host.awaitGateIdleAndSettle()

            // Target file MUST NOT be truncated or written before user confirms!
            targetFile.readText(Charsets.UTF_8) shouldBe sentinel
            val dialogRoot = fx.host.showingDialogRoot()
                .shouldNotBeNull()
            val dialogText = fx.host.collectAllText(dialogRoot)
            dialogText shouldContain "50001"
            dialogText shouldContain "超出"

            // 3. LocalAppLocked MUST suppress the pending confirmation dialog and recover it on unlock.
            fx.appLocked.value = true
            fx.host.pumpFrames(15)
            fx.host.showingDialogRoot() shouldBe null
            targetFile.readText(Charsets.UTF_8) shouldBe sentinel

            fx.appLocked.value = false
            fx.host.pumpFrames(15)
            val recoveredDialog = fx.host.showingDialogRoot().shouldNotBeNull()
            fx.host.collectAllText(recoveredDialog) shouldContain "50001"

            // 4. Insert a 50,002nd row while confirmation dialog is open, then confirm:
            //    MUST write the exact confirmed 50,001-row immutable snapshot!
            bulkInsertExpenses(
                db = layer.database,
                ledgerId = fx.ledgerId,
                categoryId = fx.categoryId,
                startIndex = CsvCodecSupport.MAX_ROWS + 1,
                count = 1,
                uidPrefix = "r",
                merchant = "",
                note = "",
                baseTsMs = BASE_TS_MS,
            )
            fx.host.clickDialogButton(recoveredDialog, "仍导出单文件（仅外部查看）")
            fx.host.awaitGateIdleAndSettle()

            val exportedLines = targetFile.readLines(Charsets.UTF_8)
            // 1 header + exactly 50,001 data rows (NOT 50,002).
            exportedLines.size shouldBe (CsvCodecSupport.MAX_ROWS + 2)
            // Import side remains unweakened and still rejects 50,001 rows.
            val err = shouldThrow<IllegalArgumentException> {
                targetFile.inputStream().use { CsvImportParsers.parse(it, shanghai) }
            }
            err.message.orEmpty() shouldContain "50000"
        }

    @Test
    fun `R15 crossing 16 MiB UTF-8 byte limit during SAF picker holds file untouched and leaves target untouched on cancel`() =
        withScreenFixture { fx ->
            val layer = fx.app.dataLayer.shouldNotBeNull()
            val chineseMerchant = "店".repeat(160)
            val chineseNote = "账".repeat(500)
            val headerBytes = CsvExporter.exportToBytes(emptyList(), shanghai).size
            val sampleRow = CsvExportRow(
                uid = "b00000",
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

            // 1. Seed right at <= 16 MiB boundary -> preflight passes & opens SAF picker.
            bulkInsertExpenses(
                db = layer.database,
                ledgerId = fx.ledgerId,
                categoryId = fx.categoryId,
                startIndex = 0,
                count = maxFittingRows,
                uidPrefix = "b",
                merchant = chineseMerchant,
                note = chineseNote,
                baseTsMs = BASE_TS_MS,
            )

            fx.host.clickActivityButton("导出 CSV")
            fx.host.awaitGateIdleAndSettle()
            fx.registry.launchCount shouldBe 1

            // 2. Concurrent heavy Chinese row crosses exact 16 MiB UTF-8 limit while SAF picker is open.
            bulkInsertExpenses(
                db = layer.database,
                ledgerId = fx.ledgerId,
                categoryId = fx.categoryId,
                startIndex = maxFittingRows,
                count = 1,
                uidPrefix = "b",
                merchant = chineseMerchant,
                note = chineseNote,
                baseTsMs = BASE_TS_MS,
            )

            val targetFile = File(fx.workDir, "r15_byte_race.csv").apply { createNewFile() }
            targetFile.length() shouldBe 0L

            fx.registry.deliverUri(Uri.fromFile(targetFile))
            fx.host.awaitGateIdleAndSettle()

            // Target file MUST remain 0 bytes before user confirms!
            targetFile.length() shouldBe 0L
            val dialogRoot = fx.host.showingDialogRoot().shouldNotBeNull()
            val dialogText = fx.host.collectAllText(dialogRoot)
            dialogText shouldContain "超过 16 MB"

            // 3. Cancel confirmation -> dialog closes and target file remains 0 bytes.
            fx.host.clickDialogButton(dialogRoot, "取消")
            fx.host.awaitGateIdleAndSettle()
            fx.host.showingDialogRoot() shouldBe null
            targetFile.length() shouldBe 0L
        }

    @Test
    fun `R15 crossing overlong field limit during SAF picker gates write, keeps file untouched on cancel, and writes exact snapshot on confirm`() =
        withScreenFixture { fx ->
            val layer = fx.app.dataLayer.shouldNotBeNull()
            runBlocking {
                layer.commitTransactionUseCase.add(
                    TransactionDraft(
                        uid = "r15-normal-1",
                        ledgerId = fx.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_500L,
                        categoryId = fx.categoryId,
                        accountId = fx.accountId,
                        merchant = "正常商户",
                        note = "正常备注",
                        occurredAtMs = BASE_TS_MS,
                    ),
                )
            }

            // 1. Preflight safe -> SAF picker launches.
            fx.host.clickActivityButton("导出 CSV")
            fx.host.awaitGateIdleAndSettle()
            fx.registry.launchCount shouldBe 1

            // 2. Concurrent insert adds a >160-char merchant while SAF picker is open.
            val overlongMerchant = "测".repeat(CsvCodecSupport.MAX_MERCHANT_LENGTH + 1)
            runBlocking {
                layer.commitTransactionUseCase.add(
                    TransactionDraft(
                        uid = "r15-overlong-2",
                        ledgerId = fx.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 2_500L,
                        categoryId = fx.categoryId,
                        accountId = fx.accountId,
                        merchant = overlongMerchant,
                        note = "超长测试",
                        occurredAtMs = BASE_TS_MS + 1_000L,
                    ),
                )
            }

            val sentinel = "SENTINEL_OVERLONG_UNTOUCHED"
            val targetFile = File(fx.workDir, "r15_overlong_race.csv").apply { writeText(sentinel, Charsets.UTF_8) }
            fx.registry.deliverUri(Uri.fromFile(targetFile))
            fx.host.awaitGateIdleAndSettle()

            // Target MUST stay untouched before confirmation, and dialog MUST report the overlong field.
            targetFile.readText(Charsets.UTF_8) shouldBe sentinel
            val dialogRoot = fx.host.showingDialogRoot().shouldNotBeNull()
            val dialogText = fx.host.collectAllText(dialogRoot)
            dialogText shouldContain "商户"
            dialogText shouldContain "超长字段"

            // Insert a 3rd row while dialog is open, then confirm -> MUST write the exact 2-row snapshot!
            runBlocking {
                layer.commitTransactionUseCase.add(
                    TransactionDraft(
                        uid = "r15-after-dialog-3",
                        ledgerId = fx.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 3_500L,
                        categoryId = fx.categoryId,
                        accountId = fx.accountId,
                        merchant = "弹窗后新增商户",
                        occurredAtMs = BASE_TS_MS + 2_000L,
                    ),
                )
            }

            fx.host.clickDialogButton(dialogRoot, "仍保留原文导出")
            fx.host.awaitGateIdleAndSettle()

            val bytes = targetFile.readBytes()
            val rawRows = CsvCodecSupport.parseRfc4180Rows(
                bytes.toString(Charsets.UTF_8).removePrefix(CsvCodecSupport.UTF8_BOM),
            )
            // 1 header + 2 confirmed rows (excluding r15-after-dialog-3)
            rawRows shouldHaveSize 3
            val header = rawRows.first()
            val uidIdx = header.indexOf("账单UID")
            val merchantIdx = header.indexOf("商户")
            val exportedByUid = rawRows.drop(1).associateBy { CsvCodecSupport.unescapeCell(it[uidIdx]) }
            exportedByUid.keys shouldBe setOf("r15-normal-1", "r15-overlong-2")
            CsvCodecSupport.unescapeCell(exportedByUid.getValue("r15-overlong-2")[merchantIdx]) shouldBe overlongMerchant

            // Confirm import behavior remains symmetric (1 valid row, 1 overlong error).
            val parsed = CsvImportParsers.parseBytes(bytes, shanghai)
            parsed.format shouldBe CsvImportFormat.QINGJIAN
            parsed.rows shouldHaveSize 1
            parsed.errors shouldHaveSize 1
        }

    @Test
    fun `R15 upfront confirmed risk writes directly when unchanged, but newly escalated risk during SAF forces fresh confirmation`() =
        withScreenFixture { fx ->
            val layer = fx.app.dataLayer.shouldNotBeNull()
            val overlongMerchant = "商".repeat(CsvCodecSupport.MAX_MERCHANT_LENGTH + 1)
            runBlocking {
                layer.commitTransactionUseCase.add(
                    TransactionDraft(
                        uid = "r15-upfront-merchant",
                        ledgerId = fx.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_800L,
                        categoryId = fx.categoryId,
                        accountId = fx.accountId,
                        merchant = overlongMerchant,
                        note = "常规备注",
                        occurredAtMs = BASE_TS_MS,
                    ),
                )
            }

            // 1. Upfront preflight warns on overlong merchant -> confirm -> SAF picker opens -> no new risk -> writes directly!
            fx.host.clickActivityButton("导出 CSV")
            fx.host.awaitGateIdleAndSettle()
            fx.registry.launchCount shouldBe 0
            val upfrontDialog = fx.host.showingDialogRoot().shouldNotBeNull()
            fx.host.clickDialogButton(upfrontDialog, "仍保留原文导出")
            fx.host.awaitGateIdleAndSettle()
            fx.registry.launchCount shouldBe 1

            val directFile = File(fx.workDir, "r15_direct_after_upfront.csv").apply { createNewFile() }
            fx.registry.deliverUri(Uri.fromFile(directFile))
            fx.host.awaitGateIdleAndSettle()
            fx.host.showingDialogRoot() shouldBe null
            directFile.readText(Charsets.UTF_8) shouldContain overlongMerchant

            // 2. Upfront confirm for 1 overlong merchant row, then a NEW overlong note row arrives during SAF ->
            //    MUST NOT write without fresh confirmation showing BOTH 商户 and 备注!
            fx.host.clickActivityButton("导出 CSV")
            fx.host.awaitGateIdleAndSettle()
            val secondUpfront = fx.host.showingDialogRoot().shouldNotBeNull()
            fx.host.clickDialogButton(secondUpfront, "仍保留原文导出")
            fx.host.awaitGateIdleAndSettle()
            fx.registry.launchCount shouldBe 2

            val overlongNote = "注".repeat(CsvCodecSupport.MAX_NOTE_LENGTH + 1)
            runBlocking {
                layer.commitTransactionUseCase.add(
                    TransactionDraft(
                        uid = "r15-escalated-note",
                        ledgerId = fx.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 2_200L,
                        categoryId = fx.categoryId,
                        accountId = fx.accountId,
                        merchant = "常规商户",
                        note = overlongNote,
                        occurredAtMs = BASE_TS_MS + 1_000L,
                    ),
                )
            }

            val sentinel = "SENTINEL_ESCALATED_UNTOUCHED"
            val escalatedFile = File(fx.workDir, "r15_escalated.csv").apply { writeText(sentinel, Charsets.UTF_8) }
            fx.registry.deliverUri(Uri.fromFile(escalatedFile))
            fx.host.awaitGateIdleAndSettle()

            escalatedFile.readText(Charsets.UTF_8) shouldBe sentinel
            val escalatedDialog = fx.host.showingDialogRoot().shouldNotBeNull()
            val escalatedText = fx.host.collectAllText(escalatedDialog)
            escalatedText shouldContain "2 笔"
            escalatedText shouldContain "商户"
            escalatedText shouldContain "备注"

            fx.host.clickDialogButton(escalatedDialog, "仍保留原文导出")
            fx.host.awaitGateIdleAndSettle()
            val written = escalatedFile.readText(Charsets.UTF_8)
            written shouldContain overlongMerchant
            written shouldContain overlongNote

            // 3. Direct coverage matrix for ConfirmedCsvExportRisks.covers.
            val byteOnly = CsvExportAssessment(
                rowCount = 5_000,
                utf8ByteSize = CsvImportParsers.MAX_BYTES.toLong() + 1L,
                linkedRefundCount = 0,
            )
            val byteWithRefund = byteOnly.copy(linkedRefundCount = 1)
            val confirmedByteOnly = ConfirmedCsvExportRisks.from(byteOnly)
            confirmedByteOnly.covers(byteOnly).shouldBeTrue()
            confirmedByteOnly.covers(byteWithRefund).shouldBeFalse()
            confirmedByteOnly.covers(byteOnly.copy(rowCount = CsvCodecSupport.MAX_ROWS + 1)).shouldBeFalse()
            confirmedByteOnly.covers(
                byteOnly.copy(overlongFieldRowCount = 1, overlongFieldLabels = listOf("商户")),
            ).shouldBeFalse()
        }

    private class ScreenComposeHost(
        private val controller: ActivityController<CsvPreWriteGateHostActivity>,
    ) {
        private val activity: CsvPreWriteGateHostActivity get() = controller.get()

        fun setContent(content: @Composable () -> Unit) {
            activity.setContent {
                QingJianTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = 1f)) {
                        Box(modifier = Modifier.size(width = WIDTH_DP.dp, height = HEIGHT_DP.dp)) {
                            content()
                        }
                    }
                }
            }
            pumpFrames(20)
        }

        fun clickActivityButton(label: String) {
            syncAllWindowLayouts()
            val roots = mutableListOf<RootForTest>()
            collectRoots(activity.window.decorView, roots)
            val root = roots.firstOrNull() ?: error("Missing activity Compose root")
            val node = findClickableNode(root, label) ?: error("Missing clickable button '$label'")
            val action = node.config.getOrNull(SemanticsActions.OnClick)?.action
                ?: error("Button '$label' has no OnClick action")
            action.invoke().shouldBeTrue()
            pumpFrames(5)
        }

        fun showingDialogRoot(): RootForTest? {
            syncAllWindowLayouts()
            val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } ?: return null
            val decor = dialog.window?.decorView ?: return null
            val roots = mutableListOf<RootForTest>()
            collectRoots(decor, roots)
            return roots.lastOrNull()
        }

        fun clickDialogButton(dialogRoot: RootForTest, label: String) {
            syncAllWindowLayouts()
            val node = findClickableNode(dialogRoot, label)
                ?: error("Missing dialog button '$label'; dialog text=${collectAllText(dialogRoot)}")
            val action = node.config.getOrNull(SemanticsActions.OnClick)?.action
                ?: error("Dialog button '$label' has no OnClick action")
            action.invoke().shouldBeTrue()
            pumpFrames(10)
        }

        fun collectAllText(root: RootForTest): String = buildString {
            walkSemantics(root.semanticsOwner.rootSemanticsNode) { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.forEach {
                    append(it.text)
                    append('\n')
                }
            }
        }

        fun awaitGateIdleAndSettle(timeoutMs: Long = 20_000L) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            pumpFrames(5)
            while (DataBackupImportActions.gate.busy.value && System.nanoTime() < deadline) {
                Thread.sleep(10L)
                pumpFrames(1)
            }
            if (DataBackupImportActions.gate.busy.value) {
                error("DataBackupImportActions.gate remained busy after ${timeoutMs}ms")
            }
            repeat(6) {
                Thread.sleep(10L)
                pumpFrames(5)
            }
        }

        fun pumpFrames(frames: Int, stepMs: Long = 16L) {
            syncAllWindowLayouts()
            repeat(frames) {
                ShadowLooper.idleMainLooper(stepMs, TimeUnit.MILLISECONDS)
                syncAllWindowLayouts()
            }
            ShadowLooper.idleMainLooper()
            syncAllWindowLayouts()
        }

        fun dispose() {
            ShadowDialog.getShownDialogs().forEach { dialog ->
                runCatching { if (dialog.isShowing) dialog.dismiss() }
            }
            pumpFrames(5)
            runCatching { controller.pause().stop().destroy() }
            ShadowLooper.idleMainLooper()
        }

        private fun syncAllWindowLayouts() {
            ensureViewSized(activity.window.decorView)
            val allRoots = mutableListOf<RootForTest>()
            collectRoots(activity.window.decorView, allRoots)
            ShadowDialog.getShownDialogs()
                .filter { it.isShowing }
                .forEach { dialog ->
                    dialog.window?.let { win ->
                        win.setLayout(WIDTH_DP, HEIGHT_DP)
                        val decor = win.decorView
                        ensureViewSized(decor)
                        collectRoots(decor, allRoots)
                    }
                }
            allRoots.forEach { it.measureAndLayoutForTest() }
        }

        private fun ensureViewSized(view: View) {
            if (view.width != WIDTH_DP || view.height != HEIGHT_DP || view.isLayoutRequested) {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(WIDTH_DP, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(HEIGHT_DP, View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, WIDTH_DP, HEIGHT_DP)
            }
        }

        private fun findClickableNode(root: RootForTest, label: String): SemanticsNode? {
            var found: SemanticsNode? = null
            walkSemantics(root.semanticsOwner.rootSemanticsNode) { node ->
                if (found != null) return@walkSemantics
                val hasClick = node.config.getOrNull(SemanticsActions.OnClick)?.action != null
                if (!hasClick) return@walkSemantics
                val textMatch = node.config.getOrNull(SemanticsProperties.Text)
                    ?.any { it.text == label } == true
                if (textMatch) {
                    found = node
                }
            }
            return found
        }

        private fun walkSemantics(node: SemanticsNode, visit: (SemanticsNode) -> Unit) {
            visit(node)
            node.children.forEach { walkSemantics(it, visit) }
        }

        private fun collectRoots(view: View, out: MutableList<RootForTest>) {
            if (view is RootForTest && out.none { it === view }) {
                out += view
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    collectRoots(view.getChildAt(i), out)
                }
            }
        }
    }
}
