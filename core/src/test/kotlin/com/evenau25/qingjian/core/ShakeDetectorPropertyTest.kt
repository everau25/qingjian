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
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.float
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import kotlin.math.sqrt

class ShakeDetectorPropertyTest {

    @Test
    fun `BUG-CORE-17 delayed sensor batches and negative lags never trigger phantom shakes`() = runBugProperty(
        bugId = "BUG-CORE-17",
        testName = "delayed_sensor_batch_never_triggers",
    ) { config ->
        val badLagArb = Arb.long(1501L..30_000L).withEdgecases(1501L, 2000L, 10_000L)
        val negLagArb = Arb.long(-10_000L..-1L).withEdgecases(-1L, -500L)
        val accelArb = Arb.float(25f..60f)

        checkAll(config, badLagArb, negLagArb, accelArb) { lag, negLag, accel ->
            val detector = ShakeDetector()
            var t = 10_000L
            repeat(10) {
                detector.sample(timeMs = t, x = accel, y = 0f, z = 0f, receivedAtMs = t + lag).shouldBeFalse()
                t += 150L
            }
            repeat(10) {
                detector.sample(timeMs = t, x = accel, y = 0f, z = 0f, receivedAtMs = t + negLag).shouldBeFalse()
                t += 150L
            }
        }
    }

    @Test
    fun `BUG-CORE-17 stale sample between two peaks resets partial count and normal accel never triggers`() = runBugProperty(
        bugId = "BUG-CORE-17",
        testName = "stale_sample_resets_peaks_and_normal_accel_silent",
    ) { config ->
        val staleLagArb = Arb.long(1501L..10_000L).withEdgecases(1501L, 1502L)
        val stepArb = Arb.long(120L..200L).withEdgecases(120L, 150L, 200L)

        checkAll(config, staleLagArb, stepArb) { staleLag, step ->
            val detector = ShakeDetector()
            val t0 = 5_000L
            // Two strong peaks (< 3 -> does not trigger yet)
            detector.sample(t0, 30f, 0f, 0f, t0).shouldBeFalse()
            detector.sample(t0 + step, 30f, 0f, 0f, t0 + step).shouldBeFalse()
            // Stale sample resets peak state
            detector.sample(t0 + step + 20L, 30f, 0f, 0f, t0 + step + 20L + staleLag).shouldBeFalse()
            // Next single peak (count becomes 1, NOT 3!) must NOT trigger
            detector.sample(t0 + step * 2, 30f, 0f, 0f, t0 + step * 2).shouldBeFalse()
            // Second peak after reset -> still false
            detector.sample(t0 + step * 3, 30f, 0f, 0f, t0 + step * 3).shouldBeFalse()
            // Third peak after reset (within 700ms of first post-reset peak) -> triggers!
            detector.sample(t0 + step * 4, 30f, 0f, 0f, t0 + step * 4).shouldBeTrue()
        }

        // Normal acceleration vectors with ||a|| < 24 never trigger across random bursts.
        val normalSampleArb = Arb.bind(
            Arb.float(-13f..13f),
            Arb.float(-13f..13f),
            Arb.float(-13f..13f),
        ) { x, y, z ->
            val norm = sqrt(x * x + y * y + z * z)
            if (norm >= 23.9f) Triple(x * 23f / norm, y * 23f / norm, z * 23f / norm) else Triple(x, y, z)
        }
        checkAll(config, Arb.list(normalSampleArb, 1..60)) { samples ->
            val detector = ShakeDetector()
            var t = 10_000L
            for ((x, y, z) in samples) {
                detector.sample(t, x, y, z, t).shouldBeFalse()
                t += 150L
            }
        }
    }

    @Test
    fun `BUG-CORE-17 3000ms cooldown blocks all rapid bursts until exact cooldown boundary`() = runBugProperty(
        bugId = "BUG-CORE-17",
        testName = "cooldown_3000ms_enforced_strictly",
    ) { config ->
        val baseTimeArb = Arb.long(10_000L..1_000_000L).withEdgecases(10_000L)
        val validLagArb = Arb.long(0L..1500L).withEdgecases(0L, 1500L)
        val cooldownProbeOffsetArb = Arb.long(1L..2999L).withEdgecases(1L, 150L, 1500L, 2999L)

        checkAll(config, baseTimeArb, validLagArb, cooldownProbeOffsetArb) { t0, lag, probeOffset ->
            val detector = ShakeDetector()
            detector.sample(t0, 28f, 0f, 0f, t0 + lag).shouldBeFalse()
            detector.sample(t0 + 150L, 0f, 28f, 0f, t0 + 150L + lag).shouldBeFalse()
            val triggerTime = t0 + 300L
            detector.sample(triggerTime, 0f, 0f, 28f, triggerTime + lag).shouldBeTrue()

            // Any sample strictly inside (triggerTime, triggerTime + 3000ms) MUST return false.
            var cursor = triggerTime + 120L
            while (cursor < triggerTime + 3000L) {
                detector.sample(cursor, 35f, 35f, 35f, cursor).shouldBeFalse()
                cursor += 140L
            }
            detector.sample(triggerTime + probeOffset, 40f, 0f, 0f, triggerTime + probeOffset).shouldBeFalse()
            detector.sample(triggerTime + 2999L, 40f, 0f, 0f, triggerTime + 2999L).shouldBeFalse()

            // Fresh 3-shake burst starting at triggerTime + 3000L triggers cleanly.
            val nextStart = triggerTime + 3000L
            detector.sample(nextStart, 30f, 0f, 0f, nextStart).shouldBeFalse()
            detector.sample(nextStart + 150L, 30f, 0f, 0f, nextStart + 150L).shouldBeFalse()
            detector.sample(nextStart + 300L, 30f, 0f, 0f, nextStart + 300L).shouldBeTrue()
        }
    }
}
