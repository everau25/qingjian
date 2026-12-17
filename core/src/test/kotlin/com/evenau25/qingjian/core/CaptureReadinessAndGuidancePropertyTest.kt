/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import org.junit.Test

class CaptureReadinessAndGuidancePropertyTest {

    @Test
    fun `BUG-CORE-18 exhaustive 16-state CaptureReadiness obeys exact blocker precedence`() = runBugProperty(
        bugId = "BUG-CORE-18",
        testName = "exhaustive_16_state_readiness_precedence",
    ) {
        var statesChecked = 0
        checkAll(
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
        ) { enabled, permitted, connected, runtimeRunning ->
            val readiness = CaptureReadiness(enabled, permitted, connected, runtimeRunning)
            val expected = when {
                !enabled -> CaptureBlocker.DISABLED
                !permitted -> CaptureBlocker.PERMISSION
                !connected -> CaptureBlocker.CONNECTION
                !runtimeRunning -> CaptureBlocker.RUNTIME
                else -> CaptureBlocker.NONE
            }
            readiness.blocker shouldBe expected
            statesChecked++
        }
        statesChecked shouldBe 16
    }

    @Test
    fun `BUG-CORE-18 ColorOsGuidance sanitizes control chars bounds lengths gates SDK 33 and stays pure-Root`() = runBugProperty(
        bugId = "BUG-CORE-18",
        testName = "device_profile_sanitization_and_sdk_gate",
    ) { config ->
        val noisyStringArb = Arb.string(0..150).map { raw ->
            "Prefix\n\r\t\u0000\u0007$raw\r\nSuffix"
        }.withEdgecases(
            "",
            "\n\r\t",
            "OnePlus 15T\nInjectedLine\r\n" + "X".repeat(200),
            "HONOR\u0000Magic\t7",
        )
        val sdkArb = Arb.int(26..36).withEdgecases(26, 30, 32, 33, 34, 36)

        checkAll(config, noisyStringArb, noisyStringArb, noisyStringArb, noisyStringArb, sdkArb) { mfg, brand, model, ver, sdk ->
            val guidance = ColorOsGuidance.forDevice(
                DeviceProfile(
                    manufacturer = mfg,
                    brand = brand,
                    model = model,
                    androidVersion = ver,
                    sdk = sdk,
                ),
            )
            guidance.device.manufacturer.length shouldBeLessThanOrEqual 40
            guidance.device.brand.length shouldBeLessThanOrEqual 40
            guidance.device.model.length shouldBeLessThanOrEqual 64
            guidance.device.androidVersion.length shouldBeLessThanOrEqual 24

            // Single-line and zero ASCII control chars in deviceLabel.
            guidance.deviceLabel shouldNotContain "\n"
            guidance.deviceLabel shouldNotContain "\r"
            guidance.deviceLabel.any { it.code < 0x20 || it.code == 0x7F }.shouldBeFalse()

            // SDK < 33 must never promise Android 13+ "允许受限设置".
            if (sdk >= 33) {
                guidance.restrictedHint shouldContain "允许受限设置"
            } else {
                guidance.restrictedHint shouldNotContain "允许受限设置"
            }

            // Pure-Root redline: zero accessibility instructions in any guidance text.
            val allGuidanceText = listOf(
                guidance.rootManagerHint,
                guidance.overlayHint,
                guidance.batteryHint,
                guidance.autostartHint,
                guidance.taskLockInstruction,
                guidance.restrictedHint,
            ).joinToString(" ")
            allGuidanceText shouldNotContain "无障碍"
        }
    }

    @Test
    fun `BUG-CORE-18 OEM routing distinguishes Honor vs Huawei and Realme vs OnePlus vs OPPO`() {
        val honorOnHuawei = ColorOsGuidance.forDevice(DeviceProfile("HUAWEI", "HONOR", "Magic7", "15", 35))
        honorOnHuawei.family shouldBe "honor"
        honorOnHuawei.label shouldBe "荣耀"

        val huawei = ColorOsGuidance.forDevice(DeviceProfile("HUAWEI", "HUAWEI", "Mate70", "14", 34))
        huawei.family shouldBe "huawei"
        huawei.label shouldBe "华为"

        val realmeOnOppo = ColorOsGuidance.forDevice(DeviceProfile("OPPO", "realme", "GT7", "16", 36))
        realmeOnOppo.family shouldBe "realme"
        realmeOnOppo.label shouldBe "真我"

        val onePlus = ColorOsGuidance.forDevice(DeviceProfile("OnePlus", "OnePlus", "15T", "16", 36))
        onePlus.family shouldBe "oneplus"
        onePlus.label shouldBe "一加"
        onePlus.restrictedHint.contains("允许受限设置").shouldBeTrue()

        val oppo = ColorOsGuidance.forDevice(DeviceProfile("OPPO", "OPPO", "Find X8", "16", 36))
        oppo.family shouldBe "oppo"
        oppo.label shouldBe "OPPO"
    }
}
