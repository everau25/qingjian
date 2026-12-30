/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.data.db.DatabaseSeeder
import com.evenau25.qingjian.domain.model.AppLockStorageException
import com.evenau25.qingjian.domain.model.AppLockStorageFailureKind
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowNotificationManager
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Red -> Green regression suite for R13 (stale notification 4701 "撤销" action cleanup):
 * - Publishing notification 4701 ONCE with "撤销" and then triggering screen-off relock,
 *   30-second background grace expiry, or `CONFIG_ERROR` WITHOUT calling `showSaved` again must
 *   immediately withdraw 4701 or refresh it to remove the "撤销" action.
 * - Generation tokens must prevent any stale timer from deleting or clobbering a newer 4701.
 * - Replaying the previously captured "撤销" `PendingIntent` must still execute zero DB writes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = QingJianApp::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotificationUndoStaleActionR2Test {

    private companion object {
        const val INITIAL_BALANCE_CENTS = 200_000L
    }

    private fun actionTitlesOf(notification: Notification?): List<String> =
        notification?.actions?.map { it.title.toString() }.orEmpty()

    private fun assertNoUndoActionOn4701(shadowNm: ShadowNotificationManager) {
        val current = shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)
        if (current != null) {
            actionTitlesOf(current) shouldNotContain "撤销"
        }
    }

    private fun captureUndoIntentFrom4701(shadowNm: ShadowNotificationManager): Intent {
        val notif = shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID).shouldNotBeNull()
        val undoAction = notif.actions.shouldNotBeNull().first { it.title.toString() == "撤销" }
        val intent = Shadows.shadowOf(undoAction.actionIntent).savedIntent.shouldNotBeNull()
        intent.action shouldBe CaptureNotificationActionReceiver.ACTION_UNDO
        return intent
    }

    private suspend fun commitSampleBill(
        app: QingJianApp,
        seq: Int,
        amountCents: Long,
    ): CaptureIngestResult.Saved {
        val data = app.dataLayer.shouldNotBeNull()
        val now = data.clock.nowMillis() + seq * 60_000L
        val extId = "42000020261229990$seq"
        val capture = Capture(
            source = Source.OCR,
            origin = "payment_auto:${PaymentApps.WECHAT}",
            text = "支付成功\n¥${amountCents / 100}.${(amountCents % 100).toString().padStart(2, '0')}\n测试商户$seq\n交易单号 $extId",
            receivedAt = now,
        )
        val bill = ParsedBill(
            amountCents = amountCents,
            direction = Direction.EXPENSE,
            merchant = "测试商户$seq",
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
            eventKey = "r13-ev-$seq",
            requireReview = false,
        ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
        return data.capturePipelineUseCase.commitCandidate(ready.candidate)
            .shouldBeInstanceOf<CaptureIngestResult.Saved>()
    }

    private fun withBootedApp(block: suspend (QingJianApp, ShadowNotificationManager) -> Unit) {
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
                block(app, shadowNm)
            }
        } finally {
            runCatching { app.liveUpdate.cancel() }
            runCatching { app.screenOffRelockMonitor.unregister(app) }
            runCatching { app.applicationScope.cancel() }
            runCatching { app.dataLayer?.database?.close() }
        }
    }

    @Test
    fun `R13-1 screen-off relock removes stale undo action from active notification 4701 and blocks replayed PendingIntent`() =
        withBootedApp { app, shadowNm ->
            val data = app.dataLayer.shouldNotBeNull()
            val wechat = data.accountRepository.getAll().first { it.uid == "acc_wechat" }

            data.appLockRepository.setPin("1234", enableLock = true)
            app.preferencesRepository.refreshFromStorage().shouldBeTrue()
            data.appLockUseCase.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.Unlocked>()

            val tx1 = commitSampleBill(app, seq = 1, amountCents = 2_500L)
            val expectedBalance = INITIAL_BALANCE_CENTS - 2_500L

            // Publish notification 4701 ONCE while unlocked.
            app.liveUpdate.showSaved(tx1.summary).shouldBeTrue()
            actionTitlesOf(shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)) shouldContainExactly
                listOf("撤销", "修改")
            val staleUndoIntent = captureUndoIntentFrom4701(shadowNm)

            // Trigger screen-off relock WITHOUT calling showSaved again.
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            ShadowLooper.idleMainLooper()
            data.appLockUseCase.currentState().isLocked.shouldBeTrue()

            // Active notification 4701 must be cancelled or have its "撤销" action removed.
            assertNoUndoActionOn4701(shadowNm)

            // Replaying the captured stale PendingIntent must perform zero DB/balance/trash writes.
            val staleTxId = staleUndoIntent.getLongExtra(CaptureNotificationActionReceiver.EXTRA_TX_ID, -1L)
            val staleTxUid = staleUndoIntent.getStringExtra(CaptureNotificationActionReceiver.EXTRA_TX_UID).orEmpty()
            CaptureNotificationActionReceiver.executeUndo(app, staleTxId, staleTxUid).shouldBeFalse()
            data.transactionRepository.getById(tx1.summary.transactionId).shouldNotBeNull()
            data.accountRepository.getById(wechat.id).shouldNotBeNull().balanceCents shouldBe expectedBalance
            data.trashedTransactionRepository.getAll().shouldBeEmpty()
        }

    @Test
    fun `R13-2 background 30s grace timeout removes stale undo action from active 4701 without onActivityStart or showSaved`() =
        withBootedApp { app, shadowNm ->
            val data = app.dataLayer.shouldNotBeNull()
            val wechat = data.accountRepository.getAll().first { it.uid == "acc_wechat" }

            data.appLockRepository.setPin("1234", enableLock = true)
            app.preferencesRepository.refreshFromStorage().shouldBeTrue()
            data.appLockUseCase.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.Unlocked>()

            val tx1 = commitSampleBill(app, seq = 2, amountCents = 2_850L)
            val expectedBalance = INITIAL_BALANCE_CENTS - 2_850L

            // Background app at t0, then advance 29s (still inside 30s grace period).
            val t0 = app.clock.elapsedRealtimeMs()
            app.relockTracker.onActivityStart(t0, data.appLockUseCase, instanceId = 1L)
            app.relockTracker.onActivityStop(
                elapsedRealtimeMs = t0,
                isChangingConfigurations = false,
                isBiometricPromptActive = false,
                isScreenInteractive = true,
                isFinishing = false,
                lockUseCase = data.appLockUseCase,
                instanceId = 1L,
            )
            ShadowLooper.idleMainLooper(29_000L, TimeUnit.MILLISECONDS)
            (app.clock.elapsedRealtimeMs() - t0 >= 29_000L).shouldBeTrue()

            // Publish notification 4701 ONCE at t=29s (with 8s TTL, 1s before grace expiry).
            app.liveUpdate.showSaved(tx1.summary).shouldBeTrue()
            actionTitlesOf(shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)) shouldContainExactly
                listOf("撤销", "修改")
            val staleUndoIntent = captureUndoIntentFrom4701(shadowNm)

            // Advance 2s to t=31s WITHOUT calling onActivityStart() or showSaved() again.
            ShadowLooper.idleMainLooper(2_000L, TimeUnit.MILLISECONDS)

            // Active notification 4701 must no longer expose "撤销", and session must be locked.
            assertNoUndoActionOn4701(shadowNm)
            data.appLockUseCase.currentState().isLocked.shouldBeTrue()

            // Replaying stale PendingIntent performs zero DB writes.
            val staleTxId = staleUndoIntent.getLongExtra(CaptureNotificationActionReceiver.EXTRA_TX_ID, -1L)
            val staleTxUid = staleUndoIntent.getStringExtra(CaptureNotificationActionReceiver.EXTRA_TX_UID).orEmpty()
            CaptureNotificationActionReceiver.executeUndo(app, staleTxId, staleTxUid).shouldBeFalse()
            data.transactionRepository.getById(tx1.summary.transactionId).shouldNotBeNull()
            data.accountRepository.getById(wechat.id).shouldNotBeNull().balanceCents shouldBe expectedBalance
            data.trashedTransactionRepository.getAll().shouldBeEmpty()
        }

    @Test
    fun `R13-3 entering CONFIG_ERROR removes stale undo action from active 4701 and blocks replayed PendingIntent`() =
        withBootedApp { app, shadowNm ->
            val data = app.dataLayer.shouldNotBeNull()
            val wechat = data.accountRepository.getAll().first { it.uid == "acc_wechat" }

            var injectedFailure: AppLockStorageFailureKind? = null
            val faultRepo = object : AppLockRepositoryPort {
                override suspend fun isLockEnabled(): Boolean {
                    injectedFailure?.let { throw AppLockStorageException(it, "simulated $it") }
                    return true
                }

                override suspend fun getFailedAttempts(): Int {
                    injectedFailure?.let { throw AppLockStorageException(it, "simulated $it") }
                    return 0
                }

                override suspend fun getLockoutUntilMs(): Long {
                    injectedFailure?.let { throw AppLockStorageException(it, "simulated $it") }
                    return 0L
                }

                override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) = Unit
                override suspend fun resetFailures() = Unit
                override suspend fun verifyPin(pin: String): Boolean {
                    injectedFailure?.let { throw AppLockStorageException(it, "simulated $it") }
                    return pin == "1234"
                }
            }
            val faultLockUseCase = AppLockUseCase(faultRepo, app.clock)
            faultLockUseCase.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.Unlocked>()

            val isolatedLiveUpdate = RecognitionLiveUpdate(
                context = app,
                undoActionAllowedProvider = {
                    shouldIncludeNotificationUndoAction(
                        preferencesLoaded = true,
                        lockEnabled = true,
                        hasLockUseCase = true,
                        sessionUnlocked = faultLockUseCase.isSessionUnlockedSnapshot(),
                        backgroundRelockPending = false,
                        hasObservedStorageFailure = faultLockUseCase.hasObservedStorageFailure(),
                    )
                },
            )
            try {
                val tx1 = commitSampleBill(app, seq = 3, amountCents = 3_200L)
                val expectedBalance = INITIAL_BALANCE_CENTS - 3_200L

                // Publish notification 4701 ONCE while healthy & unlocked.
                isolatedLiveUpdate.showSaved(tx1.summary).shouldBeTrue()
                actionTitlesOf(shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)) shouldContainExactly
                    listOf("撤销", "修改")
                val staleUndoIntent = captureUndoIntentFrom4701(shadowNm)

                // Transition to CONFIG_ERROR (storage corruption observed) WITHOUT calling showSaved again.
                injectedFailure = AppLockStorageFailureKind.CORRUPTED
                val failedState = faultLockUseCase.currentState()
                failedState.hasStorageFailure.shouldBeTrue()
                faultLockUseCase.hasObservedStorageFailure().shouldBeTrue()

                ShadowLooper.idleMainLooper(1_500L, TimeUnit.MILLISECONDS)

                // Active notification 4701 must no longer expose "撤销".
                assertNoUndoActionOn4701(shadowNm)

                // Guard decision must classify CONFIG_ERROR and block undo with zero DB writes.
                resolveNotificationUndoAccess(failedState, lockSettingEnabled = true) shouldBe
                    NotificationUndoAccess.CONFIG_ERROR
                data.appLockRepository.setPin("1234", enableLock = true)
                app.preferencesRepository.refreshFromStorage().shouldBeTrue()
                val staleTxId = staleUndoIntent.getLongExtra(CaptureNotificationActionReceiver.EXTRA_TX_ID, -1L)
                val staleTxUid = staleUndoIntent.getStringExtra(CaptureNotificationActionReceiver.EXTRA_TX_UID).orEmpty()
                CaptureNotificationActionReceiver.executeUndo(app, staleTxId, staleTxUid).shouldBeFalse()
                data.transactionRepository.getById(tx1.summary.transactionId).shouldNotBeNull()
                data.accountRepository.getById(wechat.id).shouldNotBeNull().balanceCents shouldBe expectedBalance
                data.trashedTransactionRepository.getAll().shouldBeEmpty()
            } finally {
                isolatedLiveUpdate.cancel()
            }
        }

    @Test
    fun `R13-4 generation guard prevents old timer from deleting newer 4701 or clobbering notices and preserves lock-off flow`() =
        withBootedApp { app, shadowNm ->
            val data = app.dataLayer.shouldNotBeNull()
            data.appLockRepository.setPin("1234", enableLock = true)
            app.preferencesRepository.refreshFromStorage().shouldBeTrue()
            data.appLockUseCase.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.Unlocked>()

            val tx1 = commitSampleBill(app, seq = 4, amountCents = 1_500L)
            val tx2 = commitSampleBill(app, seq = 5, amountCents = 4_800L)

            // 1. Post tx1 at t=29s (grace expires at t=30s).
            val t0 = app.clock.elapsedRealtimeMs()
            app.relockTracker.onActivityStart(t0, data.appLockUseCase, instanceId = 10L)
            app.relockTracker.onActivityStop(
                elapsedRealtimeMs = t0,
                isChangingConfigurations = false,
                isBiometricPromptActive = false,
                isScreenInteractive = true,
                isFinishing = false,
                lockUseCase = data.appLockUseCase,
                instanceId = 10L,
            )
            ShadowLooper.idleMainLooper(29_000L, TimeUnit.MILLISECONDS)
            app.liveUpdate.showSaved(tx1.summary).shouldBeTrue()
            val gen1 = app.liveUpdate.currentSavedNotificationGeneration()

            // 2. At t=29.5s user returns to foreground (unlocked) and a newer notification tx2 replaces 4701.
            ShadowLooper.idleMainLooper(500L, TimeUnit.MILLISECONDS)
            app.relockTracker.onActivityStart(app.clock.elapsedRealtimeMs(), data.appLockUseCase, instanceId = 11L)
            app.liveUpdate.showSaved(tx2.summary).shouldBeTrue()
            val gen2 = app.liveUpdate.currentSavedNotificationGeneration()
            (gen2 > gen1).shouldBeTrue()

            // Explicit stale-generation reconciliation from gen1 must be ignored and leave gen2 intact.
            app.liveUpdate.reconcileUndoAction(expectedGeneration = gen1).shouldBeFalse()

            // 3. Advance past tx1's old t=30s grace deadline -> newer tx2 notification MUST stay intact with "撤销".
            ShadowLooper.idleMainLooper(2_000L, TimeUnit.MILLISECONDS)
            val activeAfterOldDeadline = shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)
                .shouldNotBeNull()
            activeAfterOldDeadline.extras.getCharSequence(Notification.EXTRA_TITLE).toString() shouldContain "48"
            actionTitlesOf(activeAfterOldDeadline) shouldContainExactly listOf("撤销", "修改")

            // 4. Dismissed notification 4701 must NOT be resurrected as a ghost when relock occurs.
            val nm = app.getSystemService(NotificationManager::class.java).shouldNotBeNull()
            nm.cancel(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            ShadowLooper.idleMainLooper()
            shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID) shouldBe null

            // 5. Replace 4701 with a plain notice, then trigger screen-off -> notice must NOT be overwritten with tx2.
            data.appLockUseCase.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.Unlocked>()
            app.liveUpdate.showSaved(tx2.summary).shouldBeTrue()
            app.liveUpdate.showNotice("同步完成").shouldBeTrue()
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            ShadowLooper.idleMainLooper()
            val noticeAfterRelock = shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)
                .shouldNotBeNull()
            noticeAfterRelock.extras.getCharSequence(Notification.EXTRA_TEXT).toString() shouldBe "同步完成"
            actionTitlesOf(noticeAfterRelock).shouldBeEmpty()

            // 6. When App Lock is disabled, screen-off must NOT strip "撤销" from active 4701.
            data.appLockRepository.setLockEnabled(false)
            app.preferencesRepository.refreshFromStorage().shouldBeTrue()
            app.liveUpdate.showSaved(tx2.summary).shouldBeTrue()
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            ShadowLooper.idleMainLooper()
            actionTitlesOf(shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)) shouldContainExactly
                listOf("撤销", "修改")
        }

    @Implements(NotificationManager::class)
    class FaultyActiveNotificationsShadow : ShadowNotificationManager() {
        @Implementation
        override fun getActiveNotifications(): Array<StatusBarNotification> {
            if (throwOnActiveNotifications.get()) {
                throw RuntimeException("simulated NotificationManager.getActiveNotifications IPC failure")
            }
            return super.getActiveNotifications()
        }

        companion object {
            val throwOnActiveNotifications = AtomicBoolean(false)
        }
    }

    @Test
    @Config(shadows = [FaultyActiveNotificationsShadow::class])
    fun `F05 activeNotifications exception on relock never resurrects dismissed 4701, blocks old undo, and preserves next-gen 4701`() =
        withBootedApp { app, shadowNm ->
            FaultyActiveNotificationsShadow.throwOnActiveNotifications.set(false)
            try {
                val data = app.dataLayer.shouldNotBeNull()
                val wechat = data.accountRepository.getAll().first { it.uid == "acc_wechat" }

                data.appLockRepository.setPin("1234", enableLock = true)
                app.preferencesRepository.refreshFromStorage().shouldBeTrue()
                data.appLockUseCase.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.Unlocked>()

                val tx1 = commitSampleBill(app, seq = 6, amountCents = 2_600L)
                val expectedBalanceAfterTx1 = INITIAL_BALANCE_CENTS - 2_600L

                // 1. Publish 4701 while unlocked and capture old undo PendingIntent.
                app.liveUpdate.showSaved(tx1.summary).shouldBeTrue()
                val gen1 = app.liveUpdate.currentSavedNotificationGeneration()
                actionTitlesOf(shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)) shouldContainExactly
                    listOf("撤销", "修改")
                val staleUndoIntent = captureUndoIntentFrom4701(shadowNm)

                // 2. User dismisses 4701 before the watchdog polls again.
                val nm = app.getSystemService(NotificationManager::class.java).shouldNotBeNull()
                nm.cancel(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)
                shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID) shouldBe null

                // 3. Inject activeNotifications query exception and trigger screen-off relock within 8s TTL.
                FaultyActiveNotificationsShadow.throwOnActiveNotifications.set(true)
                app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
                ShadowLooper.idleMainLooper()
                data.appLockUseCase.currentState().isLocked.shouldBeTrue()

                // Dismissed 4701 MUST NEVER be resurrected as a ghost notification!
                shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID) shouldBe null

                // Old undo PendingIntent MUST remain blocked with zero DB writes.
                val staleTxId = staleUndoIntent.getLongExtra(CaptureNotificationActionReceiver.EXTRA_TX_ID, -1L)
                val staleTxUid = staleUndoIntent.getStringExtra(CaptureNotificationActionReceiver.EXTRA_TX_UID).orEmpty()
                CaptureNotificationActionReceiver.executeUndo(app, staleTxId, staleTxUid).shouldBeFalse()
                data.transactionRepository.getById(tx1.summary.transactionId).shouldNotBeNull()
                data.accountRepository.getById(wechat.id).shouldNotBeNull().balanceCents shouldBe expectedBalanceAfterTx1
                data.trashedTransactionRepository.getAll().shouldBeEmpty()

                // 4. Interleave a next save (gen2) after unlocking; stale gen1 reconcile under fault MUST NOT cancel gen2!
                data.appLockUseCase.verifyPin("1234").shouldBeInstanceOf<PinVerifyResult.Unlocked>()
                val tx2 = commitSampleBill(app, seq = 7, amountCents = 5_100L)
                app.liveUpdate.showSaved(tx2.summary).shouldBeTrue()
                val gen2 = app.liveUpdate.currentSavedNotificationGeneration()
                (gen2 > gen1).shouldBeTrue()

                app.liveUpdate.reconcileUndoAction(expectedGeneration = gen1).shouldBeFalse()
                val activeGen2 = shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)
                    .shouldNotBeNull()
                activeGen2.extras.getCharSequence(Notification.EXTRA_TITLE).toString() shouldContain "51"
                actionTitlesOf(activeGen2) shouldContainExactly listOf("撤销", "修改")

                // 5. setActiveNotificationsQueryForTesting returning null also yields UNKNOWN without wiping relock lifecycle hooks.
                app.liveUpdate.setActiveNotificationsQueryForTesting { null }
                nm.cancel(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID)
                app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
                ShadowLooper.idleMainLooper()
                shadowNm.getNotification(RecognitionLiveUpdate.SAVED_NOTIFICATION_ID) shouldBe null
            } finally {
                app.liveUpdate.setActiveNotificationsQueryForTesting(null)
                FaultyActiveNotificationsShadow.throwOnActiveNotifications.set(false)
            }
        }

    @Test
    fun `F05-2 concurrent UNKNOWN relock reconcile interleaved with next-gen save never resurrects or cancels newer 4701`() {
        fun sampleSummary(id: Long, amountCents: Long) = CapturedTxSummary(
            transactionId = id,
            uid = "uid-$id",
            type = com.evenau25.qingjian.core.bookkeeping.TransactionKind.EXPENSE,
            amountCents = amountCents,
            merchant = "商户$id",
            categoryName = "餐饮",
            accountName = "微信零钱",
            occurredAtMs = 1_760_000_000_000L + id,
            reviewState = com.evenau25.qingjian.domain.model.TransactionReviewState.POSTED,
            createdAtMs = 1_760_000_000_000L + id,
        )

        // Case A: Interleave BEFORE notificationPostLock — gen2 posts before gen1 acquires post lock.
        run {
            val allowed = AtomicBoolean(true)
            val beforeCheckEntered = CountDownLatch(1)
            val releaseBeforeCheck = CountDownLatch(1)
            val pauseNextCheck = AtomicBoolean(false)
            val refreshCalls = AtomicInteger(0)
            val cancelCalls = AtomicInteger(0)
            val clockMs = AtomicLong(10_000L)

            val tracker = SavedNotificationUndoTracker(
                undoActionAllowedProvider = { allowed.get() },
                savedNotificationPresenceProvider = { throw RuntimeException("activeNotifications IPC failure") },
                refreshWithoutUndo = { _, _ -> refreshCalls.incrementAndGet(); true },
                cancelSavedNotification = { cancelCalls.incrementAndGet() },
            )
            tracker.bindLifecycle(
                elapsedRealtimeProvider = { clockMs.get() },
                reconcileBeforeCheck = {
                    if (pauseNextCheck.compareAndSet(true, false)) {
                        beforeCheckEntered.countDown()
                        releaseBeforeCheck.await(5, TimeUnit.SECONDS).shouldBeTrue()
                    }
                },
            )

            tracker.postSavedSlot(sampleSummary(1L, 1_200L), null, false, true) { true }.shouldBeTrue()
            val gen1 = tracker.currentGeneration()
            allowed.set(false)
            pauseNextCheck.set(true)

            val reconcileResult = AtomicBoolean(true)
            val t1 = thread(start = true) {
                reconcileResult.set(tracker.reconcile(expectedGeneration = gen1))
            }
            beforeCheckEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

            // Before t1 acquires notificationPostLock, user unlocks and next save (gen2) replaces 4701.
            allowed.set(true)
            tracker.postSavedSlot(sampleSummary(2L, 3_400L), null, false, true) { true }.shouldBeTrue()
            val gen2 = tracker.currentGeneration()
            (gen2 > gen1).shouldBeTrue()

            releaseBeforeCheck.countDown()
            t1.join(5_000L)
            t1.isAlive.shouldBeFalse()

            reconcileResult.get().shouldBeFalse()
            refreshCalls.get() shouldBe 0
            cancelCalls.get() shouldBe 0
            tracker.currentGeneration() shouldBe gen2
        }

        // Case B: Interleave DURING notificationPostLock while presence query throws — gen1 cancels strictly BEFORE gen2 posts!
        run {
            val allowed = AtomicBoolean(true)
            val presenceEntered = CountDownLatch(1)
            val releasePresence = CountDownLatch(1)
            val pauseNextPresence = AtomicBoolean(false)
            val refreshCalls = AtomicInteger(0)
            val events = Collections.synchronizedList(mutableListOf<String>())
            val clockMs = AtomicLong(20_000L)

            val tracker = SavedNotificationUndoTracker(
                undoActionAllowedProvider = { allowed.get() },
                savedNotificationPresenceProvider = {
                    if (pauseNextPresence.compareAndSet(true, false)) {
                        presenceEntered.countDown()
                        releasePresence.await(5, TimeUnit.SECONDS).shouldBeTrue()
                    }
                    throw RuntimeException("activeNotifications binder failure")
                },
                refreshWithoutUndo = { _, _ ->
                    refreshCalls.incrementAndGet()
                    events += "refresh"
                    true
                },
                cancelSavedNotification = { events += "cancel:4701" },
            )
            tracker.bindLifecycle(elapsedRealtimeProvider = { clockMs.get() })

            tracker.postSavedSlot(sampleSummary(10L, 1_800L), null, false, true) {
                events += "post:tx1"
                true
            }.shouldBeTrue()
            val gen1 = tracker.currentGeneration()

            // First verify stillAllowed == true with UNKNOWN does NOT call notify or cancel and keeps tracking.
            tracker.reconcile(expectedGeneration = gen1).shouldBeFalse()
            refreshCalls.get() shouldBe 0
            events shouldContainExactly listOf("post:tx1")

            // Now relock -> reconcile holds notificationPostLock while presence query pauses & throws.
            allowed.set(false)
            pauseNextPresence.set(true)
            val reconcileResult = AtomicBoolean(false)
            val tRelock = thread(start = true) {
                reconcileResult.set(tracker.reconcile(expectedGeneration = gen1))
            }
            presenceEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

            // Concurrently start gen2 save -> must block on notificationPostLock until gen1's cancel completes!
            allowed.set(true)
            val tNextSave = thread(start = true) {
                tracker.postSavedSlot(sampleSummary(20L, 4_900L), null, false, true) {
                    events += "post:tx2"
                    true
                }.shouldBeTrue()
            }
            // Give tNextSave a brief moment to contend on notificationPostLock while tRelock still holds it.
            Thread.sleep(60L)
            events shouldContainExactly listOf("post:tx1")

            releasePresence.countDown()
            tRelock.join(5_000L)
            tNextSave.join(5_000L)
            tRelock.isAlive.shouldBeFalse()
            tNextSave.isAlive.shouldBeFalse()

            reconcileResult.get().shouldBeTrue()
            refreshCalls.get() shouldBe 0
            events shouldContainExactly listOf("post:tx1", "cancel:4701", "post:tx2")
        }
    }
}
