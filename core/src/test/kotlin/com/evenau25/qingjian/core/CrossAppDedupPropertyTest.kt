/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.text.Normalizer
import java.time.Instant

class CrossAppDedupPropertyTest {
    private val baseTime = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()

    private val merchantProviderArb = Arb.element(
        "meituan",
        "meituan_waimai",
        "dianping",
        "taobao",
        PaymentApps.MEITUAN,
        PaymentApps.MEITUAN_WAIMAI,
        PaymentApps.DIANPING,
        PaymentApps.TAOBAO,
    )

    private val walletProviderArb = Arb.element(
        "wechat",
        "alipay",
        PaymentApps.WECHAT,
        PaymentApps.ALIPAY,
    )

    private val genericWalletMerchantArb = Arb.of(
        "美团平台商户",
        "美团点评",
        "美团外卖",
        "北京三快在线科技有限公司",
        "上海汉涛信息咨询有限公司",
        "大众点评商户",
        "淘宝平台商户",
        "浙江淘宝网络有限公司",
        "微信支付",
        "支付宝支出",
    )

    @Test
    fun `BUG-CORE-20 suppresses duplicate within 120s window and safely enriches only generic external merchant`() = runBugProperty(
        bugId = "BUG-CORE-20",
        testName = "cross_app_120s_window_and_merchant_enrichment",
    ) { config ->
        val deltaArb = Arb.long(0L..200_000L).withEdgecases(
            0L, 1_000L, 45_000L, 119_999L, 120_000L, 120_001L, 180_000L, 200_000L,
        )

        checkAll(
            config,
            merchantProviderArb,
            walletProviderArb,
            SyntheticArbs.positiveCents(Money.MAX_CENTS),
            deltaArb,
            Arb.boolean(),
            genericWalletMerchantArb,
            SyntheticArbs.syntheticBranchStore(),
        ) { merchantApp, walletApp, amount, absDelta, incomingAfter, genericMerchant, realStore ->
            val incomingTime = if (incomingAfter) baseTime + absDelta else baseTime - absDelta
            val externalGeneric = ConfirmedExternalPayment(
                txId = 7001L,
                provider = walletApp,
                amountCents = amount,
                occurredAtMs = baseTime,
                merchant = genericMerchant,
                direction = Direction.EXPENSE,
            )
            val incoming = IncomingPostCashierDetection(
                provider = merchantApp,
                amountCents = amount,
                occurredAtMs = incomingTime,
                merchant = realStore,
                direction = Direction.EXPENSE,
                isInternalWalletPayment = false,
            )

            val decision = CrossAppDedupCoordinator.evaluate(incoming, listOf(externalGeneric))
            if (absDelta <= CrossAppDedupCoordinator.CROSS_APP_DEDUP_WINDOW_MS) {
                val suppressed = decision.shouldBeInstanceOf<CrossAppDedupDecision.SuppressDuplicate>()
                suppressed.existingTxId shouldBe 7001L
                suppressed.enrichedMerchantIfBetter shouldBe Normalizer.normalize(realStore, Normalizer.Form.NFKC)

                // If existing wallet merchant is ALREADY specific (non-generic), MUST NOT overwrite it.
                val externalSpecific = externalGeneric.copy(txId = 7002L, merchant = "星澜咖啡馆(高新店)")
                val keepSpecific = CrossAppDedupCoordinator.evaluate(incoming, listOf(externalSpecific))
                    .shouldBeInstanceOf<CrossAppDedupDecision.SuppressDuplicate>()
                keepSpecific.existingTxId shouldBe 7002L
                keepSpecific.enrichedMerchantIfBetter.shouldBeNull()

                // If incoming merchant is ALSO generic, MUST NOT propose enrichment.
                val incomingGeneric = incoming.copy(merchant = genericMerchant)
                val noEnrich = CrossAppDedupCoordinator.evaluate(incomingGeneric, listOf(externalGeneric))
                    .shouldBeInstanceOf<CrossAppDedupDecision.SuppressDuplicate>()
                noEnrich.existingTxId shouldBe 7001L
                noEnrich.enrichedMerchantIfBetter.shouldBeNull()
            } else {
                decision shouldBe CrossAppDedupDecision.AllowNew
            }
        }
    }

    @Test
    fun `BUG-CORE-20 different amount internal wallet payment income or non-post-cashier app always books independently`() = runBugProperty(
        bugId = "BUG-CORE-20",
        testName = "cross_app_non_duplicate_conditions_allow_new",
    ) { config ->
        checkAll(
            config,
            merchantProviderArb,
            walletProviderArb,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.syntheticBranchStore(),
        ) { merchantApp, walletApp, amount, realStore ->
            val external = ConfirmedExternalPayment(
                txId = 8001L,
                provider = walletApp,
                amountCents = amount,
                occurredAtMs = baseTime,
                merchant = "美团平台商户",
                direction = Direction.EXPENSE,
            )
            val baseIncoming = IncomingPostCashierDetection(
                provider = merchantApp,
                amountCents = amount,
                occurredAtMs = baseTime + 5_000L,
                merchant = realStore,
                direction = Direction.EXPENSE,
                isInternalWalletPayment = false,
            )

            // Different amount -> AllowNew
            CrossAppDedupCoordinator.evaluate(baseIncoming.copy(amountCents = amount + 1L), external) shouldBe
                CrossAppDedupDecision.AllowNew

            // Paid with internal Meituan wallet/pay -> AllowNew (independent transaction)
            CrossAppDedupCoordinator.evaluate(baseIncoming.copy(isInternalWalletPayment = true), external) shouldBe
                CrossAppDedupDecision.AllowNew

            // Income direction -> AllowNew
            CrossAppDedupCoordinator.evaluate(baseIncoming.copy(direction = Direction.INCOME), external) shouldBe
                CrossAppDedupDecision.AllowNew
            CrossAppDedupCoordinator.evaluate(baseIncoming, external.copy(direction = Direction.INCOME)) shouldBe
                CrossAppDedupDecision.AllowNew

            // Non-post-cashier incoming provider (e.g. direct wechat/alipay) -> AllowNew
            CrossAppDedupCoordinator.evaluate(baseIncoming.copy(provider = walletApp), external) shouldBe
                CrossAppDedupDecision.AllowNew

            // Closest-in-time external candidate wins deterministically.
            val farther = external.copy(txId = 8002L, occurredAtMs = baseTime - 50_000L)
            val closer = external.copy(txId = 8003L, occurredAtMs = baseTime + 4_000L)
            val chosen = CrossAppDedupCoordinator.evaluate(baseIncoming, listOf(farther, closer))
                .shouldBeInstanceOf<CrossAppDedupDecision.SuppressDuplicate>()
            chosen.existingTxId shouldBe 8003L
        }
    }
}
