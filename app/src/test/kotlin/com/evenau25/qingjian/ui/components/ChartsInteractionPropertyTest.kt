/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Unit & property-based tests covering `BUG-026`:
 * - Trend chart tap selection, re-tap deselection, and horizontal drag scrubbing across all bucket sizes.
 * - Donut chart angular/radial hit-testing, re-tap deselection, outside-ring clearing, and rounding guards.
 * - Provider-backed gesture dispatch (`rememberUpdatedState` model) never writes to stale callbacks or
 *   reads stale `activeIdx` / geometry across Expense <-> Income toggles and same-length month switches.
 * - Static compliance guard ensuring `ChartsCanvas.kt` uses `rememberUpdatedState`, sound `pointerInput`
 *   keys, and stays strictly within the `<= 500` LOC maintainability cap.
 */
class ChartsInteractionPropertyTest {

    private class SelectionHolder(var value: Int? = null)

    @Test
    fun `BUG-026 trend tap selects bucket and re-tapping same bucket reliably deselects`() = runBugProperty(
        bugId = "BUG-026",
        testName = "trendTapSelectsAndRetapDeselects",
    ) { config ->
        checkAll(
            config,
            Arb.int(1..31),
            Arb.int(120..2000),
            Arb.int(0..30),
            Arb.int(0..30),
        ) { bucketCount, widthInt, rawFirst, rawSecond ->
            val width = widthInt.toFloat()
            val firstIdx = rawFirst % bucketCount
            val secondIdx = rawSecond % bucketCount
            val firstX = xForBucket(firstIdx, width, bucketCount)
            val secondX = xForBucket(secondIdx, width, bucketCount)

            // Tap from unselected state selects firstIdx
            resolveTrendTapSelection(firstX, width, bucketCount, currentSelectedIndex = null) shouldBe firstIdx

            // Re-tapping the already-selected bucket ALWAYS deselects it
            resolveTrendTapSelection(firstX, width, bucketCount, currentSelectedIndex = firstIdx).shouldBeNull()

            // Tapping another bucket switches selection cleanly
            val afterSecond = resolveTrendTapSelection(secondX, width, bucketCount, currentSelectedIndex = firstIdx)
            if (secondIdx == firstIdx) {
                afterSecond.shouldBeNull()
            } else {
                afterSecond shouldBe secondIdx
            }

            // Out-of-bounds stale selection never prevents clean selection
            resolveTrendTapSelection(firstX, width, bucketCount, currentSelectedIndex = bucketCount + 5) shouldBe firstIdx
            resolveTrendTapSelection(firstX, width, bucketCount, currentSelectedIndex = -1) shouldBe firstIdx
        }
    }

    @Test
    fun `BUG-026 trend drag scrubbing is bounded monotonic and safe on edge coordinates`() = runBugProperty(
        bugId = "BUG-026",
        testName = "trendDragScrubbingBoundedAndMonotonic",
    ) { config ->
        checkAll(
            config,
            Arb.int(1..31),
            Arb.int(80..2000),
            Arb.int(-400..2400),
            Arb.int(-400..2400),
        ) { bucketCount, widthInt, x1Int, x2Int ->
            val width = widthInt.toFloat()
            val lo = minOf(x1Int, x2Int).toFloat()
            val hi = maxOf(x1Int, x2Int).toFloat()

            val idxLo = resolveTrendDragSelection(lo, width, bucketCount)!!
            val idxHi = resolveTrendDragSelection(hi, width, bucketCount)!!
            idxLo shouldBeInRange 0..(bucketCount - 1)
            idxHi shouldBeInRange 0..(bucketCount - 1)
            idxLo shouldBeLessThanOrEqual idxHi

            resolveTrendDragSelection(-10f, width, bucketCount) shouldBe 0
            resolveTrendDragSelection(width + 10f, width, bucketCount) shouldBe (bucketCount - 1)
        }
    }

