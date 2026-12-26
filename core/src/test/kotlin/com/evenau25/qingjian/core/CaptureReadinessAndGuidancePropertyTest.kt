/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

class CaptureReadinessAndGuidancePropertyTest {

    @Test
    fun `BUG-CORE-18 ColorOsGuidance sanitize strips control chars and enforces length bounds`() = runBugProperty(
        bugId = "BUG-CORE-18",
        testName = "device_string_sanitization_and_length_bound",
    ) { config ->
        val noisyStringArb = Arb.string(0..150).map { raw ->
            "Prefix\n\r\t\u0000\u0007$raw\r\nSuffix"
        }.withEdgecases(
            "",
            "\n\r\t",
            "OnePlus 15T\nInjectedLine\r\n" + "X".repeat(200),
            "HONOR\u0000Magic\t7",
        )
        val maxLenArb = Arb.int(1..80).withEdgecases(1, 24, 40, 64)

        checkAll(config, noisyStringArb, maxLenArb) { raw, maxLen ->
            val sanitized = ColorOsGuidance.sanitize(raw, maxLen)
            sanitized.length shouldBeLessThanOrEqual maxLen
            sanitized shouldNotContain "\n"
            sanitized shouldNotContain "\r"
            sanitized.any { it.code < 0x20 || it.code == 0x7F }.shouldBeFalse()
        }
    }
}
