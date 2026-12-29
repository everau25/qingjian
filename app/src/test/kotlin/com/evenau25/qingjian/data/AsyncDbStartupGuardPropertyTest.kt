/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data

import com.evenau25.qingjian.AsyncDatabaseOpenCoordinator
import com.evenau25.qingjian.ColdStartAutoHealCoordinator
import com.evenau25.qingjian.DisabledCaptureLedgerPort
import com.evenau25.qingjian.LiveCaptureLedgerPort
import com.evenau25.qingjian.data.db.DbOpenDecision
import com.evenau25.qingjian.data.db.DbSnapshotManager
import com.evenau25.qingjian.data.db.PreUpgradeDbGuard
import com.evenau25.qingjian.data.db.PropertiesDbMetaStore
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.db.copyAtomically
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Property & regression tests for `P0-2` (async [PreUpgradeDbGuard] + disk-full safe fallback):
 * 1. Snapshot creation `IOException` / `SecurityException` returns [DbOpenDecision.BackupFailed]
 *    without throwing, without mutating `qingjian.db`, and cleans up partial `.tmp` / sidecar files;
 *    retrying once storage recovers succeeds cleanly.
 * 2. [AsyncDatabaseOpenCoordinator] enforces safe `Opening -> BackupFailed -> Opening -> Ready`,
 *    `Opening -> DowngradeBlocked`, serialized retry under contention, and `awaitSettled()` suspension
 *    for cold-started receivers/services.
 * 3. Source-level guards confirm `QingJianApp.onCreate` never calls `openGuarded` synchronously on
 *    the main thread and all cold-start receivers/service await `awaitDatabaseReady()`.
 */
class AsyncDbStartupGuardPropertyTest {

