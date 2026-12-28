/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureSettingsSnapshot
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.diag.PiiScrubber
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/**
 * Property-based regression tests for v1.0.1 field fixes:
 * - `BUG-ROOT-13`: 55-minute zombie service (`serviceRunning=true, streamConnected=false`) MUST heal on resume.
 * - `BUG-ROOT-14`: UID-0 bank notification stream command validates packages & avoids forbidden tokens.
 * - `BUG-ROOT-15`: `RootNotificationDumpParser` safely parses AOSP/ColorOS `dumpsys notification --noredact`
 *   & `logcat -b events` notification lines, respects user filtering (`{0, 999}`), ignores `mArchive:`,
 *   and prefers `bigText` over truncated `text`.
 * - `P0-1`: `RootBankNotificationWatcher` separates debounce waiting from in-flight ingestion,
 *   serializes per-package scans with dirty rescanning, commits `seenKeys` only after completion,
 *   propagates `CancellationException`, and cleanly stops all pending/active scans on `cancelAll()`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BankNotificationAndZombieHealPropertyTest {

    private class ZombieTestRootHost(
        var serviceRunning: Boolean,
        var streamConnected: Boolean,
    ) : RootHost {
        override val packageName: String = "com.evenau25.qingjian"
        override val sdkInt: Int = 36
        override var rootEverAuthorized: Boolean = true
        override var autoRestoreOnResume: Boolean = true
        override var autoRestoreOnBoot: Boolean = true
        override var lastActionSummary: String = ""
        override var lastActionAt: Long = 0L
        var syncCalls: Int = 0

        override fun nowMs(): Long = 1_797_488_000_000L
        override fun elapsedRealtimeMs(): Long = 500_000L
        override fun isOverlayAllowed(): Boolean = true
        override fun isRootServiceRunning(): Boolean = serviceRunning
        override fun isStreamConnected(): Boolean = streamConnected
        override fun isBatteryExempt(): Boolean = true
        override fun areNotificationsEnabled(): Boolean = true
        override fun isPromotedNotificationsAllowed(): Boolean = true
        override fun isCaptureEnabled(): Boolean = true
        override fun syncRootCaptureService(): Boolean {
            syncCalls += 1
            return true
        }
        override fun onPermissionsChanged() = Unit
        override fun logEvent(stage: String, outcome: String, ok: Boolean, summary: String) = Unit
    }

    @Test
    fun `BUG-ROOT-13 zombie foreground service with disconnected stream triggers auto-heal on resume`() = runBugProperty(
        bugId = "BUG-ROOT-13",
        testName = "zombie_service_dead_stream_heals_on_resume",
    ) { config ->
        checkAll(config, Arb.boolean(), Arb.boolean()) { running, streamConnected ->
            val host = ZombieTestRootHost(serviceRunning = running, streamConnected = streamConnected)
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(0, "uid=0(root)", "")
            }
            val manager = RootPrivilegeManager(
                host = host,
                shell = shell,
                lastAutoHealElapsedMs = AtomicLong(Long.MIN_VALUE),
                mutex = Mutex(),
            )
            val report = manager.tryAutoHealOnResume()
            if (running && streamConnected) {
                report.shouldBeNull()
                host.syncCalls shouldBe 0
            } else {
                // Both dead service AND zombie service (running=true, streamConnected=false) MUST heal!
                report.shouldNotBeNull().ok.shouldBeTrue()
                host.syncCalls shouldBe 1
            }
        }
    }

    @Test
    fun `BUG-ROOT-14 bank notification event stream builder validates packages and preserves zero-browsing invariants`() = runBugProperty(
        bugId = "BUG-ROOT-14",
        testName = "bank_notification_stream_command_safety",
    ) { config ->
        val bankPkgArb = Arb.element(BankNotificationApp.packagesForEnabledIds(BankNotificationApp.defaultEnabledIds).toList())
        val badPkgArb = Arb.of("com.bank;id", "com.bank|cat", "bankonly", "", "com.bank\$(id)")

        checkAll(config, bankPkgArb, badPkgArb) { bankPkg, badPkg ->
            val cmd = RootEventCommandBuilder.buildEventStreamCommand(
                ownPackage = "com.evenau25.qingjian",
                targetPackages = listOf(PaymentApps.MEITUAN_WAIMAI, PaymentApps.WECHAT),
                bankNotificationPackages = listOf(bankPkg),
            )
            cmd shouldContain "HB ready"
            cmd shouldContain "notification_enqueue"
            cmd shouldContain bankPkg
            cmd shouldContain "WMMP"
            cmd shouldContain "WMOrderDetail"
            cmd shouldNotContain "notification_listener"
            cmd shouldNotContain "grep"
            cmd shouldNotContain "LauncherUI"
            cmd shouldNotContain "MainActivity"

            shouldThrow<IllegalArgumentException> {
                RootEventCommandBuilder.buildEventStreamCommand(
                    ownPackage = "com.evenau25.qingjian",
                    targetPackages = listOf(PaymentApps.WECHAT),
                    bankNotificationPackages = listOf(badPkg),
                )
            }
        }
    }

    @Test
    fun `BUG-ROOT-15 dumpsys notification noredact and logcat notification_enqueue parse cleanly and ignore archive`() = runBugProperty(
        bugId = "BUG-ROOT-15",
        testName = "dumpsys_notification_noredact_and_event_parsing",
    ) { config ->
        val tailArb = Arb.int(1000..9999)
        val userIdArb = Arb.of(0, 999, 10, 11)
        val fuzzArb = Arb.string(0..60)

        checkAll(config, tailArb, userIdArb, fuzzArb) { tailNum, userId, fuzz ->
            val tail = tailNum.toString()
            val enqueueLine =
                "1797487320.123  1234  5678 I notification_enqueue: [10299,8812,com.android.bankabc,42,NULL,$userId,Notification(channel=push),0]"
            val parsedEv = RootNotificationDumpParser.parseNotificationEventLine(enqueueLine)
            if (userId in RootEventParser.DEFAULT_ALLOWED_USER_IDS) {
                parsedEv.shouldNotBeNull()
                parsedEv.packageName shouldBe "com.android.bankabc"
                parsedEv.userId shouldBe userId
            } else {
                parsedEv.shouldBeNull()
            }

            // Real OnePlus 15T Android 16 dumpsys notification --noredact structure with bigText + archive tail.
            val dump = """
                Notification List:
                  NotificationRecord(0x123456: pkg=com.android.bankabc user=UserHandle{0} id=42 tag=null key=0|com.android.bankabc|42|null|10299)
                    mPostTimeMs=1797487320000
                    extras={
                      android.title=String (中国农业银行)
                      android.text=String (您尾号为${tail}的农行信用卡于12月17日14:01发生一笔消费16.99元，详情请...)
                      android.bigText=SpannableString (您尾号为${tail}的农行信用卡于12月17日14:01发生一笔消费16.99元，详情请登录掌银查看。)
                    }
                  NotificationRecord(0x789abc: pkg=com.tencent.mm user=UserHandle{0} id=1 key=0|com.tencent.mm|1|null|10100)
                    extras={
                      android.title=String (微信)
                      android.text=String (你好)
                    }
                mArchive:
                  NotificationRecord(0xdeadbeef: pkg=com.android.bankabc user=UserHandle{0} id=99 key=0|com.android.bankabc|99|null|10299)
                    mPostTimeMs=1797400000000
                    extras={
                      android.title=String (中国农业银行)
                      android.text=String (您尾号为9999的农行信用卡于12月16日10:00发生一笔消费888.00元)
                    }
            """.trimIndent()

            val records = RootNotificationDumpParser.parseActiveNotifications(dump, "com.android.bankabc")
            records shouldHaveSize 1
            val rec = records.single()
            rec.title shouldBe "中国农业银行"
            rec.bestBody shouldContain "详情请登录掌银查看"

            val bankRes = BankNotificationParser.parse(
                packageName = rec.packageName,
                title = rec.title,
                body = rec.bestBody,
                postedAtMs = rec.postTimeMs,
                zoneId = ZoneId.of("Asia/Shanghai"),
            )
            bankRes.reason shouldBe "matched_expense"
            bankRes.parsed.shouldNotBeNull().amountCents shouldBe 1699L
            bankRes.parsed!!.cardTail shouldBe tail

            // Random fuzz input NEVER crashes parser.
            RootNotificationDumpParser.parseNotificationEventLine(fuzz)
            RootNotificationDumpParser.parseActiveNotifications(fuzz, "com.android.bankabc")
        }
    }

    @Test
    fun `REG-13 RootBankNotificationWatcher debug recording suppresses bank, SMS, and OTP text without altering parser inputs`() = runBugProperty(
        bugId = "REG-13",
        testName = "bank_notification_watcher_debug_sensitivity_and_parser_non_regression",
        iterations = 40,
    ) { config ->
        val tailArb = Arb.int(1000..9999)
        val otpArb = Arb.int(100000..999999)
        checkAll(config, tailArb, otpArb) { tailNum, otpNum ->
            val tail = tailNum.toString()
            val otp = otpNum.toString()
            val zone = ZoneId.of("Asia/Shanghai")
            val postedAt = 1_797_487_320_000L

            val recorder = ManualDebugRecorder(clockMs = { 100L })
            recorder.start(includeSanitizedText = true)

            // 1. Matched bank notification: parser MUST still receive unmodified inputs (BUG-016), debug drops rawLines.
            val bankTitle = "中国农业银行"
            val bankBody = "您尾号为${tail}的农行信用卡于12月17日14:01发生一笔消费16.99元，余额50000.00元。"
            val bankRes = BankNotificationParser.parse("com.android.bankabc", bankTitle, bankBody, postedAt, zone)
            bankRes.reason shouldBe "matched_expense"
            bankRes.parsed.shouldNotBeNull().amountCents shouldBe 1699L
            bankRes.parsed!!.cardTail shouldBe tail
            RootBankNotificationWatcher.recordDebugNotificationParse(
                recorder = recorder,
                packageName = "com.android.bankabc",
                title = bankTitle,
                body = bankBody,
                result = bankRes,
                durationMs = 15L,
            )

            // 2. Ignored SMS OTP notification: parser returns null AND debug drops rawLines completely.
            val smsOtpTitle = "95555"
            val smsOtpBody = "【招商银行】您的动态验证码为$otp，用于尾号$tail 快捷支付，5分钟内有效，切勿告知他人。"
            val smsOtpRes = BankNotificationParser.parse("com.oplus.mms", smsOtpTitle, smsOtpBody, postedAt, zone)
            smsOtpRes.parsed.shouldBeNull()
            RootBankNotificationWatcher.recordDebugNotificationParse(
                recorder = recorder,
                packageName = "com.oplus.mms",
                title = smsOtpTitle,
                body = smsOtpBody,
                result = smsOtpRes,
                durationMs = 12L,
            )

            // 3. Ignored personal non-bank SMS: debug drops rawLines completely.
            val personalTitle = "朋友甲"
            val personalBody = "明晚7点老地方见，记得带卡尾号$tail"
            val personalRes = BankNotificationParser.parse("com.android.mms", personalTitle, personalBody, postedAt, zone)
            personalRes.parsed.shouldBeNull()
            RootBankNotificationWatcher.recordDebugNotificationParse(
                recorder = recorder,
                packageName = "com.android.mms",
                title = personalTitle,
                body = personalBody,
                result = personalRes,
                durationMs = 10L,
            )

            // 4. Ignored Alipay OTP notification: non-bank wallet package, but OTP line triggers sensitive suppression.
            val alipayOtpBody = "您的安全校验码为$otp，请勿泄露给他人。"
            val alipayOtpRes = BankNotificationParser.parse(PaymentApps.ALIPAY, "支付宝", alipayOtpBody, postedAt, zone)
            alipayOtpRes.parsed.shouldBeNull()
            RootBankNotificationWatcher.recordDebugNotificationParse(
                recorder = recorder,
                packageName = PaymentApps.ALIPAY,
                title = "支付宝",
                body = alipayOtpBody,
                result = alipayOtpRes,
                durationMs = 11L,
            )

            // 5. Benign matched Alipay wallet notification with 尾号: parser keeps exact cardTail, debug scrubs 尾号 but keeps skeleton.
            val alipayTxBody = "交易提醒：你有一笔16.99元的支出，尾号 $tail 付款成功"
            val alipayTxRes = BankNotificationParser.parse(PaymentApps.ALIPAY, "支付宝", alipayTxBody, postedAt, zone)
            alipayTxRes.reason shouldBe "matched_expense"
            alipayTxRes.parsed.shouldNotBeNull().amountCents shouldBe 1699L
            alipayTxRes.parsed!!.cardTail shouldBe tail
            RootBankNotificationWatcher.recordDebugNotificationParse(
                recorder = recorder,
                packageName = PaymentApps.ALIPAY,
                title = "支付宝",
                body = alipayTxBody,
                result = alipayTxRes,
                durationMs = 14L,
            )

            val bundle = recorder.stop(reason = "manual_stop").shouldNotBeNull()
            bundle.events shouldHaveSize 5
            // Bank app, SMS OTP, personal SMS, and Alipay OTP all MUST have empty sanitizedLines!
            bundle.events[0].sanitizedLines.shouldBeEmpty()
            bundle.events[0].reason shouldBe "bank_abc EXPENSE hasTail=true"
            bundle.events[1].sanitizedLines.shouldBeEmpty()
            bundle.events[2].sanitizedLines.shouldBeEmpty()
            bundle.events[2].reason shouldBe "sms_no_bank_signature"
            bundle.events[3].sanitizedLines.shouldBeEmpty()

            // Benign Alipay notification retains non-sensitive debug skeleton while scrubbing 尾号.
            val alipayDebugText = bundle.events[4].sanitizedLines.joinToString("\n")
            alipayDebugText shouldContain "16.99元"
            alipayDebugText shouldNotContain tail
            alipayDebugText shouldContain PiiScrubber.REDACTED

            val exportedJson = ManualDebugRecorder.toJson(bundle.copy(sessionId = "sess_fixed"))
            exportedJson shouldNotContain otp
            exportedJson shouldNotContain tail
            exportedJson shouldNotContain "50000.00"
            exportedJson shouldNotContain "明晚7点老地方见"
        }
    }

    private enum class IngestFailureMode { RUNTIME_EXCEPTION, CANCELLATION_EXCEPTION }

    private fun formatYuan(cents: Int): String =
        "${cents / 100}.${(cents % 100).toString().padStart(2, '0')}"

    private fun buildNotificationDump(
        pkg: String,
        title: String,
        entries: List<Triple<Int, Long, String>>,
    ): String = buildString {
        appendLine("Notification List:")
        for ((id, postTimeMs, body) in entries) {
            appendLine("  NotificationRecord(0x${id.toString(16)}: pkg=$pkg user=UserHandle{0} id=$id tag=null key=0|$pkg|$id|null|10299)")
            appendLine("    mPostTimeMs=$postTimeMs")
            appendLine("    extras={")
            appendLine("      android.title=String ($title)")
            appendLine("      android.bigText=SpannableString ($body)")
            appendLine("    }")
        }
    }

    @Test
    fun `P0-1 same-package notification arriving mid-ingest never cancels in-flight ingest and triggers follow-up scan`() =
        runBugProperty(
            bugId = "P0-1",
            testName = "mid_ingest_same_package_event_never_cancels_and_rescans",
            iterations = 40,
        ) { config ->
            val amountArb = Arb.int(100..50_000)
            val tailArb = Arb.int(1000..9999)
            val midEventsArb = Arb.int(1..4)

            checkAll(config, amountArb, amountArb, tailArb, midEventsArb) { rawAmount1, rawAmount2, tailNum, midEventsCount ->
                val amount1 = rawAmount1
                val amount2 = if (rawAmount2 == rawAmount1) rawAmount2 + 1 else rawAmount2

                runTest(StandardTestDispatcher()) {
                    val baseWallMs = 1_797_487_320_000L
                    val pkg = "com.android.bankabc"
                    val body1 = "您尾号为${tailNum}的农行信用卡于12月17日14:01发生一笔消费${formatYuan(amount1)}元，详情请登录掌银查看。"
                    val body2 = "您尾号为${tailNum}的农行信用卡于12月17日14:02发生一笔消费${formatYuan(amount2)}元，详情请登录掌银查看。"

                    var activeDump = buildNotificationDump(pkg, "中国农业银行", listOf(Triple(1, baseWallMs, body1)))
                    var dumpCalls = 0
                    var ingestAttempts = 0
                    var activeIngests = 0
                    var maxConcurrentIngests = 0
                    var firstCancelled = false
                    val firstEntered = CompletableDeferred<Unit>()
                    val releaseFirst = CompletableDeferred<Unit>()
                    val ingestedAmounts = mutableListOf<Long>()

                    val fakeShell = object : ShellRunner {
                        override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                            dumpCalls += 1
                            return RootCommandResult(0, activeDump, "")
                        }
                    }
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
                            val callNo = ++ingestAttempts
                            activeIngests += 1
                            maxConcurrentIngests = maxOf(maxConcurrentIngests, activeIngests)
                            try {
                                if (callNo == 1) {
                                    firstEntered.complete(Unit)
                                    try {
                                        releaseFirst.await()
                                    } catch (ce: CancellationException) {
                                        firstCancelled = true
                                        throw ce
                                    }
                                }
                                ingestedAmounts += parsed.amountCents
                            } finally {
                                activeIngests -= 1
                            }
                        },
                        shell = fakeShell,
                        nowWallMs = { baseWallMs + currentTime },
                        debounceMs = 280L,
                    )

                    watcher.onNotificationEvent(RootNotificationEvent(0, pkg, 1, baseWallMs))
                    advanceTimeBy(280L)
                    runCurrent()

                    firstEntered.isCompleted.shouldBeTrue()
                    dumpCalls shouldBe 1
                    firstCancelled.shouldBeFalse()

                    // A burst of same-package notifications arrives while first ingest is suspended mid-flight.
                    activeDump = buildNotificationDump(
                        pkg,
                        "中国农业银行",
                        listOf(
                            Triple(1, baseWallMs, body1),
                            Triple(2, baseWallMs + 100L, body2),
                        ),
                    )
                    repeat(midEventsCount) { idx ->
                        watcher.onNotificationEvent(
                            RootNotificationEvent(0, pkg, 2 + idx, baseWallMs + 100L + idx * 20L),
                        )
                        advanceTimeBy(20L)
                        runCurrent()
                    }
                    advanceTimeBy(400L)
                    runCurrent()

                    // In-flight ingest MUST remain intact and scans MUST stay serialized per package.
                    firstCancelled.shouldBeFalse()
                    dumpCalls shouldBe 1

                    releaseFirst.complete(Unit)
                    advanceUntilIdle()

                    firstCancelled.shouldBeFalse()
                    maxConcurrentIngests shouldBe 1
                    dumpCalls shouldBe 2
                    ingestedAmounts shouldBe listOf(amount1.toLong(), amount2.toLong())
                }
            }
        }

    @Test
    fun `P0-1 WeChat follow-up scan after mid-ingest arrival respects debounce and cooldown`() =
        runBugProperty(
            bugId = "P0-1",
            testName = "wechat_followup_scan_respects_cooldown_and_debounce",
            iterations = 30,
        ) { config ->
            val ingestDurArb = Arb.long(0L..2_500L).withEdgecases(0L, 100L, 1_499L, 1_500L, 2_500L)
            val amountArb = Arb.int(100..50_000)

            checkAll(config, ingestDurArb, amountArb, amountArb) { ingestDurMs, rawAmount1, rawAmount2 ->
                val amount1 = rawAmount1
                val amount2 = if (rawAmount2 == rawAmount1) rawAmount2 + 1 else rawAmount2

                runTest(StandardTestDispatcher()) {
                    val baseWallMs = 1_797_487_320_000L
                    val pkg = PaymentApps.WECHAT
                    val body1 = "微信支付凭证：已支付${formatYuan(amount1)}元，商户：瑞幸咖啡"
                    val body2 = "微信支付凭证：已支付${formatYuan(amount2)}元，商户：星巴克"

                    var activeDump = buildNotificationDump(pkg, "微信支付", listOf(Triple(1, baseWallMs, body1)))
                    val dumpTimes = mutableListOf<Long>()
                    val ingestedAmounts = mutableListOf<Long>()
                    var ingestCalls = 0
                    val firstEntered = CompletableDeferred<Unit>()
                    val releaseFirst = CompletableDeferred<Unit>()

                    val fakeShell = object : ShellRunner {
                        override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                            dumpTimes += currentTime
                            return RootCommandResult(0, activeDump, "")
                        }
                    }
                    val watcher = RootBankNotificationWatcher(
                        settingsProvider = {
                            CaptureSettingsSnapshot(
                                bankNotifyEnabled = true,
                                enabledBankNotifyIds = setOf(BankNotificationApp.WECHAT_NOTIFY.id),
                            )
                        },
                        diagnostics = CaptureDiagnosticSink.NoOp,
                        manualDebugRecorderProvider = { null },
                        scope = this,
                        shouldStayActive = { true },
                        ingestNotification = { parsed, _ ->
                            if (++ingestCalls == 1) {
                                firstEntered.complete(Unit)
                                releaseFirst.await()
                            }
                            ingestedAmounts += parsed.amountCents
                        },
                        shell = fakeShell,
                        nowWallMs = { baseWallMs + currentTime },
                        wechatDebounceMs = 1_500L,
                        wechatCooldownMs = 3_000L,
                    )

                    watcher.onNotificationEvent(RootNotificationEvent(0, pkg, 1, baseWallMs))
                    advanceTimeBy(1_500L)
                    runCurrent()

                    firstEntered.isCompleted.shouldBeTrue()
                    dumpTimes shouldBe listOf(1_500L)

                    activeDump = buildNotificationDump(
                        pkg,
                        "微信支付",
                        listOf(
                            Triple(1, baseWallMs, body1),
                            Triple(2, baseWallMs + 50L, body2),
                        ),
                    )
                    watcher.onNotificationEvent(RootNotificationEvent(0, pkg, 2, baseWallMs + 50L))
                    if (ingestDurMs > 0L) advanceTimeBy(ingestDurMs)
                    runCurrent()
                    dumpTimes shouldBe listOf(1_500L)

                    releaseFirst.complete(Unit)
                    advanceUntilIdle()

                    val finishTime = 1_500L + ingestDurMs
                    val expectedWait = maxOf(1_500L, (3_000L - ingestDurMs).coerceAtLeast(0L))
                    dumpTimes shouldBe listOf(1_500L, finishTime + expectedWait)
                    (dumpTimes[1] - dumpTimes[0]) shouldBeGreaterThanOrEqual 3_000L
                    (dumpTimes[1] - finishTime) shouldBeGreaterThanOrEqual 1_500L
                    ingestedAmounts shouldBe listOf(amount1.toLong(), amount2.toLong())
                }
            }
        }

    @Test
    fun `P0-1 exception or CancellationException during ingest never poisons seenKeys and allows clean retry`() =
        runBugProperty(
            bugId = "P0-1",
            testName = "ingest_error_or_cancellation_does_not_poison_seen_keys",
            iterations = 40,
        ) { config ->
            val modeArb = Arb.element(IngestFailureMode.entries)
            val failCountArb = Arb.int(1..3)
            val amountArb = Arb.int(100..50_000)
            val tailArb = Arb.int(1000..9999)

            checkAll(config, modeArb, failCountArb, amountArb, tailArb) { mode, failCount, amountCents, tailNum ->
                runTest(StandardTestDispatcher()) {
                    val baseWallMs = 1_797_487_320_000L
                    val pkg = "com.android.bankabc"
                    val noiseBody = "【农业银行】您的动态验证码为654321，切勿告知他人。"
                    val txBody = "您尾号为${tailNum}的农行信用卡于12月17日14:01发生一笔消费${formatYuan(amountCents)}元，详情请登录掌银查看。"
                    val dump = buildNotificationDump(
                        pkg,
                        "中国农业银行",
                        listOf(
                            Triple(1, baseWallMs, noiseBody),
                            Triple(2, baseWallMs + 10L, txBody),
                        ),
                    )
                    val diagEvents = mutableListOf<Triple<String, String, String>>()
                    val recorder = ManualDebugRecorder(clockMs = { baseWallMs + currentTime }).apply {
                        start(includeSanitizedText = false)
                    }
                    var ingestAttempts = 0
                    val ingestedAmounts = mutableListOf<Long>()

                    val watcher = RootBankNotificationWatcher(
                        settingsProvider = {
                            CaptureSettingsSnapshot(
                                bankNotifyEnabled = true,
                                enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                            )
                        },
                        diagnostics = CaptureDiagnosticSink { cat, stage, outcome, _ ->
                            diagEvents += Triple(cat, stage, outcome)
                        },
                        manualDebugRecorderProvider = { recorder },
                        scope = this,
                        shouldStayActive = { true },
                        ingestNotification = { parsed, _ ->
                            ingestAttempts += 1
                            if (ingestAttempts <= failCount) {
                                when (mode) {
                                    IngestFailureMode.RUNTIME_EXCEPTION -> throw IllegalStateException("db locked")
                                    IngestFailureMode.CANCELLATION_EXCEPTION -> throw CancellationException("mid-ingest cancel")
                                }
                            }
                            ingestedAmounts += parsed.amountCents
                        },
                        shell = object : ShellRunner {
                            override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                                RootCommandResult(0, dump, "")
                        },
                        nowWallMs = { baseWallMs + currentTime },
                    )

                    repeat(failCount) {
                        when (mode) {
                            IngestFailureMode.CANCELLATION_EXCEPTION ->
                                shouldThrow<CancellationException> { watcher.inspectPackageNotifications(pkg) }
                            IngestFailureMode.RUNTIME_EXCEPTION ->
                                watcher.inspectPackageNotifications(pkg)
                        }
                    }

                    ingestedAmounts.shouldBeEmpty()
                    val ingestErrorCount = diagEvents.count { it == Triple("bank_notify", "ingest", "error") }
                    ingestErrorCount shouldBe if (mode == IngestFailureMode.RUNTIME_EXCEPTION) failCount else 0

                    // Next scan MUST retry the unpoisoned fingerprint and succeed.
                    watcher.inspectPackageNotifications(pkg)
                    ingestedAmounts shouldBe listOf(amountCents.toLong())

                    // Once succeeded, seenKeys IS committed so a subsequent scan skips it cleanly.
                    watcher.inspectPackageNotifications(pkg)
                    ingestedAmounts shouldBe listOf(amountCents.toLong())
                    ingestAttempts shouldBe failCount + 1

                    // Non-matching OTP body was committed on the first scan and never re-logged on retries.
                    val bundle = recorder.stop("manual_stop").shouldNotBeNull()
                    bundle.events.count { it.kind == "bank_notify_parse" && it.outcome == "ignored" } shouldBe 1
                    bundle.events.count { it.kind == "bank_notify_parse" && it.outcome == "matched" } shouldBe failCount + 1
                }
            }
        }

    @Test
    fun `P0-1 cancelAll cancels pending debounced and active in-flight scans cleanly without poisoning seenKeys`() =
        runBugProperty(
            bugId = "P0-1",
            testName = "cancel_all_cancels_pending_and_active_scans_cleanly",
            iterations = 30,
        ) { config ->
            val amountArb = Arb.int(100..50_000)
            val tailArb = Arb.int(1000..9999)

            checkAll(config, amountArb, amountArb, tailArb) { abcAmount, alipayAmount, tailNum ->
                runTest(StandardTestDispatcher()) {
                    val baseWallMs = 1_797_487_320_000L
                    val abcPkg = "com.android.bankabc"
                    val alipayPkg = PaymentApps.ALIPAY
                    val abcDump = buildNotificationDump(
                        abcPkg,
                        "中国农业银行",
                        listOf(
                            Triple(
                                1,
                                baseWallMs,
                                "您尾号为${tailNum}的农行信用卡于12月17日14:01发生一笔消费${formatYuan(abcAmount)}元，详情请登录掌银查看。",
                            ),
                        ),
                    )
                    val alipayDump = buildNotificationDump(
                        alipayPkg,
                        "支付宝",
                        listOf(
                            Triple(
                                2,
                                baseWallMs,
                                "交易提醒：你有一笔${formatYuan(alipayAmount)}元的支出，尾号 ${tailNum} 付款成功",
                            ),
                        ),
                    )

                    var abcDumps = 0
                    var alipayDumps = 0
                    var blockFirstAbc = true
                    var activeCancelled = false
                    val activeEntered = CompletableDeferred<Unit>()
                    val blockForever = CompletableDeferred<Unit>()
                    val diagEvents = mutableListOf<Triple<String, String, String>>()
                    val ingestedByPkg = mutableListOf<Pair<String, Long>>()

                    val fakeShell = object : ShellRunner {
                        override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                            when {
                                command.contains(abcPkg) -> {
                                    abcDumps += 1
                                    RootCommandResult(0, abcDump, "")
                                }
                                command.contains(alipayPkg) -> {
                                    alipayDumps += 1
                                    RootCommandResult(0, alipayDump, "")
                                }
                                else -> RootCommandResult(0, "", "")
                            }
                    }

                    val watcher = RootBankNotificationWatcher(
                        settingsProvider = {
                            CaptureSettingsSnapshot(
                                bankNotifyEnabled = true,
                                enabledBankNotifyIds = setOf(
                                    BankNotificationApp.ABC.id,
                                    BankNotificationApp.ALIPAY_NOTIFY.id,
                                ),
                            )
                        },
                        diagnostics = CaptureDiagnosticSink { cat, stage, outcome, _ ->
                            diagEvents += Triple(cat, stage, outcome)
                        },
                        manualDebugRecorderProvider = { null },
                        scope = this,
                        shouldStayActive = { true },
                        ingestNotification = { parsed, _ ->
                            if (parsed.packageName == abcPkg && blockFirstAbc) {
                                activeEntered.complete(Unit)
                                try {
                                    blockForever.await()
                                } catch (ce: CancellationException) {
                                    activeCancelled = true
                                    throw ce
                                }
                            }
                            ingestedByPkg += (parsed.packageName to parsed.amountCents)
                        },
                        shell = fakeShell,
                        nowWallMs = { baseWallMs + currentTime },
                        debounceMs = 280L,
                    )

                    // 1. Start an active in-flight ABC scan suspended mid-ingest + queue a dirty follow-up.
                    watcher.onNotificationEvent(RootNotificationEvent(0, abcPkg, 1, baseWallMs))
                    advanceTimeBy(280L)
                    runCurrent()
                    activeEntered.isCompleted.shouldBeTrue()
                    abcDumps shouldBe 1
                    watcher.onNotificationEvent(RootNotificationEvent(0, abcPkg, 2, baseWallMs + 280L))

                    // 2. Also enqueue a pending debounced Alipay scan halfway through its wait window.
                    watcher.onNotificationEvent(RootNotificationEvent(0, alipayPkg, 3, baseWallMs + 280L))
                    advanceTimeBy(140L)
                    runCurrent()
                    alipayDumps shouldBe 0

                    // 3. cancelAll() MUST cancel both the active ABC scan (and its dirty follow-up) and pending Alipay wait.
                    watcher.cancelAll()
                    advanceUntilIdle()

                    activeCancelled.shouldBeTrue()
                    abcDumps shouldBe 1
                    alipayDumps shouldBe 0
                    ingestedByPkg.shouldBeEmpty()
                    diagEvents.count { it == Triple("bank_notify", "ingest", "error") } shouldBe 0

                    // 4. Subsequent events recover cleanly and retry the previously cancelled notification.
                    blockFirstAbc = false
                    watcher.onNotificationEvent(RootNotificationEvent(0, abcPkg, 4, baseWallMs + 1_000L))
                    watcher.onNotificationEvent(RootNotificationEvent(0, alipayPkg, 5, baseWallMs + 1_000L))
                    advanceUntilIdle()

                    abcDumps shouldBe 2
                    alipayDumps shouldBe 1
                    ingestedByPkg.toSet() shouldBe setOf(
                        abcPkg to abcAmount.toLong(),
                        alipayPkg to alipayAmount.toLong(),
                    )
                }
            }
        }

    @Test
    fun `P0-1 pre-inspect burst coalesces debounce without early dumps or duplicate ingests`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = 1_797_487_320_000L
            val pkg = "com.android.bankabc"
            val dump = buildNotificationDump(
                pkg,
                "中国农业银行",
                listOf(
                    Triple(
                        1,
                        baseWallMs,
                        "您尾号为4321的农行信用卡于12月17日14:01发生一笔消费16.99元，详情请登录掌银查看。",
                    ),
                ),
            )
            var dumpCalls = 0
            val ingestedAmounts = mutableListOf<Long>()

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
                ingestNotification = { parsed, _ -> ingestedAmounts += parsed.amountCents },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                        dumpCalls += 1
                        return RootCommandResult(0, dump, "")
                    }
                },
                nowWallMs = { baseWallMs + currentTime },
                debounceMs = 280L,
            )

            // Five rapid events 100ms apart coalesce into one dump 280ms after the last event (t = 680ms).
            repeat(5) { idx ->
                watcher.onNotificationEvent(RootNotificationEvent(0, pkg, idx + 1, baseWallMs + idx * 100L))
                if (idx < 4) {
                    advanceTimeBy(100L)
                    runCurrent()
                }
            }

            advanceTimeBy(279L)
            runCurrent()
            dumpCalls shouldBe 0

            advanceTimeBy(1L)
            runCurrent()
            dumpCalls shouldBe 1
            ingestedAmounts shouldBe listOf(1699L)

            advanceUntilIdle()
            dumpCalls shouldBe 1
        }

    @Test
    fun `P0-4 bank notification arriving before DB is ready is not marked seen and ingests cleanly once DB opens`() =
        runTest(StandardTestDispatcher()) {
            val baseWallMs = 1_797_487_320_000L
            val pkg = "com.android.bankabc"
            val dump = buildNotificationDump(
                pkg,
                "中国农业银行",
                listOf(
                    Triple(
                        1,
                        baseWallMs,
                        "您尾号为4321的农行信用卡于12月17日14:01发生一笔消费28.50元，详情请登录掌银查看。",
                    ),
                ),
            )
            var dbReady = false
            var ledgerBound = false
            val committedAmounts = mutableListOf<Long>()
            val realLedger = object : com.evenau25.qingjian.domain.port.CaptureLedgerPort {
                override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
                override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
                override suspend fun findSummary(transactionId: Long): com.evenau25.qingjian.domain.port.CapturedTxSummary? = null
                override suspend fun prepareCandidate(
                    capture: com.evenau25.qingjian.core.Capture,
                    bill: com.evenau25.qingjian.core.ParsedBill,
                    eventKey: String?,
                    requireReview: Boolean,
                ): com.evenau25.qingjian.domain.port.CapturePrepOutcome {
                    val amt = bill.amountCents ?: 0L
                    return com.evenau25.qingjian.domain.port.CapturePrepOutcome.Ready(
                        com.evenau25.qingjian.domain.port.PendingCaptureCandidate(
                            eventKey = eventKey,
                            capture = capture,
                            bill = bill,
                            ledgerId = 1L,
                            type = com.evenau25.qingjian.core.bookkeeping.TransactionKind.EXPENSE,
                            amountCents = amt,
                            categoryId = 1L,
                            categoryName = "其他",
                            accountId = 1L,
                            accountName = "农行卡 4321",
                            merchant = bill.merchant,
                            note = "",
                            occurredAtMs = bill.occurredAt,
                            timeExplicit = bill.timeExplicit,
                            reviewState = com.evenau25.qingjian.domain.model.TransactionReviewState.POSTED,
                        ),
                    )
                }

                override suspend fun commitCandidate(
                    candidate: com.evenau25.qingjian.domain.port.PendingCaptureCandidate,
                    overrides: com.evenau25.qingjian.domain.port.CaptureUserOverrides?,
                ): com.evenau25.qingjian.domain.port.CaptureIngestResult {
                    committedAmounts += candidate.amountCents
                    return com.evenau25.qingjian.domain.port.CaptureIngestResult.Saved(
                        com.evenau25.qingjian.domain.port.CapturedTxSummary(
                            transactionId = 1L,
                            uid = "tx-1",
                            type = candidate.type,
                            amountCents = candidate.amountCents,
                            merchant = candidate.merchant,
                            categoryName = candidate.categoryName,
                            accountName = candidate.accountName,
                            occurredAtMs = candidate.occurredAtMs,
                            reviewState = candidate.reviewState,
                            createdAtMs = candidate.occurredAtMs,
                        ),
                    )
                }

                override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit
                override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = false
            }

            val noOpFeedback = object : com.evenau25.qingjian.domain.port.CaptureFeedbackPort {
                override fun showLoading(taskId: Long, message: String) = Unit
                override fun showPendingOverlay(
                    taskId: Long,
                    candidate: com.evenau25.qingjian.domain.port.PendingCaptureCandidate,
                    countdownSec: Int,
                    onCommit: (com.evenau25.qingjian.domain.port.CaptureUserOverrides?) -> Unit,
                    onDismiss: () -> Unit,
                    onHandoffToFullEdit: () -> Unit,
                ) = onCommit(null)
                override fun showSavedFeedback(saved: com.evenau25.qingjian.domain.port.CaptureIngestResult.Saved) = Unit
                override fun showTerminalNotice(message: String) = Unit
                override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
            }

            val liveLedger = com.evenau25.qingjian.LiveCaptureLedgerPort {
                if (ledgerBound) realLedger else com.evenau25.qingjian.DisabledCaptureLedgerPort
            }
            val fakeHost = object : com.evenau25.qingjian.capture.CaptureRuntimeHost {
                override val applicationScope = this@runTest
                override val captureLedger = liveLedger
                override val recognitionTasks = com.evenau25.qingjian.DisabledRecognitionTaskPort
                override val captureFeedback = noOpFeedback
                override val ocrClient = com.evenau25.qingjian.ocr.OcrClient(
                    object : com.evenau25.qingjian.ocr.RecognitionBackend {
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
                override val captureQueue: com.evenau25.qingjian.capture.PaymentRecognitionQueue
                    get() = error("unused")
                override val rootHealthWatchdog: RootHealthWatchdog
                    get() = error("unused")
                override val liveUpdate: com.evenau25.qingjian.capture.RecognitionLiveUpdate
                    get() = error("unused")
                override val alarmRescheduler = com.evenau25.qingjian.capture.AlarmRescheduleCallback {}
                override val diagnostics = CaptureDiagnosticSink.NoOp
                override val taskRecovery = CompletableDeferred(Unit)
                override val isDatabaseAvailable: Boolean
                    get() = dbReady
                override fun settingsSnapshot(): CaptureSettingsSnapshot = CaptureSettingsSnapshot(
                    autoBookkeepingEnabled = false,
                    bankNotifyEnabled = true,
                    enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    overlayEnabled = false,
                )
                override fun createMainActivityIntent() = error("unused")
                override fun createEditTransactionIntent(transactionId: Long) = error("unused")
                override fun createRootCenterIntent() = error("unused")
            }

            var dumpCalls = 0
            val watcher = RootBankNotificationWatcher(
                host = fakeHost,
                scope = this,
                shouldStayActive = { true },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                        dumpCalls += 1
                        return RootCommandResult(0, dump, "")
                    }
                },
                nowWallMs = { baseWallMs + currentTime },
                debounceMs = 0L,
            )

            // Phase 1: DB is NOT ready yet -> inspection must NOT dump or mark the notification as seen!
            watcher.inspectPackageNotifications(pkg)
            committedAmounts.shouldBeEmpty()
            dumpCalls shouldBe 0

            // Phase 2: Even if DB flag flips before real ledger binds (DisabledCaptureLedgerPort still active),
            // DisabledCaptureLedgerPort returns Skipped(DATABASE_UNAVAILABLE_MESSAGE) so seenKeys stays clean!
            dbReady = true
            watcher.inspectPackageNotifications(pkg)
            committedAmounts.shouldBeEmpty()
            dumpCalls shouldBe 1

            // Phase 3: Real ledger binds -> the exact same notification MUST be ingested cleanly (never swallowed)!
            ledgerBound = true
            watcher.inspectPackageNotifications(pkg)
            committedAmounts shouldBe listOf(2850L)
            dumpCalls shouldBe 2
        }
}
