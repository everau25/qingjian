/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.data.repo.RoomDiagnosticRepository
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.RootHealthConfig
import com.evenau25.qingjian.domain.usecase.RootHealthStatus
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.root.RootHealthNotifier
import com.evenau25.qingjian.root.RootHealthWatchdog
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Property-based tests for [CrashLogStore], [CrashBlackboxHandler], [DiagnosticBundleExporter],
 * [RootHealthWatchdog], [PaymentPlatformRegistry], and concurrent [DateTimeFormatter] safety
 * covering `BUG-DOM-11`, `BUG-DOM-12`, and `BUG-DOM-14`.
 */
class CrashBlackboxAndHealthPropertyTest {

    private val jsonCodec = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("qingjian-pbt-diag-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crashLogStoreScrubsCanaryPiiAndCapsRollingEntriesAtTen() = runBugProperty(
        bugId = "BUG-DOM-14",
        testName = "crashLogStoreScrubsCanaryPiiAndCapsRollingEntriesAtTen",
        iterations = 60,
    ) { config ->
        val countArb = Arb.int(1..25).withEdgecases(1, 10, 11, 20)
        checkAll(
            config,
            countArb,
            SyntheticArbs.canaryToken("PII"),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticTxId(),
            Arb.boolean(),
        ) { count, canary, merchant, txId, redactMessages ->
            withTempDir { dir ->
                val logFile = File(dir, CrashBlackboxHandler.CRASH_LOG_FILE_NAME)
                val store = CrashLogStore(logFile)
                val amount = "¥123.45"
                val extraSecret = "custom-term-$count"
                val expectedIds = ArrayList<String>(count)

                repeat(count) { idx ->
                    val err = IllegalStateException(
                        "err#$idx merchant=$merchant $canary tx=$txId paid $amount | pipe\nline2 $extraSecret",
                    )
                    val entry = store.recordThrowable(
                        throwable = err,
                        timestampMs = 1_760_000_000_000L + idx * 1_000L,
                        versionName = "1.0.0",
                        versionCode = 1,
                        deviceModel = "TestDevice",
                        sdkInt = 36,
                        threadName = "worker-$idx",
                        redactMessages = redactMessages,
                        extraSensitiveTerms = listOf(extraSecret),
                    )
                    expectedIds += entry.id
                }

                val entries = store.readAll()
                entries.size shouldBeLessThanOrEqual CrashLogStore.DEFAULT_MAX_ENTRIES
                entries.size shouldBe minOf(count, CrashLogStore.DEFAULT_MAX_ENTRIES)
                entries.map { it.id } shouldBe expectedIds.takeLast(CrashLogStore.DEFAULT_MAX_ENTRIES)
                store.readRecords().map { it.id } shouldBe expectedIds.takeLast(CrashLogStore.DEFAULT_MAX_ENTRIES).asReversed()

                val rawOnDisk = logFile.readText(Charsets.UTF_8)
                rawOnDisk shouldNotContain canary
                rawOnDisk shouldNotContain merchant
                rawOnDisk shouldNotContain txId
                rawOnDisk shouldNotContain amount
                rawOnDisk shouldNotContain extraSecret
            }
        }
    }