    private fun sqliteBytes(userVersion: Int, tag: Int): ByteArray {
        val bytes = ByteArray(128)
        "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        bytes[60] = ((userVersion ushr 24) and 0xFF).toByte()
        bytes[61] = ((userVersion ushr 16) and 0xFF).toByte()
        bytes[62] = ((userVersion ushr 8) and 0xFF).toByte()
        bytes[63] = (userVersion and 0xFF).toByte()
        for (i in 100 until bytes.size) {
            bytes[i] = ((tag * 17 + i) and 0xFF).toByte()
        }
        return bytes
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("qingjian-p0-2-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `P0-2 snapshot IOException and SecurityException return BackupFailed, clean up tmp files, keep db untouched, and recover on retry`() =
        runBugProperty(
            bugId = "P0-2",
            testName = "pre_upgrade_backup_failure_and_retry_recovery",
            iterations = 30,
        ) { config ->
            val failureKindArb = Arb.element("enospc", "security", "wal_enospc", "unwritable_dir")
            checkAll(
                config,
                Arb.int(1..4),
                Arb.int(1..10),
                Arb.boolean(),
                failureKindArb,
            ) { oldDbVer, oldAppCode, schemaUpgrade, failureKind ->
                withTempDir { root ->
                    val dbFile = File(root, QingJianDatabase.DB_NAME)
                    val walFile = File("${dbFile.path}-wal")
                    val snapshotDir = File(root, PreUpgradeDbGuard.SNAPSHOT_DIR_NAME)
                    val metaStore = PropertiesDbMetaStore(File(root, PreUpgradeDbGuard.META_FILE_NAME))
                    val originalDb = sqliteBytes(oldDbVer, oldAppCode)
                    val originalWal = byteArrayOf(0x37, 0x7F, 0x06, 0x82.toByte(), oldAppCode.toByte())
                    dbFile.writeBytes(originalDb)
                    walFile.writeBytes(originalWal)

                    var failCopy = true
                    val manager = DbSnapshotManager(
                        dbFile = dbFile,
                        snapshotDir = snapshotDir,
                        clockMs = { 1_760_000_000_000L },
                        copyFile = { src, dst ->
                            if (!failCopy) {
                                copyAtomically(src, dst)
                            } else {
                                when (failureKind) {
                                    "enospc" -> {
                                        dst.parentFile?.mkdirs()
                                        val tmp = File(dst.parentFile, "${dst.name}.tmp")
                                        tmp.writeBytes(byteArrayOf(1, 2, 3))
                                        // Simulate copyAtomically cleanup path via missing source or explicit IOException
                                        tmp.delete()
                                        throw IOException("No space left on device (ENOSPC)")
                                    }
                                    "security" -> throw SecurityException("Permission denied")
                                    "wal_enospc" -> {
                                        if (src.name.endsWith("-wal")) {
                                            throw IOException("No space left on device while copying WAL")
                                        }
                                        copyAtomically(src, dst)
                                    }
                                    else -> {
                                        // Force copyAtomically to fail after mkdirs by pointing at a non-existent source
                                        copyAtomically(File(root, "missing-source.db"), dst)
                                    }
                                }
                            }
                        },
                    )
                    val guard = PreUpgradeDbGuard(manager, metaStore)
                    guard.recordOpened(oldDbVer, oldAppCode)

                    val nextDbVer = if (schemaUpgrade) oldDbVer + 1 else oldDbVer
                    val nextAppCode = if (schemaUpgrade) oldAppCode else oldAppCode + 1

                    // 1. Failing pre-upgrade backup MUST return BackupFailed (never throw, never AllowOpen).
                    val failed = guard.evaluate(nextDbVer, nextAppCode)
                        .shouldBeInstanceOf<DbOpenDecision.BackupFailed>()
                    failed.reason.isNotBlank().shouldBeTrue()
                    if (failureKind == "enospc" || failureKind == "wal_enospc") {
                        failed.reason shouldContain "空间不足"
                    }
                    // Original DB, WAL, and metadata MUST remain bit-for-bit untouched.
                    dbFile.readBytes().contentEquals(originalDb).shouldBeTrue()
                    walFile.readBytes().contentEquals(originalWal).shouldBeTrue()
                    guard.currentMeta().lastOpenedDbVersion shouldBe oldDbVer
                    guard.currentMeta().lastOpenedVersionCode shouldBe oldAppCode
                    // Zero lingering snapshots or `.tmp` files after failed backup!
                    manager.listSnapshots().shouldBeEmpty()
                    val leftoverTmp = snapshotDir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty()
                    leftoverTmp.shouldBeEmpty()

                    // 2. Once storage recovers, retrying evaluate() succeeds and creates a verified snapshot.
                    failCopy = false
                    val recovered = guard.evaluate(nextDbVer, nextAppCode)
                        .shouldBeInstanceOf<DbOpenDecision.AllowOpen>()
                    val snap = recovered.snapshotFile.shouldNotBeNull()
                    snap.isFile.shouldBeTrue()
                    snap.readBytes().contentEquals(originalDb).shouldBeTrue()
                    File("${snap.path}-wal").readBytes().contentEquals(originalWal).shouldBeTrue()
                }
            }
        }

    @Test
    fun `P0-2 copyAtomically cleans up partial tmp file when target move or copy fails`() {
        withTempDir { root ->
            val src = File(root, "source.db").apply { writeBytes(sqliteBytes(3, 1)) }
            val blockingDirAsTarget = File(root, "snapshot-target.db").apply {
                mkdirs()
                File(this, "nested.txt").writeText("non-empty directory forces Files.move to fail")
            }
            var threw = false
            try {
                copyAtomically(src, blockingDirAsTarget)
            } catch (_: IOException) {
                threw = true
            }
            threw.shouldBeTrue()
            File(root, "${blockingDirAsTarget.name}.tmp").exists().shouldBeFalse()
        }
    }

    private sealed interface FakeOpenState {
        data object Opening : FakeOpenState
        data class Ready(val tag: String) : FakeOpenState
        data class BackupFailed(val reason: String) : FakeOpenState
    }

    @Test
    fun `P0-2 AsyncDatabaseOpenCoordinator transitions Opening to BackupFailed to Opening to Ready and serializes concurrent awaits`(): Unit =
        runBlocking {
            val attempts = AtomicInteger(0)
            val gate1 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<Unit>()
            val boundReadyCount = AtomicInteger(0)

            val coordinator = AsyncDatabaseOpenCoordinator<FakeOpenState>(
                openAction = {
                    when (attempts.incrementAndGet()) {
                        1 -> {
                            gate1.await()
                            FakeOpenState.BackupFailed("设备存储空间不足")
                        }
                        else -> {
                            gate2.await()
                            FakeOpenState.Ready("db-opened")
                        }
                    }
                },
                isOpening = { it is FakeOpenState.Opening },
                isRetryableFailure = { it is FakeOpenState.BackupFailed },
                openingState = FakeOpenState.Opening,
                onUnexpectedException = { FakeOpenState.BackupFailed(it.message.orEmpty()) },
                onSuccess = { if (it is FakeOpenState.Ready) boundReadyCount.incrementAndGet() },
            )

            // Initial state is Opening.
            coordinator.state.value shouldBe FakeOpenState.Opening

            val firstOpenJob = launch { coordinator.openOrRetry(forceRetry = false) }
            val waiter1 = async { coordinator.awaitSettled() }
            val waiter2 = async { coordinator.awaitSettled() }
            delay(20L)
            waiter1.isCompleted.shouldBeFalse()
            waiter2.isCompleted.shouldBeFalse()

            // First attempt fails -> waiters receive BackupFailed, onReady not called.
            gate1.complete(Unit)
            firstOpenJob.join()
            val firstResults = withTimeout(2_000L) { awaitAll(waiter1, waiter2) }
            firstResults.forEach { it.shouldBeInstanceOf<FakeOpenState.BackupFailed>() }
            coordinator.state.value.shouldBeInstanceOf<FakeOpenState.BackupFailed>()
            boundReadyCount.get() shouldBe 0

            // Non-forced openOrRetry stays at BackupFailed without incrementing attempts.
            coordinator.openOrRetry(forceRetry = false).shouldBeInstanceOf<FakeOpenState.BackupFailed>()
            attempts.get() shouldBe 1

            // User taps Retry -> transitions back through Opening -> Ready, serialized across concurrent retries.
            val retry1 = async { coordinator.openOrRetry(forceRetry = true) }
            val retry2 = async { coordinator.openOrRetry(forceRetry = true) }
            delay(20L)
            coordinator.state.value shouldBe FakeOpenState.Opening

            gate2.complete(Unit)
            val retryOutcomes = withTimeout(2_000L) { awaitAll(retry1, retry2) }
            retryOutcomes.forEach { it shouldBe FakeOpenState.Ready("db-opened") }
            coordinator.state.value shouldBe FakeOpenState.Ready("db-opened")
            attempts.get() shouldBe 2
            boundReadyCount.get() shouldBe 1

            // Subsequent awaitSettled returns Ready immediately.
            coordinator.awaitSettled() shouldBe FakeOpenState.Ready("db-opened")
        }

    @Test
    fun `P0-2 AsyncDatabaseOpenCoordinator forDataOpen latches DowngradeBlocked and converts unexpected exceptions to BackupFailed`(): Unit =
        runBlocking {
            val attempts = AtomicInteger(0)
            val downgradeCoordinator = AsyncDatabaseOpenCoordinator.forDataOpen(
                openAction = {
                    attempts.incrementAndGet()
                    DataOpenResult.DowngradeBlocked(installedDbVersion = 2, existingDbVersion = 3)
                },
            )
            val first = downgradeCoordinator.openOrRetry(forceRetry = false)
            first shouldBe DataOpenResult.DowngradeBlocked(installedDbVersion = 2, existingDbVersion = 3)
            val forced = downgradeCoordinator.openOrRetry(forceRetry = true)
            forced shouldBe first
            attempts.get() shouldBe 1
            downgradeCoordinator.awaitSettled() shouldBe first

            val exceptionCoordinator = AsyncDatabaseOpenCoordinator.forDataOpen(
                openAction = { throw IllegalStateException("unexpected fs error") },
            )
            val failed = exceptionCoordinator.openOrRetry(forceRetry = false)
                .shouldBeInstanceOf<DataOpenResult.BackupFailed>()
            failed.reason shouldContain "IllegalStateException"
        }

    @Test
    fun `P0-2 LiveCaptureLedgerPort routes seamlessly from Disabled to active delegate after async open`(): Unit =
        runBlocking {
            val active = AtomicReference<CaptureLedgerPort>(DisabledCaptureLedgerPort)
            val live = LiveCaptureLedgerPort { active.get() }

            // Before DB opens: safe disabled behavior (never throws UninitializedPropertyAccessException).
            live.undoTransaction(1L, "u1").shouldBeFalse()
            live.findSummary(1L) shouldBe null

            // After DB opens: atomically switches to real delegate.
            active.set(
                object : CaptureLedgerPort {
                    override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
                    override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
                    override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null
                    override suspend fun prepareCandidate(
                        capture: Capture,
                        bill: ParsedBill,
                        eventKey: String?,
                        requireReview: Boolean,
                    ): CapturePrepOutcome = CapturePrepOutcome.Ignored
                    override suspend fun commitCandidate(
                        candidate: PendingCaptureCandidate,
                        overrides: CaptureUserOverrides?,
                    ): CaptureIngestResult = CaptureIngestResult.Skipped("ok")
                    override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit
                    override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean =
                        transactionId == 1L && expectedUid == "u1"
                },
            )
            live.undoTransaction(1L, "u1").shouldBeTrue()
        }

    @Test
    fun `P0-2 wiring guard verifies async open in QingJianApp, Opening and BackupFailed UI in MainActivity, and awaitDatabaseReady in cold-start receivers`() {
        val repoRoot = locateRepoRoot()
        val appSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/QingJianApp.kt").readText()
        val onCreateStart = appSrc.indexOf("override fun onCreate()")
        val onCreateEnd = appSrc.indexOf("fun openDatabaseAsync", startIndex = onCreateStart)
        val onCreateBody = appSrc.substring(onCreateStart, onCreateEnd)
        onCreateBody shouldNotContain "QingJianDataLayer.openGuarded"
        onCreateBody shouldContain "openDatabaseAsync("
        appSrc shouldContain "withContext(Dispatchers.IO)"
        appSrc shouldContain "QingJianDataLayer.openGuarded"
        appSrc shouldContain "override suspend fun awaitDatabaseReady()"

        val mainActivitySrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/MainActivity.kt").readText()
        mainActivitySrc shouldContain "DataOpenResult.Opening"
        mainActivitySrc shouldContain "StartupOpeningScreen()"
        mainActivitySrc shouldContain "is DataOpenResult.BackupFailed"
        mainActivitySrc shouldContain "BackupFailedScreen("
        mainActivitySrc shouldContain "app.retryOpenDatabase()"

        val coldStartPaths = listOf(
            "app/src/main/java/com/evenau25/qingjian/root/RootBootRestoreReceiver.kt",
            "app/src/main/java/com/evenau25/qingjian/root/RootWatchdogReceiver.kt",
            "app/src/main/java/com/evenau25/qingjian/alarm/RecurringRuleReceiver.kt",
            "app/src/main/java/com/evenau25/qingjian/capture/CaptureNotificationActionReceiver.kt",
            "app/src/main/java/com/evenau25/qingjian/root/RootCaptureService.kt",
        )
        for (rel in coldStartPaths) {
            val src = File(repoRoot, rel).readText()
            src shouldContain "awaitDatabaseReady()"
        }
    }

    @Test
    fun `P1-2 cold-start async DB ready invokes deferred resume auto-heal and RootCenterScreen uses stopOrSyncRootService`() =
        runBugProperty(
            bugId = "P1-2",
            testName = "cold_start_auto_heal_coordinator_and_wiring",
        ) { config ->
            // 1. Cold start: MainActivity resumes BEFORE DB is ready -> deferred until onDatabaseReady() fires once.
            run {
                val coord = ColdStartAutoHealCoordinator()
                coord.onActivityResumed(1L).shouldBeFalse()
                coord.onDatabaseReady().shouldBeTrue()
                // Repeated onDatabaseReady does not re-trigger.
                coord.onDatabaseReady().shouldBeFalse()
                // Subsequent warm resume triggers immediately.
                coord.onActivityResumed(1L).shouldBeTrue()
            }

            // 2. Background cold start (no Activity ever resumed) -> onDatabaseReady() MUST NOT trigger foreground FGS heal.
            run {
                val coord = ColdStartAutoHealCoordinator()
                coord.onDatabaseReady().shouldBeFalse()
                // Later foreground open triggers immediately.
                coord.onActivityResumed(2L).shouldBeTrue()
            }

            // 3. Cold start where user leaves foreground before DB finishes -> onDatabaseReady() MUST NOT trigger in background.
            run {
                val coord = ColdStartAutoHealCoordinator()
                coord.onActivityResumed(3L).shouldBeFalse()
                coord.onActivityPaused(3L)
                coord.onDatabaseReady().shouldBeFalse()
                // Returning to foreground later triggers immediately.
                coord.onActivityResumed(3L).shouldBeTrue()
            }

            // 4. Property invariant across random resume/pause/db-ready sequences.
            val opArb = Arb.element("resume1", "pause1", "resume2", "pause2", "dbReady")
            checkAll(config, Arb.list(opArb, 1..25)) { ops ->
                val coord = ColdStartAutoHealCoordinator()
                var dbReady = false
                var pending = false
                val resumed = linkedSetOf<Long>()
                for (op in ops) {
                    when (op) {
                        "resume1" -> {
                            resumed.add(1L)
                            val expected = dbReady
                            pending = !dbReady
                            coord.onActivityResumed(1L) shouldBe expected
                        }
                        "pause1" -> {
                            resumed.remove(1L)
                            if (resumed.isEmpty()) pending = false
                            coord.onActivityPaused(1L)
                        }
                        "resume2" -> {
                            resumed.add(2L)
                            val expected = dbReady
                            pending = !dbReady
                            coord.onActivityResumed(2L) shouldBe expected
                        }
                        "pause2" -> {
                            resumed.remove(2L)
                            if (resumed.isEmpty()) pending = false
                            coord.onActivityPaused(2L)
                        }
                        "dbReady" -> {
                            dbReady = true
                            val expected = resumed.isNotEmpty() && pending
                            pending = false
                            coord.onDatabaseReady() shouldBe expected
                        }
                    }
                }
            }

            val repoRoot = locateRepoRoot()
            val appSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/QingJianApp.kt").readText()
            val bindStart = appSrc.indexOf("private fun bindReadyDataLayer(")
            val bindEnd = appSrc.indexOf("override fun onTrimMemory(", startIndex = bindStart)
            val bindBody = appSrc.substring(bindStart, bindEnd)
            bindBody shouldContain "onDatabaseReady()"
            bindBody shouldContain "runResumeAutoHeal()"

            val mainActivitySrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/MainActivity.kt").readText()
            mainActivitySrc shouldContain "onMainActivityResumed("
            mainActivitySrc shouldContain "onMainActivityPaused("

            val rootCenterSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/rootcenter/RootCenterScreen.kt").readText()
            rootCenterSrc shouldNotContain "app.syncRootService()"
        }

    @Test
    fun `P0-4 cold-start settingsSnapshot stays disabled before DB ready and DisabledCaptureLedgerPort never fakes duplicates`(): Unit =
        runBlocking {
            val repoRoot = locateRepoRoot()
            val appSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/QingJianApp.kt").readText()
            val settingsStart = appSrc.indexOf("override fun settingsSnapshot()")
            val settingsEnd = appSrc.indexOf("override fun bootPreferencesSnapshot()", startIndex = settingsStart)
            val settingsBody = appSrc.substring(settingsStart, settingsEnd)
            // Must NOT fall back to bare CaptureSettingsSnapshot() whose bankNotifyEnabled defaults to true!
            settingsBody shouldNotContain "CaptureSettingsSnapshot()"
            settingsBody shouldContain "CaptureSettingsSnapshot.DISABLED"

            // CaptureSettingsSnapshot.DISABLED keeps every capture trigger off and sends RootCaptureService into WAIT_FOR_PREFS.
            com.evenau25.qingjian.capture.CaptureSettingsSnapshot.DISABLED.anyCaptureEnabled.shouldBeFalse()
            com.evenau25.qingjian.capture.CaptureSettingsSnapshot.DISABLED.enabledBankNotifyPackages().shouldBeEmpty()
            val guard = com.evenau25.qingjian.root.RootCaptureServiceLifecycleGuard()
            guard.markReady().shouldBeTrue()
            val decision = guard.evaluateStartCommand(
                action = "sync",
                stopAction = "stop",
                wakeAction = "wake",
                hasHost = true,
                preferencesLoaded = false,
                shouldStayActive = com.evenau25.qingjian.capture.CaptureSettingsSnapshot.DISABLED.anyCaptureEnabled,
                startForeground = { true },
                onDeactivateAndStop = { error("must not stop while waiting for prefs") },
            )
            decision shouldBe com.evenau25.qingjian.root.StartCommandDecision.WAIT_FOR_PREFS

            // Placeholder port before DB opens must NEVER return true from hasCaptureEvent() (which tricks
            // CaptureProcessor into DuplicateBeforeModel and permanently marks notifications seen).
            DisabledCaptureLedgerPort.hasCaptureEvent("bank:cmb:cold-start-1").shouldBeFalse()
            val prep = DisabledCaptureLedgerPort.prepareCandidate(
                capture = Capture(com.evenau25.qingjian.core.Source.NOTIFICATION, "bank_notify:cmb.pb", "支出28.50元", 1_760_000_000_000L),
                bill = ParsedBill(
                    amountCents = 2850L,
                    direction = com.evenau25.qingjian.core.Direction.EXPENSE,
                    merchant = "招商银行",
                    category = "其他",
                    occurredAt = 1_760_000_000_000L,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                ),
                eventKey = "bank:cmb:cold-start-1",
                requireReview = false,
            )
            prep.shouldBeInstanceOf<CapturePrepOutcome.Skipped>()
        }

    @Test
    fun `A06 taskRecovery gate settles without deadlock on success failure cancel and QingJianApp publishes activeTaskRecovery before readyData`(): Unit =
        runBlocking {
            // 1. Normal completion settles both recoverySignal and previousSignal.
            val prev1 = CompletableDeferred<Unit>()
            val sig1 = CompletableDeferred<Unit>()
            com.evenau25.qingjian.runTaskRecoveryGate(sig1, prev1) { /* ok */ }
            sig1.isCompleted.shouldBeTrue()
            sig1.isCancelled.shouldBeFalse()
            prev1.isCompleted.shouldBeTrue()
            com.evenau25.qingjian.awaitTaskRecoveryGate(sig1).shouldBeTrue()

            // 2. Non-cancellation exception settles signals without deadlock (never leaves waiters hung).
            val prev2 = CompletableDeferred<Unit>()
            val sig2 = CompletableDeferred<Unit>()
            var threwIo = false
            try {
                com.evenau25.qingjian.runTaskRecoveryGate(sig2, prev2) {
                    throw IOException("disk hiccup")
                }
            } catch (_: IOException) {
                threwIo = true
            }
            threwIo.shouldBeTrue()
            sig2.isCompleted.shouldBeTrue()
            sig2.isCancelled.shouldBeFalse()
            prev2.isCompleted.shouldBeTrue()
            com.evenau25.qingjian.awaitTaskRecoveryGate(sig2).shouldBeTrue()

            // 3. Cancellation cancels both signals and propagates CancellationException; await returns false.
            val prev3 = CompletableDeferred<Unit>()
            val sig3 = CompletableDeferred<Unit>()
            var threwCancel = false
            try {
                com.evenau25.qingjian.runTaskRecoveryGate(sig3, prev3) {
                    throw kotlinx.coroutines.CancellationException("shutdown")
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                threwCancel = true
            }
            threwCancel.shouldBeTrue()
            sig3.isCancelled.shouldBeTrue()
            prev3.isCancelled.shouldBeTrue()
            com.evenau25.qingjian.awaitTaskRecoveryGate(sig3).shouldBeFalse()

            // 4. Source wiring guard: QingJianApp sets activeTaskRecovery BEFORE readyData and completes
            //    task recovery gate BEFORE runStartupHousekeeping(skipTaskRecovery = true) and runResumeAutoHeal().
            val repoRoot = locateRepoRoot()
            val appSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/QingJianApp.kt").readText()
            val bindStart = appSrc.indexOf("private fun bindReadyDataLayer(")
            val bindEnd = appSrc.indexOf("private fun logDiagnosticFallback(", startIndex = bindStart)
            val bindBody = appSrc.substring(bindStart, bindEnd)
            val setRecoveryIdx = bindBody.indexOf("activeTaskRecovery = recoverySignal")
            val setReadyIdx = bindBody.indexOf("readyData = data")
            val gateIdx = bindBody.indexOf("runTaskRecoveryGate(")
            val housekeepingIdx = bindBody.indexOf("runStartupHousekeeping(skipTaskRecovery = true)")
            val autoHealIdx = bindBody.indexOf("runResumeAutoHeal()")
            (setRecoveryIdx in 0 until setReadyIdx).shouldBeTrue()
            (gateIdx in 0 until housekeepingIdx).shouldBeTrue()
            (housekeepingIdx in 0 until autoHealIdx).shouldBeTrue()
            appSrc shouldNotContain "purgeUnusedTaskImages"
            appSrc shouldContain "cleanupTerminalTaskImage"
        }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").isFile && File(current, "app/build.gradle.kts").isFile) {
                return current
            }
            val child = File(current, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                return child
            }
            current = current.parentFile
        }
        error("Unable to locate QingJian repository root from user.dir=${System.getProperty("user.dir")}")
    }
}
