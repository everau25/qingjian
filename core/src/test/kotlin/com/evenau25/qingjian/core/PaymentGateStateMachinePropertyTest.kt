/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

class PaymentGateStateMachinePropertyTest {

    private sealed interface GateOp {
        data class Observe(val slot: Int) : GateOp
        data class Claim(val slot: Int) : GateOp
        data class Release(val slot: Int) : GateOp
        data object ObserveNull : GateOp
        data object Reset : GateOp
    }

    @Test
    fun `BUG-CORE-16 60-step stateful PBT matches LinkedHashSet reference model exactly`() = runBugProperty(
        bugId = "BUG-CORE-16",
        testName = "payment_gate_60_step_state_machine",
    ) { config ->
        val slotCount = 6
        val matches = (0 until slotCount).map { idx ->
            PaymentMatch(
                signature = "sig-$idx",
                transactionId = "TX000000000000000$idx",
                packageName = PaymentApps.WECHAT,
                windowId = idx + 1,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                eventIdentity = "ev-$idx",
                direction = Direction.EXPENSE,
            )
        }
        val opArb: Arb<GateOp> = Arb.bind(Arb.int(0..9), Arb.int(0 until slotCount)) { kind, slot ->
            when (kind) {
                0, 1, 2 -> GateOp.Observe(slot)
                3, 4, 5 -> GateOp.Claim(slot)
                6, 7 -> GateOp.Release(slot)
                8 -> GateOp.ObserveNull
                else -> GateOp.Reset
            }
        }

        checkAll(config, Arb.list(opArb, 1..60)) { ops ->
            val gate = PaymentGate()
            var modelCurrent: String? = null
            val modelClaimed = LinkedHashSet<String>()

            for (op in ops) {
                when (op) {
                    is GateOp.Observe -> {
                        val m = matches[op.slot]
                        modelCurrent = m.eventIdentity
                        val expected = m.eventIdentity !in modelClaimed
                        gate.observe(m) shouldBe expected
                    }
                    is GateOp.Claim -> {
                        val m = matches[op.slot]
                        val expected = if (modelCurrent != m.eventIdentity || m.eventIdentity in modelClaimed) {
                            false
                        } else {
                            modelClaimed += m.eventIdentity
                            if (modelClaimed.size > 256) modelClaimed.remove(modelClaimed.first())
                            true
                        }
                        gate.claim(m) shouldBe expected
                    }
                    is GateOp.Release -> {
                        val m = matches[op.slot]
                        modelClaimed.remove(m.eventIdentity)
                        gate.release(m)
                        // Verify releasing m leaves every other claimed identity strictly intact!
                        for (otherIdx in 0 until slotCount) {
                            if (otherIdx == op.slot) continue
                            val other = matches[otherIdx]
                            if (other.eventIdentity in modelClaimed) {
                                // Observe without altering modelCurrent afterwards? Re-sync modelCurrent to keep model exact.
                                modelCurrent = other.eventIdentity
                                gate.observe(other) shouldBe false
                                gate.claim(other) shouldBe false
                            }
                        }
                    }
                    GateOp.ObserveNull -> {
                        modelCurrent = null
                        gate.observe(null) shouldBe false
                    }
                    GateOp.Reset -> {
                        modelCurrent = null
                        modelClaimed.clear()
                        gate.reset()
                    }
                }
            }
        }
    }

    @Test
    fun `BUG-CORE-16 promo banner refresh preserves match signature and eventIdentity preventing double capture`() = runBugProperty(
        bugId = "BUG-CORE-16",
        testName = "promo_refresh_preserves_signature_and_identity",
    ) { config ->
        val promoArb = Arb.of(
            "微信支付有优惠 领2个金币",
            "笔笔攒最高立减5元",
            "点击领取随机红包 3.88元",
            "摇一摇免单活动进行中",
            "花呗分期免息体验",
        )
        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticTxId().withEdgecases("TX31qNa71EcvvPIgGP4U0mj"),
            promoArb,
            promoArb,
        ) { cents, txId, promo1, promo2 ->
            val amt = "¥${Money.format(cents)}"
            // Case 1: With transactionId, promo refresh preserves both signature and eventIdentity.
            val pageWithTx1 = PaymentPage(
                PaymentApps.WECHAT,
                windowId = 50,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = listOf("支付成功", amt, "交易单号：$txId", promo1, "完成"),
            )
            val pageWithTx2 = pageWithTx1.copy(
                texts = listOf("支付成功", amt, "交易单号：$txId", promo2, "完成"),
            )
            val m1 = PaymentPageDetector.detect(pageWithTx1, visitId = "visit-1")
            val m2 = PaymentPageDetector.detect(pageWithTx2, visitId = "visit-1")
            m1.shouldNotBeNull()
            m2.shouldNotBeNull()
            m2.signature shouldBe m1.signature
            m2.eventIdentity shouldBe m1.eventIdentity

            val gate = PaymentGate()
            gate.observe(m1) shouldBe true
            gate.claim(m1) shouldBe true
            gate.observe(m2) shouldBe false
            gate.claim(m2) shouldBe false

            // Case 2: Without transactionId, promo refresh on same visitId still preserves eventIdentity!
            val pageNoTx1 = PaymentPage(
                PaymentApps.WECHAT,
                windowId = 51,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = listOf("支付成功", amt, promo1, "完成"),
            )
            val pageNoTx2 = pageNoTx1.copy(
                texts = listOf("支付成功", amt, promo2, "完成"),
            )
            val n1 = PaymentPageDetector.detect(pageNoTx1, visitId = "visit-2")
            val n2 = PaymentPageDetector.detect(pageNoTx2, visitId = "visit-2")
            n1.shouldNotBeNull()
            n2.shouldNotBeNull()
            n2.eventIdentity shouldBe n1.eventIdentity
            gate.observe(n1) shouldBe true
            gate.claim(n1) shouldBe true
            gate.observe(n2) shouldBe false
        }
    }
}
