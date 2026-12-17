/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual as shouldBeLongGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

/**
 * Property-based tests for [ShellRunner], [SuShellRunner], and [RootActivityPolicy]
 * covering `BUG-ROOT-08`.
 */
class RootShellAndPolicyPropertyTest {

    private val pngMagic = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    @Test
    fun frameFingerprintIsDeterministicAndSensitiveToSingleBitFlip() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "frameFingerprintIsDeterministicAndSensitiveToSingleBitFlip",
    ) { config ->
        val bytesArb = Arb.byteArray(Arb.int(0..4096), Arb.byte())
            .withEdgecases(ByteArray(0), byteArrayOf(0), byteArrayOf(0xFF.toByte()))
        checkAll(config, bytesArb, Arb.int(0..4095), Arb.int(0..7)) { data, rawIdx, bit ->
            val fp1 = ShellRunner.frameFingerprint(data)
            val fp2 = ShellRunner.frameFingerprint(data.copyOf())
            fp1 shouldBe fp2
            fp1.size shouldBe data.size

            if (data.isNotEmpty()) {
                val idx = rawIdx % data.size
                val flipped = data.copyOf()
                flipped[idx] = (flipped[idx].toInt() xor (1 shl bit)).toByte()
                ShellRunner.frameFingerprint(flipped) shouldNotBe fp1
            }
        }
    }

    @Test
    fun isPngNeverThrowsAndMatchesExactEightByteMagic() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "isPngNeverThrowsAndMatchesExactEightByteMagic",
    ) { config ->
        val rawArb = Arb.byteArray(Arb.int(0..1024), Arb.byte())
            .withEdgecases(ByteArray(0), pngMagic.copyOf(7), pngMagic.copyOf())
        val validPngArb = Arb.byteArray(Arb.int(0..512), Arb.byte()).map { pngMagic + it }

        checkAll(config, rawArb) { data ->
            val expected = data.size >= 8 && pngMagic.indices.all { data[it] == pngMagic[it] }
            ShellRunner.isPng(data) shouldBe expected
        }
        checkAll(config, validPngArb, Arb.int(0..7), Arb.int(0..7)) { png, headerIdx, bit ->
            ShellRunner.isPng(png).shouldBeTrue()
            val corrupted = png.copyOf()
            corrupted[headerIdx] = (corrupted[headerIdx].toInt() xor (1 shl bit)).toByte()
            ShellRunner.isPng(corrupted).shouldBeFalse()
        }
    }

    @Test
    fun computeInSampleSizeIsPowerOfTwoWithExactBounds() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "computeInSampleSizeIsPowerOfTwoWithExactBounds",
    ) { config ->
        val dimArb = Arb.choice(
            Arb.int(-10..10_000),
            Arb.of(-1, 0, 1, 2, 1800, 3600, 3601, Int.MAX_VALUE / 2, Int.MAX_VALUE),
        )
        val maxEdgeArb = Arb.choice(
            Arb.int(-10..10_000),
            Arb.of(-1, 0, 1, 720, 1800, Int.MAX_VALUE),
        )
        checkAll(config, dimArb, dimArb, maxEdgeArb) { w, h, maxEdge ->
            val s = ShellRunner.computeInSampleSize(w, h, maxEdge)
            s shouldBeGreaterThanOrEqual 1
            // Exact power of two
            (s and (s - 1)) shouldBe 0

            val longest = maxOf(w, h)
            if (w < 1 || h < 1 || maxEdge < 1 || longest < maxEdge) {
                s shouldBe 1
            } else {
                (longest / s) shouldBeGreaterThanOrEqual maxEdge
                val doubled = s.toLong() * 2L
                (longest.toLong() / doubled < maxEdge.toLong()).shouldBeTrue()
            }
        }
    }

    @Test
    fun postCashierBackoffIsMonotonicAndReasonSetsAreDisjoint() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "postCashierBackoffIsMonotonicAndReasonSetsAreDisjoint",
    ) { config ->
        checkAll(config, Arb.int(1..50), Arb.int(1..50)) { a, b ->
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            RootActivityPolicy.postCashierRetryDelayMs(hi) shouldBeLongGreaterThanOrEqual
                RootActivityPolicy.postCashierRetryDelayMs(lo)
        }

        val reasonArb = Arb.choice(
            Arb.of(
                "no_expense_status",
                "no_meituan_post_cashier_status",
                "ecommerce_prohibited:0",
                "meituan_prohibited:2",
                "amounts_count:0",
                "amounts_count:2",
                "taobao_flash_structure",
                "taobao_structure",
                "non_positive_amount",
                "history_header",
                "sensitive",
                "sensitive_activity",
                "sensitive_text",
                "matched_expense",
                "",
            ),
            Arb.element("ecommerce_prohibited:", "meituan_prohibited:", "amounts_count:", "sensitive")
                .map { "$it${42}" },
            Arb.string(0..40),
        )
        checkAll(config, reasonArb) { reason ->
            val isTransition = RootActivityPolicy.isPostCashierTransitionReason(reason)
            val isAmountWait = RootActivityPolicy.isPostCashierAmountWaitReason(reason)
            (isTransition && isAmountWait).shouldBeFalse()
            if (reason == "history_header" || reason.startsWith("sensitive")) {
                isTransition.shouldBeFalse()
                isAmountWait.shouldBeFalse()
            }
        }
    }

    @Test
    fun terminateAsyncReturnsImmediatelyOffCallerForStubbornProcess() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "terminateAsyncReturnsImmediatelyOffCallerForStubbornProcess",
        iterations = 12,
    ) { config ->
        // Warm up the single-thread terminator executor once so thread startup is not counted.
        val warmupDone = CountDownLatch(1)
        SuShellRunner.terminateAsync(StubbornProcess(blockMs = 1L, ignoreGraceful = false)) {
            warmupDone.countDown()
        }
        warmupDone.await(2, TimeUnit.SECONDS).shouldBeTrue()

        val blockMsArb = Arb.long(300L..1_500L).withEdgecases(300L, 600L, 1_500L)
        val spawned = mutableListOf<StubbornProcess>()
        try {
            checkAll(config, blockMsArb) { blockMs ->
                val proc = StubbornProcess(blockMs = blockMs, ignoreGraceful = true)
                spawned += proc
                val callerThread = Thread.currentThread()
                val startNs = System.nanoTime()
                SuShellRunner.terminateAsync(proc)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                elapsedMs shouldBeLessThan 100L
                val observedThread = proc.destroyThread
                if (observedThread != null) {
                    (observedThread !== callerThread).shouldBeTrue()
                }
            }
            // Verify at least the first stubborn process actually entered terminate on the background thread
            val first = spawned.first()
            first.destroyCalled.await(2, TimeUnit.SECONDS).shouldBeTrue()
            (first.destroyThread !== Thread.currentThread()).shouldBeTrue()
        } finally {
            // Release all latched dummy waitFor calls immediately so executor drains with zero sleep.
            spawned.forEach(StubbornProcess::release)
        }
    }

    private class StubbornProcess(
        private val blockMs: Long,
        private val ignoreGraceful: Boolean,
    ) : Process() {
        private val releaseLatch = CountDownLatch(1)
        private val alive = AtomicBoolean(true)
        val destroyCalled = CountDownLatch(1)
        val destroyCount = AtomicInteger(0)
        @Volatile var destroyThread: Thread? = null

        fun release() {
            alive.set(false)
            releaseLatch.countDown()
        }

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            releaseLatch.await(blockMs, TimeUnit.MILLISECONDS)
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (!alive.get()) return true
            val waitMs = minOf(blockMs, unit.toMillis(timeout).coerceAtLeast(1L))
            releaseLatch.await(waitMs, TimeUnit.MILLISECONDS)
            return !alive.get()
        }

        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0

        override fun destroy() {
            destroyThread = Thread.currentThread()
            destroyCount.incrementAndGet()
            destroyCalled.countDown()
            if (!ignoreGraceful) {
                release()
            }
        }

        override fun destroyForcibly(): Process {
            destroyThread = Thread.currentThread()
            destroyCount.incrementAndGet()
            destroyCalled.countDown()
            return this
        }
    }
}
