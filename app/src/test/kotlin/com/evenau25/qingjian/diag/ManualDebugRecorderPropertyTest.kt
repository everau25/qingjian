/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Property-based tests for [ManualDebugRecorder] and [PiiScrubber.scrubForDebugText] (`BUG-DIAG-01`):
 * - Idle recorder records zero events.
 * - 10-minute auto-stop strictly ends active recording.
 * - Event buffer stays strictly bounded by `maxEvents`.
 * - Sensitive/password screens NEVER emit OCR text lines even when `includeSanitizedText == true`.
 * - `includeSanitizedText == true` keeps CJK UI status/labels/amounts while still scrubbing phone,
 *   ID card, full card number, long order IDs, emails, and secrets.
 */
class ManualDebugRecorderPropertyTest {

    @Test
    fun `BUG-DIAG-01 manual debug recorder enforces idle zero-capture, 10m auto-stop, and sensitive-screen zero-text`() = runBugProperty(
        bugId = "BUG-DIAG-01",
        testName = "manual_debug_recorder_lifecycle_and_privacy_bounds",
    ) { config ->
        checkAll(
            config,
            Arb.boolean(),
            Arb.boolean(),
            Arb.int(1..40),
            Arb.long(0L..900_000L),
        ) { includeText, isSensitive, count, advanceMs ->
            val clock = AtomicLong(1_797_488_000_000L)
            val recorder = ManualDebugRecorder(
                clockMs = clock::get,
                maxSessionDurationMs = 600_000L,
                maxEvents = 20,
            )

            // Idle recorder MUST ignore all events.
            recorder.record(kind = "probe", pkg = "com.tencent.mm", outcome = "ignored")
            recorder.isRecording.shouldBeFalse()
            recorder.uiState.value.eventCount shouldBe 0

            recorder.start(includeSanitizedText = includeText)
            recorder.isRecording.shouldBeTrue()

            val sampleLines = listOf(
                "支付成功 ¥16.99",
                "支付方式 中国农业银行信用卡(1375)",
                "联系手机 13812345678 身份证 110101199001011234",
                "卡号 6228 4800 1234 5678 901 订单号 202612172200148899112233",
                "邮箱 user@example.com SYNTH_CANARY_999",
            )
            repeat(count) { idx ->
                recorder.record(
                    kind = "probe",
                    pkg = "com.sankuai.meituan.takeoutnew",
                    activity = "com.meituan.android.cashier.activity.MTCashierActivity",
                    outcome = "retry_cashier",
                    reason = "step_$idx",
                    rawLines = sampleLines,
                    isSensitive = isSensitive,
                )
            }

            clock.addAndGet(advanceMs)
            val bundle = if (advanceMs >= 600_000L) {
                recorder.isRecording.shouldBeFalse()
                recorder.uiState.value.lastCompletedSession.shouldNotBeNull()
            } else {
                recorder.stop(reason = "manual_stop").shouldNotBeNull()
            }

            bundle.events.size shouldBeLessThanOrEqual 20
            bundle.events.shouldNotBeEmpty()
            val lastEvent = bundle.events.last()
            if (!includeText || isSensitive) {
                // Zero text when includeText=false OR whenever screen is sensitive/password!
                lastEvent.sanitizedLines.shouldBeEmpty()
            } else {
                val joined = lastEvent.sanitizedLines.joinToString("\n")
                joined shouldContain "支付成功 ¥16.99"
                joined shouldContain "中国农业银行信用卡(1375)"
                // Hard PII still strictly scrubbed!
                joined shouldNotContain "13812345678"
                joined shouldNotContain "110101199001011234"
                joined shouldNotContain "6228 4800 1234 5678"
                joined shouldNotContain "202612172200148899112233"
                joined shouldNotContain "user@example.com"
                joined shouldNotContain "SYNTH_CANARY_999"
            }
        }
    }