    @Test
    fun crashLogStructuredJsonRoundTripHasZeroDelimiterCollision() = runBugProperty(
        bugId = "BUG-DOM-12",
        testName = "crashLogStructuredJsonRoundTripHasZeroDelimiterCollision",
    ) { config ->
        val trickyArb = Arb.string(0..40).withEdgecases(
            "a|b|c",
            "line1\nline2\nline3",
            "ctrl\u0001char",
            "quote\"and\\slash",
            "emoji🎉☕αβγЖ",
            "|\\|\n|\u0001|\"|",
        )
        checkAll(config, trickyArb, trickyArb) { rawId, rawDetail ->
            // Raw JSON codec preserves arbitrary characters including |, \n, \u0001, quotes, backslashes, Unicode
            val entry = CrashLogEntry(
                id = rawId,
                timestamp = 1_760_000_000_000L,
                versionName = "1.0.0",
                versionCode = 1,
                deviceModel = "Dev",
                sdkInt = 36,
                threadName = "main",
                exceptionType = "java.lang.RuntimeException",
                summary = rawDetail,
                stackTrace = "at Foo.bar(Foo.kt:1)\n$rawDetail",
            )
            val encoded = jsonCodec.encodeToString(entry)
            encoded shouldNotContain "\n"
            jsonCodec.decodeFromString<CrashLogEntry>(encoded) shouldBe entry
        }

        // CrashLogStore JSON-lines persists safe non-PII ASCII/symbol/delimiter strings losslessly
        val safeDelimiterArb = Arb.element(
            "a|b|c",
            "line1\nline2",
            "quote\"and\\slash",
            "emoji🎉αβγ",
            "k1|v1\nk2|v2",
        )
        checkAll(config, safeDelimiterArb, safeDelimiterArb) { d1, d2 ->
            withTempDir { dir ->
                val store = CrashLogStore(File(dir, "crash.log"))
                val stored1 = store.append(
                    CrashLogEntry(
                        id = "id-1",
                        timestamp = 1L,
                        versionName = "1.0.0",
                        versionCode = 1,
                        deviceModel = "Dev",
                        sdkInt = 36,
                        threadName = "main",
                        summary = d1,
                        stackTrace = "at A(A.kt:1)\n$d2",
                    ),
                )
                val stored2 = store.append(
                    CrashLogEntry(
                        id = "id-2",
                        timestamp = 2L,
                        versionName = "1.0.0",
                        versionCode = 1,
                        deviceModel = "Dev",
                        sdkInt = 36,
                        threadName = "main",
                        summary = d2,
                        stackTrace = "at B(B.kt:2)\n$d1",
                    ),
                )
                store.readAll() shouldBe listOf(stored1, stored2)
                stored1.summary shouldBe d1
                stored2.summary shouldBe d2
            }
        }
    }

    @Test
    fun crashBlackboxHandlerRecordsAndAlwaysDelegatesToPreviousHandler() {
        withTempDir { dir ->
            val store = CrashLogStore(File(dir, "crash.log"))
            val delegated = AtomicBoolean(false)
            val capturedThread = AtomicReference<Thread?>()
            val capturedThrowable = AtomicReference<Throwable?>()
            val prev = Thread.UncaughtExceptionHandler { t, e ->
                delegated.set(true)
                capturedThread.set(t)
                capturedThrowable.set(e)
            }
            val handler = CrashBlackboxHandler(
                store = store,
                previousHandler = prev,
                versionName = "1.0.0",
                versionCode = 1,
                deviceModel = "Dev",
                sdkInt = 36,
                clockMs = { 42L },
            )
            val err = RuntimeException("SYNTH_CRASH_99999 secret")
            handler.uncaughtException(Thread.currentThread(), err)
            delegated.get().shouldBeTrue()
            capturedThread.get() shouldBe Thread.currentThread()
            capturedThrowable.get() shouldBe err
            store.readAll() shouldHaveSize 1
            store.readAll().first().summary shouldNotContain "SYNTH_CRASH_99999"
        }
    }

