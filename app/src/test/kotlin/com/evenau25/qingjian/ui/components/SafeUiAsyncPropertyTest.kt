/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import android.content.ActivityNotFoundException
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.runGuardedStep
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.NonReadableChannelException
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit & property-based tests covering `BUG-011`:
 * - Durable work in `applicationScope` finishes completely when the Compose `uiScope` is cancelled
 *   (back press / rotation), and `onUiResult` is never invoked after disposal.
 * - `DurableOperationGate` prevents double-tap / concurrent execution (including batch undo).
 * - `launchSafPickerSafely` catches `ActivityNotFoundException` and surfaces a clear message.
 * - Static compliance check: all SAF output streams use `"wt"` truncation mode and all 6 launcher
 *   call sites are guarded by `launchSafPickerSafely`.
 */
class SafeUiAsyncPropertyTest {

    @Test
    fun `BUG-011 durable work survives uiScope cancellation and never invokes disposed UI callback`(): Unit =
        runBlocking {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val gate = DurableOperationGate()
                val workStarted = CompletableDeferred<Unit>()
                val allowWorkFinish = CompletableDeferred<Unit>()
                val workFinished = AtomicInteger(0)
                val uiCallbackCount = AtomicInteger(0)

                val deferred = gate.runExclusive(
                    appScope = appScope,
                    uiScope = uiScope,
                    dispatcher = Dispatchers.Default,
                    work = {
                        workStarted.complete(Unit)
                        allowWorkFinish.await()
                        workFinished.incrementAndGet()
                        "ok"
                    },
                    onUiResult = {
                        uiCallbackCount.incrementAndGet()
                    },
                ).shouldNotBeNull()

                withTimeout(3_000L) { workStarted.await() }
                gate.busy.value.shouldBeTrue()

                // Simulate user pressing Back or rotating screen mid-backup/import/setup
                uiScope.cancel()
                allowWorkFinish.complete(Unit)

                val result = withTimeout(3_000L) { deferred.await() }
                result.getOrThrow() shouldBe "ok"
                workFinished.get() shouldBe 1
                gate.busy.value.shouldBeFalse()
                uiCallbackCount.get() shouldBe 0
            } finally {
                uiScope.cancel()
                appScope.cancel()
            }
        }

    @Test
    fun `BUG-011 DurableOperationGate blocks rapid double-tap concurrency and unlocks cleanly after completion`() =
        runBugProperty(
            bugId = "BUG-011",
            testName = "durableOperationGateBlocksDoubleTapConcurrency",
            iterations = 25,
        ) { config ->
            checkAll(config, Arb.int(2..8), Arb.boolean()) { tapCount, shouldThrow ->
                val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val gate = DurableOperationGate()
                    val release = CompletableDeferred<Unit>()
                    val executions = AtomicInteger(0)
                    val uiNotified = CompletableDeferred<Result<String>>()

                    val first = gate.runExclusive(
                        appScope = appScope,
                        uiScope = uiScope,
                        dispatcher = Dispatchers.Default,
                        work = {
                            executions.incrementAndGet()
                            release.await()
                            if (shouldThrow) error("synthetic failure") else "done"
                        },
                        onUiResult = { uiNotified.complete(it) },
                    ).shouldNotBeNull()

                    // Rapid duplicate taps while busy MUST all be rejected
                    repeat(tapCount - 1) {
                        gate.runExclusive(
                            appScope = appScope,
                            uiScope = uiScope,
                            dispatcher = Dispatchers.Default,
                            work = {
                                executions.incrementAndGet()
                                "duplicate"
                            },
                            onUiResult = {},
                        ).shouldBeNull()
                    }

                    gate.busy.value.shouldBeTrue()
                    release.complete(Unit)
                    withTimeout(3_000L) { first.await() }
                    val uiRes = withTimeout(3_000L) { uiNotified.await() }
                    uiRes.isFailure shouldBe shouldThrow
                    executions.get() shouldBe 1
                    gate.busy.value.shouldBeFalse()

                    // After completion, gate allows the next operation cleanly
                    val second = gate.runExclusive(
                        appScope = appScope,
                        uiScope = uiScope,
                        dispatcher = Dispatchers.Default,
                        work = { executions.incrementAndGet() },
                        onUiResult = {},
                    ).shouldNotBeNull()
                    withTimeout(3_000L) { second.await() }.getOrThrow() shouldBe 2
                } finally {
                    uiScope.cancel()
                    appScope.cancel()
                }
            }
        }

    @Test
    fun `BUG-011 launchSafPickerSafely catches ActivityNotFoundException with clear user message`() {
        var reported: String? = null
        val failed = launchSafPickerSafely(onUnavailable = { reported = it }) {
            throw ActivityNotFoundException("No DocumentsUI")
        }
        failed.shouldBeFalse()
        reported.shouldNotBeNull().shouldNotBeBlank()
        reported shouldBe DOCUMENT_PICKER_UNAVAILABLE_MESSAGE

        var launched = false
        val ok = launchSafPickerSafely(onUnavailable = { error("unexpected unavailable") }) {
            launched = true
        }
        ok.shouldBeTrue()
        launched.shouldBeTrue()
        SAF_TRUNCATE_WRITE_MODE shouldBe "wt"
    }

    @Test
    fun `BUG-011 all SAF output streams truncate with wt and all 6 launcher sites are guarded`() {
        val repoRoot = locateRepoRoot()
        val files = listOf(
            "app/src/main/java/com/evenau25/qingjian/ui/mine/DataBackupImportScreen.kt",
            "app/src/main/java/com/evenau25/qingjian/ui/mine/DataBackupImportActions.kt",
            "app/src/main/java/com/evenau25/qingjian/ui/rootcenter/RootCenterScreen.kt",
            "app/src/main/java/com/evenau25/qingjian/ui/rootcenter/RootCenterDiagActions.kt",
        ).map { File(repoRoot, it) }

        val rawOpenOutputPattern = Regex("""openOutputStream\s*\(\s*[^,)]+\s*\)""")
        var guardedPickerCount = 0
        var truncatingOpenCount = 0
        for (file in files) {
            val text = file.readText(Charsets.UTF_8)
            rawOpenOutputPattern.containsMatchIn(text).shouldBeFalse()
            guardedPickerCount += Regex("""launchSafPickerSafely\s*\(""").findAll(text).count()
            truncatingOpenCount += Regex("""openTruncatingOutputStream\s*\(""").findAll(text).count()
        }
        guardedPickerCount shouldBe 6
        truncatingOpenCount shouldBe 4
    }

    @Test
    fun `BUG-034a DataBackupImportActions streams backup decode and import preview without ByteArrayOutputStream buffering`() {
        val repoRoot = locateRepoRoot()
        val actionsFile = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/mine/DataBackupImportActions.kt",
        )
        val text = actionsFile.readText(Charsets.UTF_8)
        text.contains("ByteArrayOutputStream").shouldBeFalse()
        text.contains("readUriBounded").shouldBeFalse()
        text.contains("PlainBackupCodec.decodeStream").shouldBeTrue()
        text.contains("importBillsUseCase.previewStream").shouldBeTrue()
        text.contains("OutputStreamWriter").shouldBeTrue()
    }

    @Test
    fun `P1-8 QingJianApp and SafeUiAsync stop silently swallowing exceptions and record sanitized diagnostics`(): Unit =
        runBlocking {
            val recorded = mutableListOf<List<String>>()
            val sink = CaptureDiagnosticSink { category, stage, outcome, detail ->
                recorded += listOf(category, stage, outcome, detail)
            }

            // 1. runGuardedStep records Zero-PII diagnostic event on non-cancellation throw and falls back if sink fails.
            runGuardedStep(sink, "startup", "housekeeping") {
                throw IllegalStateException("星巴克 amountCents=3800 尾号8899 SYNTH_ERR_1")
            }
            recorded.size shouldBe 1
            recorded.single()[0] shouldBe "startup"
            recorded.single()[1] shouldBe "housekeeping"
            recorded.single()[2] shouldBe "error"
            recorded.single()[3].contains("IllegalStateException").shouldBeTrue()
            recorded.single()[3].contains("星巴克").shouldBeFalse()
            recorded.single()[3].contains("3800").shouldBeFalse()
            recorded.single()[3].contains("8899").shouldBeFalse()
            recorded.single()[3].contains("SYNTH_ERR_1").shouldBeFalse()

            val fallbackLogs = mutableListOf<String>()
            runGuardedStep(
                diagnostics = CaptureDiagnosticSink { _, _, _, _ -> throw IOException("diag db full") },
                category = "startup",
                stage = "await_prefs",
                onFallbackLog = { msg, _ -> fallbackLogs += msg },
            ) {
                throw IllegalStateException("boom")
            }
            fallbackLogs.size shouldBe 1
            fallbackLogs.single().contains("await_prefs").shouldBeTrue()

            // 2. runGuardedStep ALWAYS rethrows CancellationException.
            shouldThrow<CancellationException> {
                runGuardedStep(sink, "startup", "cancelled_step") {
                    throw CancellationException("cancelled")
                }
            }

            // 3. launchDurableIo records sanitized diagnostics + invokes onError, and propagates CancellationException cleanly.
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val uiEvents = mutableListOf<List<String>>()
                val uiSink = CaptureDiagnosticSink { c, s, o, d -> uiEvents += listOf(c, s, o, d) }
                val onErrorSeen = CompletableDeferred<Throwable>()
                val failJob = launchDurableIo(
                    appScope = scope,
                    dispatcher = Dispatchers.Default,
                    diagnostics = uiSink,
                    stage = "toggle_bank_notify",
                    onError = { onErrorSeen.complete(it) },
                ) {
                    throw IOException("disk full amount=99.00 尾号1234")
                }
                failJob.join()
                withTimeout(2_000L) { onErrorSeen.await() }.javaClass shouldBe IOException::class.java
                uiEvents.size shouldBe 1
                uiEvents.single()[0] shouldBe "ui"
                uiEvents.single()[1] shouldBe "toggle_bank_notify"
                uiEvents.single()[2] shouldBe "error"
                uiEvents.single()[3].contains("99.00").shouldBeFalse()
                uiEvents.single()[3].contains("1234").shouldBeFalse()

                val cancelJob = launchDurableIo(
                    appScope = scope,
                    dispatcher = Dispatchers.Default,
                    diagnostics = uiSink,
                    stage = "cancel_test",
                ) {
                    throw CancellationException("user_cancel")
                }
                cancelJob.join()
                cancelJob.isCancelled.shouldBeTrue()
                uiEvents.size shouldBe 1
            } finally {
                scope.cancel()
            }

            // 4. Source-level guards confirm zero empty catch blocks remain in QingJianApp and SafeUiAsync.
            val repoRoot = locateRepoRoot()
            val appSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/QingJianApp.kt").readText(Charsets.UTF_8)
            val bindStart = appSrc.indexOf("private fun bindReadyDataLayer(")
            val bindEnd = appSrc.indexOf("override fun onTrimMemory(", startIndex = bindStart)
            val bindBody = appSrc.substring(bindStart, bindEnd)
            bindBody.contains("catch (_: Throwable)").shouldBeFalse()

            val safeUiSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/components/SafeUiAsync.kt").readText(Charsets.UTF_8)
            val launchStart = safeUiSrc.indexOf("internal fun launchDurableIo(")
            val launchEnd = safeUiSrc.indexOf("internal class DurableOperationGate", startIndex = launchStart)
            val launchBody = safeUiSrc.substring(launchStart, launchEnd)
            launchBody.contains("catch (_: Throwable)").shouldBeFalse()
        }

    @Test
    fun `REG-14 SAF open succeeds directly on wt without trying rwt or w`() {
        SAF_TRUNCATE_WRITE_MODES shouldContainExactly listOf("wt", "rwt", "w")
        val attempted = mutableListOf<String>()
        val truncated = AtomicBoolean(false)
        val expected = ByteArrayOutputStream()

        val actual = openTruncatingOutputStreamWithFallback(
            openByMode = { mode ->
                attempted += mode
                expected
            },
            truncateOnWriteOnlyFallback = { truncated.set(true) },
        )

        actual shouldBe expected
        attempted shouldContainExactly listOf("wt")
        truncated.get().shouldBeFalse()
    }

    @Test
    fun `REG-14 SAF open degrades from wt to rwt on mode-unsupported error or null without trying w`() {
        val wtFailures: List<() -> ByteArrayOutputStream?> = listOf(
            { null },
            { throw IllegalArgumentException("Unsupported mode: wt") },
            { throw UnsupportedOperationException("Mode wt not supported") },
            { throw FileNotFoundException("Invalid mode: wt") },
            { throw IOException("open failed: EINVAL (Invalid argument)") },
        )

        for (wtBehavior in wtFailures) {
            val attempted = mutableListOf<String>()
            val truncated = AtomicBoolean(false)
            val expected = ByteArrayOutputStream()

            val actual = openTruncatingOutputStreamWithFallback(
                openByMode = { mode ->
                    attempted += mode
                    when (mode) {
                        "wt" -> wtBehavior()
                        "rwt" -> expected
                        else -> error("Should not reach mode=$mode")
                    }
                },
                truncateOnWriteOnlyFallback = { truncated.set(true) },
            )

            actual shouldBe expected
            attempted shouldContainExactly listOf("wt", "rwt")
            truncated.get().shouldBeFalse()
        }
    }

    @Test
    fun `REG-14 SAF open degrades wt to rwt to w and truncates pre-existing longer file to zero trailing bytes`() =
        runBugProperty(
            bugId = "REG-14",
            testName = "saf_write_only_fallback_truncates_stale_trailing_bytes",
            iterations = 20,
        ) { config ->
            val tempDir = Files.createTempDirectory("qingjian-reg14-").toFile()
            try {
                checkAll(
                    config,
                    Arb.string(minSize = 40, maxSize = 120),
                    Arb.string(minSize = 1, maxSize = 25),
                ) { oldPayload, newPayload ->
                    val target = File(tempDir, "overwrite-${System.nanoTime()}.json")
                    val initialBytes = (oldPayload + "_STALE_TRAILING_GARBAGE_99999").toByteArray(Charsets.UTF_8)
                    val replacementBytes = newPayload.toByteArray(Charsets.UTF_8)
                    target.writeBytes(initialBytes)

                    val attempted = mutableListOf<String>()
                    val raf = RandomAccessFile(target, "rw")
                    val stream = try {
                        openTruncatingOutputStreamWithFallback(
                            openByMode = { mode ->
                                attempted += mode
                                when (mode) {
                                    "wt" -> throw IllegalArgumentException("Unsupported mode: wt")
                                    "rwt" -> throw FileNotFoundException("Unsupported mode: rwt")
                                    "w" -> object : FileOutputStream(raf.fd) {
                                        override fun close() {
                                            try {
                                                super.close()
                                            } finally {
                                                raf.close()
                                            }
                                        }
                                    }
                                    else -> error("Unexpected mode: $mode")
                                }
                            },
                        )
                    } catch (error: Throwable) {
                        runCatching { raf.close() }
                        throw error
                    }

                    attempted shouldContainExactly listOf("wt", "rwt", "w")
                    stream.shouldNotBeNull().use { out ->
                        out.write(replacementBytes)
                        out.flush()
                    }
                    target.readBytes().toList() shouldBe replacementBytes.toList()
                    target.length() shouldBe replacementBytes.size.toLong()
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `REG-14 write-only fallback permits non-seekable pipe errors but closes and rethrows real truncate failures`() {
        // Non-seekable pipe error (ESPIPE / EINVAL) is recognized as ignorable on pipes.
        isNonSeekableTruncateError(IOException("lseek failed: ESPIPE (Illegal seek)")).shouldBeTrue()
        isNonSeekableTruncateError(IOException("ftruncate failed: EINVAL (Invalid argument)")).shouldBeTrue()
        isNonSeekableTruncateError(IOException("ENOSPC: No space left on device")).shouldBeFalse()
        isNonSeekableTruncateError(IOException("open failed: EIO (I/O error)")).shouldBeFalse()

        // Fatal truncate failure on "w" fallback MUST close the opened stream and rethrow without swallowing.
        val closed = AtomicBoolean(false)
        val trackedStream = object : ByteArrayOutputStream() {
            override fun close() {
                closed.set(true)
                super.close()
            }
        }
        val thrown = shouldThrow<IOException> {
            openTruncatingOutputStreamWithFallback(
                openByMode = { mode ->
                    when (mode) {
                        "wt", "rwt" -> throw UnsupportedOperationException("mode $mode unsupported")
                        "w" -> trackedStream
                        else -> null
                    }
                },
                truncateOnWriteOnlyFallback = {
                    throw IOException("ENOSPC: No space left on device")
                },
            )
        }
        thrown.message shouldBe "ENOSPC: No space left on device"
        closed.get().shouldBeTrue()
    }

    @Test
    fun `REG-14 unrecoverable errors pass through immediately without fallback and exhausted modes preserve suppressed failures`() {
        val unrecoverable: List<Throwable> = listOf(
            SecurityException("Permission Denial: writing uri"),
            CancellationException("Export cancelled"),
            FileNotFoundException("open failed: ENOSPC (No space left on device)"),
            FileNotFoundException("open failed: EDQUOT (Disk quota exceeded)"),
            FileNotFoundException("open failed: EACCES (Permission denied)"),
            FileNotFoundException("Access denied"),
            FileNotFoundException("open failed: EPERM (Operation not permitted)"),
            FileNotFoundException("open failed: EROFS (Read-only file system)"),
            FileNotFoundException("open failed: ENOENT (No such file or directory)"),
            FileNotFoundException("Document 42 not found"),
            FileNotFoundException("No content provider: content://missing/doc"),
            IOException("open failed: EIO (I/O error)"),
            IOException("Broken pipe"),
            FileNotFoundException("wrapped").apply { initCause(SecurityException("Permission denied")) },
            IllegalStateException("Provider crashed unexpectedly"),
        )

        for (failure in unrecoverable) {
            val attempted = mutableListOf<String>()
            val caught = shouldThrow<Throwable> {
                openTruncatingOutputStreamWithFallback(
                    openByMode = { mode ->
                        attempted += mode
                        throw failure
                    },
                )
            }
            caught shouldBe failure
            attempted shouldContainExactly listOf("wt")
        }

        // All modes returning null returns null cleanly.
        val nullAttempts = mutableListOf<String>()
        openTruncatingOutputStreamWithFallback(
            openByMode = { mode ->
                nullAttempts += mode
                null
            },
        ).shouldBeNull()
        nullAttempts shouldContainExactly listOf("wt", "rwt", "w")

        // All modes failing with recoverable errors rethrows the final error with prior failures suppressed.
        val allFailAttempts = mutableListOf<String>()
        val finalError = FileNotFoundException("Unsupported mode: w")
        val exhausted = shouldThrow<FileNotFoundException> {
            openTruncatingOutputStreamWithFallback(
                openByMode = { mode ->
                    allFailAttempts += mode
                    when (mode) {
                        "wt" -> throw IllegalArgumentException("Unsupported mode: wt")
                        "rwt" -> throw UnsupportedOperationException("Unsupported mode: rwt")
                        "w" -> throw finalError
                        else -> null
                    }
                },
            )
        }
        exhausted shouldBe finalError
        allFailAttempts shouldContainExactly listOf("wt", "rwt", "w")
        exhausted.suppressed.size shouldBe 2
    }

    @Test
    fun `REG-21 non-empty file truncate failure with non-seekable error closes stream and rethrows without corruption`() =
        runBugProperty(
            bugId = "REG-21",
            testName = "saf_write_only_non_empty_truncate_failure_closes_and_rethrows",
            iterations = 20,
        ) { config ->
            val tempDir = Files.createTempDirectory("qingjian-reg21-nonempty-").toFile()
            val errorArb = Arb.element(
                "ftruncate failed: EINVAL (Invalid argument)",
                "ftruncate failed: EOPNOTSUPP (Operation not supported)",
                "lseek failed: ESPIPE (Illegal seek)",
                "Channel is not seekable",
            )
            try {
                checkAll(
                    config,
                    Arb.string(minSize = 16, maxSize = 120),
                    errorArb,
                ) { oldPayload, errMsg ->
                    val target = File(tempDir, "nonempty-${System.nanoTime()}.json")
                    val initialBytes = (oldPayload + "_EXISTING_BACKUP_TAIL").toByteArray(Charsets.UTF_8)
                    target.writeBytes(initialBytes)

                    val streamClosed = AtomicBoolean(false)
                    val rafClosed = AtomicBoolean(false)
                    val truncateError = IOException(errMsg)
                    val attempted = mutableListOf<String>()
                    val raf = RandomAccessFile(target, "rw")

                    val thrown = shouldThrow<IOException> {
                        openTruncatingOutputStreamWithFallback(
                            openByMode = { mode ->
                                attempted += mode
                                when (mode) {
                                    "wt" -> throw IllegalArgumentException("Unsupported mode: wt")
                                    "rwt" -> throw FileNotFoundException("Unsupported mode: rwt")
                                    "w" -> TrackingChannelFileOutputStream(
                                        raf = raf,
                                        streamClosed = streamClosed,
                                        rafClosed = rafClosed,
                                        onTruncate = { throw truncateError },
                                    )
                                    else -> error("Unexpected mode: $mode")
                                }
                            },
                        )
                    }

                    attempted shouldContainExactly listOf("wt", "rwt", "w")
                    thrown shouldBe truncateError
                    thrown.suppressed.size shouldBe 2
                    streamClosed.get().shouldBeTrue()
                    rafClosed.get().shouldBeTrue()
                    // Existing file MUST stay intact (never overwritten with trailing stale bytes).
                    target.readBytes().toList() shouldBe initialBytes.toList()
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `REG-21 empty file and pipe-like size failures still fall back and write cleanly`() {
        val tempDir = Files.createTempDirectory("qingjian-reg21-fallback-").toFile()
        try {
            val truncateErrors = listOf(
                "lseek failed: ESPIPE (Illegal seek)",
                "ftruncate failed: EINVAL (Invalid argument)",
                "ftruncate failed: EOPNOTSUPP (Operation not supported)",
            )
            val sizeBehaviors: List<Pair<String, (FileChannel) -> Long>> = listOf(
                "empty_real_file_size_zero" to { delegate -> delegate.size() },
                "pipe_size_zero" to { _ -> 0L },
                "pipe_size_espipe" to { _ -> throw IOException("lseek failed: ESPIPE (Illegal seek)") },
                "pipe_size_non_readable" to { _ -> throw NonReadableChannelException() },
                "pipe_size_unsupported" to { _ -> throw UnsupportedOperationException("Pipe has no size") },
            )

            for (errMsg in truncateErrors) {
                for ((label, sizeProvider) in sizeBehaviors) {
                    val target = File(tempDir, "$label-${System.nanoTime()}.json")
                    target.writeBytes(ByteArray(0))
                    val expectedPayload = """{"case":"$label","ok":true}""".toByteArray(Charsets.UTF_8)
                    val streamClosed = AtomicBoolean(false)
                    val rafClosed = AtomicBoolean(false)
                    val raf = RandomAccessFile(target, "rw")

                    val stream = try {
                        openTruncatingOutputStreamWithFallback(
                            openByMode = { mode ->
                                when (mode) {
                                    "wt" -> throw IllegalArgumentException("Unsupported mode: wt")
                                    "rwt" -> throw UnsupportedOperationException("Unsupported mode: rwt")
                                    "w" -> TrackingChannelFileOutputStream(
                                        raf = raf,
                                        streamClosed = streamClosed,
                                        rafClosed = rafClosed,
                                        onTruncate = { throw IOException(errMsg) },
                                        onSize = sizeProvider,
                                    )
                                    else -> error("Unexpected mode: $mode")
                                }
                            },
                        )
                    } catch (error: Throwable) {
                        runCatching { raf.close() }
                        throw error
                    }

                    stream.shouldNotBeNull()
                    streamClosed.get().shouldBeFalse()
                    rafClosed.get().shouldBeFalse()
                    stream.use { out ->
                        out.write(expectedPayload)
                        out.flush()
                    }
                    streamClosed.get().shouldBeTrue()
                    rafClosed.get().shouldBeTrue()
                    target.readBytes().toList() shouldBe expectedPayload.toList()
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `REG-21 fatal truncate errors on empty file or pipe still close stream and rethrow`() {
        val tempDir = Files.createTempDirectory("qingjian-reg21-fatal-").toFile()
        try {
            val fatalErrors = listOf(
                IOException("ENOSPC: No space left on device"),
                IOException("open failed: EIO (I/O error)"),
                IOException("ftruncate failed: EACCES (Permission denied)"),
            )
            for (fatal in fatalErrors) {
                val target = File(tempDir, "empty-fatal-${System.nanoTime()}.csv")
                target.writeBytes(ByteArray(0))
                val streamClosed = AtomicBoolean(false)
                val rafClosed = AtomicBoolean(false)
                val raf = RandomAccessFile(target, "rw")

                val thrown = shouldThrow<IOException> {
                    openTruncatingOutputStreamWithFallback(
                        openByMode = { mode ->
                            when (mode) {
                                "wt", "rwt" -> throw UnsupportedOperationException("Unsupported mode: $mode")
                                "w" -> TrackingChannelFileOutputStream(
                                    raf = raf,
                                    streamClosed = streamClosed,
                                    rafClosed = rafClosed,
                                    onTruncate = { throw fatal },
                                    onSize = { 0L },
                                )
                                else -> null
                            }
                        },
                    )
                }

                thrown shouldBe fatal
                streamClosed.get().shouldBeTrue()
                rafClosed.get().shouldBeTrue()
                target.length() shouldBe 0L
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private class TrackingChannelFileOutputStream(
        private val raf: RandomAccessFile,
        private val streamClosed: AtomicBoolean,
        private val rafClosed: AtomicBoolean,
        private val onTruncate: (FileChannel) -> FileChannel,
        private val onSize: (FileChannel) -> Long = { it.size() },
    ) : FileOutputStream(raf.fd) {
        private val wrappedChannel: FileChannel by lazy {
            DelegatingFileChannel(
                delegate = super.getChannel(),
                onTruncate = onTruncate,
                onSize = onSize,
            )
        }

        override fun getChannel(): FileChannel = wrappedChannel

        override fun close() {
            streamClosed.set(true)
            try {
                super.close()
            } finally {
                rafClosed.set(true)
                raf.close()
            }
        }
    }

    private class DelegatingFileChannel(
        private val delegate: FileChannel,
        private val onTruncate: (FileChannel) -> FileChannel,
        private val onSize: (FileChannel) -> Long,
    ) : FileChannel() {
        override fun read(dst: ByteBuffer): Int = delegate.read(dst)
        override fun read(dsts: Array<ByteBuffer>, offset: Int, length: Int): Long =
            delegate.read(dsts, offset, length)
        override fun write(src: ByteBuffer): Int = delegate.write(src)
        override fun write(srcs: Array<ByteBuffer>, offset: Int, length: Int): Long =
            delegate.write(srcs, offset, length)
        override fun position(): Long = delegate.position()
        override fun position(newPosition: Long): FileChannel = apply { delegate.position(newPosition) }
        override fun size(): Long = onSize(delegate)
        override fun truncate(size: Long): FileChannel = onTruncate(delegate)
        override fun force(metaData: Boolean) = delegate.force(metaData)
        override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long =
            delegate.transferTo(position, count, target)
        override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long =
            delegate.transferFrom(src, position, count)
        override fun read(dst: ByteBuffer, position: Long): Int = delegate.read(dst, position)
        override fun write(src: ByteBuffer, position: Long): Int = delegate.write(src, position)
        override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer =
            delegate.map(mode, position, size)
        override fun lock(position: Long, size: Long, shared: Boolean): FileLock =
            delegate.lock(position, size, shared)
        override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock? =
            delegate.tryLock(position, size, shared)
        override fun implCloseChannel() = delegate.close()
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
        error("Unable to locate repository root")
    }
}
