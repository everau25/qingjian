/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ocr

import com.evenau25.qingjian.pbt.runBugProperty
import com.paddle.ocr.postprocess.QuadTextCrop
import com.paddle.ocr.preprocess.RecPreprocessor
import com.paddle.ocr.util.BitmapUtils
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import org.opencv.core.Point
import java.io.File
import java.security.MessageDigest

/**
 * `BUG-031`: `:paddle-ocr-sdk` native Mat release & narrow-box preprocessing safety tests.
 * - Verifies narrow/degenerate boxes (including 1x200, 0x200, 200x1, 1x10000) always produce
 *   valid resize dimensions `>= 1` and `<= 3200` and crop dimensions `>= 1`.
 * - Verifies `BitmapUtils` reuses non-hardware `ARGB_8888` bitmaps without redundant copy and
 *   guard-checks temporary copy nullability / recycling without touching caller bitmaps.
 * - Verifies generated SDK adapters release intermediate Mats in `try/finally` while leaving
 *   `OpenCVUtils.kt` (`BUG-037`) untouched.
 */
class PaddleOcrSdkSafetyPropertyTest {

    @Test
    fun `BUG-031 RecPreprocessor target width stays within 1 to 3200 including 1x200 and degenerate boxes`() = runBugProperty(
        bugId = "BUG-031",
        testName = "rec_preprocessor_target_width_narrow_and_degenerate_bounds",
    ) { config ->
        val dimArb = Arb.int(0..10_000).withEdgecases(0, 1, 2, 48, 200, 3200, 10_000)
        checkAll(config, dimArb, dimArb) { w, h ->
            RecPreprocessor.computeTargetWidth(w, h) shouldBeInRange 1..3200
        }

        // Explicit 1x200 ultra-narrow vertical box, rotated 200x1 horizontal box, and zero-width edge cases.
        RecPreprocessor.computeTargetWidth(width = 1, height = 200) shouldBe 1
        RecPreprocessor.computeTargetWidth(width = 0, height = 200) shouldBe 1
        RecPreprocessor.computeTargetWidth(width = 1, height = 10_000) shouldBe 1
        RecPreprocessor.computeTargetWidth(width = 200, height = 1) shouldBe 3200
        RecPreprocessor.computeTargetWidth(width = 1, height = 0) shouldBe 48
    }

    @Test
    fun `BUG-031 QuadTextCrop dimensions stay at least 1x1 for 1x200 narrow and collapsed quads`() = runBugProperty(
        bugId = "BUG-031",
        testName = "quad_text_crop_narrow_1x200_and_degenerate_dimensions",
    ) { config ->
        val coordArb = Arb.int(0..2_000).withEdgecases(0, 1, 200, 2_000)
        checkAll(config, coordArb, coordArb, coordArb, coordArb) { x, y, w, h ->
            val ordered = listOf(
                Point(x.toDouble(), y.toDouble()),
                Point((x + w).toDouble(), y.toDouble()),
                Point((x + w).toDouble(), (y + h).toDouble()),
                Point(x.toDouble(), (y + h).toDouble()),
            )
            val (dstW, dstH) = QuadTextCrop.computeCropDimensions(ordered)
            dstW shouldBeGreaterThanOrEqual 1
            dstH shouldBeGreaterThanOrEqual 1
        }

        // Explicit 1x200 narrow box and 0x200 degenerate line.
        val narrow1x200 = listOf(Point(10.0, 0.0), Point(11.0, 0.0), Point(11.0, 200.0), Point(10.0, 200.0))
        QuadTextCrop.computeCropDimensions(narrow1x200) shouldBe (1 to 200)

        val collapsed0x200 = listOf(Point(10.0, 0.0), Point(10.0, 0.0), Point(10.0, 200.0), Point(10.0, 200.0))
        QuadTextCrop.computeCropDimensions(collapsed0x200) shouldBe (1 to 200)
    }

    @Test
    fun `BUG-031 BitmapUtils reuses non-hardware ARGB_8888 and generated adapters guard Mat release without touching OpenCVUtils`() {
        BitmapUtils.shouldReuseConfigName("ARGB_8888").shouldBeTrue()
        BitmapUtils.shouldReuseConfigName("HARDWARE").shouldBeFalse()
        BitmapUtils.shouldReuseConfigName("RGB_565").shouldBeFalse()
        BitmapUtils.shouldReuseConfigName("RGBA_F16").shouldBeFalse()
        BitmapUtils.shouldReuseConfigName(null).shouldBeFalse()

        val repoRoot = locateRepoRoot()
        val genRoot = File(repoRoot, ".tools/ocr-ab/sdk/build/generated/ledger-ort-memory/com/paddle/ocr")
        require(genRoot.isDirectory) { "Generated paddle-ocr-sdk adapter directory missing at ${genRoot.absolutePath}" }

        val bitmapSrc = File(genRoot, "util/BitmapUtils.kt").readText(Charsets.UTF_8)
        bitmapSrc shouldContain "if (reuse)"
        bitmapSrc shouldContain "?: throw IllegalStateException"
        bitmapSrc shouldContain "if (!reuse) bmp.recycle()"
        bitmapSrc shouldContain "rgba?.release()"

        val recSrc = File(genRoot, "preprocess/RecPreprocessor.kt").readText(Charsets.UTF_8)
        recSrc shouldContain ".coerceAtLeast(1)"
        recSrc shouldContain "finally {"
        recSrc shouldContain "resizedMats.forEach { it.release() }"
        recSrc shouldContain "floatMats.forEach { it.release() }"
        recSrc shouldContain "paddedMats.forEach { it.release() }"

        val cropSrc = File(genRoot, "postprocess/QuadTextCrop.kt").readText(Charsets.UTF_8)
        cropSrc shouldContain "rectInput.release()"
        cropSrc shouldContain "rotated?.release()"
        cropSrc shouldContain "dst?.release()"
        cropSrc shouldContain "m?.release()"

        val detSrc = File(genRoot, "preprocess/DetPreprocessor.kt").readText(Charsets.UTF_8)
        detSrc shouldContain "channels.forEach { it.release() }"
        detSrc shouldContain "floatMat?.release()"
        detSrc shouldContain "resized?.release()"
        detSrc shouldContain "convertedInput?.release()"

        // BUG-037 (OpenCVUtils.kt) MUST remain untouched and match pinned upstream SHA-256.
        val openCvPinned = File(repoRoot, ".tools/ocr-ab/sdk/src/main/java/com/paddle/ocr/util/OpenCVUtils.kt")
        val openCvGenerated = File(genRoot, "util/OpenCVUtils.kt")
        sha256Hex(openCvGenerated.readBytes()) shouldBe sha256Hex(openCvPinned.readBytes())
        sha256Hex(openCvPinned.readBytes()) shouldBe "ed3fd0918df9ccff85c6f2da3ea22a1cabe31d1cd68f11a3a3c1915a758bb5f5"
    }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").isFile && File(current, "LICENSE").isFile) return current
            val child = File(current, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "LICENSE").isFile) return child
            current = current.parentFile
        }
        error("Unable to locate QingJian repository root")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
