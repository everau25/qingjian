/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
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
        "pinduoduo",
        "jd",
        "douyin",
        PaymentApps.MEITUAN,
        PaymentApps.MEITUAN_WAIMAI,
        PaymentApps.DIANPING,
        PaymentApps.TAOBAO,
        PaymentApps.PINDUODUO,
        PaymentApps.JD,
        PaymentApps.DOUYIN,
        PaymentApps.DOUYIN_MALL,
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
        "拼多多消费",
        "上海寻梦信息技术有限公司",
        "京东消费",
        "北京京东世纪信息技术有限公司",
        "抖音商城消费",
        "武汉合众易宝科技有限公司",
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

    @Test
    fun `BUG-015 cross-channel bank notifications merge wallet+bank and bankApp+SMS while protecting distinct cards and windows`() =
        runBugProperty(
            bugId = "BUG-015",
            testName = "bank_cross_source_channel_pairs_and_card_tail_guardrails",
        ) { config ->
            val walletOriginArb = Arb.element(
                "bank_notify:${PaymentApps.ALIPAY}",
                "bank_notify:${PaymentApps.WECHAT}",
            )
            val deltaArb = Arb.long(-120_000L..120_000L).withEdgecases(-120_000L, -1_000L, 0L, 5_000L, 120_000L)
            val tailArb = Arb.int(1000..9999)

            checkAll(
                config,
                walletOriginArb,
                SyntheticArbs.realisticBillCents(),
                deltaArb,
                tailArb,
                SyntheticArbs.syntheticBranchStore(),
            ) { walletOrigin, cents, deltaMs, tailNum, realStore ->
                val tailA = tailNum.toString()
                val tailB = ((tailNum % 8999) + 1000).let { if (it == tailNum) ((it + 1) % 8999) + 1000 else it }.toString()

                // 1. Wallet notification first -> CMB bank app notification within 120s => merge + upgrade account, preserve real merchant
                val walletExisting = ConfirmedExternalPayment(
                    txId = 9101L,
                    provider = walletOrigin,
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = realStore,
                    direction = Direction.EXPENSE,
                )
                val bankAfterWallet = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:cmb.pb",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + deltaMs,
                    incomingMerchant = "招商银行信用卡消费",
                    recentTransactions = listOf(walletExisting),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_cmb",
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                bankAfterWallet.existingTxId shouldBe 9101L
                bankAfterWallet.upgradeAccountFromIncoming.shouldBeTrue()
                bankAfterWallet.silent.shouldBeTrue()
                bankAfterWallet.enrichedMerchantIfBetter.shouldBeNull()

                // 2. CMB bank app first -> Wallet notification within 120s => merge + enrich generic merchant, do NOT downgrade account
                val bankExisting = ConfirmedExternalPayment(
                    txId = 9102L,
                    provider = "bank_notify:cmb.pb",
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = "招商银行信用卡消费",
                    direction = Direction.EXPENSE,
                    cardTail = tailA,
                    bankId = "bank_cmb",
                )
                val walletAfterBank = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = walletOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + deltaMs,
                    incomingMerchant = realStore,
                    recentTransactions = listOf(bankExisting),
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                walletAfterBank.existingTxId shouldBe 9102L
                walletAfterBank.upgradeAccountFromIncoming.shouldBeFalse()
                walletAfterBank.silent.shouldBeTrue()
                walletAfterBank.enrichedMerchantIfBetter.shouldNotBeNull()

                // 3. ABC bank app + ABC bank SMS (same bank, same tail) within 120s => merge cleanly
                val abcAppExisting = ConfirmedExternalPayment(
                    txId = 9103L,
                    provider = "bank_notify:com.android.bankabc",
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = "农业银行储蓄卡消费",
                    direction = Direction.EXPENSE,
                    cardTail = tailA,
                    bankId = "bank_abc",
                )
                val abcSmsAfterApp = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + deltaMs,
                    incomingMerchant = "中国农业银行消费",
                    recentTransactions = listOf(abcAppExisting),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                abcSmsAfterApp.existingTxId shouldBe 9103L
                abcSmsAfterApp.silent.shouldBeTrue()

                // 4. Distinct explicit card tails MUST NEVER merge (even wallet+bank or app+SMS)
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 2_000L,
                    incomingMerchant = "中国农业银行消费",
                    recentTransactions = listOf(abcAppExisting),
                    incomingCardTail = tailB,
                    incomingBankId = "bank_abc",
                ) shouldBe BankCrossSourceDecision.AllowNew

                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = walletOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 2_000L,
                    incomingMerchant = realStore,
                    recentTransactions = listOf(bankExisting),
                    incomingCardTail = tailB,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 5. Different bank app vs different bank SMS MUST NEVER merge
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 2_000L,
                    incomingMerchant = "招商银行信用卡消费",
                    recentTransactions = listOf(abcAppExisting),
                    incomingBankId = "bank_cmb",
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 6. Beyond 120s window MUST NEVER merge
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:cmb.pb",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 120_001L,
                    incomingMerchant = "招商银行信用卡消费",
                    recentTransactions = listOf(walletExisting),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_cmb",
                ) shouldBe BankCrossSourceDecision.AllowNew
            }
        }

    @Test
    fun `BUG-NFC-DISCOUNT-01 30s bank and same-wallet discount reconciliation with strict anti-false-merge guardrails`() =
        runBugProperty(
            bugId = "BUG-NFC-DISCOUNT-01",
            testName = "discount_reconciliation_30s_and_guardrails",
        ) { config ->
            checkAll(
                config,
                Arb.long(300L..100_000L),
                Arb.long(1L..250L),
                Arb.long(500L..29_000L),
                Arb.int(1000..9999),
            ) { origCents, discountCents, arrivalDelayMs, tailNum ->
                val actualCents = origCents - discountCents
                val tailA = tailNum.toString()
                val tailB = ((tailNum % 8999) + 1000).let { if (it == tailNum) ((it + 1) % 8999) + 1000 else it }.toString()
                // Simulates real lunch timing: Alipay NFC captured at 12:26:37.723, ABC bank push arrives +arrivalDelayMs
                // with minute-truncated occurredAtMs (12:26:00.000 -> -37.723s earlier than capture!).
                val captureMs = 1_798_259_197_723L
                val minuteTruncatedBankOccurredMs = 1_798_259_160_000L
                val incomingReceivedMs = captureMs + arrivalDelayMs

                val alipayScreen = ConfirmedExternalPayment(
                    txId = 7101L,
                    provider = "payment_auto:${PaymentApps.ALIPAY}",
                    amountCents = origCents,
                    occurredAtMs = captureMs,
                    merchant = "支付宝支出",
                    direction = Direction.EXPENSE,
                    capturedAtMs = captureMs,
                )

                // 1. Alipay screen (origCents) -> ABC bank push (actualCents < origCents) within 30s (minute-truncated ts)
                val bankReconciled = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = minuteTruncatedBankOccurredMs,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = incomingReceivedMs,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                bankReconciled.existingTxId shouldBe 7101L
                bankReconciled.correctedAmountCents shouldBe actualCents
                bankReconciled.originalAmountCents shouldBe origCents
                bankReconciled.upgradeAccountFromIncoming.shouldBeTrue()
                bankReconciled.silent.shouldBeFalse()

                // 2. Alipay screen -> same-wallet Alipay notify (actualCents < origCents) within 30s
                val walletReconciled = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:${PaymentApps.ALIPAY}",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "支付宝支出",
                    recentTransactions = listOf(alipayScreen),
                    incomingReceivedAtMs = incomingReceivedMs,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                walletReconciled.existingTxId shouldBe 7101L
                walletReconciled.correctedAmountCents shouldBe actualCents
                walletReconciled.originalAmountCents shouldBe origCents
                walletReconciled.upgradeAccountFromIncoming.shouldBeFalse()
                walletReconciled.silent.shouldBeFalse()

                // 3. Cross-wallet guard: Alipay screen -> WeChat wallet notify MUST NEVER discount-reconcile
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:${PaymentApps.WECHAT}",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "微信支出",
                    recentTransactions = listOf(alipayScreen),
                    incomingReceivedAtMs = incomingReceivedMs,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 4. Higher incoming amount (not a discount) MUST NEVER merge
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = origCents + 100L,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = incomingReceivedMs,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 5. Beyond 30s discount window MUST NEVER merge
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = captureMs + 30_001L,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = captureMs + 30_001L,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 6. Stale bank timestamp (>65s before capture) MUST NEVER hijack new purchase
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = captureMs - 120_000L,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = incomingReceivedMs,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 7. Explicit non-bank sub-channel (e.g. 花呗/余额宝) MUST NEVER merge with bank card push
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen.copy(hasExplicitNonBankMethod = true)),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = incomingReceivedMs,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 8. Different card tail or different bank MUST NEVER merge
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen.copy(cardTail = tailB, bankId = "bank_abc")),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = incomingReceivedMs,
                ) shouldBe BankCrossSourceDecision.AllowNew

                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen.copy(bankId = "bank_cmb")),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = incomingReceivedMs,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 9. Already bank-confirmed / already discount-reconciled / hasLinkedRefunds MUST NEVER re-reconcile
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen.copy(alreadyBankConfirmed = true)),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = incomingReceivedMs,
                ) shouldBe BankCrossSourceDecision.AllowNew

                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen.copy(hasLinkedRefunds = true)),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = incomingReceivedMs,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 10. Exact-amount match ALWAYS takes priority over discount reconciliation
                val exactMatch = ConfirmedExternalPayment(
                    txId = 7102L,
                    provider = "payment_auto:${PaymentApps.ALIPAY}",
                    amountCents = actualCents,
                    occurredAtMs = captureMs - 5_000L,
                    merchant = "支付宝支出",
                    direction = Direction.EXPENSE,
                    capturedAtMs = captureMs - 5_000L,
                )
                val exactWins = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(alipayScreen, exactMatch),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = incomingReceivedMs,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                exactWins.existingTxId shouldBe 7102L
                exactWins.correctedAmountCents.shouldBeNull()
                exactWins.silent.shouldBeTrue()

                // 11. Strictly one-directional: BANK_APP existing -> smaller SCREEN_CAPTURE incoming MUST NOT reconcile
                val bankExisting = ConfirmedExternalPayment(
                    txId = 7103L,
                    provider = "bank_notify:com.android.bankabc",
                    amountCents = origCents,
                    occurredAtMs = captureMs,
                    merchant = "农业银行信用卡消费",
                    direction = Direction.EXPENSE,
                    cardTail = tailA,
                    bankId = "bank_abc",
                    capturedAtMs = captureMs,
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = false,
                    incomingOrigin = "payment_auto:${PaymentApps.ALIPAY}",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = incomingReceivedMs,
                    incomingMerchant = "支付宝支出",
                    recentTransactions = listOf(bankExisting),
                    incomingReceivedAtMs = incomingReceivedMs,
                ) shouldBe BankCrossSourceDecision.AllowNew
            }
        }
}
