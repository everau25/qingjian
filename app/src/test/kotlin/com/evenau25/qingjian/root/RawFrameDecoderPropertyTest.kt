/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

/**
 * Property-based tests for [RawFrameDecoder] covering `BUG-ROOT-19`:
 * - Exact 12-byte & 16-byte raw `screencap` RGBA_8888 header validation.
 * - Strict rejection of malformed formats, truncated frames, or extra trailing bytes (triggering PNG fallback).
 * - Deterministic stride fingerprinting sensitive to pixel mutations.
 * - Single-pass RGBA→ARGB downsampling honoring `maxEdge`.
 */
class RawFrameDecoderPropertyTest {

    private fun buildRawFrame(
        width: Int,
        height: Int,
        headerBytes: Int = RawFrameDecoder.HEADER_V2_BYTES,
        format: Int = RawFrameDecoder.PIXEL_FORMAT_RGBA_8888,
        seedByte: Byte = 0x2A,
    ): ByteArray {
        val total = headerBytes + width * height * 4
        val buf = ByteArray(total)
        writeLeInt(buf, 0, width)
        writeLeInt(buf, 4, height)
        writeLeInt(buf, 8, format)
        if (headerBytes == RawFrameDecoder.HEADER_V2_BYTES) {
            writeLeInt(buf, 12, 1) // colorspace
        }
        var p = headerBytes
        var i = 0
        while (p + 4 <= total) {
            val v = (seedByte.toInt() + i) and 0xFF
            buf[p] = v.toByte()                // R
            buf[p + 1] = ((v + 17) and 0xFF).toByte() // G
            buf[p + 2] = ((v + 53) and 0xFF).toByte() // B
            buf[p + 3] = 0xFF.toByte()         // A
            p += 4
            i++
        }
        return buf
    }

    private fun writeLeInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    @Test
    fun `BUG-ROOT-19 raw header validation accepts valid 12B and 16B RGBA_8888 and rejects malformed buffers`() = runBugProperty(
        bugId = "BUG-ROOT-19",
        testName = "raw_frame_header_validation_and_rejection",
    ) { config ->
        val dimArb = Arb.int(1..96).withEdgecases(1, 2, 16, 64, 96)
        checkAll(config, dimArb, dimArb, Arb.boolean(), Arb.byte()) { w, h, useV2, seed ->
            val hdrSize = if (useV2) RawFrameDecoder.HEADER_V2_BYTES else RawFrameDecoder.HEADER_V1_BYTES
            val valid = buildRawFrame(w, h, headerBytes = hdrSize, seedByte = seed)

            val parsed = RawFrameDecoder.parseHeader(valid).shouldNotBeNull()
            parsed.width shouldBe w
            parsed.height shouldBe h
            parsed.format shouldBe RawFrameDecoder.PIXEL_FORMAT_RGBA_8888
            parsed.headerBytes shouldBe hdrSize

            // Non-RGBA_8888 format must fail cleanly (so runner falls back to screencap -p)
            val wrongFormat = buildRawFrame(w, h, headerBytes = hdrSize, format = 2)
            RawFrameDecoder.parseHeader(wrongFormat).shouldBeNull()

            // Truncated or oversized payload must fail cleanly
            RawFrameDecoder.parseHeader(valid.copyOf(valid.size - 1)).shouldBeNull()
            RawFrameDecoder.parseHeader(valid + byteArrayOf(0)).shouldBeNull()
        }

        // Degenerate inputs never throw
        RawFrameDecoder.parseHeader(ByteArray(0)).shouldBeNull()
        RawFrameDecoder.parseHeader(ByteArray(15)).shouldBeNull()
        RawFrameDecoder.parseHeader(buildRawFrame(1, 1).apply { writeLeInt(this, 0, 0) }).shouldBeNull()
        RawFrameDecoder.parseHeader(buildRawFrame(1, 1).apply { writeLeInt(this, 4, -5) }).shouldBeNull()
    }