    @Test
    fun `BUG-026 trend gesture dispatch always targets latest state across mode toggles and same-length months`() =
        runBugProperty(
            bugId = "BUG-026",
            testName = "trendDispatchTargetsLatestStateAcrossSwitches",
        ) { config ->
            checkAll(
                config,
                Arb.int(7..31),
                Arb.int(0..30),
                Arb.int(0..30),
                Arb.int(0..30),
            ) { sameLenCount, rawIdxA, rawIdxB, rawIdxC ->
                val width = 1000f
                val idxA = rawIdxA % sameLenCount
                val idxB = rawIdxB % sameLenCount
                val idxC = rawIdxC % sameLenCount

                val monthAExpense = SelectionHolder()
                val monthAIncome = SelectionHolder()
                val monthBIncome = SelectionHolder()
                val shorterMonth = SelectionHolder()

                // Mutable references modelling Compose rememberUpdatedState inside a single long-lived pointerInput.
                var latestCount = sameLenCount
                var latestActive: Int? = monthAExpense.value
                var latestOnSelect: (Int?) -> Unit = { monthAExpense.value = it }

                fun tapAt(x: Float): Boolean = dispatchTrendTap(
                    tapX = x,
                    chartWidth = width,
                    bucketCountProvider = { latestCount },
                    activeIndexProvider = { latestActive },
                    onSelectProvider = { latestOnSelect },
                )

                fun dragAt(x: Float): Boolean = dispatchTrendDrag(
                    dragX = x,
                    chartWidth = width,
                    bucketCountProvider = { latestCount },
                    onSelectProvider = { latestOnSelect },
                )

                // 1) Month A Expense: tap selects, re-tap deselects, tap selects again.
                tapAt(xForBucket(idxA, width, sameLenCount)).shouldBeTrue()
                monthAExpense.value shouldBe idxA
                latestActive = monthAExpense.value

                tapAt(xForBucket(idxA, width, sameLenCount)).shouldBeTrue()
                monthAExpense.value.shouldBeNull()
                latestActive = monthAExpense.value

                tapAt(xForBucket(idxA, width, sameLenCount)).shouldBeTrue()
                monthAExpense.value shouldBe idxA
                latestActive = monthAExpense.value

                // 2) Toggle Expense -> Income (same bucket count, brand-new MutableState & callback).
                latestActive = monthAIncome.value
                latestOnSelect = { monthAIncome.value = it }

                tapAt(xForBucket(idxB, width, sameLenCount)).shouldBeTrue()
                monthAIncome.value shouldBe idxB
                monthAExpense.value shouldBe idxA // Old abandoned state untouched
                latestActive = monthAIncome.value

                // Re-tapping selected Income bar deselects cleanly
                tapAt(xForBucket(idxB, width, sameLenCount)).shouldBeTrue()
                monthAIncome.value.shouldBeNull()
                latestActive = monthAIncome.value

                // Dragging updates the active Income state holder
                dragAt(xForBucket(idxC, width, sameLenCount)).shouldBeTrue()
                monthAIncome.value shouldBe idxC
                monthAExpense.value shouldBe idxA
                latestActive = monthAIncome.value

                // 3) Same-length month switch (e.g. Jul 31d -> Aug 31d): same count, brand-new state holder.
                latestActive = monthBIncome.value
                latestOnSelect = { monthBIncome.value = it }

                tapAt(xForBucket(idxA, width, sameLenCount)).shouldBeTrue()
                monthBIncome.value shouldBe idxA
                monthAIncome.value shouldBe idxC // Previous month untouched
                latestActive = monthBIncome.value

                tapAt(xForBucket(idxA, width, sameLenCount)).shouldBeTrue()
                monthBIncome.value.shouldBeNull()
                latestActive = monthBIncome.value

                // 4) Shorter month switch (e.g. 31d -> 7d or 28d): latestCount prevents out-of-range index.
                val nextCount = (sameLenCount / 2).coerceAtLeast(1)
                latestCount = nextCount
                latestActive = shorterMonth.value
                latestOnSelect = { shorterMonth.value = it }

                dragAt(width).shouldBeTrue()
                shorterMonth.value shouldBe (nextCount - 1)

                // Empty series safely no-ops without invoking callback.
                var emptyCalled = false
                latestCount = 0
                latestOnSelect = { emptyCalled = true }
                tapAt(width / 2f).shouldBeFalse()
                dragAt(width / 2f).shouldBeFalse()
                emptyCalled.shouldBeFalse()
            }
        }

    @Test
    fun `BUG-026 donut hit-testing maps every visible slice accurately toggles on re-tap and clears outside ring`() =
        runBugProperty(
            bugId = "BUG-026",
            testName = "donutHitTestingAndRetapToggle",
        ) { config ->
            checkAll(
                config,
                Arb.list(Arb.long(100L..10_000L), 1..8),
                Arb.int(120..600),
            ) { amounts, canvasDimInt ->
                val dim = canvasDimInt.toFloat()
                val total = amounts.sum()
                val sweeps = computeDonutSweepAngles(amounts, total)
                sweeps.size shouldBe amounts.size

                var cursorDeg = 0.0
                for (i in sweeps.indices) {
                    val sweep = sweeps[i].toDouble()
                    val midDeg = cursorDeg + sweep / 2.0
                    val (tapX, tapY) = pointOnDonutRing(angleDeg = midDeg, radiusRatio = 0.74f, canvasSize = dim)

                    hitTestDonutSlice(tapX, tapY, dim, dim, sweeps) shouldBe i
                    resolveDonutTapSelection(tapX, tapY, dim, dim, sweeps, currentSelectedIndex = null) shouldBe i
                    resolveDonutTapSelection(tapX, tapY, dim, dim, sweeps, currentSelectedIndex = i).shouldBeNull()
                    resolveDonutTapSelection(tapX, tapY, dim, dim, sweeps, currentSelectedIndex = sweeps.size + 2) shouldBe i
                    cursorDeg += sweep
                }

                // Inside center hole clears selection
                val (holeX, holeY) = pointOnDonutRing(angleDeg = 45.0, radiusRatio = 0.2f, canvasSize = dim)
                hitTestDonutSlice(holeX, holeY, dim, dim, sweeps).shouldBeNull()
                resolveDonutTapSelection(holeX, holeY, dim, dim, sweeps, currentSelectedIndex = 0).shouldBeNull()

                // Outside outer ring (corner) clears selection
                hitTestDonutSlice(0f, 0f, dim, dim, sweeps).shouldBeNull()
                resolveDonutTapSelection(0f, 0f, dim, dim, sweeps, currentSelectedIndex = 0).shouldBeNull()
            }
        }

