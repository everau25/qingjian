/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ocr

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Test

/**
 * Property-based tests for [LocalInferenceGate], [EphemeralOcrResultCache],
 * and [LocalRecognitionClient] covering `BUG-ROOT-10`.
 */
class OcrGateAndCachePropertyTest {

    private class FakeEngine(val id: Int) : Closeable {
        val closed = AtomicBoolean(false)
        val closeCount = AtomicInteger(0)
        val closedLatch = CountDownLatch(1)
        override fun close() {
            closed.set(true)
            closeCount.incrementAndGet()
            closedLatch.countDown()
        }
    }

    private sealed interface CacheOp {
        data class Put(val key: Long, val tag: Int) : CacheOp
        data class Take(val key: Long) : CacheOp
        data class Remove(val key: Long) : CacheOp
        data class Tick(val deltaMs: Long) : CacheOp
        data object Clear : CacheOp
    }

    private fun sampleOcr(tag: Int): LocalOcrResult = LocalOcrResult(
        width = 720,
        height = 1280,
        elapsedMs = tag.toLong(),
        lines = listOf(OcrLine("line-$tag", null)),
    )

    @Test
    fun inferenceGateSerializesConcurrentTasksWithCancelAndThrows() = runBugProperty(
        bugId = "BUG-ROOT-10",
        testName = "inferenceGateSerializesConcurrentTasksWithCancelAndThrows",
    ) { config ->
        val pool = Executors.newFixedThreadPool(6) { r ->
            Thread(r, "pbt-ocr-gate").apply { isDaemon = true }
        }
        val dispatcher = pool.asCoroutineDispatcher()
        try {
            val taskCountArb = Arb.int(2..24).withEdgecases(2, 8, 16, 24)
            val modeArb = Arb.list(Arb.int(0..3), 2..24) // 0=ok, 1=throw, 2=cancelSelf, 3=cancelBeforeStart
            checkAll(config, taskCountArb, modeArb) { count, modes ->
                val gate = LocalInferenceGate(idleTimeoutMs = 60_000L)
                val active = AtomicInteger(0)
                val peak = AtomicInteger(0)
                val startBarrier = CountDownLatch(1)
                val scope = CoroutineScope(dispatcher + SupervisorJob())
                try {
                    val jobs = (0 until count).map { idx ->
                        val mode = modes[idx % modes.size]
                        val deferred = scope.async {
                            startBarrier.await(2, TimeUnit.SECONDS)
                            gate.runWithWarmResource(FakeEngine::class.java, { FakeEngine(0) }) {
                                val cur = active.incrementAndGet()
                                peak.accumulateAndGet(cur, ::maxOf)
                                try {
                                    // Brief deterministic CPU work (no blocking sleep)
                                    var acc = idx
                                    repeat(200) { acc = (acc * 31) xor it }
                                    when (mode) {
                                        1 -> error("synthetic ocr failure $acc")
                                        2 -> throw CancellationException("synthetic self cancel")
                                        else -> acc
                                    }
                                } finally {
                                    active.decrementAndGet()
                                }
                            }
                        }
                        if (mode == 3) {
                            deferred.cancel()
                        }
                        deferred
                    }
                    startBarrier.countDown()
                    jobs.map { d -> runCatching { d.await() } }
                    peak.get() shouldBeLessThanOrEqual 1
                    active.get() shouldBe 0
                    // Gate remains usable after arbitrary cancels/throws
                    gate.runWithWarmResource(FakeEngine::class.java, { FakeEngine(0) }) { 42 } shouldBe 42
                } finally {
                    scope.cancel()
                    gate.releaseWarmEngine()
                }
            }
        } finally {
            dispatcher.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun releaseWarmEngineMidCallDefersCloseUntilReturn() = runBugProperty(
        bugId = "BUG-ROOT-10",
        testName = "releaseWarmEngineMidCallDefersCloseUntilReturn",
        iterations = 30,
    ) { config ->
        val pool = Executors.newSingleThreadExecutor { r ->
            Thread(r, "pbt-ocr-warm").apply { isDaemon = true }
        }
        val dispatcher = pool.asCoroutineDispatcher()
        try {
            checkAll(config, Arb.boolean(), Arb.int(1..5)) { shouldThrow, releaseCalls ->
                val gate = LocalInferenceGate(idleTimeoutMs = 60_000L)
                val engine = FakeEngine(1)
                val entered = CountDownLatch(1)
                val proceed = CountDownLatch(1)
                val scope = CoroutineScope(dispatcher + SupervisorJob())
                try {
                    val job = scope.launch {
                        runCatching {
                            gate.runWithWarmResource(FakeEngine::class.java, { engine }) {
                                entered.countDown()
                                proceed.await(3, TimeUnit.SECONDS).shouldBeTrue()
                                if (shouldThrow) error("synthetic mid-call boom")
                                "ok"
                            }
                        }
                    }
                    entered.await(3, TimeUnit.SECONDS).shouldBeTrue()
                    gate.isInUse().shouldBeTrue()

                    repeat(releaseCalls) { gate.releaseWarmEngine() }
                    engine.closed.get().shouldBeFalse()

                    proceed.countDown()
                    job.join()
                    engine.closed.get().shouldBeTrue()
                    engine.closeCount.get() shouldBe 1
                    gate.isInUse().shouldBeFalse()
                    gate.hasWarmEngine().shouldBeFalse()
                } finally {
                    scope.cancel()
                }
            }
        } finally {
            dispatcher.close()
            pool.shutdownNow()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onTrimMemoryReleasesIffLevelAtLeast40() = runBugProperty(
        bugId = "BUG-ROOT-10",
        testName = "onTrimMemoryReleasesIffLevelAtLeast40",
    ) { config ->
        val levelArb = Arb.int(-10..100).withEdgecases(0, 5, 10, 15, 20, 39, 40, 41, 60, 80)
        checkAll(config, levelArb) { level ->
            val gate = LocalInferenceGate(idleTimeoutMs = 60_000L)
            val engine = FakeEngine(level)
            runTest(StandardTestDispatcher()) {
                gate.runWithWarmResource(FakeEngine::class.java, { engine }) { "warmed" }
                advanceUntilIdle()
            }
            gate.hasWarmEngine().shouldBeTrue()
            val released = gate.onTrimMemory(level)
            if (level >= LocalInferenceGate.TRIM_MEMORY_RELEASE_THRESHOLD) {
                released.shouldBeTrue()
                gate.hasWarmEngine().shouldBeFalse()
                engine.closedLatch.await(2, TimeUnit.SECONDS).shouldBeTrue()
            } else {
                released.shouldBeFalse()
                gate.hasWarmEngine().shouldBeTrue()
                engine.closed.get().shouldBeFalse()
                gate.releaseWarmEngine()
                engine.closedLatch.await(2, TimeUnit.SECONDS).shouldBeTrue()
            }
        }
    }

    @Test
    fun ephemeralCacheMatchesReferenceLinkedHashMapModel() = runBugProperty(
        bugId = "BUG-ROOT-10",
        testName = "ephemeralCacheMatchesReferenceLinkedHashMapModel",
    ) { config ->
        val maxEntriesArb = Arb.int(1..16).withEdgecases(1, 2, 4, 16)
        val ttlArb = Arb.long(0L..1_000L).withEdgecases(0L, 1L, 100L, 1_000L)
        val keyArb = Arb.long(1L..12L)
        val opArb: Arb<CacheOp> = Arb.choice(
            Arb.bind(keyArb, Arb.int(1..10_000)) { k, t -> CacheOp.Put(k, t) },
            keyArb.map { CacheOp.Take(it) },
            keyArb.map { CacheOp.Remove(it) },
            Arb.long(0L..600L).withEdgecases(0L, 1L, 100L, 101L).map { CacheOp.Tick(it) },
            Arb.element(CacheOp.Clear),
        )
        checkAll(config, maxEntriesArb, ttlArb, Arb.list(opArb, 1..80)) { maxEntries, ttlMs, ops ->
            val clock = AtomicLong(10_000L)
            val cache = EphemeralOcrResultCache(ttlMs = ttlMs, maxEntries = maxEntries, nowMs = clock::get)
            val model = LinkedHashMap<Long, Pair<Int, Long>>()

            fun pruneModel(now: Long) {
                val it = model.entries.iterator()
                while (it.hasNext()) {
                    if (now > it.next().value.second) it.remove()
                }
            }

            for (op in ops) {
                when (op) {
                    is CacheOp.Put -> {
                        cache.put(op.key, sampleOcr(op.tag))
                        val now = clock.get()
                        pruneModel(now)
                        model.remove(op.key)
                        model[op.key] = op.tag to (now + ttlMs)
                        while (model.size > maxEntries) {
                            model.remove(model.entries.iterator().next().key)
                        }
                    }

                    is CacheOp.Take -> {
                        val actual = cache.take(op.key)
                        val now = clock.get()
                        val entry = model.remove(op.key)
                        pruneModel(now)
                        val expectedTag = entry?.takeIf { now <= it.second }?.first
                        actual?.elapsedMs shouldBe expectedTag?.toLong()
                        // Single-use: immediate second take must always return null
                        cache.take(op.key) shouldBe null
                    }

                    is CacheOp.Remove -> {
                        cache.remove(op.key)
                        model.remove(op.key)
                    }

                    is CacheOp.Tick -> {
                        clock.addAndGet(op.deltaMs)
                    }

                    CacheOp.Clear -> {
                        cache.clear()
                        model.clear()
                    }
                }
                val actualSize = cache.size()
                pruneModel(clock.get())
                actualSize shouldBeLessThanOrEqual maxEntries
                actualSize shouldBe model.size
            }
        }
    }

    @Test
    fun clampCapturedAtForSkewAbsorbsUpTo60sAndRejectsFarFuture() = runBugProperty(
        bugId = "BUG-ROOT-10",
        testName = "clampCapturedAtForSkewAbsorbsUpTo60sAndRejectsFarFuture",
    ) { config ->
        val maxSkew = LocalRecognitionClient.MAX_BACKWARD_CLOCK_SKEW_MS
        val receivedArb = Arb.long(1_600_000_000_000L..1_900_000_000_000L)
            .withEdgecases(1_760_000_000_000L)
        val deltaArb = Arb.choice(
            Arb.long(-600_000L..600_000L),
            Arb.long(-100_000_000_000L..0L),
            Arb.long(maxSkew + 1L..maxSkew + 10_000_000L),
        ).withEdgecases(-maxSkew - 1L, -maxSkew, -1L, 0L, 1L, maxSkew - 1L, maxSkew, maxSkew + 1L)

        checkAll(config, receivedArb, deltaArb) { receivedAt, delta ->
            val liveAt = receivedAt + delta
            val clamped = LocalRecognitionClient.clampCapturedAtForSkew(receivedAt, liveAt)
            clamped shouldBeGreaterThanOrEqual receivedAt
            if (delta <= maxSkew) {
                if (delta >= 0L) {
                    clamped shouldBe liveAt
                } else {
                    clamped shouldBe receivedAt
                }
            } else {
                clamped shouldBe receivedAt
            }
            LocalRecognitionClient.clampCapturedAtForSkew(receivedAt, null) shouldBe receivedAt
        }

        // Near Long.MAX_VALUE must never overflow
        val nearMax = Long.MAX_VALUE - 10L
        LocalRecognitionClient.clampCapturedAtForSkew(nearMax, nearMax + 5L) shouldBe nearMax
    }
}
