/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.db.DatabaseSeeder
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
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
 * Real-SQLite integration tests for Batch 7 B04 Lever B1 (notification undo archives into the
 * 30-day Trash Bin instead of hard-deleting):
 * - Matching `(txId, uid)` notification undo reverses balance, preserves `capture_events`,
 *   archives the full snapshot (incl. `uid`, `discountCents`, `identities`, display names) into
 *   `trashed_transactions`, and roundtrips cleanly via `restoreFromTrash`.
 * - Wrong UID or linked-refund parent expenses roll back atomically and leave zero orphan trash rows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotificationUndoTrashIntegrationTest {

    private companion object {
        val dbSeq = AtomicInteger(0)
        const val INITIAL_BALANCE_CENTS = 100_000L
        const val BASE_NOW_MS = 1_785_000_000_000L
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

    private fun withDataLayer(block: suspend (QingJianDataLayer, Long) -> Unit) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_b04_undo_trash_${System.nanoTime()}_$seq.db"
        val cacheDir = File(context.cacheDir, "b04_task_imgs_$seq").apply { mkdirs() }
        val diagDir = File(context.cacheDir, "b04_diag_$seq").apply { mkdirs() }
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = QingJianDatabase.open(context, dbName = dbName)
        try {
            runBlocking {
                val fixedClock = object : ClockPort {
                    override fun nowMillis(): Long = BASE_NOW_MS
                    override fun today(zoneId: ZoneId): LocalDate =
                        Instant.ofEpochMilli(BASE_NOW_MS).atZone(zoneId).toLocalDate()
                    override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
                    override fun elapsedRealtimeMs(): Long = 50_000L
                }
                val dataStore = FakePreferencesDataStore()
                val prefsRepo = AppPreferencesRepository(dataStore = dataStore, scope = prefsScope)
                val layer = QingJianDataLayer(
                    database = db,
                    preferencesRepository = prefsRepo,
                    appLockRepository = DataStoreAppLockRepository(dataStore),
                    alarmScheduler = AlarmScheduler(context),
                    diagnosticExporter = DiagnosticBundleExporter(outputDir = diagDir, clockMs = { BASE_NOW_MS }),
                    taskImageStorage = FileTaskImageStorage(cacheDir),
                    clock = fixedClock,
                )
                DatabaseSeeder.seedIfEmpty(db, fixedClock)
                val wechat = layer.accountRepository.getAll().first { it.uid == "acc_wechat" }
                layer.accountRepository.upsert(wechat.copy(balanceCents = INITIAL_BALANCE_CENTS))
                block(layer, wechat.id)
            }
        } finally {
            prefsScope.cancel()
            db.close()
            context.deleteDatabase(dbName)
            cacheDir.deleteRecursively()
            diagDir.deleteRecursively()
        }
    }

    @Test
    fun `B04 B1 notification undo via QingJianDataLayer archives to 30-day trash bin with identities and restores cleanly`() =
        withDataLayer { layer, wechatId ->
            val eventKey = "b04-ocr-wechat-1"
            val externalTxId = "420000202612290001"
            val capture = Capture(
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.WECHAT}",
                text = "支付成功\n¥28.50\n瑞幸咖啡\n交易单号 $externalTxId",
                receivedAt = BASE_NOW_MS,
            )
            val bill = ParsedBill(
                amountCents = 2_850L,
                direction = Direction.EXPENSE,
                merchant = "瑞幸咖啡",
                category = "餐饮美食",
                occurredAt = BASE_NOW_MS,
                transactionId = externalTxId,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
                discountCents = 350L,
            )

            val ready = layer.capturePipelineUseCase.prepareCandidate(
                capture = capture,
                bill = bill,
                eventKey = eventKey,
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val saved = layer.capturePipelineUseCase.commitCandidate(ready.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            val savedSummary = saved.summary

            layer.transactionRepository.getById(savedSummary.transactionId).shouldNotBeNull()
            layer.accountRepository.getById(wechatId).shouldNotBeNull().balanceCents shouldBe
                (INITIAL_BALANCE_CENTS - 2_850L)
            val savedIdentities = layer.identityRepository.getByTransactionId(savedSummary.transactionId)
            savedIdentities shouldContainExactly listOf(TransactionIdentity("wechat", externalTxId))
            layer.captureEventRepository.exists(eventKey).shouldBeTrue()

            // Notification "撤销" must archive to 30-day Trash Bin instead of hard-deleting.
            layer.capturePipelineUseCase.undoTransaction(savedSummary.transactionId, savedSummary.uid).shouldBeTrue()
            layer.transactionRepository.getById(savedSummary.transactionId).shouldBeNull()
            layer.identityRepository.getByTransactionId(savedSummary.transactionId).shouldBeEmpty()
            layer.accountRepository.getById(wechatId).shouldNotBeNull().balanceCents shouldBe INITIAL_BALANCE_CENTS
            layer.captureEventRepository.exists(eventKey).shouldBeTrue()

            val trashed = layer.trashedTransactionRepository.getAll()
            trashed shouldHaveSize 1
            val trashedItem = trashed.single()
            trashedItem.uid shouldBe savedSummary.uid
            trashedItem.amountCents shouldBe 2_850L
            trashedItem.discountCents shouldBe 350L
            trashedItem.accountNameSnapshot shouldBe "微信零钱"
            trashedItem.identities shouldContainExactly savedIdentities

            // Restoring from Trash Bin recovers exact transaction, identities, and balance.
            val restoreResult = layer.ledgerManagementUseCase.restoreFromTrash(trashedItem.id)
            restoreResult.transaction.uid shouldBe savedSummary.uid
            restoreResult.transaction.amountCents shouldBe 2_850L
            restoreResult.transaction.discountCents shouldBe 350L
            layer.identityRepository.getByTransactionId(restoreResult.transaction.id) shouldContainExactly savedIdentities
            layer.accountRepository.getById(wechatId).shouldNotBeNull().balanceCents shouldBe
                (INITIAL_BALANCE_CENTS - 2_850L)
            layer.trashedTransactionRepository.getAll().shouldBeEmpty()
        }

    @Test
    fun `B04 B1 wrong uid and linked-refund parent expense undo roll back atomically with zero orphan trash rows`() =
        withDataLayer { layer, wechatId ->
            val ledgerId = layer.ledgerRepository.getDefault().shouldNotBeNull().id
            val foodCatId = layer.categoryRepository.getAll().first { it.name == "餐饮美食" }.id

            val parent = layer.commitTransactionUseCase.add(
                TransactionDraft(
                    ledgerId = ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 5_000L,
                    categoryId = foodCatId,
                    accountId = wechatId,
                    merchant = "京东自营",
                    occurredAtMs = BASE_NOW_MS,
                ),
            )
            // Wrong UID must do nothing and write zero trash rows.
            layer.capturePipelineUseCase.undoTransaction(parent.id, "wrong-uid").shouldBeFalse()
            layer.transactionRepository.getById(parent.id).shouldNotBeNull()
            layer.trashedTransactionRepository.getAll().shouldBeEmpty()

            // Attach a linked refund: undo must reject and roll back any trash archive atomically.
            val refund = layer.commitTransactionUseCase.add(
                TransactionDraft(
                    ledgerId = ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 1_200L,
                    categoryId = foodCatId,
                    accountId = wechatId,
                    refundOfId = parent.id,
                    merchant = "京东自营",
                    occurredAtMs = BASE_NOW_MS + 60_000L,
                ),
            )
            val expectedBalance = INITIAL_BALANCE_CENTS - 5_000L + 1_200L
            layer.accountRepository.getById(wechatId).shouldNotBeNull().balanceCents shouldBe expectedBalance

            shouldThrow<DomainValidationException> {
                layer.capturePipelineUseCase.undoTransaction(parent.id, parent.uid)
            }.message.shouldNotBeNull().shouldContain("关联退款")

            layer.transactionRepository.getById(parent.id).shouldNotBeNull()
            layer.transactionRepository.getById(refund.id).shouldNotBeNull()
            layer.accountRepository.getById(wechatId).shouldNotBeNull().balanceCents shouldBe expectedBalance
            layer.trashedTransactionRepository.getAll().shouldBeEmpty()
        }
}