    @Test
    fun `BUG-ROOT-19 stride fingerprint and single-pass RGBA to ARGB downsampling preserve channels and bounds`() = runBugProperty(
        bugId = "BUG-ROOT-19",
        testName = "raw_frame_stride_fingerprint_and_downsampling",
    ) { config ->
        val dimArb = Arb.int(4..80).withEdgecases(4, 16, 32, 64, 80)
        val maxEdgeArb = Arb.int(4..120).withEdgecases(4, 16, 40, 80, 120)

        checkAll(config, dimArb, dimArb, maxEdgeArb, Arb.byte()) { w, h, maxEdge, seed ->
            val raw = buildRawFrame(w, h, seedByte = seed)
            val header = RawFrameDecoder.parseHeader(raw).shouldNotBeNull()

            // Fingerprint determinism + trailing pixel mutation detection
            val fp1 = RawFrameDecoder.strideFingerprint(raw, header)
            val fp2 = RawFrameDecoder.strideFingerprint(raw.copyOf(), header)
            fp1 shouldBe fp2
            val mutated = raw.copyOf()
            mutated[mutated.lastIndex - 3] = (mutated[mutated.lastIndex - 3].toInt() xor 0x01).toByte()
            RawFrameDecoder.strideFingerprint(mutated, header) shouldNotBe fp1

            // Downsampling respects maxEdge and exact RGBA -> ARGB mapping at pixel (0, 0)
            val down = RawFrameDecoder.extractDownsampledArgb(raw, header, maxEdge).shouldNotBeNull()
            maxOf(down.width, down.height) shouldBeLessThanOrEqual maxEdge
            (down.width >= 1 && down.height >= 1).shouldBeTrue()
            down.argb.size shouldBe down.width * down.height

            val base = header.headerBytes
            val expected0 = ((raw[base + 3].toInt() and 0xFF) shl 24) or
                ((raw[base].toInt() and 0xFF) shl 16) or
                ((raw[base + 1].toInt() and 0xFF) shl 8) or
                (raw[base + 2].toInt() and 0xFF)
            down.argb[0] shouldBe expected0
        }
    }

    private fun gcd(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) {
            val t = x % y
            x = y
            y = t
        }
        return x
    }

    @Test
    fun `BUG-004b default stride is coprime with common screen widths and fingerprints 1_5K frame under 5ms`() = runBugProperty(
        bugId = "BUG-004b",
        testName = "raw_frame_coprime_stride_and_fast_pure_kotlin_fingerprint",
        iterations = 1,
    ) { _ ->
        val stride = RawFrameDecoder.DEFAULT_FINGERPRINT_STRIDE_PIXELS
        for (width in listOf(720, 1080, 1216, 1264, 1280, 1440, 1600)) {
            gcd(stride, width) shouldBe 1
        }

        // Verify a 1.5K frame (1216 x 2640 RGBA_8888 ≈ 12.8MB) fingerprints in < 5ms after JIT warmup
        // and detects mutations on non-multiple-of-16 vertical columns.
        val width = 1216
        val height = 2640
        val raw = buildRawFrame(width, height, seedByte = 0x13)
        val header = RawFrameDecoder.parseHeader(raw).shouldNotBeNull()

        // Warm up JIT
        repeat(5) { RawFrameDecoder.strideFingerprint(raw, header) }

        val startNs = System.nanoTime()
        val fp = RawFrameDecoder.strideFingerprint(raw, header)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        elapsedMs shouldBeLessThan 5L

        // Mutate a sampled pixel whose column is NOT divisible by 16 (proving 2D coverage beyond vertical stripes).
        val sampleIndex = 5 // pixel index = 5 * 37 = 185 (185 % 16 == 9 != 0)
        val bytePos = header.headerBytes + sampleIndex * stride * 4
        val mutated = raw.copyOf()
        mutated[bytePos] = (mutated[bytePos].toInt() xor 0x40).toByte()
        RawFrameDecoder.strideFingerprint(mutated, header) shouldNotBe fp
    }
}
