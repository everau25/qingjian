/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.RecognitionTask
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Test
import java.nio.file.Files

/**
 * Property-based regression tests for `BUG-020`:
 * - [PiiScrubber.scrubJson] parses structurally, always emits valid parseable JSON, redacts
 *   sensitive keys/embedded key-values, preserves non-sensitive numeric telemetry fields
 *   (`timestampMs`, `durationMs`, `seq`, `exitCode`), and falls back safely on malformed inputs.
 * - [PiiScrubber.scrub] does not swallow JSON quotes when scrubbing `sensitiveKeyValue`.
 * - [DiagnosticBundleExporter.buildBundle] re-scrubs `recentCrashes` with `extraSensitiveTerms`
 *   and `fullRedaction`.
 */
class PiiScrubberAndDiagnosticExportPropertyTest {

    private val cjkRegex = Regex("""[\p{IsHan}\u3400-\u4DBF]""")

    @Test
    fun `BUG-020 scrubJson emits valid parseable JSON and preserves non-sensitive numeric telemetry`() = runBugProperty(
        bugId = "BUG-020",
        testName = "pii_scrubber_scrub_json_validity_and_telemetry_preservation",
        iterations = 60,
    ) { config ->
        val tsArb = Arb.long(1_700_000_000_000L..1_899_999_999_999L)
        val durationArb = Arb.long(1L..15_000L)
        val seqArb = Arb.int(1..999)
        val tailArb = Arb.int(1000..9999)
        val wxArb = Arb.element("demo_wx_01", "wxid_synth_002", "sample_wx_77")
        val personArb = Arb.element("测试用户甲", "虚构对象乙")
        checkAll(
            config,
            tsArb,
            durationArb,
            seqArb,
            tailArb,
            wxArb,
            personArb,
            SyntheticArbs.canaryToken("JSON"),
            SyntheticArbs.syntheticMerchant(),
            Arb.boolean(),
        ) { tsMs, durationMs, seq, tailNum, wxId, person, canary, merchant, redactCjk ->
            val tail = tailNum.toString()
            val rawJson = """
                {
                  "seq": $seq,
                  "timestampMs": $tsMs,
                  "durationMs": $durationMs,
                  "exitCode": 0,
                  "timedOut": false,
                  "hasTail": true,
                  "merchant": "$merchant",
                  "title": "订单标题_$canary",
                  "cardNo": 6228480012345678,
                  "cardTail": "$tail",
                  "tail": $tail,
                  "wechatId": "$wxId",
                  "detail": "merchant=$merchant; note=\"secret_$canary\"; 商户：$person; tail=$tail; 尾号为$tail; 微信号：$wxId; 转账给 $person(**丙)",
                  "nested": {
                    "atMs": $tsMs,
                    "items": [
                      {"note": "inner_$canary", "count": $seq, "msg": "cardTail $tail ¥66.80"}
                    ]
                  }
                }
            """.trimIndent()

            val scrubbed = PiiScrubber.scrubJson(rawJson, redactCjk = redactCjk)
            val parsed = Json.parseToJsonElement(scrubbed).jsonObject

            // Non-sensitive numeric/boolean telemetry fields MUST remain intact!
            parsed["seq"]!!.jsonPrimitive.int shouldBe seq
            parsed["timestampMs"]!!.jsonPrimitive.long shouldBe tsMs
            parsed["durationMs"]!!.jsonPrimitive.long shouldBe durationMs
            parsed["exitCode"]!!.jsonPrimitive.int shouldBe 0
            parsed["timedOut"]!!.jsonPrimitive.boolean shouldBe false
            parsed["hasTail"]!!.jsonPrimitive.boolean shouldBe true

            // Sensitive keys MUST be uniformly replaced with "[REDACTED]".
            parsed["merchant"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            parsed["title"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            parsed["cardNo"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            parsed["cardTail"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            parsed["tail"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            parsed["wechatId"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED

            val nested = parsed["nested"]!!.jsonObject
            nested["atMs"]!!.jsonPrimitive.long shouldBe tsMs
            val firstItem = nested["items"]!!.jsonArray.first().jsonObject
            firstItem["note"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            firstItem["count"]!!.jsonPrimitive.int shouldBe seq

            // Zero PII leakage in scrubbed string/sensitive fields and serialized output.
            val scrubbedDetail = parsed["detail"]!!.jsonPrimitive.content
            val scrubbedItemMsg = firstItem["msg"]!!.jsonPrimitive.content
            scrubbedDetail shouldNotContain tail
            scrubbedItemMsg shouldNotContain tail
            scrubbed shouldNotContain merchant
            scrubbed shouldNotContain canary
            scrubbed shouldNotContain "6228480012345678"
            scrubbed shouldNotContain wxId
            scrubbed shouldNotContain person
            scrubbed shouldNotContain "66.80"

            // Direct PiiScrubber.scrub on JSON-formatted string must also preserve quotes & stay parseable!
            val flatJson = """{"detail":"merchant=$merchant","quoted":"note=\"$canary\"","cn":"商户：$person","k":"tail=$tail"}"""
            val flatScrubbed = PiiScrubber.scrub(flatJson, redactCjk = redactCjk)
            val flatParsed = Json.parseToJsonElement(flatScrubbed) as JsonObject
            flatParsed["detail"]!!.jsonPrimitive.content shouldContain PiiScrubber.REDACTED
            flatScrubbed shouldNotContain merchant
            flatScrubbed shouldNotContain canary
            flatScrubbed shouldNotContain person
            flatScrubbed shouldNotContain tail

            // Malformed non-JSON input safely falls back to text scrubbing without throwing.
            val broken = "{broken merchant=$merchant tail=$tail 微信号：$wxId $canary"
            val brokenScrubbed = PiiScrubber.scrubJson(broken, redactCjk = redactCjk)
            brokenScrubbed shouldNotContain merchant
            brokenScrubbed shouldNotContain tail
            brokenScrubbed shouldNotContain wxId
            brokenScrubbed shouldNotContain canary
        }
    }

    @Test
    fun `BUG-020 diagnostic bundle exporter re-scrubs recentCrashes with extraSensitiveTerms and fullRedaction`() = runBugProperty(
        bugId = "BUG-020",
        testName = "diagnostic_bundle_exporter_recent_crashes_secondary_scrub",
        iterations = 60,
    ) { config ->
        val extraTermArb = Arb.element("demo_ledger_alpha", "custom_acct_beta", "虚构隐私账本名")
        val wxArb = Arb.element("demo_wx_09", "wxid_synth_999")
        val personArb = Arb.element("测试用户甲", "虚构收款人乙")
        val tailArb = Arb.int(1000..9999)
        checkAll(
            config,
            extraTermArb,
            wxArb,
            personArb,
            tailArb,
            SyntheticArbs.canaryToken("CRASH"),
            Arb.boolean(),
        ) { extraTerm, wxId, person, tailNum, canary, fullRedaction ->
            val tail = tailNum.toString()
            val dir = Files.createTempDirectory("qingjian-pbt-bug020-diag-").toFile()
            try {
                val exporter = DiagnosticBundleExporter(outputDir = dir, clockMs = { 1_700_000_000_000L })
                val rawCrash = CrashLogEntry(
                    id = "crash-$extraTerm",
                    timestamp = 1_700_000_000_000L,
                    versionName = "1.1.0",
                    versionCode = 5,
                    deviceModel = "TestPhone",
                    sdkInt = 36,
                    threadName = "worker-$extraTerm",
                    exceptionType = "IllegalStateException:$extraTerm",
                    summary = "中文异常 $extraTerm 微信号：$wxId 转账给 $person tail=$tail $canary",
                    stackTrace = "at com.evenau25.qingjian.Demo.run(Demo.kt:42)\nCaused by: 尾号为$tail $extraTerm $canary",
                )
                val bundle = exporter.buildBundle(
                    appVersion = DiagnosticAppVersion("1.1.0", 5, "com.evenau25.qingjian", "paddle-v6-tiny"),
                    device = DiagnosticDeviceInfo("DemoMfg", "DemoBrand", "TestPhone", "16", 36),
                    rootStatus = DiagnosticRootStatus(authorized = true),
                    recentTrace = listOf("trace $extraTerm"),
                    diagnosticEvents = listOf(
                        DiagnosticEvent(
                            id = 1L,
                            atMs = 1_700_000_000_000L,
                            channel = "diag",
                            stage = "test",
                            outcome = "ok",
                            detailsJson = """{"timestampMs":1700000000000,"detail":"$extraTerm"}""",
                        ),
                    ),
                    recentCrashes = listOf(rawCrash),
                    fullRedaction = fullRedaction,
                    extraSensitiveTerms = listOf(extraTerm),
                )

                val scrubbedCrash = bundle.recentCrashes.single()
                val bundleJson = exporter.toJson(bundle)
                Json.parseToJsonElement(bundleJson)

                bundleJson shouldNotContain extraTerm
                bundleJson shouldNotContain canary
                bundleJson shouldNotContain wxId
                bundleJson shouldNotContain person
                scrubbedCrash.summary shouldNotContain tail
                scrubbedCrash.stackTrace shouldNotContain tail
                scrubbedCrash.stackTrace shouldContain "com.evenau25.qingjian.Demo.run(Demo.kt:42)"

                if (fullRedaction) {
                    cjkRegex.containsMatchIn(scrubbedCrash.summary).shouldBeFalse()
                    cjkRegex.containsMatchIn(scrubbedCrash.stackTrace).shouldBeFalse()
                    cjkRegex.containsMatchIn(scrubbedCrash.threadName).shouldBeFalse()
                    cjkRegex.containsMatchIn(scrubbedCrash.exceptionType).shouldBeFalse()
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `REG-13 scrubJson and scrub redact OTP keys, inline OTPs, and card-tail variants without corrupting JSON`() = runBugProperty(
        bugId = "REG-13",
        testName = "pii_scrubber_otp_and_card_tail_json_integrity",
        iterations = 40,
    ) { config ->
        val otpArb = Arb.int(100000..999999)
        val tailArb = Arb.int(1000..9999)
        checkAll(config, otpArb, tailArb, Arb.boolean()) { otpNum, tailNum, redactCjk ->
            val otp = otpNum.toString()
            val tail = tailNum.toString()
            val rawJson = """
                {
                  "seq": 7,
                  "durationMs": 125,
                  "exitCode": 0,
                  "otp": "$otp",
                  "verificationCode": "$otp",
                  "smsCode": $otp,
                  "detail": "动态验证码：$otp; Verification code: $otp; 尾号*$tail; 卡尾号 $tail; ${otp}（短信验证码）"
                }
            """.trimIndent()

            val scrubbed = PiiScrubber.scrubJson(rawJson, redactCjk = redactCjk)
            val parsed = Json.parseToJsonElement(scrubbed).jsonObject

            parsed["seq"]!!.jsonPrimitive.int shouldBe 7
            parsed["durationMs"]!!.jsonPrimitive.long shouldBe 125L
            parsed["exitCode"]!!.jsonPrimitive.int shouldBe 0
            parsed["otp"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            parsed["verificationCode"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            parsed["smsCode"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            scrubbed shouldNotContain otp
            scrubbed shouldNotContain tail
            scrubbed shouldNotContain "]]"

            val flatJson = """{"msg":"验证码=\"$otp\"","tail":"尾号*$tail","en":"OTP: $otp"}"""
            val flatScrubbed = PiiScrubber.scrub(flatJson, redactCjk = redactCjk)
            Json.parseToJsonElement(flatScrubbed) as JsonObject
            flatScrubbed shouldNotContain otp
            flatScrubbed shouldNotContain tail
            flatScrubbed shouldNotContain "]]"
        }
    }

    @Test
    fun `P1-8 scrubJson and scrub redact English monetary keys amount, amountCents, balanceCents, and discountCents`() =
        runBugProperty(
            bugId = "P1-8",
            testName = "pii_scrubber_english_monetary_keys",
            iterations = 40,
        ) { config ->
            val centsArb = Arb.long(1_001L..9_999_999L)
            checkAll(config, centsArb, centsArb, Arb.boolean()) { amtCents, balCents, redactCjk ->
                val rawJson = """
                    {
                      "seq": 3,
                      "durationMs": 42,
                      "exitCode": 0,
                      "amount": "188.50",
                      "amountCents": $amtCents,
                      "amount_cents": $amtCents,
                      "balance": -12345.67,
                      "balanceCents": $balCents,
                      "balance_cents": $balCents,
                      "discountCents": 500,
                      "detail": "amount=188.50; amountCents=$amtCents; balanceCents=$balCents"
                    }
                """.trimIndent()

                val scrubbed = PiiScrubber.scrubJson(rawJson, redactCjk = redactCjk)
                val parsed = Json.parseToJsonElement(scrubbed).jsonObject

                parsed["seq"]!!.jsonPrimitive.int shouldBe 3
                parsed["durationMs"]!!.jsonPrimitive.long shouldBe 42L
                parsed["exitCode"]!!.jsonPrimitive.int shouldBe 0
                parsed["amount"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
                parsed["amountCents"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
                parsed["amount_cents"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
                parsed["balance"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
                parsed["balanceCents"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
                parsed["balance_cents"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
                parsed["discountCents"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
                scrubbed shouldNotContain amtCents.toString()
                scrubbed shouldNotContain balCents.toString()
                scrubbed shouldNotContain "188.50"
                scrubbed shouldNotContain "12345.67"

                val flat = """{"msg":"amount=188.50 balanceCents=$balCents","amountCents":$amtCents}"""
                val flatScrubbed = PiiScrubber.scrub(flat, redactCjk = redactCjk)
                Json.parseToJsonElement(flatScrubbed) as JsonObject
                flatScrubbed shouldNotContain amtCents.toString()
                flatScrubbed shouldNotContain balCents.toString()
                flatScrubbed shouldNotContain "188.50"
            }
        }

    @Test
    fun `P1-8 diagnostic bundle exports up to 50 Zero-PII recognition_tasks summaries`() {
        val dir = Files.createTempDirectory("qingjian-p1-8-tasks-").toFile()
        try {
            val exporter = DiagnosticBundleExporter(outputDir = dir, clockMs = { 1_760_000_000_000L })
            val tasks = (1..65).map { idx ->
                RecognitionTask(
                    id = idx.toLong(),
                    source = if (idx % 2 == 0) Source.NOTIFICATION else Source.OCR,
                    origin = "payment_auto:com.tencent.mm",
                    status = if (idx % 3 == 0) RecognitionTaskStatus.FAILED else RecognitionTaskStatus.SUCCEEDED,
                    message = "已记账 星巴克 ¥88.50 尾号8899 SYNTH_TASK_$idx",
                    transactionId = if (idx % 3 == 0) null else 1000L + idx,
                    allowIncome = idx % 5 == 0,
                    paymentIdentity = "secret_payment_identity_token_$idx",
                    livePaymentAtMs = 1_760_000_000_000L + idx,
                    diagnosticJson = """{"durationMs":${100 + idx},"merchant":"星巴克","amountCents":8850,"balanceCents":999999,"cardTail":"8899"}""",
                    createdAtMs = 1_760_000_000_000L + idx,
                    updatedAtMs = 1_760_000_000_500L + idx,
                )
            }
            val bundle = exporter.buildBundle(
                appVersion = DiagnosticAppVersion("1.3.0", 8, "com.evenau25.qingjian", "paddle-v6-tiny"),
                device = DiagnosticDeviceInfo("DemoMfg", "DemoBrand", "TestPhone", "16", 36),
                rootStatus = DiagnosticRootStatus(authorized = true),
                recentTrace = emptyList(),
                diagnosticEvents = emptyList(),
                recentCrashes = emptyList(),
                fullRedaction = true,
                recentRecognitionTasks = tasks,
            )

            // Capped at 50 entries and keeps newest-first ordering from DAO.
            bundle.recentRecognitionTasks.size shouldBe DiagnosticBundleExporter.MAX_RECOGNITION_TASKS
            bundle.recentRecognitionTasks.first().id shouldBe 1L
            bundle.recentRecognitionTasks.last().id shouldBe 50L
            bundle.recentRecognitionTasks[0].hasTransaction shouldBe true
            bundle.recentRecognitionTasks[2].hasTransaction shouldBe false

            val serialized = exporter.toJson(bundle)
            val parsedRoot = Json.parseToJsonElement(serialized).jsonObject
            parsedRoot["recentRecognitionTasks"]!!.jsonArray.size shouldBe 50

            // Zero PII leakage: paymentIdentity omitted, amounts/merchants/canaries/CJK scrubbed.
            serialized shouldNotContain "secret_payment_identity_token"
            serialized shouldNotContain "星巴克"
            serialized shouldNotContain "88.50"
            serialized shouldNotContain "8850"
            serialized shouldNotContain "999999"
            serialized shouldNotContain "8899"
            serialized shouldNotContain "SYNTH_TASK_"
            bundle.recentRecognitionTasks.forEach { summary ->
                cjkRegex.containsMatchIn(summary.message).shouldBeFalse()
                cjkRegex.containsMatchIn(summary.origin).shouldBeFalse()
                val diagObj = Json.parseToJsonElement(summary.diagnosticJson).jsonObject
                diagObj["durationMs"]!!.jsonPrimitive.long shouldBe (100L + summary.id)
                diagObj["merchant"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
                diagObj["amountCents"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
                diagObj["balanceCents"]!!.jsonPrimitive.content shouldBe PiiScrubber.REDACTED
            }
        } finally {
            dir.deleteRecursively()
        }

        var dir2: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").canonicalFile
        var repoRoot: java.io.File? = null
        while (dir2 != null) {
            if (java.io.File(dir2, "settings.gradle.kts").isFile && java.io.File(dir2, "app/build.gradle.kts").isFile) {
                repoRoot = dir2
                break
            }
            val child = java.io.File(dir2, "qingjian")
            if (java.io.File(child, "settings.gradle.kts").isFile && java.io.File(child, "app/build.gradle.kts").isFile) {
                repoRoot = child
                break
            }
            dir2 = dir2.parentFile
        }
        val root = requireNotNull(repoRoot)
        val actionsSrc = java.io.File(root, "app/src/main/java/com/evenau25/qingjian/ui/rootcenter/RootCenterDiagActions.kt").readText()
        actionsSrc shouldContain "recognitionTaskPort.getRecent("
    }
}
