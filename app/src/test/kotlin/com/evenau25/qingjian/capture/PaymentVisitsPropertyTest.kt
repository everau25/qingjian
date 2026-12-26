/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.content.SharedPreferences
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.platforms.AlipayPlatformRule
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.root.IntKeyValueStore
import com.evenau25.qingjian.root.MonotonicWindowIdSequence
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

/**
 * Property-based tests for [MonotonicWindowIdSequence] and [PaymentVisits]
 * covering `BUG-ROOT-05`.
 */
class PaymentVisitsPropertyTest {

    private class InMemoryIntStore : IntKeyValueStore {
        private val map = HashMap<String, Int>()
        override fun getInt(key: String, defaultValue: Int): Int = map[key] ?: defaultValue
        override fun putIntCommit(key: String, value: Int): Boolean {
            map[key] = value
            return true
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private var clearAll = false
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) { pending[key] = value; removals.remove(key) }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) { pending[key] = values?.toSet(); removals.remove(key) }
            }

            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) { pending[key] = value; removals.remove(key) }
            }

            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) { pending[key] = value; removals.remove(key) }
            }

            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) { pending[key] = value; removals.remove(key) }
            }

            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) { pending[key] = value; removals.remove(key) }
            }

            override fun remove(key: String?) = apply {
                if (key != null) { removals.add(key); pending.remove(key) }
            }

            override fun clear() = apply { clearAll = true; pending.clear(); removals.clear() }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                removals.forEach(data::remove)
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    private val nfcActivity = AlipayPlatformRule.EPHEMERAL_NFC_RESULT_ACTIVITY
    private val retainedAlipayActivity = "com.alipay.android.msp.ui.views.MspContainerActivity"
    private val alipayLauncherActivity = "com.alipay.mobile.quinox.LauncherActivity"

    private fun alipaySuccessPage(windowId: Int, activity: String, cents: Long, merchant: String): PaymentPage =
        PaymentPage(
            packageName = PaymentApps.ALIPAY,
            windowId = windowId,
            activity = activity,
            texts = listOf("支付成功", "¥${Money.format(cents)}", merchant, "完成"),
            editable = false,
        )

    @Test
    fun monotonicWindowIdSequenceStrictlyIncreasesAcrossRestarts() = runBugProperty(
        bugId = "BUG-ROOT-05",
        testName = "monotonicWindowIdSequenceStrictlyIncreasesAcrossRestarts",
    ) { config ->
        val blockSizeArb = Arb.int(1..1000).withEdgecases(1, 2, 10, 64, 1000)
        // true = Next, false = Restart
        val opsArb = Arb.list(Arb.boolean(), 1..200).withEdgecases(
            listOf(true, false, true, false, true),
            listOf(false, false, true, true, false, true),
        )
        checkAll(config, blockSizeArb, opsArb) { blockSize, ops ->
            val store = InMemoryIntStore()
            var seq = MonotonicWindowIdSequence(store = store, blockSize = blockSize)
            val seen = HashSet<Int>()
            var last = 0
            for (isNext in ops) {
                if (isNext) {
                    val id = seq.next()
                    id shouldBeGreaterThan last
                    seen.add(id).shouldBeTrue()
                    last = id
                } else {
                    seq = MonotonicWindowIdSequence(store = store, blockSize = blockSize)
                }
            }
        }
    }

    @Test
    fun `BUG-032 monotonicWindowIdSequence degrades gracefully in memory and logs warning when commit fails`() = runBugProperty(
        bugId = "BUG-032",
        testName = "window_id_sequence_graceful_fallback_on_persist_failure",
    ) { config ->
        val blockSizeArb = Arb.int(1..32).withEdgecases(1, 2, 5, 16, 32)
        val failBlocksArb = Arb.int(1..6)
        checkAll(config, blockSizeArb, failBlocksArb, Arb.boolean()) { blockSize, failBlocks, recoverLater ->
            var allowCommit = false
            val map = HashMap<String, Int>()
            val flakyStore = object : IntKeyValueStore {
                override fun getInt(key: String, defaultValue: Int): Int = map[key] ?: defaultValue
                override fun putIntCommit(key: String, value: Int): Boolean {
                    if (!allowCommit) return false
                    map[key] = value
                    return true
                }
            }
            val recordedWarnings = mutableListOf<Triple<Int, Int, Int>>()
            val seq = MonotonicWindowIdSequence(
                store = flakyStore,
                blockSize = blockSize,
                onPersistFailure = { start, nextBase, count ->
                    recordedWarnings += Triple(start, nextBase, count)
                },
            )

            // Allocate across multiple blocks while putIntCommit returns false -> never throws & stays strictly increasing.
            var last = 0
            val failingCalls = failBlocks * blockSize
            repeat(failingCalls) {
                val id = seq.next()
                id shouldBeGreaterThan last
                last = id
            }
            seq.persistFailures shouldBe failBlocks
            recordedWarnings.size shouldBe failBlocks
            recordedWarnings.first().third shouldBe 1
            recordedWarnings.last().third shouldBe failBlocks

            if (recoverLater) {
                // Once storage recovers, the next block persists the advanced base so restarts remain monotonic.
                allowCommit = true
                val afterRecoveryId = seq.next()
                afterRecoveryId shouldBeGreaterThan last
                seq.persistFailures shouldBe failBlocks

                val restarted = MonotonicWindowIdSequence(store = flakyStore, blockSize = blockSize)
                restarted.next() shouldBeGreaterThan afterRecoveryId
            }
        }
    }

    @Test
    fun nfcResultPageRotatesVisitIdStrictlyPerWindowAndSixtySecondRule() = runBugProperty(
        bugId = "BUG-ROOT-05",
        testName = "nfcResultPageRotatesVisitIdStrictlyPerWindowAndSixtySecondRule",
    ) { config ->
        val rotateMs = PaymentVisits.EPHEMERAL_NFC_ROTATE_INTERVAL_MS
        val deltaArb = Arb.long(0L..300_000L).withEdgecases(
            0L,
            1L,
            rotateMs - 1L,
            rotateMs,
            rotateMs + 1L,
            86_400_000L,
        )
        val baseTime = 1_760_000_000_000L

        checkAll(config, SyntheticArbs.realisticBillCents(), SyntheticArbs.syntheticMerchant(), deltaArb, Arb.boolean()) {
            cents, merchant, delta, missingResultAt ->
            val prefs = InMemorySharedPreferences()
            val visits = PaymentVisits.forTesting(prefs)

            val first = visits.detect(alipaySuccessPage(10, nfcActivity, cents, merchant), nowMs = baseTime)
                .shouldNotBeNull()

            if (missingResultAt) {
                prefs.edit().putLong("${PaymentApps.ALIPAY}.result_at", 0L).commit()
            }

            // Same window stays deduped for any delta (even if >= 60s or result_at == 0)
            val sameWindow = visits.detect(
                alipaySuccessPage(10, nfcActivity, cents, merchant),
                nowMs = baseTime + delta,
            ).shouldNotBeNull()
            sameWindow.eventIdentity shouldBe first.eventIdentity

            // Restore result_at state before testing new window rotation
            if (missingResultAt) {
                prefs.edit().putLong("${PaymentApps.ALIPAY}.result_at", 0L).commit()
            } else {
                prefs.edit().putLong("${PaymentApps.ALIPAY}.result_at", baseTime).commit()
            }

            val newWindow = visits.detect(
                alipaySuccessPage(11, nfcActivity, cents, merchant),
                nowMs = baseTime + delta,
            ).shouldNotBeNull()
            if (missingResultAt || delta >= rotateMs) {
                newWindow.eventIdentity shouldNotBe first.eventIdentity
            } else {
                newWindow.eventIdentity shouldBe first.eventIdentity
            }
        }
    }

    @Test
    fun nonNfcRetainedScreenStaysStableUntilNavigationBeginVisitOrResetKeyword() = runBugProperty(
        bugId = "BUG-ROOT-05",
        testName = "nonNfcRetainedScreenStaysStableUntilNavigationBeginVisitOrResetKeyword",
    ) { config ->
        val keywordArb = Arb.element(PaymentVisits.RESET_KEYWORDS)
        val triggerArb = Arb.element("navigation", "beginVisit", "resetKeyword", "editable")
        val baseTime = 1_760_000_000_000L

        checkAll(config, SyntheticArbs.realisticBillCents(), SyntheticArbs.syntheticMerchant(), triggerArb, keywordArb) {
            cents, merchant, trigger, keyword ->
            val prefs = InMemorySharedPreferences()
            val visits = PaymentVisits.forTesting(prefs)

            val first = visits.detect(
                alipaySuccessPage(1, retainedAlipayActivity, cents, merchant),
                nowMs = baseTime,
            ).shouldNotBeNull()

            // Even with a new window ID and > 60s elapsed, a retained non-NFC screen stays stable
            val retained = visits.detect(
                alipaySuccessPage(2, retainedAlipayActivity, cents, merchant),
                nowMs = baseTime + 600_000L,
            ).shouldNotBeNull()
            retained.eventIdentity shouldBe first.eventIdentity

            when (trigger) {
                "navigation" -> visits.diagnose(
                    PaymentPage(PaymentApps.ALIPAY, 3, alipayLauncherActivity, listOf("首页"), editable = false),
                    nowMs = baseTime + 601_000L,
                )

                "beginVisit" -> visits.beginVisit(PaymentApps.ALIPAY)

                "resetKeyword" -> visits.diagnose(
                    PaymentPage(PaymentApps.ALIPAY, 3, retainedAlipayActivity, listOf(keyword), editable = false),
                    nowMs = baseTime + 601_000L,
                )

                "editable" -> visits.diagnose(
                    PaymentPage(PaymentApps.ALIPAY, 3, retainedAlipayActivity, listOf("金额"), editable = true),
                    nowMs = baseTime + 601_000L,
                )
            }

            val afterReset = visits.detect(
                alipaySuccessPage(4, retainedAlipayActivity, cents, merchant),
                nowMs = baseTime + 602_000L,
            ).shouldNotBeNull()
            afterReset.eventIdentity shouldNotBe first.eventIdentity
        }
    }
}
