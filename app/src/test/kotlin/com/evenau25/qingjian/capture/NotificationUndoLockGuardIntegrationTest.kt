/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.BackgroundRelockTracker
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.data.db.DatabaseSeeder
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * End-to-end Robolectric integration test on real [QingJianApp] for Batch 7 B04 (`B1 + B2b`):
 * - When app lock is enabled and session is locked (cold start, B03 `ACTION_SCREEN_OFF`, or
 *   `>= 30s` screen-on background timeout without `onActivityStart()`), `RecognitionLiveUpdate.showSaved`
 *   omits the "撤销" action (retaining only "修改") AND `CaptureNotificationActionReceiver` fails
 *   closed on any stale/direct `ACTION_UNDO` without mutating transactions, balances, or trash.
 * - When app lock is unlocked (active session or `< 30s` screen-on grace) or disabled,
 *   `RecognitionLiveUpdate.showSaved` shows both "撤销" and "修改", and `executeUndo` moves the
 *   transaction into the 30-day Trash Bin cleanly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = QingJianApp::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotificationUndoLockGuardIntegrationTest {

    private companion object {
        const val INITIAL_BALANCE_CENTS = 200_000L
    }

    @Test
    fun `B04 B2b notification hides undo action and receiver blocks undo when locked, after screen-off, or after 30s background timeout`() {
        val app = ApplicationProvider.getApplicationContext<QingJianApp>()
        val nm = app.getSystemService(NotificationManager::class.java).shouldNotBeNull()
        val shadowNm = Shadows.shadowOf(nm)
        try {
            runBlocking {
                app.awaitDatabaseReady().shouldBeTrue()
                app.taskRecovery.await()
                app.awaitPreferencesLoaded()
                val data = app.dataLayer.shouldNotBeNull()
                DatabaseSeeder.seedIfEmpty(data.database, data.clock)

                val wechat = data.accountRepository.getAll().first { it.uid == "acc_wechat" }
                data.accountRepository.upsert(wechat.copy(balanceCents = INITIAL_BALANCE_CENTS))

                suspend fun commitSampleBill(seq: Int, amountCents: Long): CaptureIngestResult.Saved {
                    val now = data.clock.nowMillis() + seq * 60_000L
                    val extId = "42000020261229010$seq"
                    val capture = Capture(
                        source = Source.OCR,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        text = "支付成功\n¥${amountCents / 100}.${(amountCents % 100).toString().padStart(2, '0')}\n测试咖啡$seq\n交易单号 $extId",
                        receivedAt = now,
                    )
                    val bill = ParsedBill(
                        amountCents = amountCents,
                        direction = Direction.EXPENSE,
                        merchant = "测试咖啡$seq",
                        category = "餐饮美食",
                        occurredAt = now,
                        transactionId = extId,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = true,
                    )
                    val ready = data.capturePipelineUseCase.prepareCandidate(
                        capture = capture,
                        bill = bill,
                        eventKey = "b04-lock-ev-$seq",
                        requireReview = false,
                    ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                    return data.capturePipelineUseCase.commitCandidate(ready.candidate)
                        .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                }

                fun postedSavedActionTitles(): List<String> {
                    val notif = shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)
                        .shouldNotBeNull()
                    return notif.actions?.map { it.title.toString() }.orEmpty()
                }

                // 1. Enable App Lock (session starts LOCKED on cold start).
                data.appLockRepository.setPin("1234", enableLock = true)
                app.preferencesRepository.refreshFromStorage().shouldBeTrue()
                val lockedState = data.appLockUseCase.currentState()
                lockedState.isEnabled.shouldBeTrue()
                lockedState.isLocked.shouldBeTrue()

                val tx1 = commitSampleBill(seq = 1, amountCents = 2_500L)
                val balanceAfterTx1 = INITIAL_BALANCE_CENTS - 2_500L

                // Locked session: notification MUST omit "撤销" (only "修改" shown).
                app.liveUpdate.showSaved(tx1.summary).shouldBeTrue()
                postedSavedActionTitles() shouldContainExactly listOf("修改")

                // Locked session: direct/stale receiver undo MUST fail closed with zero DB or trash mutation.
                CaptureNotificationActionReceiver.executeUndo(
                    host = app,
                    txId = tx1.summary.transactionId,
                    txUid = tx1.summary.uid,
                ).shouldBeFalse()
                data.transactionRepository.getById(tx1.summary.transactionId).shouldNotBeNull()
                data.accountRepository.getById(wechat.id).shouldNotBeNull().balanceCents shouldBe balanceAfterTx1
                data.trashedTransactionRepository.getAll().shouldBeEmpty()

                // 2. Unlock session -> notification shows ["撤销", "修改"] and undo moves tx1 to 30-day Trash Bin.
                data.appLockUseCase.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.Unlocked>()
                data.appLockUseCase.currentState().isLocked.shouldBeFalse()

                app.liveUpdate.showSaved(tx1.summary).shouldBeTrue()
                postedSavedActionTitles() shouldContainExactly listOf("撤销", "修改")

                CaptureNotificationActionReceiver.executeUndo(
                    host = app,
                    txId = tx1.summary.transactionId,
                    txUid = tx1.summary.uid,
                ).shouldBeTrue()
                data.transactionRepository.getById(tx1.summary.transactionId).shouldBeNull()
                data.accountRepository.getById(wechat.id).shouldNotBeNull().balanceCents shouldBe INITIAL_BALANCE_CENTS
                val trashedAfterTx1 = data.trashedTransactionRepository.getAll()
                trashedAfterTx1 shouldHaveSize 1
                trashedAfterTx1.single().uid shouldBe tx1.summary.uid
                data.ledgerManagementUseCase.deleteTrashedPermanently(trashedAfterTx1.single().id)

                // 3. B03 ACTION_SCREEN_OFF relock -> hides "撤销" AND blocks stale receiver undo.
                val tx2 = commitSampleBill(seq = 2, amountCents = 3_200L)
                val balanceAfterTx2 = INITIAL_BALANCE_CENTS - 3_200L

                app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                data.appLockUseCase.currentState().isLocked.shouldBeTrue()

                app.liveUpdate.showSaved(tx2.summary).shouldBeTrue()
                postedSavedActionTitles() shouldContainExactly listOf("修改")

                CaptureNotificationActionReceiver.executeUndo(
                    host = app,
                    txId = tx2.summary.transactionId,
                    txUid = tx2.summary.uid,
                ).shouldBeFalse()
                data.transactionRepository.getById(tx2.summary.transactionId).shouldNotBeNull()
                data.accountRepository.getById(wechat.id).shouldNotBeNull().balanceCents shouldBe balanceAfterTx2
                data.trashedTransactionRepository.getAll().shouldBeEmpty()

                // 4. Screen-on background < 30s grace stays allowed; >= 30s timeout without onActivityStart() blocks undo!
                data.appLockUseCase.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.Unlocked>()
                val baseElapsed = app.clock.elapsedRealtimeMs()
                app.relockTracker.onActivityStart(baseElapsed - 20_000L, data.appLockUseCase, instanceId = 1L)
                app.relockTracker.onActivityStop(
                    elapsedRealtimeMs = baseElapsed - 10_000L,
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = data.appLockUseCase,
                    instanceId = 1L,
                )
                app.liveUpdate.showSaved(tx2.summary).shouldBeTrue()
                postedSavedActionTitles() shouldContainExactly listOf("撤销", "修改")

                // Simulate >= 30s screen-on background without ever calling onActivityStart().
                app.relockTracker.onActivityStart(baseElapsed, data.appLockUseCase, instanceId = 2L)
                app.relockTracker.onActivityStop(
                    elapsedRealtimeMs = baseElapsed - BackgroundRelockTracker.DEFAULT_GRACE_PERIOD_MS - 1_000L,
                    isChangingConfigurations = false,
                    isBiometricPromptActive = false,
                    isScreenInteractive = true,
                    isFinishing = false,
                    lockUseCase = data.appLockUseCase,
                    instanceId = 2L,
                )
                app.liveUpdate.showSaved(tx2.summary).shouldBeTrue()
                postedSavedActionTitles() shouldContainExactly listOf("修改")

                CaptureNotificationActionReceiver.executeUndo(
                    host = app,
                    txId = tx2.summary.transactionId,
                    txUid = tx2.summary.uid,
                ).shouldBeFalse()
                data.appLockUseCase.currentState().isLocked.shouldBeTrue()
                data.transactionRepository.getById(tx2.summary.transactionId).shouldNotBeNull()
                data.accountRepository.getById(wechat.id).shouldNotBeNull().balanceCents shouldBe balanceAfterTx2
                data.trashedTransactionRepository.getAll().shouldBeEmpty()

                // 5. Disable app lock -> notification shows ["撤销", "修改"] and undo archives tx2 to Trash Bin.
                data.appLockRepository.setLockEnabled(false)
                app.preferencesRepository.refreshFromStorage().shouldBeTrue()
                app.liveUpdate.showSaved(tx2.summary).shouldBeTrue()
                postedSavedActionTitles() shouldContainExactly listOf("撤销", "修改")

                CaptureNotificationActionReceiver.executeUndo(
                    host = app,
                    txId = tx2.summary.transactionId,
                    txUid = tx2.summary.uid,
                ).shouldBeTrue()
                data.transactionRepository.getById(tx2.summary.transactionId).shouldBeNull()
                data.accountRepository.getById(wechat.id).shouldNotBeNull().balanceCents shouldBe INITIAL_BALANCE_CENTS
                data.trashedTransactionRepository.getAll().map { it.uid } shouldContainExactly listOf(tx2.summary.uid)
            }
        } finally {
            runCatching { app.screenOffRelockMonitor.unregister(app) }
            runCatching { app.applicationScope.cancel() }
            runCatching { app.dataLayer?.database?.close() }
        }
    }
}
