/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

import com.evenau25.qingjian.domain.model.DiagnosticEvent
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
}