    @Test
    fun diagnosticBundleExporterScrubsPiiRespectsCapsAndRingConstantIs300() = runBugProperty(
        bugId = "BUG-DOM-11",
        testName = "diagnosticBundleExporterScrubsPiiRespectsCapsAndRingConstantIs300",
        iterations = 40,
    ) { config ->
        RoomDiagnosticRepository.MAX_DIAGNOSTIC_ROWS shouldBe 300
        checkAll(
            config,
            SyntheticArbs.canaryToken("DIAG"),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticTxId(),
            Arb.int(1..12).withEdgecases(1, 5, 6, 12),
        ) { canary, merchant, txId, exportCount ->
            withTempDir { dir ->
                val clock = AtomicLong(1_760_000_000_000L)
                val exporter = DiagnosticBundleExporter(
                    outputDir = dir,
                    maxRetainedBundles = DiagnosticBundleExporter.DEFAULT_MAX_BUNDLES,
                    clockMs = clock::get,
                )
                val bundle = exporter.buildBundle(
                    appVersion = DiagnosticAppVersion("1.0.0", 1, "com.evenau25.qingjian", "paddle-v6-tiny"),
                    device = DiagnosticDeviceInfo("OnePlus", "OnePlus", "15T", "16", 36),
                    rootStatus = DiagnosticRootStatus(
                        authorized = true,
                        serviceRunning = true,
                        streamConnected = true,
                        extra = mapOf("note" to "merchant=$merchant $canary"),
                    ),
                    recentTrace = List(250) { idx -> "trace#$idx $canary $txId" },
                    diagnosticEvents = listOf(
                        DiagnosticEvent(
                            id = 1L,
                            atMs = clock.get(),
                            channel = "capture",
                            stage = "parse",
                            outcome = "ok",
                            detailsJson = """{"merchant":"$merchant","rawText":"$canary","amount":"¥88.50","txId":"$txId"}""",
                        ),
                    ),
                    recentCrashes = emptyList(),
                    fullRedaction = true,
                )
                bundle.recentTrace.size shouldBeLessThanOrEqual 200
                val payload = exporter.toJson(bundle)
                payload shouldNotContain canary
                payload shouldNotContain merchant
                payload shouldNotContain txId
                payload shouldNotContain "¥88.50"

                val baos = ByteArrayOutputStream()
                exporter.exportToStream(bundle, baos)
                baos.toString(Charsets.UTF_8.name()) shouldBe payload

                repeat(exportCount) {
                    val file = exporter.exportToFile(bundle)
                    file.isFile.shouldBeTrue()
                }
                val retained = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.size ?: 0
                retained shouldBeLessThanOrEqual DiagnosticBundleExporter.DEFAULT_MAX_BUNDLES
                retained shouldBe minOf(exportCount, DiagnosticBundleExporter.DEFAULT_MAX_BUNDLES)
            }
        }
    }

    private enum class HealthOp {
        FAILURE,
        RESTART,
        KILL,
        HEARTBEAT,
        CHECK_STALE_SHORT,
        CHECK_STALE_LONG,
    }

    @Test
    fun rootHealthWatchdogLatchesAlertOncePerOutageAndCancelsOnRecovery() = runBugProperty(
        bugId = "BUG-DOM-14",
        testName = "rootHealthWatchdogLatchesAlertOncePerOutageAndCancelsOnRecovery",
    ) { config ->
        val thresholdArb = Arb.int(1..5).withEdgecases(1, 3, 5)
        val opsArb = Arb.list(Arb.element(HealthOp.entries), 1..80).withEdgecases(
            listOf(HealthOp.FAILURE, HealthOp.FAILURE, HealthOp.FAILURE, HealthOp.FAILURE, HealthOp.HEARTBEAT),
            listOf(HealthOp.HEARTBEAT, HealthOp.CHECK_STALE_LONG, HealthOp.CHECK_STALE_LONG, HealthOp.HEARTBEAT),
        )
        checkAll(config, thresholdArb, opsArb) { threshold, ops ->
            val nowElapsed = AtomicLong(1_000L)
            val clock = object : ClockPort {
                override fun nowMillis(): Long = 1_760_000_000_000L + nowElapsed.get()
                override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(nowMillis()).atZone(zoneId).toLocalDate()
                override fun zoneId(): ZoneId = ZoneOffset.UTC
                override fun elapsedRealtimeMs(): Long = nowElapsed.get()
            }
            var shows = 0
            var cancels = 0
            var alertShown = false
            val notifier = object : RootHealthNotifier {
                override fun showRecoveryAlert(reason: String) {
                    alertShown.shouldBeFalse()
                    shows += 1
                    alertShown = true
                }

                override fun cancelRecoveryAlert() {
                    cancels += 1
                    alertShown = false
                }
            }
            val cfg = RootHealthConfig(failureThreshold = threshold, heartbeatTimeoutMs = 10_000L, alertCooldownMs = 0L)
            val watchdog = RootHealthWatchdog(notifier = notifier, config = cfg, clock = clock)

            var consecutive = 0
            var lastHealthy: Long? = null
            var expectedAlertActive = false

            for (op in ops) {
                when (op) {
                    HealthOp.FAILURE -> {
                        nowElapsed.addAndGet(100L)
                        watchdog.recordServiceFailure("err")
                        consecutive += 1
                        if (consecutive >= threshold && !expectedAlertActive) expectedAlertActive = true
                    }

                    HealthOp.RESTART -> {
                        nowElapsed.addAndGet(100L)
                        watchdog.recordWatchdogRestart("wd")
                        consecutive += 1
                        if (consecutive >= threshold && !expectedAlertActive) expectedAlertActive = true
                    }

                    HealthOp.KILL -> {
                        nowElapsed.addAndGet(100L)
                        watchdog.recordProcessKill("oom")
                        consecutive += 1
                        if (consecutive >= threshold && !expectedAlertActive) expectedAlertActive = true
                    }

                    HealthOp.HEARTBEAT -> {
                        nowElapsed.addAndGet(100L)
                        val wasAlert = expectedAlertActive
                        val beforeCancels = cancels
                        watchdog.recordHealthyHeartbeat()
                        consecutive = 0
                        lastHealthy = nowElapsed.get()
                        expectedAlertActive = false
                        if (wasAlert) {
                            cancels shouldBe (beforeCancels + 1)
                        }
                        watchdog.snapshot().status shouldBe RootHealthStatus.HEALTHY
                    }

                    HealthOp.CHECK_STALE_SHORT -> {
                        nowElapsed.addAndGet(500L)
                        watchdog.checkStaleness()
                        if (lastHealthy != null && nowElapsed.get() - lastHealthy >= cfg.heartbeatTimeoutMs) {
                            expectedAlertActive = true
                        }
                    }

                    HealthOp.CHECK_STALE_LONG -> {
                        nowElapsed.addAndGet(15_000L)
                        watchdog.checkStaleness()
                        if (lastHealthy != null && nowElapsed.get() - lastHealthy >= cfg.heartbeatTimeoutMs) {
                            expectedAlertActive = true
                        }
                    }
                }
                watchdog.snapshot().alertActive shouldBe expectedAlertActive
                alertShown shouldBe expectedAlertActive
            }
            (shows >= cancels).shouldBeTrue()
        }
    }