    @Test
    fun `BUG-026 donut dispatch tracks latest geometry and callbacks across Expense Income toggles and month switches`() =
        runBugProperty(
            bugId = "BUG-026",
            testName = "donutDispatchTargetsLatestGeometryAndState",
        ) { config ->
            checkAll(
                config,
                Arb.int(160..480),
                Arb.long(100L..50_000L),
            ) { dimInt, amount ->
                val dim = dimInt.toFloat()

                // Both Expense and Income have a single 100% category (identical sweepAngles = [360f]).
                val singleSweep = computeDonutSweepAngles(listOf(amount), amount)
                val expenseState = SelectionHolder()
                val incomeState = SelectionHolder()
                val monthAState = SelectionHolder()
                val monthBState = SelectionHolder()

                var latestSweeps = singleSweep
                var latestActive: Int? = expenseState.value
                var latestOnSelect: (Int?) -> Unit = { expenseState.value = it }

                fun tapAt(angleDeg: Double, radiusRatio: Float = 0.74f): Boolean {
                    val (x, y) = pointOnDonutRing(angleDeg, radiusRatio, dim)
                    return dispatchDonutTap(
                        tapX = x,
                        tapY = y,
                        canvasWidth = dim,
                        canvasHeight = dim,
                        sweepAnglesProvider = { latestSweeps },
                        activeIndexProvider = { latestActive },
                        onSelectProvider = { latestOnSelect },
                    )
                }

                // 1) Expense single slice: select then re-tap deselect then select.
                tapAt(90.0).shouldBeTrue()
                expenseState.value shouldBe 0
                latestActive = expenseState.value

                tapAt(90.0).shouldBeTrue()
                expenseState.value.shouldBeNull()
                latestActive = expenseState.value

                tapAt(90.0).shouldBeTrue()
                expenseState.value shouldBe 0
                latestActive = expenseState.value

                // 2) Toggle Expense -> Income with IDENTICAL sweepAngles [360f] and brand-new state holder.
                latestActive = incomeState.value
                latestOnSelect = { incomeState.value = it }

                tapAt(210.0).shouldBeTrue()
                incomeState.value shouldBe 0
                expenseState.value shouldBe 0 // Previous state untouched
                latestActive = incomeState.value

                tapAt(210.0).shouldBeTrue()
                incomeState.value.shouldBeNull()
                latestActive = incomeState.value

                // 3) Switch Month A ([90°, 270°]) -> Month B ([270°, 90°]): same 6 o'clock tap hits different slice!
                latestSweeps = computeDonutSweepAngles(listOf(100L, 300L), 400L)
                latestActive = monthAState.value
                latestOnSelect = { monthAState.value = it }

                tapAt(180.0).shouldBeTrue()
                monthAState.value shouldBe 1
                latestActive = monthAState.value

                latestSweeps = computeDonutSweepAngles(listOf(300L, 100L), 400L)
                latestActive = monthBState.value
                latestOnSelect = { monthBState.value = it }

                tapAt(180.0).shouldBeTrue()
                monthBState.value shouldBe 0
                monthAState.value shouldBe 1 // Month A untouched
                latestActive = monthBState.value

                // Re-tapping 6 o'clock deselects Month B slice 0
                tapAt(180.0).shouldBeTrue()
                monthBState.value.shouldBeNull()
                latestActive = monthBState.value

                // Tapping center hole clears an active selection
                tapAt(315.0).shouldBeTrue()
                monthBState.value shouldBe 1
                latestActive = monthBState.value
                tapAt(315.0, radiusRatio = 0.15f).shouldBeTrue()
                monthBState.value.shouldBeNull()
            }
        }