    @Test
    fun `BUG-DIAG-02 manual debug export caps retained files at rolling max limit`() = runBugProperty(
        bugId = "BUG-DIAG-02",
        testName = "manual_debug_export_rolling_retention_cap",
        iterations = 40,
    ) { config ->
        checkAll(config, Arb.int(1..12).withEdgecases(1, 5, 6, 12)) { count ->
            val dir = Files.createTempDirectory("qingjian-pbt-debug-export-").toFile()
            try {
                val created = ArrayList<String>(count)
                val baseTs = 1_797_488_000_000L
                repeat(count) { idx ->
                    val ts = baseTs + idx * 1_000L
                    val bundle = ManualDebugSessionBundle(
                        sessionId = "dbg_$ts",
                        startedAtMs = ts,
                        stoppedAtMs = ts + 500L,
                        stopReason = "manual_stop",
                        includeSanitizedText = false,
                        eventsCount = 0,
                        events = emptyList(),
                    )
                    val exported = ManualDebugRecorder.exportToFile(dir, bundle)
                    exported.isFile.shouldBeTrue()
                    created += exported.name
                    val surviving = dir.listFiles { f ->
                        f.isFile && f.name.startsWith("qingjian-debug-") && f.name.endsWith(".json")
                    }.orEmpty()
                    surviving.size shouldBeLessThanOrEqual ManualDebugRecorder.DEFAULT_MAX_RETAINED_FILES
                }
                val finalNames = dir.listFiles { f ->
                    f.isFile && f.name.startsWith("qingjian-debug-") && f.name.endsWith(".json")
                }.orEmpty().map { it.name }.sorted()
                finalNames shouldBe created.takeLast(ManualDebugRecorder.DEFAULT_MAX_RETAINED_FILES).sorted()
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private enum class StopTrigger { MANUAL, CHECK_AUTO_STOP, IS_RECORDING_TIMEOUT, RECORD_TIMEOUT }

    @Test
    fun `BUG-020 recorder resets includeSanitizedText state and invokes onSessionStopped once across manual and timeout stops`() = runBugProperty(
        bugId = "BUG-020",
        testName = "manual_debug_recorder_stop_callback_and_reset_all_paths",
        iterations = 60,
    ) { config ->
        checkAll(config, Arb.boolean(), Arb.element(StopTrigger.entries)) { includeText, trigger ->
            val clock = AtomicLong(1_797_488_000_000L)
            val persistedIncludeText = AtomicBoolean(includeText)
            val callbackCount = AtomicInteger(0)
            val recorder = ManualDebugRecorder(
                clockMs = clock::get,
                maxSessionDurationMs = 600_000L,
                onSessionStopped = {
                    callbackCount.incrementAndGet()
                    persistedIncludeText.set(false)
                },
            )

            // Stopping while idle must not trigger spurious reset callbacks.
            recorder.stop()
            callbackCount.get() shouldBe 0

            recorder.start(includeSanitizedText = includeText)
            recorder.uiState.value.includeSanitizedText shouldBe includeText
            recorder.record(kind = "probe", pkg = "com.example.pay", outcome = "seen")

            when (trigger) {
                StopTrigger.MANUAL -> {
                    recorder.stop(reason = "manual_stop").shouldNotBeNull()
                }
                StopTrigger.CHECK_AUTO_STOP -> {
                    clock.addAndGet(600_000L)
                    recorder.checkAutoStop().shouldNotBeNull()
                }
                StopTrigger.IS_RECORDING_TIMEOUT -> {
                    clock.addAndGet(600_000L)
                    recorder.isRecording.shouldBeFalse()
                }
                StopTrigger.RECORD_TIMEOUT -> {
                    clock.addAndGet(600_000L)
                    recorder.record(kind = "probe", pkg = "com.example.pay", outcome = "late")
                }
            }

            callbackCount.get() shouldBe 1
            persistedIncludeText.get().shouldBeFalse()
            recorder.uiState.value.recording.shouldBeFalse()
            recorder.uiState.value.includeSanitizedText.shouldBeFalse()
            recorder.uiState.value.lastCompletedSession.shouldNotBeNull().includeSanitizedText shouldBe includeText

            // Repeated stop after already stopped must stay idempotent.
            recorder.stop()
            callbackCount.get() shouldBe 1
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `BUG-020 session controller auto-stops on timeout, resets switch, and prevents stale reset race`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val persisted = AtomicBoolean(true)
        val allowWriteGate = CompletableDeferred<Unit>()
        var blockFirstResetWrite = false
        val baseMs = 1_700_000_000_000L
        val clockMs = { baseMs + testScheduler.currentTime }

        lateinit var controller: ManualDebugSessionController
        val recorder = ManualDebugRecorder(
            clockMs = clockMs,
            maxSessionDurationMs = 10_000L,
            onSessionStopped = { controller.onSessionStopped() },
        )
        controller = ManualDebugSessionController(
            recorder = recorder,
            scope = this,
            ioDispatcher = dispatcher,
            awaitPrefsLoaded = {
                if (blockFirstResetWrite) {
                    blockFirstResetWrite = false
                    allowWriteGate.await()
                }
            },
            readIncludeText = persisted::get,
            writeIncludeText = { value -> persisted.set(value) },
            autoStopDurationMs = 10_000L,
        )

        // 1) Auto-timeout resets persisted flag to false.
        val s1 = recorder.start(includeSanitizedText = persisted.get())
        controller.onSessionStarted(s1)
        advanceTimeBy(10_000L)
        runCurrent()
        recorder.isRecording.shouldBeFalse()
        recorder.uiState.value.lastCompletedSession.shouldNotBeNull().stopReason shouldBe "timeout_10m"
        persisted.get().shouldBeFalse()

        // 2) Race: stop triggers slow reset, user immediately re-enables switch -> stale reset MUST NOT overwrite true!
        controller.setIncludeSanitizedText(true)
        runCurrent()
        persisted.get().shouldBeTrue()

        val s2 = recorder.start(includeSanitizedText = persisted.get())
        controller.onSessionStarted(s2)
        blockFirstResetWrite = true
        recorder.stop(reason = "manual_stop")
        runCurrent() // reset coroutine is now suspended in awaitPrefsLoaded()

        controller.setIncludeSanitizedText(true)
        allowWriteGate.complete(Unit)
        runCurrent()
        persisted.get().shouldBeTrue()

        // 3) Restart cancels old auto-stop timer so old timeout does not kill the new session.
        val s3 = recorder.start(includeSanitizedText = true)
        controller.onSessionStarted(s3)
        advanceTimeBy(6_000L)
        runCurrent()
        val s4 = recorder.start(includeSanitizedText = true)
        controller.onSessionStarted(s4)
        advanceTimeBy(6_000L)
        runCurrent()
        recorder.isRecording.shouldBeTrue()

        // 4) Cold-start scheduleResetIfIdle must NOT clobber flag while recording, and MUST reset once idle.
        controller.scheduleResetIfIdle()
        runCurrent()
        persisted.get().shouldBeTrue()

        recorder.stop(reason = "manual_stop")
        runCurrent()
        persisted.get().shouldBeFalse()

        // 5) Idle cold-start scheduleResetIfIdle resets a stale persisted true flag to false.
        persisted.set(true)
        controller.scheduleResetIfIdle()
        runCurrent()
        persisted.get().shouldBeFalse()
    }

    @Test
    fun `BUG-020 zero-text mode and sensitive screens strictly scrub reason of bank names and card tails`() = runBugProperty(
        bugId = "BUG-020",
        testName = "manual_debug_recorder_reason_zero_pii_scrubbing",
        iterations = 60,
    ) { config ->
        val bankNameArb = Arb.element("测试商业银行", "虚构储蓄银行", "示例联合银行")
        val tailArb = Arb.int(1000..9999)
        val tailFormArb = Arb.element("tail=", "tail: ", "tail：", "tail ", "cardTail=", "尾号：", "尾号为")
        checkAll(
            config,
            bankNameArb,
            tailArb,
            tailFormArb,
            SyntheticArbs.canaryToken("BANK"),
            Arb.boolean(),
        ) { bankName, tailNum, tailPrefix, canary, includeTextWithSensitive ->
            val tail = tailNum.toString()
            val fixedClock = AtomicLong(1_700_000_000_000L)
            val recorder = ManualDebugRecorder(clockMs = fixedClock::get)
            recorder.start(includeSanitizedText = includeTextWithSensitive)

            recorder.record(
                kind = "bank_notify_parse",
                pkg = "com.example.bank",
                outcome = "matched",
                reason = "$bankName EXPENSE $tailPrefix$tail $canary",
                isSensitive = includeTextWithSensitive,
            )
            recorder.record(
                kind = "bank_notify_parse",
                pkg = "com.example.bank",
                outcome = "matched",
                reason = "bank_demo EXPENSE hasTail=true",
                isSensitive = includeTextWithSensitive,
            )

            val bundle = recorder.stop(reason = "manual_stop").shouldNotBeNull()
            val firstReason = bundle.events[0].reason
            firstReason shouldNotContain bankName
            firstReason shouldNotContain tail
            firstReason shouldNotContain canary
            bundle.events[1].reason shouldBe "bank_demo EXPENSE hasTail=true"

            val jsonText = ManualDebugRecorder.toJson(bundle)
            Json.parseToJsonElement(jsonText)
            jsonText shouldNotContain bankName
            jsonText shouldNotContain canary
        }
    }

    @Test
    fun `BUG-020 scrubForDebugText redacts WeChat IDs and transfer recipients while keeping UI skeleton and amounts`() = runBugProperty(
        bugId = "BUG-020",
        testName = "scrub_for_debug_text_wechat_id_and_transfer_person",
        iterations = 60,
    ) { config ->
        val wxPrefixArb = Arb.element("微信号：", "微信号: ", "微信号 ", "微信号", "WeChat ID: ")
        val wxIdArb = Arb.element("demo_wx_01", "wxid_synth_001", "fake_user_88", "sample_id_99")
        val personArb = Arb.element("测试用户甲", "虚构昵称乙", "Demo User")
        val maskedRealArb = Arb.element("(**丙)", "（**丁）", " (*X)", "")
        checkAll(config, wxPrefixArb, wxIdArb, personArb, maskedRealArb) { wxPrefix, wxId, person, maskedReal ->
            val recorder = ManualDebugRecorder()
            recorder.start(includeSanitizedText = true)
            val lines = listOf(
                "$wxPrefix$wxId",
                "转账给 $person$maskedReal",
                "转账给$person$maskedReal ¥18.50",
                "向$person 转账 18.50元",
                "收到${person}的转账",
                "支付成功 ¥18.50",
                "支付方式 中国农业银行信用卡(1375)",
                "微信号/手机号",
                "方向：转账",
                "定向转账",
                "收到 100.00元 转账",
            )
            recorder.record(
                kind = "probe",
                pkg = "com.tencent.mm",
                activity = "com.tencent.mm.plugin.remittance.ui.RemittanceUI",
                outcome = "retry_cashier",
                rawLines = lines,
            )

            val bundle = recorder.stop(reason = "manual_stop").shouldNotBeNull()
            val joined = bundle.events.single().sanitizedLines.joinToString("\n")
            joined shouldNotContain wxId
            joined shouldNotContain person
            if (maskedReal.isNotEmpty()) {
                joined shouldNotContain maskedReal.trim()
            }
            joined shouldContain "[WECHAT_ID]"
            joined shouldContain "[PERSON]"
            joined shouldContain "支付成功 ¥18.50"
            joined shouldContain "¥18.50"
            joined shouldContain "18.50元"
            joined shouldContain "中国农业银行信用卡(1375)"
            joined shouldContain "微信号/手机号"
            joined shouldContain "方向：转账"
            joined shouldContain "定向转账"
            joined shouldContain "收到 100.00元 转账"
        }
    }

    @Test
    fun `REG-13 scrubForDebugText redacts diverse OTP phrasings and card-tail variants while preserving benign debug info`() = runBugProperty(
        bugId = "REG-13",
        testName = "scrub_for_debug_text_otp_and_card_tail_variants",
        iterations = 60,
    ) { config ->
        val otpArb = Arb.int(100000..999999)
        val shortOtpArb = Arb.int(1000..9999)
        val tailArb = Arb.int(1000..9999)
        checkAll(config, otpArb, shortOtpArb, tailArb) { otp6Num, otp4Num, tailNum ->
            val otp6 = otp6Num.toString()
            val otp6Spaced = "${otp6.substring(0, 3)} ${otp6.substring(3, 6)}"
            val otp4 = otp4Num.toString()
            val tail = tailNum.toString()

            val otpInputs = listOf(
                "您的动态验证码为$otp6，5分钟内有效",
                "短信验证码：$otp6",
                "短信验证码(5分钟有效)为 $otp6",
                "校验码 $otp4",
                "您的动态口令是：$otp6Spaced",
                "确认码：$otp4",
                "${otp6}（动态验证码）",
                "$otp6(短信验证码)",
                "${otp6}是您的校验码",
                "Your verification code is $otp6.",
                "Verification Code: $otp6",
                "OTP: $otp6",
                "One-time password: $otp6",
                "$otp6 is your verification code",
                "$otp4 is your OTP",
            )
            for (raw in otpInputs) {
                val scrubbed = PiiScrubber.scrubForDebugText(raw)
                scrubbed shouldNotContain otp6
                scrubbed shouldNotContain otp6Spaced
                scrubbed shouldNotContain otp4
                scrubbed shouldContain "[OTP]"

                val strict = PiiScrubber.scrub(raw, redactCjk = false)
                strict shouldNotContain otp6
                strict shouldNotContain otp6Spaced
                strict shouldNotContain otp4
                strict shouldNotContain "]]"
            }

            val tailInputs = listOf(
                "您尾号${tail}的信用卡消费16.99元",
                "尾号 $tail 消费",
                "尾号为$tail 农行卡",
                "尾号为 $tail",
                "尾号是$tail",
                "尾号：$tail",
                "尾号: $tail",
                "尾号*$tail",
                "尾号****$tail",
                "尾号＊$tail",
                "尾号为*$tail",
                "尾号($tail)",
                "尾号（$tail）",
                "尾号（*$tail）",
                "卡尾号$tail",
                "卡尾号 $tail",
                "卡尾号为$tail",
                "卡尾号*$tail",
                "tail=$tail",
                "cardTail: $tail",
                "card_tail=$tail",
            )
            for (raw in tailInputs) {
                val scrubbed = PiiScrubber.scrubForDebugText(raw)
                scrubbed shouldNotContain tail
                scrubbed shouldContain PiiScrubber.REDACTED
                scrubbed shouldNotContain "]]"

                val strict = PiiScrubber.scrub(raw, redactCjk = false)
                strict shouldNotContain tail
                strict shouldNotContain "]]"
            }

            // Non-sensitive debug skeleton, amounts, dates, payment-method labels, and telemetry stay intact.
            val benign = listOf(
                "支付成功 ¥16.99",
                "支付方式 中国农业银行信用卡(1375)",
                "交易时间 2026-12-25 14:01:00",
                "bank_demo EXPENSE hasTail=true",
                "取餐码 8821",
                "错误码 4001",
                "您的验证码5分钟内有效",
            )
            for (line in benign) {
                PiiScrubber.scrubForDebugText(line) shouldBe line
            }
        }
    }

    @Test
    fun `REG-13 ManualDebugRecorder enforces defense-in-depth sensitivity for bank, SMS, and OTP events even if caller omits isSensitive`() = runBugProperty(
        bugId = "REG-13",
        testName = "manual_debug_recorder_defense_in_depth_bank_sms_otp",
        iterations = 40,
    ) { config ->
        val sensitivePkgArb = Arb.element(
            "com.android.bankabc",
            "cmb.pb",
            "com.icbc",
            "com.android.mms",
            "com.oplus.mms",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.njcb.mbank",
        )
        val otpLineArb = Arb.element(
            "您的动态验证码为 483920，切勿告知他人",
            "短信校验码：654321",
            "Your verification code is 918273",
            "【招商银行】您尾号1234的信用卡消费28.50元",
        )
        checkAll(config, sensitivePkgArb, otpLineArb) { sensitivePkg, otpLine ->
            val recorder = ManualDebugRecorder(clockMs = { 100L })
            recorder.start(includeSanitizedText = true)

            // 1. Bank/SMS package without caller isSensitive=true -> MUST still suppress sanitizedLines!
            recorder.record(
                kind = "bank_notify_parse",
                pkg = sensitivePkg,
                outcome = "ignored",
                reason = "sms_no_bank_signature",
                rawLines = listOf("95555", "您的尾号1234卡片验证码483920，余额50000.00元"),
                isSensitive = false,
            )

            // 2. Non-bank package carrying OTP or bank SMS header -> MUST suppress sanitizedLines!
            recorder.record(
                kind = "probe",
                pkg = "com.tencent.mm",
                activity = "com.tencent.mm.framework.app.UIPageFragmentActivity",
                outcome = "retry_cashier",
                rawLines = listOf("支付中", otpLine),
                isSensitive = false,
            )

            // 3. Non-bank benign payment page with 尾号 -> keeps non-sensitive skeleton but scrubs 尾号!
            recorder.record(
                kind = "probe",
                pkg = "com.eg.android.AlipayGphone",
                activity = "com.alipay.android.msp.ui.views.MspContainerActivity",
                outcome = "captured",
                rawLines = listOf("支付成功 ¥28.50", "使用尾号*6789付款"),
                isSensitive = false,
            )

            val bundle = recorder.stop(reason = "manual_stop").shouldNotBeNull()
            bundle.events[0].sanitizedLines.shouldBeEmpty()
            bundle.events[0].reason shouldBe "sms_no_bank_signature"
            bundle.events[1].sanitizedLines.shouldBeEmpty()

            val benignLines = bundle.events[2].sanitizedLines.joinToString("\n")
            benignLines shouldContain "支付成功 ¥28.50"
            benignLines shouldNotContain "6789"
            benignLines shouldContain PiiScrubber.REDACTED

            val json = ManualDebugRecorder.toJson(bundle.copy(sessionId = "sess_fixed"))
            json shouldNotContain "483920"
            json shouldNotContain "654321"
            json shouldNotContain "918273"
            json shouldNotContain "1234"
            json shouldNotContain "6789"
            json shouldNotContain "50000.00"
        }
    }
}
