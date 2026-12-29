/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.DisabledRecognitionTaskPort
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureProcessor
import com.evenau25.qingjian.capture.CaptureSettingsSnapshot
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.data.db.DatabaseSeeder
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.repo.RoomAccountRepository
import com.evenau25.qingjian.data.repo.RoomCaptureEventRepository
import com.evenau25.qingjian.data.repo.RoomCategoryRepository
import com.evenau25.qingjian.data.repo.RoomChannelDefaultRepository
import com.evenau25.qingjian.data.repo.RoomIdentityRepository
import com.evenau25.qingjian.data.repo.RoomLedgerRepository
import com.evenau25.qingjian.data.repo.RoomTransactionRepository
import com.evenau25.qingjian.data.repo.RoomTransactionRunner
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.usecase.CapturePipelineUseCase
import com.evenau25.qingjian.domain.usecase.CommitTransactionUseCase
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionBackend
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/**
 * Red -> Green regression & property tests for A03 (folded notification refresh delta tracking).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FoldedNotificationDeltaPropertyTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun buildInboxDump(
        pkg: String,
        title: String,
        lines: List<String>,
        postTimeMs: Long,
        notifId: Int = 1,
        userId: Int = 0,
        key: String? = "$userId|$pkg|$notifId|null|10299",
        creationTimeMs: Long? = null,
        updateTimeMs: Long? = null,
        forceTextLinesForSingle: Boolean = false,
    ): String = buildString {
        appendLine("Notification List:")
        appendRecordBlock(
            pkg = pkg,
            title = title,
            lines = lines,
            postTimeMs = postTimeMs,
            notifId = notifId,
            userId = userId,
            key = key,
            creationTimeMs = creationTimeMs,
            updateTimeMs = updateTimeMs,
            forceTextLinesForSingle = forceTextLinesForSingle,
        )
    }

    private fun StringBuilder.appendRecordBlock(
        pkg: String,
        title: String,
        lines: List<String>,
        postTimeMs: Long,
        notifId: Int = 1,
        userId: Int = 0,
        key: String? = "$userId|$pkg|$notifId|null|10299",
        creationTimeMs: Long? = null,
        updateTimeMs: Long? = null,
        forceTextLinesForSingle: Boolean = false,
    ) {
        val keyPart = key?.let { " key=$it" }.orEmpty()
        appendLine("  NotificationRecord(0x${notifId.toString(16)}: pkg=$pkg user=UserHandle{$userId} id=$notifId tag=null$keyPart):")
        if (creationTimeMs != null) appendLine("    mCreationTimeMs=$creationTimeMs")
        appendLine("    postTime=$postTimeMs")
        if (updateTimeMs != null) appendLine("    mUpdateTimeMs=$updateTimeMs")
        appendLine("    extras={")
        appendLine("      android.title=String ($title)")
        if (lines.size == 1 && !forceTextLinesForSingle) {
            appendLine("      android.bigText=SpannableString (${lines.single()})")
        } else if (lines.isNotEmpty()) {
            val inline = lines.joinToString(", ") { "String ($it)" }
            appendLine("      android.text=String (${lines.size}条新消息)")
            appendLine("      android.textLines=CharSequence[] ([$inline])")
        }
        appendLine("    }")
    }

    private fun buildEmptyDump(): String = "Notification List:\n"

    private data class RealPipelineFixture(
        val db: QingJianDatabase,
        val pipeline: CapturePipelineUseCase,
        val txRepo: RoomTransactionRepository,
        val clock: ClockPort,
    )

    private fun createRealPipeline(nowRef: AtomicLong): RealPipelineFixture {
        val context: Context = ApplicationProvider.getApplicationContext()
        val db = Room.inMemoryDatabaseBuilder(context, QingJianDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val clock = object : ClockPort {
            override fun nowMillis(): Long = nowRef.get()
            override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(nowRef.get()).atZone(zoneId).toLocalDate()
            override fun zoneId(): ZoneId = zone
            override fun elapsedRealtimeMs(): Long = nowRef.get()
        }
        val txRunner = RoomTransactionRunner(db)
        val ledgerRepo = RoomLedgerRepository(db)
        val accountRepo = RoomAccountRepository(db)
        val categoryRepo = RoomCategoryRepository(db)
        val txRepo = RoomTransactionRepository(db)
        val identityRepo = RoomIdentityRepository(db)
        val channelRepo = RoomChannelDefaultRepository(db)
        val captureEventRepo = RoomCaptureEventRepository(db)
        val commitUseCase = CommitTransactionUseCase(
            txRunner = txRunner,
            ledgerRepo = ledgerRepo,
            accountRepo = accountRepo,
            txRepo = txRepo,
            identityRepo = identityRepo,
            clock = clock,
        )
        val pipeline = CapturePipelineUseCase(
            txRunner = txRunner,
            ledgerRepo = ledgerRepo,
            accountRepo = accountRepo,
            categoryRepo = categoryRepo,
            channelDefaultRepo = channelRepo,
            txRepo = txRepo,
            identityRepo = identityRepo,
            captureEventRepo = captureEventRepo,
            commitTransaction = commitUseCase,
            clock = clock,
        )
        return RealPipelineFixture(db, pipeline, txRepo, clock)
    }

    private val noOpFeedback = object : CaptureFeedbackPort {
        override fun showLoading(taskId: Long, message: String) = Unit
        override fun showPendingOverlay(
            taskId: Long,
            candidate: PendingCaptureCandidate,
            countdownSec: Int,
            onCommit: (CaptureUserOverrides?) -> Unit,
            onDismiss: () -> Unit,
            onHandoffToFullEdit: () -> Unit,
        ) = onCommit(null)
        override fun showSavedFeedback(saved: CaptureIngestResult.Saved) = Unit
        override fun showTerminalNotice(message: String) = Unit
        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    private val unusedOcrClient = OcrClient(
        object : RecognitionBackend {
            override suspend fun recognize(
                image: ByteArray,
                onPrepared: (ByteArray) -> Unit,
                stillAllowed: () -> Boolean,
                livePaymentAt: Long?,
                expenseOnly: Boolean,
                origin: String,
            ) = error("unused")
        },
    )

    @Test
    fun `A03 mandatory folded sequence prevents old-line rebooking while preserving duplicate-text append and post-clear repost`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
            val nowRef = AtomicLong(baseWallMs)
            val fixture = createRealPipeline(nowRef)
            try {
                DatabaseSeeder.seedIfEmpty(fixture.db, clock = fixture.clock)
                val pkg = "com.android.bankabc"
                val lineA = "您尾号1375的农行信用卡消费16.99元"
                val lineB = "您尾号1375的农行信用卡消费28.00元"

                val settings = CaptureSettingsSnapshot(
                    bankNotifyEnabled = true,
                    enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    overlayEnabled = false,
                )
                val processor = CaptureProcessor(
                    ledger = fixture.pipeline,
                    tasks = DisabledRecognitionTaskPort,
                    feedback = noOpFeedback,
                    client = unusedOcrClient,
                    settingsProvider = { settings },
                    runtimeScope = this,
                    nowMs = { nowRef.get() },
                    zoneId = { zone },
                )

                var activeDump = buildInboxDump(
                    pkg = pkg,
                    title = "中国农业银行",
                    lines = listOf(lineA),
                    postTimeMs = baseWallMs,
                    creationTimeMs = baseWallMs,
                )
                val watcher = RootBankNotificationWatcher(
                    settingsProvider = { settings },
                    diagnostics = CaptureDiagnosticSink.NoOp,
                    manualDebugRecorderProvider = { null },
                    scope = this,
                    shouldStayActive = { true },
                    ingestNotification = { parsed, allowed ->
                        processor.processBankNotification(parsed = parsed, allowed = allowed)
                    },
                    shell = object : ShellRunner {
                        override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                            RootCommandResult(0, activeDump, "")
                    },
                    nowWallMs = { nowRef.get() },
                    debounceMs = 0L,
                )

                // Step 1: [A] arrives at t=0.
                watcher.inspectPackageNotifications(pkg)
                fixture.txRepo.getAll().map { it.amountCents } shouldBe listOf(1699L)

                // Step 2: 3 minutes later, same folded notification refreshes to [A, B].
                val t2 = baseWallMs + 3 * 60_000L
                nowRef.set(t2)
                activeDump = buildInboxDump(
                    pkg = pkg,
                    title = "中国农业银行",
                    lines = listOf(lineA, lineB),
                    postTimeMs = baseWallMs,
                    creationTimeMs = baseWallMs,
                    updateTimeMs = t2,
                )
                watcher.inspectPackageNotifications(pkg)
                fixture.txRepo.getAll().sortedBy { it.id }.map { it.amountCents } shouldBe listOf(1699L, 2800L)

                // Step 3a: 5 seconds later (same 15s bucket!), appends second identical B -> [A, B, B].
                val t3a = t2 + 5_000L
                nowRef.set(t3a)
                activeDump = buildInboxDump(
                    pkg = pkg,
                    title = "中国农业银行",
                    lines = listOf(lineA, lineB, lineB),
                    postTimeMs = baseWallMs,
                    creationTimeMs = baseWallMs,
                    updateTimeMs = t3a,
                )
                watcher.inspectPackageNotifications(pkg)
                val after3a = fixture.txRepo.getAll().sortedBy { it.id }
                after3a.map { it.amountCents } shouldBe listOf(1699L, 2800L, 2800L)
                // Same-payload within 120s is intentionally preserved and flagged REVIEW by DuplicateDetector.
                after3a[2].reviewState shouldBe TransactionReviewState.REVIEW

                // Step 3b: 3 minutes later (outside 120s window), appends another identical B -> [A, B, B, B].
                val t3b = t3a + 3 * 60_000L
                nowRef.set(t3b)
                activeDump = buildInboxDump(
                    pkg = pkg,
                    title = "中国农业银行",
                    lines = listOf(lineA, lineB, lineB, lineB),
                    postTimeMs = baseWallMs,
                    creationTimeMs = baseWallMs,
                    updateTimeMs = t3b,
                )
                watcher.inspectPackageNotifications(pkg)
                val after3b = fixture.txRepo.getAll().sortedBy { it.id }
                after3b.map { it.amountCents } shouldBe listOf(1699L, 2800L, 2800L, 2800L)
                after3b[3].reviewState shouldBe TransactionReviewState.POSTED

                // Step 4: Notification disappears (healthy empty dump).
                val t4 = t3b + 60_000L
                nowRef.set(t4)
                activeDump = buildEmptyDump()
                watcher.inspectPackageNotifications(pkg)

                // Step 5: Fresh notification [A] arrives after clear.
                val t5 = t4 + 60_000L
                nowRef.set(t5)
                activeDump = buildInboxDump(
                    pkg = pkg,
                    title = "中国农业银行",
                    lines = listOf(lineA),
                    postTimeMs = t5,
                    creationTimeMs = t5,
                )
                watcher.inspectPackageNotifications(pkg)
                val finalTxs = fixture.txRepo.getAll().sortedBy { it.id }
                finalTxs shouldHaveSize 5
                finalTxs.map { it.amountCents } shouldBe listOf(1699L, 2800L, 2800L, 2800L, 1699L)
                finalTxs[0].reviewState shouldBe TransactionReviewState.POSTED
                finalTxs[1].reviewState shouldBe TransactionReviewState.POSTED
                finalTxs[3].reviewState shouldBe TransactionReviewState.POSTED
                finalTxs[4].reviewState shouldBe TransactionReviewState.POSTED
            } finally {
                fixture.db.close()
            }
        }

    @Test
    fun `A03 post-clear fresh notification works via passive notification_cancel, notification_cancel_all, and mCreationTimeMs change without empty dump`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
            val nowRef = AtomicLong(baseWallMs)
            val pkg = "com.android.bankabc"
            val lineA = "您尾号1375的农行信用卡消费16.99元"

            var activeDump = buildInboxDump(pkg, "中国农业银行", listOf(lineA), baseWallMs, notifId = 42, creationTimeMs = baseWallMs)
            val ingested = mutableListOf<Long>()
            val watcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> ingested += parsed.amountCents },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                        RootCommandResult(0, activeDump, "")
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )

            // 1. Initial [A]
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1699L)

            // 2. Passive notification_cancel (NO intermediate empty dump) -> fresh [A] arrives with same key!
            val cancelLine = "1797487400.100 1000 2000 I notification_cancel: [10299,8812,$pkg,42,NULL,0,0,8,0,NULL]"
            val cancelEv = RootNotificationDumpParser.parseNotificationEventLine(cancelLine).shouldNotBeNull()
            cancelEv.isCancel.shouldBeTrue()
            cancelEv.isCancelAll.shouldBeFalse()
            watcher.onNotificationEvent(cancelEv)

            val t2 = baseWallMs + 180_000L
            nowRef.set(t2)
            activeDump = buildInboxDump(pkg, "中国农业银行", listOf(lineA), t2, notifId = 42, creationTimeMs = baseWallMs)
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1699L, 1699L)

            // 3. Passive notification_cancel_all (user clicked "Clear All", pkg=NULL, userId=-1) -> fresh [A] arrives!
            val cancelAllLine = "1797487600.200 1000 2000 I notification_cancel_all: [1000,1234,NULL,-1,0,0,8,NULL]"
            val cancelAllEv = RootNotificationDumpParser.parseNotificationEventLine(cancelAllLine).shouldNotBeNull()
            cancelAllEv.isCancel.shouldBeTrue()
            cancelAllEv.isCancelAll.shouldBeTrue()
            watcher.onNotificationEvent(cancelAllEv)

            val t3 = t2 + 180_000L
            nowRef.set(t3)
            activeDump = buildInboxDump(pkg, "中国农业银行", listOf(lineA), t3, notifId = 42, creationTimeMs = baseWallMs)
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1699L, 1699L, 1699L)

            // 4. NO cancel event and NO empty dump (simulating high-freq WeChat/e-commerce or missed logcat),
            //    only mCreationTimeMs changed because Android recreated the notification!
            val t4 = t3 + 180_000L
            nowRef.set(t4)
            activeDump = buildInboxDump(pkg, "中国农业银行", listOf(lineA), t4, notifId = 42, creationTimeMs = t4)
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1699L, 1699L, 1699L, 1699L)
        }

    @Test
    fun `A03 stale notification sitting in shade does not resurrect old line when folded later`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
            val stalePostedMs = baseWallMs - 10 * 60_000L
            val nowRef = AtomicLong(baseWallMs)
            val pkg = "com.android.bankabc"
            val oldLine = "您尾号1375的农行信用卡消费16.99元"
            val newLine = "您尾号1375的农行信用卡消费39.00元"

            var activeDump = buildInboxDump(
                pkg = pkg,
                title = "中国农业银行",
                lines = listOf(oldLine),
                postTimeMs = stalePostedMs,
                creationTimeMs = stalePostedMs,
            )
            val ingested = mutableListOf<Long>()
            val watcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> ingested += parsed.amountCents },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                        RootCommandResult(0, activeDump, "")
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )

            watcher.inspectPackageNotifications(pkg)
            ingested.shouldBeEmpty()

            val t2 = baseWallMs + 60_000L
            nowRef.set(t2)
            activeDump = buildInboxDump(
                pkg = pkg,
                title = "中国农业银行",
                lines = listOf(oldLine, newLine),
                postTimeMs = stalePostedMs,
                creationTimeMs = stalePostedMs,
                updateTimeMs = t2,
            )
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(3900L)
        }

    @Test
    fun `A03 explicit baseline seeding suppresses pre-existing shade notifications while accepting later appended lines`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
            val nowRef = AtomicLong(baseWallMs)
            val pkg = "com.android.bankabc"
            val existingLine = "您尾号1375的农行信用卡消费16.99元"
            val newLine = "您尾号1375的农行信用卡消费45.00元"

            val initialDump = buildInboxDump(pkg, "中国农业银行", listOf(existingLine), baseWallMs, creationTimeMs = baseWallMs)
            var activeDump = initialDump
            val ingested = mutableListOf<Long>()
            val watcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> ingested += parsed.amountCents },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                        RootCommandResult(0, activeDump, "")
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )

            watcher.seedActiveBaseline(RootNotificationDumpParser.parseActiveNotifications(initialDump, pkg))
            watcher.inspectPackageNotifications(pkg)
            ingested.shouldBeEmpty()

            val t2 = baseWallMs + 120_000L
            nowRef.set(t2)
            activeDump = buildInboxDump(pkg, "中国农业银行", listOf(existingLine, newLine), baseWallMs, creationTimeMs = baseWallMs, updateTimeMs = t2)
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(4500L)
        }

    @Test
    fun `A03 failed or malformed dumpsys poll never clears tracked state and causes mass rebooking`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
            val nowRef = AtomicLong(baseWallMs)
            val pkg = "com.android.bankabc"
            val lineA = "您尾号1375的农行信用卡消费16.99元"
            val lineB = "您尾号1375的农行信用卡消费28.00元"

            var nextResult = RootCommandResult(
                0,
                buildInboxDump(pkg, "中国农业银行", listOf(lineA), baseWallMs, creationTimeMs = baseWallMs),
                "",
            )
            val ingested = mutableListOf<Long>()
            val watcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> ingested += parsed.amountCents },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult = nextResult
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )

            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1699L)

            val t2 = baseWallMs + 3 * 60_000L
            nowRef.set(t2)
            nextResult = RootCommandResult(1, "", "service notification not found")
            watcher.inspectPackageNotifications(pkg)
            nextResult = RootCommandResult(-1, "", "timeout", timedOut = true)
            watcher.inspectPackageNotifications(pkg)
            nextResult = RootCommandResult(0, "", "permission denied")
            watcher.inspectPackageNotifications(pkg)
            nextResult = RootCommandResult(0, "Can't find service: notification", "")
            watcher.inspectPackageNotifications(pkg)

            nextResult = RootCommandResult(
                0,
                buildInboxDump(pkg, "中国农业银行", listOf(lineA, lineB), baseWallMs, creationTimeMs = baseWallMs, updateTimeMs = t2),
                "",
            )
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1699L, 2800L)
        }

    @Test
    fun `A03 LCS delta handles rolling window evictions, prepends, identical refresh, shrinks, and random line sequences`() =
        runBugProperty(
            bugId = "A03",
            testName = "folded_line_tracker_lcs_and_rolling_window_invariants",
            iterations = 50,
        ) { config ->
            val baseMs = 1_797_487_320_000L
            fun runSeq(steps: List<List<String>>): List<List<String>> {
                val tracker = FoldedNotificationLineTracker(watcherStartedAtMs = baseMs)
                return steps.mapIndexed { i, lines ->
                    val gen = tracker.beginScan()
                    val rec = ActiveNotificationRecord(
                        key = "0|com.android.bankabc|1|null|10299",
                        packageName = "com.android.bankabc",
                        userId = 0,
                        postTimeMs = baseMs + i * 60_000L,
                        title = "中国农业银行",
                        text = "",
                        bigText = "",
                        textLines = lines,
                        notificationId = 1,
                        creationTimeMs = baseMs,
                    )
                    val plan = tracker.planDelta(rec, lines, gen)
                    if (plan.deltaLines.isEmpty()) {
                        plan.commitNoDeltaIfNeeded()
                    } else {
                        plan.deltaLines.forEach(plan::commitLine)
                    }
                    plan.deltaLines.map { it.body }
                }
            }

            // Rolling window eviction: [A,B,C] -> [B,C,D] -> [C,D,D] -> [D,D,A]
            runSeq(
                listOf(
                    listOf("A", "B", "C"),
                    listOf("B", "C", "D"),
                    listOf("C", "D", "D"),
                    listOf("D", "D", "A"),
                ),
            ) shouldBe listOf(
                listOf("A", "B", "C"),
                listOf("D"),
                listOf("D"),
                listOf("A"),
            )

            // R02: pure rotation / reorder without frequency increase MUST NOT emit existing lines as new events.
            runSeq(listOf(listOf("A", "B", "C"), listOf("B", "C", "A"))) shouldBe listOf(listOf("A", "B", "C"), emptyList())
            runSeq(listOf(listOf("C", "B", "A"), listOf("A", "C", "B"))) shouldBe listOf(listOf("C", "B", "A"), emptyList())

            // Prepend order (newest on top): [A] -> [B, A] -> [B, B, A]
            runSeq(listOf(listOf("A"), listOf("B", "A"), listOf("B", "B", "A"))) shouldBe
                listOf(listOf("A"), listOf("B"), listOf("B"))

            // Identical lines timestamp refresh: [A, B] -> [A, B] -> empty delta
            runSeq(listOf(listOf("A", "B"), listOf("A", "B"))) shouldBe listOf(listOf("A", "B"), emptyList())

            // Shrink then re-add: [A, B] -> [A] (no delta) -> [A, B] (emits new B); [A, B, A] -> [A, B] (no delta)
            runSeq(listOf(listOf("A", "B"), listOf("A"), listOf("A", "B"))) shouldBe
                listOf(listOf("A", "B"), emptyList(), listOf("B"))
            runSeq(listOf(listOf("A", "B", "A"), listOf("A", "B"))) shouldBe
                listOf(listOf("A", "B", "A"), emptyList())

            // Property check: appending arbitrary suffix lines to any prefix emits EXACTLY that suffix.
            val tokenArb = Arb.element("L1", "L2", "L3", "L4", "L5")
            val listArb = Arb.list(tokenArb, 1..6)
            checkAll(config, listArb, listArb) { prefix, suffix ->
                val out = runSeq(listOf(prefix, prefix + suffix))
                out[0] shouldBe prefix
                out[1] shouldBe suffix
            }
        }

    @Test
    fun `A03 partial failure or cancellation mid-batch commits only succeeded lines and retries only failed remainder`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
            val nowRef = AtomicLong(baseWallMs)
            val pkg = "com.android.bankabc"
            val lineA = "您尾号1375的农行信用卡消费10.00元"
            val lineB = "您尾号1375的农行信用卡消费20.00元"
            val lineC = "您尾号1375的农行信用卡消费30.00元"

            var activeDump = buildInboxDump(pkg, "中国农业银行", listOf(lineA), baseWallMs, creationTimeMs = baseWallMs)
            val ingested = mutableListOf<Long>()
            var failCMode: String? = null

            val watcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ ->
                    if (parsed.amountCents == 3000L) {
                        when (failCMode) {
                            "error" -> throw IllegalStateException("transient error")
                            "cancel" -> throw CancellationException("transient cancel")
                        }
                    }
                    ingested += parsed.amountCents
                },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                        RootCommandResult(0, activeDump, "")
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )

            // Commit A
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1000L)

            // Refresh to [A, B, C] where B succeeds and C throws runtime error
            val t2 = baseWallMs + 180_000L
            nowRef.set(t2)
            activeDump = buildInboxDump(pkg, "中国农业银行", listOf(lineA, lineB, lineC), baseWallMs, creationTimeMs = baseWallMs, updateTimeMs = t2)
            failCMode = "error"
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1000L, 2000L)

            // Next retry throws CancellationException on C -> B MUST NOT re-ingest!
            failCMode = "cancel"
            shouldThrow<CancellationException> { watcher.inspectPackageNotifications(pkg) }
            ingested shouldBe listOf(1000L, 2000L)

            // Final healthy retry ingests ONLY C!
            failCMode = null
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1000L, 2000L, 3000L)
        }

    @Test
    fun `A03 concurrent multi-notification, dual-user isolation, missing key fallback, and mid-scan cancel fencing`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
            val nowRef = AtomicLong(baseWallMs)
            val pkg = "com.android.bankabc"
            val line1 = "您尾号1375的农行信用卡消费11.00元"
            val line2 = "您尾号1375的农行信用卡消费22.00元"
            val line3 = "您尾号1375的农行信用卡消费33.00元"

            // Two notifications in same package (u0 id=1 with missing key= & u999 id=1 with explicit key)
            var activeDump = buildString {
                appendLine("Notification List:")
                appendRecordBlock(pkg, "中国农业银行", listOf(line1), baseWallMs, notifId = 1, userId = 0, key = null)
                appendRecordBlock(pkg, "中国农业银行", listOf(line2), baseWallMs, notifId = 1, userId = 999, key = "999|$pkg|1|null|99910299")
            }
            val ingested = mutableListOf<Long>()
            val enteredDump = CompletableDeferred<Unit>()
            val releaseDump = CompletableDeferred<Unit>()
            var blockShell = false

            val watcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> ingested += parsed.amountCents },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                        if (blockShell) {
                            enteredDump.complete(Unit)
                            releaseDump.await()
                        }
                        return RootCommandResult(0, activeDump, "")
                    }
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )

            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1100L, 2200L)

            // Refresh u0 missing-key record timestamp + append line3 while u999 stays unchanged -> only line3 ingests!
            val t2 = baseWallMs + 180_000L
            nowRef.set(t2)
            activeDump = buildString {
                appendLine("Notification List:")
                appendRecordBlock(pkg, "中国农业银行", listOf(line1, line3), baseWallMs, notifId = 1, userId = 0, key = null, updateTimeMs = t2)
                appendRecordBlock(pkg, "中国农业银行", listOf(line2), baseWallMs, notifId = 1, userId = 999, key = "999|$pkg|1|null|99910299", updateTimeMs = t2)
            }
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1100L, 2200L, 3300L)

            // Mid-scan cancel fencing: start scan for u0 id=2, cancel it mid-shell, verify stale scan does NOT resurrect it.
            val t3 = t2 + 60_000L
            nowRef.set(t3)
            activeDump = buildInboxDump(pkg, "中国农业银行", listOf(line1), t3, notifId = 2, userId = 0)
            blockShell = true
            val scanJob = launch { watcher.inspectPackageNotifications(pkg) }
            runCurrent()
            enteredDump.isCompleted.shouldBeTrue()
            watcher.onNotificationEvent(
                RootNotificationEvent(userId = 0, packageName = pkg, notificationId = 2, eventEpochMs = t3, isCancel = true),
            )
            releaseDump.complete(Unit)
            scanJob.join()
            // Because cancel occurred mid-scan, the stale commit is fenced out; a fresh repost of id=2 MUST process!
            blockShell = false
            val t4 = t3 + 60_000L
            nowRef.set(t4)
            activeDump = buildInboxDump(pkg, "中国农业银行", listOf(line1), t4, notifId = 2, userId = 0)
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1100L, 2200L, 3300L, 1100L, 1100L)
        }

    @Test
    fun `A03 cold-start unseen multi-line notification routes timeless lines to REVIEW while preserving explicit-time and fresh bursts`() =
        runTest(StandardTestDispatcher()) {
            val watcherStartMs = Instant.parse("2026-12-17T06:05:00Z").toEpochMilli()
            val nowRef = AtomicLong(watcherStartMs)
            val pkg = "com.android.bankabc"
            val timelessLine = "您尾号1375的农行信用卡消费16.99元"
            val explicitTimeLine = "您尾号1375的农行信用卡于12月17日14:04消费28.00元"

            // 1. Cold-unseen multi-line folded notification spanning 3 minutes -> timeless line -> requireReview=true, explicit -> false.
            val coldDump = buildInboxDump(
                pkg = pkg,
                title = "中国农业银行",
                lines = listOf(timelessLine, explicitTimeLine),
                postTimeMs = watcherStartMs - 180_000L,
                creationTimeMs = watcherStartMs - 180_000L,
                updateTimeMs = watcherStartMs,
            )
            val parsedList = mutableListOf<ParsedBankNotification>()
            val watcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> parsedList += parsed },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                        RootCommandResult(0, coldDump, "")
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )
            watcher.inspectPackageNotifications(pkg)
            parsedList shouldHaveSize 2
            parsedList[0].requireReview.shouldBeTrue()
            parsedList[0].toParsedBill().reliable.shouldBeFalse()
            parsedList[1].requireReview.shouldBeFalse()
            parsedList[1].toParsedBill().reliable.shouldBeTrue()

            // 2. Fresh 2-line burst within 5 seconds after watcher startup -> BOTH stay POSTED (requireReview=false).
            val burstStart = watcherStartMs + 60_000L
            nowRef.set(burstStart + 5_000L)
            val burstDump = buildInboxDump(
                pkg = pkg,
                title = "中国农业银行",
                lines = listOf(timelessLine, "您尾号1375的农行信用卡消费19.00元"),
                postTimeMs = burstStart,
                notifId = 9,
                creationTimeMs = burstStart,
                updateTimeMs = burstStart + 5_000L,
            )
            val burstList = mutableListOf<ParsedBankNotification>()
            val burstWatcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> burstList += parsed },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                        RootCommandResult(0, burstDump, "")
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )
            burstWatcher.inspectPackageNotifications(pkg)
            burstList shouldHaveSize 2
            burstList.all { !it.requireReview }.shouldBeTrue()
        }

    @Test
    fun `A03 folded refresh deduplication works across bank, wallet, SMS, and e-commerce channels plus LRU cap`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
            val nowRef = AtomicLong(baseWallMs)
            val dumpsByPkg = HashMap<String, String>()
            val ingested = mutableListOf<Pair<String, Long>>()

            val watcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(
                            BankNotificationApp.ALIPAY_NOTIFY.id,
                            BankNotificationApp.WECHAT_NOTIFY.id,
                            BankNotificationApp.SMS.id,
                            BankNotificationApp.JD_NOTIFY.id,
                        ),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> ingested += (parsed.packageName to parsed.amountCents) },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                        val pkg = dumpsByPkg.keys.firstOrNull { command.contains("pkg=$it") }
                        return RootCommandResult(0, pkg?.let { dumpsByPkg[it] }.orEmpty(), "")
                    }
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )

            data class ChannelCase(
                val pkg: String,
                val title1: String,
                val title2: String,
                val lineA: String,
                val lineB: String,
                val amtA: Long,
                val amtB: Long,
            )
            val cases = listOf(
                ChannelCase(
                    pkg = PaymentApps.ALIPAY,
                    title1 = "支付宝",
                    title2 = "支付宝",
                    lineA = "交易提醒：你有一笔12.50元的支出",
                    lineB = "交易提醒：你有一笔18.00元的支出",
                    amtA = 1250L,
                    amtB = 1800L,
                ),
                ChannelCase(
                    pkg = PaymentApps.WECHAT,
                    title1 = "微信支付",
                    title2 = "[2条] 微信支付",
                    lineA = "微信支付凭证：已支付9.90元，商户：瑞幸咖啡",
                    lineB = "微信支付凭证：已支付15.00元，商户：星巴克",
                    amtA = 990L,
                    amtB = 1500L,
                ),
                ChannelCase(
                    pkg = "com.oplus.mms",
                    title1 = "95599",
                    title2 = "95599",
                    lineA = "【中国农业银行】您尾号1375信用卡消费25.00元。",
                    lineB = "【中国农业银行】您尾号1375信用卡消费36.00元。",
                    amtA = 2500L,
                    amtB = 3600L,
                ),
                ChannelCase(
                    pkg = PaymentApps.JD,
                    title1 = "退款成功提醒",
                    title2 = "退款成功提醒",
                    lineA = "您的订单【测试商品甲】已退款21.00元至农业银行信用卡*1375",
                    lineB = "您的订单【测试商品乙】已退款42.00元至农业银行信用卡*1375",
                    amtA = 2100L,
                    amtB = 4200L,
                ),
            )

            // Poll 1: [A]
            for (c in cases) {
                dumpsByPkg[c.pkg] = buildInboxDump(c.pkg, c.title1, listOf(c.lineA), baseWallMs, creationTimeMs = baseWallMs)
                watcher.inspectPackageNotifications(c.pkg)
            }
            // Poll 2 (3 min later): [A, B] with refreshed timestamp & changed folded title count for WeChat
            val t2 = baseWallMs + 180_000L
            nowRef.set(t2)
            for (c in cases) {
                dumpsByPkg[c.pkg] = buildInboxDump(
                    c.pkg, c.title2, listOf(c.lineA, c.lineB), baseWallMs, creationTimeMs = baseWallMs, updateTimeMs = t2,
                )
                watcher.inspectPackageNotifications(c.pkg)
            }

            for (c in cases) {
                ingested.filter { it.first == c.pkg }.map { it.second } shouldBe listOf(c.amtA, c.amtB)
            }

            // LRU eviction cap strictly bounds tracker memory <= MAX_TRACKED_NOTIFICATIONS (256).
            val lruTracker = FoldedNotificationLineTracker(watcherStartedAtMs = baseWallMs)
            repeat(FoldedNotificationLineTracker.MAX_TRACKED_NOTIFICATIONS + 40) { i ->
                val gen = lruTracker.beginScan()
                val rec = ActiveNotificationRecord(
                    key = "0|com.android.bankabc|$i|null|10299",
                    packageName = "com.android.bankabc",
                    userId = 0,
                    postTimeMs = baseWallMs,
                    title = "中国农业银行",
                    text = "line-$i",
                    bigText = "",
                    notificationId = i,
                )
                val plan = lruTracker.planDelta(rec, listOf("line-$i"), gen)
                plan.deltaLines.forEach(plan::commitLine)
            }
            lruTracker.trackedCount() shouldBe FoldedNotificationLineTracker.MAX_TRACKED_NOTIFICATIONS
        }

    @Test
    fun `A03 command builder guards dump header exit status and forwards passive cancel only for low-frequency packages`() {
        val bankDumpCmd = RootEventCommandBuilder.buildScopedNotificationDumpCommand("com.android.bankabc")
        bankDumpCmd shouldContain "hdr=1"
        bankDumpCmd shouldContain "test \"\$hdr\" = 1"
        bankDumpCmd shouldNotContain "grep"

        val wechatDumpCmd = RootEventCommandBuilder.buildScopedNotificationDumpCommand(
            PaymentApps.WECHAT,
            wechatPaymentKeywordFilter = true,
        )
        wechatDumpCmd shouldContain "hdr=1"
        wechatDumpCmd shouldContain "test \"\$hdr\" = 1"
        wechatDumpCmd shouldNotContain "grep"

        // Low-frequency bank + SMS get passive notification_cancel (NO ROOT_WAKE); high-frequency WeChat/JD do NOT!
        val mixedStreamCmd = RootEventCommandBuilder.buildEventStreamCommand(
            ownPackage = "com.evenau25.qingjian",
            targetPackages = emptyList(),
            bankNotificationPackages = listOf("com.android.bankabc", "com.oplus.mms", PaymentApps.WECHAT, PaymentApps.JD),
        )
        val cancelSection = mixedStreamCmd.substringAfter("*notification_cancel:*)")
        cancelSection shouldContain "*com.android.bankabc*"
        cancelSection shouldContain "*com.oplus.mms*"
        cancelSection shouldNotContain PaymentApps.WECHAT
        cancelSection shouldNotContain PaymentApps.JD
        cancelSection shouldNotContain "ROOT_WAKE"
        cancelSection shouldNotContain "start-foreground-service"
        mixedStreamCmd shouldContain "*notification_cancel_all*)"

        // Pure high-frequency passive package list: zero notification_cancel branch, only passive notification_cancel_all, zero ROOT_WAKE!
        val passiveOnlyStream = RootEventCommandBuilder.buildEventStreamCommand(
            ownPackage = "com.evenau25.qingjian",
            targetPackages = emptyList(),
            bankNotificationPackages = listOf(PaymentApps.WECHAT, PaymentApps.JD, PaymentApps.PINDUODUO),
        )
        passiveOnlyStream shouldNotContain "*notification_cancel:*)"
        passiveOnlyStream shouldContain "*notification_cancel_all*)"
        passiveOnlyStream shouldNotContain "ROOT_WAKE"
        passiveOnlyStream shouldNotContain "start-foreground-service"
    }

    @Test
    fun `R02 folded notification reorder with new arrival does not re-post existing line and keeps total 80_49`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
            val nowRef = AtomicLong(baseWallMs)
            val fixture = createRealPipeline(nowRef)
            try {
                DatabaseSeeder.seedIfEmpty(fixture.db, clock = fixture.clock)
                val pkg = "com.android.bankabc"
                val lineA = "您尾号1375的农行信用卡消费16.99元"
                val lineB = "您尾号1375的农行信用卡消费28.00元"
                val lineC = "您尾号1375的农行信用卡消费35.50元"
                val lineT1 = "您尾号1375的农行信用卡于12月17日14:00消费10.00元"
                val lineT2 = "您尾号1375的农行信用卡于12月17日14:01消费20.00元"
                val lineT3 = "您尾号1375的农行信用卡于12月17日14:04消费30.00元"

                val settings = CaptureSettingsSnapshot(
                    bankNotifyEnabled = true,
                    enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    overlayEnabled = false,
                )
                val processor = CaptureProcessor(
                    ledger = fixture.pipeline,
                    tasks = DisabledRecognitionTaskPort,
                    feedback = noOpFeedback,
                    client = unusedOcrClient,
                    settingsProvider = { settings },
                    runtimeScope = this,
                    nowMs = { nowRef.get() },
                    zoneId = { zone },
                )

                var activeDump = buildInboxDump(
                    pkg = pkg,
                    title = "中国农业银行",
                    lines = listOf(lineA, lineB),
                    postTimeMs = baseWallMs,
                    creationTimeMs = baseWallMs,
                )
                val watcher = RootBankNotificationWatcher(
                    settingsProvider = { settings },
                    diagnostics = CaptureDiagnosticSink.NoOp,
                    manualDebugRecorderProvider = { null },
                    scope = this,
                    shouldStayActive = { true },
                    ingestNotification = { parsed, allowed ->
                        processor.processBankNotification(parsed = parsed, allowed = allowed)
                    },
                    shell = object : ShellRunner {
                        override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                            RootCommandResult(0, activeDump, "")
                    },
                    nowWallMs = { nowRef.get() },
                    debounceMs = 0L,
                )

                val accountRepo = RoomAccountRepository(fixture.db)
                val initialBalances = accountRepo.getAll().associate { it.id to it.balanceCents }

                // Poll 1 (t=0): [A(16.99), B(28.00)] without independent line timestamps.
                watcher.inspectPackageNotifications(pkg)
                val afterPoll1 = fixture.txRepo.getAll().sortedBy { it.id }
                afterPoll1.map { it.amountCents } shouldBe listOf(1699L, 2800L)
                afterPoll1.all { it.reviewState == TransactionReviewState.POSTED }.shouldBeTrue()

                // Poll 2 (t=+3min): publisher reorders [A, B] -> [B, A, C(35.50)].
                // MUST emit/post ONLY C; total = 3 POSTED items = 80.49 yuan (8049 cents), NEVER re-debit A!
                val t2 = baseWallMs + 3 * 60_000L
                nowRef.set(t2)
                activeDump = buildInboxDump(
                    pkg = pkg,
                    title = "中国农业银行",
                    lines = listOf(lineB, lineA, lineC),
                    postTimeMs = baseWallMs,
                    creationTimeMs = baseWallMs,
                    updateTimeMs = t2,
                )
                watcher.inspectPackageNotifications(pkg)
                val afterPoll2 = fixture.txRepo.getAll().sortedBy { it.id }
                afterPoll2 shouldHaveSize 3
                afterPoll2.map { it.amountCents } shouldBe listOf(1699L, 2800L, 3550L)
                afterPoll2.sumOf { it.amountCents } shouldBe 8049L
                afterPoll2.all { it.reviewState == TransactionReviewState.POSTED }.shouldBeTrue()
                val totalAbsBalanceDelta = accountRepo.getAll().sumOf { acc ->
                    kotlin.math.abs(acc.balanceCents - (initialBalances[acc.id] ?: 0L))
                }
                totalAbsBalanceDelta shouldBe 8049L

                // Poll 3 (t=+6min): pure cyclic rotation [C, A, B] -> zero new transactions!
                val t3 = t2 + 3 * 60_000L
                nowRef.set(t3)
                activeDump = buildInboxDump(
                    pkg = pkg,
                    title = "中国农业银行",
                    lines = listOf(lineC, lineA, lineB),
                    postTimeMs = baseWallMs,
                    creationTimeMs = baseWallMs,
                    updateTimeMs = t3,
                )
                watcher.inspectPackageNotifications(pkg)
                fixture.txRepo.getAll() shouldHaveSize 3

                // Poll 4 (t=+9min): reorder + genuine duplicate-text line [A, C, B, A] -> emits ONLY the 2nd A!
                val t4 = t3 + 3 * 60_000L
                nowRef.set(t4)
                activeDump = buildInboxDump(
                    pkg = pkg,
                    title = "中国农业银行",
                    lines = listOf(lineA, lineC, lineB, lineA),
                    postTimeMs = baseWallMs,
                    creationTimeMs = baseWallMs,
                    updateTimeMs = t4,
                )
                watcher.inspectPackageNotifications(pkg)
                val afterPoll4 = fixture.txRepo.getAll().sortedBy { it.id }
                afterPoll4.map { it.amountCents } shouldBe listOf(1699L, 2800L, 3550L, 1699L)
                afterPoll4.all { it.reviewState == TransactionReviewState.POSTED }.shouldBeTrue()

                // Poll 5 & 6: explicit-timestamp lines reordered [T1, T2] -> [T2, T1, T3] also never duplicate T1.
                val t5 = t4 + 3 * 60_000L
                nowRef.set(t5)
                activeDump = buildString {
                    appendLine("Notification List:")
                    appendRecordBlock(pkg, "中国农业银行", listOf(lineA, lineC, lineB, lineA), baseWallMs, notifId = 1, creationTimeMs = baseWallMs, updateTimeMs = t4)
                    appendRecordBlock(pkg, "中国农业银行", listOf(lineT1, lineT2), t5, notifId = 2, creationTimeMs = t5)
                }
                watcher.inspectPackageNotifications(pkg)
                fixture.txRepo.getAll().sortedBy { it.id }.map { it.amountCents } shouldBe
                    listOf(1699L, 2800L, 3550L, 1699L, 1000L, 2000L)

                val t6 = t5 + 3 * 60_000L
                nowRef.set(t6)
                activeDump = buildString {
                    appendLine("Notification List:")
                    appendRecordBlock(pkg, "中国农业银行", listOf(lineA, lineC, lineB, lineA), baseWallMs, notifId = 1, creationTimeMs = baseWallMs, updateTimeMs = t4)
                    appendRecordBlock(pkg, "中国农业银行", listOf(lineT2, lineT1, lineT3), t5, notifId = 2, creationTimeMs = t5, updateTimeMs = t6)
                }
                watcher.inspectPackageNotifications(pkg)
                fixture.txRepo.getAll().sortedBy { it.id }.map { it.amountCents } shouldBe
                    listOf(1699L, 2800L, 3550L, 1699L, 1000L, 2000L, 3000L)
            } finally {
                fixture.db.close()
            }
        }

    @Test
    fun `R02 tracker reorder frequency guard blocks permutation duplicates while preserving duplicates, sliding window, and partial retry`() =
        runBugProperty(
            bugId = "R02",
            testName = "folded_line_tracker_reorder_frequency_guard",
            iterations = 60,
        ) { config ->
            val baseMs = 1_797_487_320_000L
            fun makeRecord(lines: List<String>, step: Int, creationMs: Long = baseMs) = ActiveNotificationRecord(
                key = "0|com.android.bankabc|1|null|10299",
                packageName = "com.android.bankabc",
                userId = 0,
                postTimeMs = baseMs + step * 60_000L,
                title = "中国农业银行",
                text = "",
                bigText = "",
                textLines = lines,
                notificationId = 1,
                creationTimeMs = creationMs,
            )

            fun runSeq(steps: List<List<String>>): List<List<String>> {
                val tracker = FoldedNotificationLineTracker(watcherStartedAtMs = baseMs)
                return steps.mapIndexed { i, lines ->
                    val gen = tracker.beginScan()
                    val plan = tracker.planDelta(makeRecord(lines, i), lines, gen)
                    if (plan.deltaLines.isEmpty()) {
                        plan.commitNoDeltaIfNeeded()
                    } else {
                        plan.deltaLines.forEach(plan::commitLine)
                    }
                    plan.deltaLines.map { it.body }
                }
            }

            // Reorder + new arrival: [A, B] -> [B, A, C] emits ONLY [C].
            runSeq(listOf(listOf("A", "B"), listOf("B", "A", "C"))) shouldBe
                listOf(listOf("A", "B"), listOf("C"))
            // Pure swap / reversal / cyclic rotation without frequency increase emits nothing.
            runSeq(listOf(listOf("A", "B"), listOf("B", "A"))) shouldBe
                listOf(listOf("A", "B"), emptyList())
            runSeq(listOf(listOf("A", "B", "C"), listOf("B", "C", "A"))) shouldBe
                listOf(listOf("A", "B", "C"), emptyList())
            runSeq(listOf(listOf("C", "B", "A"), listOf("A", "C", "B"))) shouldBe
                listOf(listOf("C", "B", "A"), emptyList())
            // Reorder + duplicate of existing line emits ONLY the excess occurrence.
            runSeq(listOf(listOf("A", "B"), listOf("B", "A", "A"))) shouldBe
                listOf(listOf("A", "B"), listOf("A"))
            runSeq(listOf(listOf("A", "B"), listOf("B", "A", "B"))) shouldBe
                listOf(listOf("A", "B"), listOf("B"))
            // Genuine duplicate append and sliding window eviction + arrival remain intact.
            runSeq(listOf(listOf("A", "B"), listOf("A", "B", "B"))) shouldBe
                listOf(listOf("A", "B"), listOf("B"))
            runSeq(listOf(listOf("A", "B", "C"), listOf("B", "C", "D"), listOf("C", "D", "D"), listOf("D", "D", "A"))) shouldBe
                listOf(listOf("A", "B", "C"), listOf("D"), listOf("D"), listOf("A"))
            // Shrink -> reorder -> re-add emits the new line cleanly.
            runSeq(listOf(listOf("A", "B", "B"), listOf("A", "B"), listOf("B", "A"), listOf("B", "A", "B"))) shouldBe
                listOf(listOf("A", "B", "B"), emptyList(), emptyList(), listOf("B"))

            // Partial failure retry during reorder: [A, B] -> [B, A, C, D] where C commits and D fails -> retry emits ONLY D.
            run {
                val tracker = FoldedNotificationLineTracker(watcherStartedAtMs = baseMs)
                val p1 = tracker.planDelta(makeRecord(listOf("A", "B"), 0), listOf("A", "B"), tracker.beginScan())
                p1.deltaLines.forEach(p1::commitLine)

                val p2 = tracker.planDelta(makeRecord(listOf("B", "A", "C", "D"), 1), listOf("B", "A", "C", "D"), tracker.beginScan())
                p2.deltaLines.map { it.body } shouldBe listOf("C", "D")
                p2.commitLine(p2.deltaLines[0]) // Commit C only; D fails transiently.

                val p3 = tracker.planDelta(makeRecord(listOf("B", "A", "C", "D"), 2), listOf("B", "A", "C", "D"), tracker.beginScan())
                p3.deltaLines.map { it.body } shouldBe listOf("D")
                p3.commitLine(p3.deltaLines[0])

                // Also when the single new line fails on [A, B] -> [B, A, E], retry still skips A/B and retries ONLY E.
                val tracker2 = FoldedNotificationLineTracker(watcherStartedAtMs = baseMs)
                val q1 = tracker2.planDelta(makeRecord(listOf("A", "B"), 0), listOf("A", "B"), tracker2.beginScan())
                q1.deltaLines.forEach(q1::commitLine)
                val q2 = tracker2.planDelta(makeRecord(listOf("B", "A", "E"), 1), listOf("B", "A", "E"), tracker2.beginScan())
                q2.deltaLines.map { it.body } shouldBe listOf("E")
                // Do not commit E (simulating failure); retry next scan.
                val q3 = tracker2.planDelta(makeRecord(listOf("B", "A", "E"), 2), listOf("B", "A", "E"), tracker2.beginScan())
                q3.deltaLines.map { it.body } shouldBe listOf("E")
            }

            // Property: for any previous list and any added multiset, shuffling prev+extra emits EXACTLY extra's multiset.
            val tokenArb = Arb.element("L1", "L2", "L3", "L4", "L5")
            val prevArb = Arb.list(tokenArb, 1..6)
            val extraArb = Arb.list(tokenArb, 0..4)
            checkAll(config, prevArb, extraArb, Arb.int(1..10_000)) { prev, extra, seed ->
                val rng = kotlin.random.Random(seed)
                val permutedOnly = prev.shuffled(rng)
                runSeq(listOf(prev, permutedOnly))[1].shouldBeEmpty()

                val shuffledCombined = (prev + extra).shuffled(rng)
                val emitted = runSeq(listOf(prev, shuffledCombined))[1]
                emitted.groupingBy { it }.eachCount() shouldBe extra.groupingBy { it }.eachCount()
            }
        }
}