    @Test
    fun `BUG-026 non-finite inputs zero-sweep slices and 360-degree float rounding stay safe and exact`() {
        // Trend non-finite / zero-width safety
        xToBucketIndex(Float.NaN, 300f, 7) shouldBe 0
        xToBucketIndex(Float.POSITIVE_INFINITY, 300f, 7) shouldBe 0
        xToBucketIndex(150f, Float.NaN, 7) shouldBe 0
        xToBucketIndex(150f, 0f, 7) shouldBe 0
        resolveTrendTapSelection(150f, 300f, bucketCount = 0, currentSelectedIndex = 0).shouldBeNull()
        resolveTrendDragSelection(150f, 300f, bucketCount = 0).shouldBeNull()

        // Donut zero-total & non-finite safety
        computeDonutSweepAngles(listOf(100L), 0L) shouldBe emptyList()
        computeDonutSweepAngles(emptyList(), 100L) shouldBe emptyList()
        hitTestDonutSlice(Float.NaN, 100f, 200f, 200f, listOf(360f)).shouldBeNull()
        hitTestDonutSlice(100f, Float.POSITIVE_INFINITY, 200f, 200f, listOf(360f)).shouldBeNull()
        hitTestDonutSlice(100f, 20f, 0f, 200f, listOf(360f)).shouldBeNull()

        // Leading zero-sweep slice must NOT steal a tap at 12 o'clock (0°)
        val withZeroLeading = listOf(0f, 180f, 180f)
        val (topX, topY) = pointOnDonutRing(angleDeg = 0.0, radiusRatio = 0.74f, canvasSize = 200f)
        hitTestDonutSlice(topX, topY, 200f, 200f, withZeroLeading) shouldBe 1

        // 7 equal slices whose float sum can fall fractionally below 360° still hit slice 6 near 359.99°
        val sevenEqual = computeDonutSweepAngles(List(7) { 100L }, 700L)
        val (nearTopLeftX, nearTopLeftY) = pointOnDonutRing(angleDeg = 359.999, radiusRatio = 0.74f, canvasSize = 200f)
        hitTestDonutSlice(nearTopLeftX, nearTopLeftY, 200f, 200f, sevenEqual) shouldBe 6

        // Rounding-tail sweeps summing slightly shy of 360° still map near-360° taps to the last slice
        val roundingShy = listOf(119.9995f, 119.9995f, 119.9995f)
        hitTestDonutSlice(nearTopLeftX, nearTopLeftY, 200f, 200f, roundingShy) shouldBe 2

        // Partial sweep donut does not falsely hit outside covered arc
        val halfDonut = listOf(90f, 90f)
        val (leftX, leftY) = pointOnDonutRing(angleDeg = 270.0, radiusRatio = 0.74f, canvasSize = 200f)
        hitTestDonutSlice(leftX, leftY, 200f, 200f, halfDonut).shouldBeNull()
    }

    @Test
    fun `BUG-026 static compliance verifies ChartsCanvas rememberUpdatedState pointerInput keys and LOC caps`() {
        val repoRoot = locateRepoRoot()
        val chartsFile = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/components/ChartsCanvas.kt")
        val policyFile = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/components/ChartGesturePolicy.kt")
        val statsFile = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/stats/StatsScreen.kt")

        val chartsText = chartsFile.readText(Charsets.UTF_8)
        chartsText shouldNotContain ".pointerInput(points.size)"
        chartsText shouldNotContain ".pointerInput(sweepAngles)"
        chartsText shouldContain "rememberUpdatedState(points)"
        chartsText shouldContain "rememberUpdatedState(sweepAngles)"
        chartsText shouldContain "rememberUpdatedState(activeIdx)"
        chartsText shouldContain "rememberUpdatedState(onSelectIndex)"
        chartsText shouldContain ".pointerInput(periodType, isIncome, points)"
        chartsText shouldContain ".pointerInput(isIncome, items, sweepAngles)"

        chartsText.lines().size shouldBeLessThanOrEqual 490
        policyFile.readText(Charsets.UTF_8).lines().size shouldBeLessThanOrEqual 500
        statsFile.readText(Charsets.UTF_8).lines().size shouldBeLessThanOrEqual 500
    }

    private fun xForBucket(index: Int, width: Float, count: Int): Float {
        if (count <= 1) return width / 2f
        return width * (index.toFloat() / (count - 1).toFloat())
    }

    private fun pointOnDonutRing(angleDeg: Double, radiusRatio: Float, canvasSize: Float): Pair<Float, Float> {
        val half = canvasSize / 2.0
        val radius = half * radiusRatio.toDouble()
        val rad = (angleDeg - 90.0) * PI / 180.0
        val x = (half + radius * cos(rad)).toFloat()
        val y = (half + radius * sin(rad)).toFloat()
        return x to y
    }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").isFile && File(current, "app/build.gradle.kts").isFile) {
                return current
            }
            val child = File(current, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                return child
            }
            current = current.parentFile
        }
        error("Unable to locate repository root")
    }
}
