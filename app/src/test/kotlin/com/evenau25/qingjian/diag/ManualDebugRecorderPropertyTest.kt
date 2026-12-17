/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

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
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test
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
}