    @Test
    fun elevenPlatformRegistryHasPairwiseDisjointPackagesAndIds() {
        val rules = PaymentPlatformRegistry.allRules
        rules shouldHaveSize 11
        PaymentApp.entries shouldHaveSize 11
        PaymentApps.allPackageNames shouldHaveSize 11

        val pkgs = rules.map { it.app.packageName }
        val ids = rules.map { it.app.id }
        val orders = rules.map { it.app.displayOrder }
        pkgs.distinct() shouldHaveSize 11
        ids.distinct() shouldHaveSize 11
        orders.distinct() shouldHaveSize 11

        for (rule in rules) {
            (PaymentPlatformRegistry.ruleFor(rule.app.packageName) === rule).shouldBeTrue()
            (PaymentPlatformRegistry.ruleFor(rule.app) === rule).shouldBeTrue()
            PaymentApps.supported(rule.app.packageName).shouldBeTrue()
        }
        PaymentApps.allPackageNames shouldContainAllList listOf(
            "com.sankuai.meituan",
            "com.sankuai.meituan.takeoutnew",
            "com.dianping.v1",
        )
    }

    private infix fun Set<String>.shouldContainAllList(expected: List<String>) {
        for (item in expected) {
            (item in this).shouldBeTrue()
        }
    }

    @Test
    fun dateTimeFormatterIsThreadSafeAcrossSixteenConcurrentThreads() {
        val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)
        val isoFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val threads = 16
        val perThread = 100
        val pool = Executors.newFixedThreadPool(threads) { r ->
            Thread(r, "pbt-dtf").apply { isDaemon = true }
        }
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = AtomicInteger(0)
        val firstError = AtomicReference<Throwable?>()
        try {
            repeat(threads) { t ->
                pool.execute {
                    try {
                        start.await(2, TimeUnit.SECONDS)
                        repeat(perThread) { i ->
                            val epochSec = 1_760_000_000L + t * 86_400L + i * 37L
                            val instant = Instant.ofEpochSecond(epochSec)
                            val formatted = formatter.format(instant)
                            val iso = isoFormatter.format(instant.atOffset(ZoneOffset.UTC))
                            val reparsed = Instant.from(isoFormatter.parse(iso))
                            if (reparsed != instant || formatted.length != 19) {
                                failures.incrementAndGet()
                            }
                        }
                    } catch (e: Throwable) {
                        failures.incrementAndGet()
                        firstError.compareAndSet(null, e)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            done.await(10, TimeUnit.SECONDS).shouldBeTrue()
            firstError.get()?.let { throw AssertionError("Concurrent DateTimeFormatter failure", it) }
            failures.get() shouldBe 0
        } finally {
            pool.shutdownNow()
        }
    }
}
