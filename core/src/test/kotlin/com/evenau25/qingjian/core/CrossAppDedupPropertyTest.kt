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
                val anchoredAlipayScreen = alipayScreen.copy(
                    cardTail = tailA,
                    bankId = "bank_abc",
                )

                // 1. Anchored Alipay screen (origCents, same bank/tail) -> ABC bank push (actualCents < origCents) within 30s (minute-truncated ts)
                val bankReconciled = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = minuteTruncatedBankOccurredMs,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(anchoredAlipayScreen),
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
                    recentTransactions = listOf(anchoredAlipayScreen),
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
                    recentTransactions = listOf(anchoredAlipayScreen),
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
                    recentTransactions = listOf(anchoredAlipayScreen),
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
                    recentTransactions = listOf(anchoredAlipayScreen.copy(hasExplicitNonBankMethod = true)),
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
                    recentTransactions = listOf(anchoredAlipayScreen.copy(alreadyBankConfirmed = true)),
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
                    recentTransactions = listOf(anchoredAlipayScreen.copy(hasLinkedRefunds = true)),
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
                    recentTransactions = listOf(anchoredAlipayScreen, exactMatch),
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

    @Test
    fun `P0-1 same-amount cross-source guardrails block conflicting merchants non-bank methods bank conflicts cross-wallets and double bank confirms`() =
        runBugProperty(
            bugId = "P0-1",
            testName = "same_amount_cross_source_five_guardrails",
        ) { config ->
            val centsArb = SyntheticArbs.realisticBillCents().withEdgecases(1_500L, 2_000L)
            val tailArb = Arb.int(1000..9999)
            checkAll(config, centsArb, tailArb) { cents, tailNum ->
                val tailA = tailNum.toString()
                val tailB = ((tailNum % 8999) + 1000).let { if (it == tailNum) ((it + 1) % 8999) + 1000 else it }.toString()

                // 1. Conflicting concrete merchants within 120s (便利店 15元 vs 奶茶店 15元) MUST NOT merge.
                val convenienceStore = ConfirmedExternalPayment(
                    txId = 9501L,
                    provider = "payment_auto:${PaymentApps.WECHAT}",
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = "全家便利店",
                    direction = Direction.EXPENSE,
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:cmb.pb",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 20_000L,
                    incomingMerchant = "喜茶奶茶店",
                    recentTransactions = listOf(convenienceStore),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_cmb",
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 2. Explicit non-bank method (微信零钱/花呗) MUST NOT merge with bank notification,
                //    even with generic merchants and identical amount.
                val explicitWalletCash = ConfirmedExternalPayment(
                    txId = 9502L,
                    provider = "payment_auto:${PaymentApps.WECHAT}",
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = "全家便利店",
                    direction = Direction.EXPENSE,
                    hasExplicitNonBankMethod = true,
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:cmb.pb",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 15_000L,
                    incomingMerchant = "招商银行信用卡消费",
                    recentTransactions = listOf(explicitWalletCash),
                    incomingCardTail = tailA,
                    incomingBankId = "bank_cmb",
                ) shouldBe BankCrossSourceDecision.AllowNew

                // Positive guardrail preservation: same-wallet notify still deduplicates explicit 花呗 screen capture.
                val huabeiScreen = ConfirmedExternalPayment(
                    txId = 9503L,
                    provider = "payment_auto:${PaymentApps.ALIPAY}",
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = "全家便利店",
                    direction = Direction.EXPENSE,
                    hasExplicitNonBankMethod = true,
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:${PaymentApps.ALIPAY}",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 3_000L,
                    incomingMerchant = "支付宝支出",
                    recentTransactions = listOf(huabeiScreen),
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                    .existingTxId shouldBe 9503L

                // 3. Already bank-confirmed transaction MUST NOT merge a second bank notification (same or other card).
                val alreadyConfirmed = ConfirmedExternalPayment(
                    txId = 9504L,
                    provider = "payment_auto:${PaymentApps.ALIPAY}",
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = "全家便利店",
                    direction = Direction.EXPENSE,
                    alreadyBankConfirmed = true,
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 10_000L,
                    incomingMerchant = "中国农业银行消费",
                    recentTransactions = listOf(alreadyConfirmed),
                    incomingCardTail = tailB,
                    incomingBankId = "bank_abc",
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 4. Conflicting bank between screen capture (CMB) and bank notification (ABC) MUST NOT merge.
                val cmbScreen = ConfirmedExternalPayment(
                    txId = 9505L,
                    provider = "payment_auto:${PaymentApps.ALIPAY}",
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = "全家便利店",
                    direction = Direction.EXPENSE,
                    bankId = "bank_cmb",
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 10_000L,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(cmbScreen),
                    incomingBankId = "bank_abc",
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 5. Cross-wallet WeChat <-> Alipay MUST NEVER merge in either direction.
                val wechatScreen = ConfirmedExternalPayment(
                    txId = 9506L,
                    provider = "payment_auto:${PaymentApps.WECHAT}",
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = "微信支出",
                    direction = Direction.EXPENSE,
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:${PaymentApps.ALIPAY}",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = "支付宝支出",
                    recentTransactions = listOf(wechatScreen),
                ) shouldBe BankCrossSourceDecision.AllowNew

                val alipayNotifyExisting = ConfirmedExternalPayment(
                    txId = 9507L,
                    provider = "bank_notify:${PaymentApps.ALIPAY}",
                    amountCents = cents,
                    occurredAtMs = baseTime,
                    merchant = "支付宝支出",
                    direction = Direction.EXPENSE,
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = false,
                    incomingOrigin = "payment_auto:${PaymentApps.WECHAT}",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = cents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = "微信支出",
                    recentTransactions = listOf(alipayNotifyExisting),
                ) shouldBe BankCrossSourceDecision.AllowNew
            }
        }

    @Test
    fun `P0-1 30s forward discount reconciliation rejects unanchored or absurd drops while preserving anchored real discounts`() =
        runBugProperty(
            bugId = "P0-1",
            testName = "forward_discount_strict_anchor_and_absurd_drop_guardrails",
        ) { config ->
            val coffeeCentsArb = Arb.long(2_000L..10_000L).withEdgecases(2_000L, 5_000L)
            val smallDiscountArb = Arb.long(50L..300L).withEdgecases(100L, 106L, 200L)
            val tailArb = Arb.int(1000..9999)

            checkAll(config, coffeeCentsArb, smallDiscountArb, tailArb) { coffeeCents, realDiscount, tailNum ->
                val tail = tailNum.toString()
                val captureMs = baseTime

                // 1. Unanchored 20元 coffee + 25s later unrelated bank SMS 2元 subway MUST NOT reconcile.
                val unanchoredCoffee = ConfirmedExternalPayment(
                    txId = 9601L,
                    provider = "payment_auto:${PaymentApps.WECHAT}",
                    amountCents = coffeeCents,
                    occurredAtMs = captureMs,
                    merchant = "瑞幸咖啡",
                    direction = Direction.EXPENSE,
                    capturedAtMs = captureMs,
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = 200L,
                    incomingOccurredAtMs = captureMs + 25_000L,
                    incomingMerchant = "招商银行信用卡消费",
                    recentTransactions = listOf(unanchoredCoffee),
                    incomingCardTail = tail,
                    incomingBankId = "bank_cmb",
                    incomingReceivedAtMs = captureMs + 25_000L,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 2. Unanchored small-delta (20元 coffee + 25s later unrelated bank SMS 19元) MUST ALSO NOT reconcile.
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = coffeeCents - 100L,
                    incomingOccurredAtMs = captureMs + 25_000L,
                    incomingMerchant = "招商银行信用卡消费",
                    recentTransactions = listOf(unanchoredCoffee),
                    incomingCardTail = tail,
                    incomingBankId = "bank_cmb",
                    incomingReceivedAtMs = captureMs + 25_000L,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 3. Even when anchored by same bank + card tail, an unverified absurd wipeout
                //    (>50% off and >¥5.00 drop, e.g. ¥20 -> ¥2 without explicit discount text) MUST NOT reconcile.
                val anchoredSameBankCoffee = unanchoredCoffee.copy(
                    txId = 9602L,
                    bankId = "bank_abc",
                    cardTail = tail,
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = 200L,
                    incomingOccurredAtMs = captureMs + 25_000L,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(anchoredSameBankCoffee),
                    incomingCardTail = tail,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = captureMs + 25_000L,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 4. Mismatched explicit notification discount (actual + incomingDiscount != existing) MUST NOT reconcile.
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = coffeeCents - 500L,
                    incomingOccurredAtMs = captureMs + 5_000L,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(anchoredSameBankCoffee),
                    incomingCardTail = tail,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = captureMs + 5_000L,
                    incomingDiscountCents = 100L,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 5. Positive regressions: real 30s instant discounts STILL reconcile cleanly when anchored!
                val discountedActual = coffeeCents - realDiscount

                // (5a) WeChat screen + same bank match (bank_abc)
                val sameBankRes = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.android.bankabc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = discountedActual,
                    incomingOccurredAtMs = captureMs + 6_000L,
                    incomingMerchant = "农业银行信用卡消费",
                    recentTransactions = listOf(unanchoredCoffee.copy(txId = 9603L, bankId = "bank_abc")),
                    incomingCardTail = tail,
                    incomingBankId = "bank_abc",
                    incomingReceivedAtMs = captureMs + 6_000L,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                sameBankRes.existingTxId shouldBe 9603L
                sameBankRes.correctedAmountCents shouldBe discountedActual
                sameBankRes.newDiscountCents shouldBe realDiscount

                // (5b) Alipay screen + same card tail match
                val sameTailRes = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = discountedActual,
                    incomingOccurredAtMs = captureMs + 6_000L,
                    incomingMerchant = "招商银行信用卡消费",
                    recentTransactions = listOf(
                        unanchoredCoffee.copy(
                            txId = 9604L,
                            provider = "payment_auto:${PaymentApps.ALIPAY}",
                            cardTail = tail,
                        ),
                    ),
                    incomingCardTail = tail,
                    incomingBankId = "bank_cmb",
                    incomingReceivedAtMs = captureMs + 6_000L,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                sameTailRes.existingTxId shouldBe 9604L
                sameTailRes.correctedAmountCents shouldBe discountedActual
                sameTailRes.newDiscountCents shouldBe realDiscount

                // (5c) UnionPay / bank push with exact explicit discount (even without bank/tail on screen!)
                val explicitDiscountRes = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.unionpay",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = discountedActual,
                    incomingOccurredAtMs = captureMs + 6_000L,
                    incomingMerchant = "云闪付消费",
                    recentTransactions = listOf(unanchoredCoffee),
                    incomingBankId = "bank_unionpay",
                    incomingReceivedAtMs = captureMs + 6_000L,
                    incomingDiscountCents = realDiscount,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                explicitDiscountRes.existingTxId shouldBe 9601L
                explicitDiscountRes.correctedAmountCents shouldBe discountedActual
                explicitDiscountRes.newDiscountCents shouldBe realDiscount

                // (5d) Matching concrete merchant anchor (瑞幸咖啡 on both sides)
                val sameMerchantRes = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:cmb.pb",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = discountedActual,
                    incomingOccurredAtMs = captureMs + 6_000L,
                    incomingMerchant = "瑞幸咖啡(高新店)",
                    recentTransactions = listOf(unanchoredCoffee),
                    incomingCardTail = tail,
                    incomingBankId = "bank_cmb",
                    incomingReceivedAtMs = captureMs + 6_000L,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                sameMerchantRes.existingTxId shouldBe 9601L
                sameMerchantRes.correctedAmountCents shouldBe discountedActual
                sameMerchantRes.newDiscountCents shouldBe realDiscount
            }
        }

    @Test
    fun `P1-4 reverse merchant-first to wallet-second same-amount dedup and regional bank or receipt generic placeholders`() =
        runBugProperty(
            bugId = "P1-4",
            testName = "reverse_merchant_first_dedup_and_generic_regional_or_receipt_placeholders",
        ) { config ->
            val deltaArb = Arb.long(0L..180_000L).withEdgecases(0L, 5_000L, 120_000L, 120_001L, 150_000L)
            val regionalMerchantArb = Arb.of(
                "南京银行储蓄卡消费",
                "杭州银行信用卡消费",
                "成都农商银行储蓄卡入账",
                "广州农商行消费",
                "河北农村商业银行消费",
                "陕西农信入账",
                "农村信用社消费",
                "徽商村镇银行消费",
                "农业银行信用卡退款",
                "微信收款",
                "支付宝收款",
            )
            val discountArb = Arb.long(50L..500L).withEdgecases(100L)

            checkAll(
                config,
                merchantProviderArb,
                walletProviderArb,
                SyntheticArbs.realisticBillCents(),
                deltaArb,
                discountArb,
                regionalMerchantArb,
                SyntheticArbs.syntheticBranchStore(),
            ) { merchantApp, walletApp, amount, absDelta, discount, genericPlaceholder, realStore ->
                // 1. Symmetric reverse same-amount cross-app dedup: Merchant booked FIRST, Wallet arrives SECOND.
                val merchantFirstConcrete = ConfirmedExternalPayment(
                    txId = 9701L,
                    provider = merchantApp,
                    amountCents = amount,
                    occurredAtMs = baseTime,
                    merchant = realStore,
                    direction = Direction.EXPENSE,
                )
                val walletIncomingGeneric = IncomingPostCashierDetection(
                    provider = walletApp,
                    amountCents = amount,
                    occurredAtMs = baseTime + absDelta,
                    merchant = "美团平台商户",
                    direction = Direction.EXPENSE,
                    discountCents = discount,
                )
                val reverseDecision = CrossAppDedupCoordinator.evaluate(walletIncomingGeneric, listOf(merchantFirstConcrete))
                if (absDelta <= CrossAppDedupCoordinator.CROSS_APP_DEDUP_WINDOW_MS) {
                    val suppressed = reverseDecision.shouldBeInstanceOf<CrossAppDedupDecision.SuppressDuplicate>()
                    suppressed.existingTxId shouldBe 9701L
                    suppressed.enrichedMerchantIfBetter.shouldBeNull()
                    suppressed.correctedAmountCents.shouldBeNull()
                    suppressed.enrichedDiscountCents shouldBe discount

                    // When merchant-first had generic placeholder and wallet has real store, enrich merchant.
                    val merchantFirstGeneric = merchantFirstConcrete.copy(txId = 9702L, merchant = "美团外卖")
                    val walletIncomingConcrete = walletIncomingGeneric.copy(merchant = realStore, discountCents = 0L)
                    val enriched = CrossAppDedupCoordinator.evaluate(walletIncomingConcrete, listOf(merchantFirstGeneric))
                        .shouldBeInstanceOf<CrossAppDedupDecision.SuppressDuplicate>()
                    enriched.existingTxId shouldBe 9702L
                    enriched.enrichedMerchantIfBetter shouldBe Normalizer.normalize(realStore, Normalizer.Form.NFKC)
                } else {
                    reverseDecision shouldBe CrossAppDedupDecision.AllowNew
                }

                // Conflicting concrete merchants in reverse order MUST NOT falsely suppress.
                CrossAppDedupCoordinator.evaluate(
                    IncomingPostCashierDetection(
                        provider = walletApp,
                        amountCents = amount,
                        occurredAtMs = baseTime + 5_000L,
                        merchant = "瑞幸咖啡",
                        direction = Direction.EXPENSE,
                    ),
                    listOf(merchantFirstConcrete.copy(merchant = "肯德基")),
                ) shouldBe CrossAppDedupDecision.AllowNew

                // Wallet-after-wallet MUST still AllowNew.
                CrossAppDedupCoordinator.evaluate(
                    walletIncomingGeneric.copy(occurredAtMs = baseTime + 5_000L),
                    listOf(merchantFirstConcrete.copy(provider = walletApp)),
                ) shouldBe CrossAppDedupDecision.AllowNew

                // 2. Regional bank (bank_sms_generic) & wallet receipt placeholders are recognized as generic.
                CrossAppDedupCoordinator.isGenericExternalMerchant(genericPlaceholder).shouldBeTrue()
                CrossAppDedupCoordinator.isGenericExternalMerchant("农行食堂").shouldBeFalse()
                CrossAppDedupCoordinator.isGenericExternalMerchant("南京银行大厦咖啡厅").shouldBeFalse()

                // Regional bank SMS (bank_sms_generic) <-> screen capture merges cleanly & enriches merchant.
                val regionalSmsFirst = ConfirmedExternalPayment(
                    txId = 9703L,
                    provider = "bank_notify:com.oplus.mms",
                    amountCents = amount,
                    occurredAtMs = baseTime,
                    merchant = "南京银行储蓄卡消费",
                    direction = Direction.EXPENSE,
                    bankId = "bank_sms_generic",
                )
                val screenAfterRegionalSms = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = false,
                    incomingOrigin = "payment_auto:${PaymentApps.WECHAT}",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = amount,
                    incomingOccurredAtMs = baseTime + 8_000L,
                    incomingMerchant = realStore,
                    recentTransactions = listOf(regionalSmsFirst),
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                screenAfterRegionalSms.existingTxId shouldBe 9703L
                screenAfterRegionalSms.enrichedMerchantIfBetter shouldBe Normalizer.normalize(realStore, Normalizer.Form.NFKC)

                // Regional bank SMS MUST NOT falsely merge with an explicit different known bank (ABC).
                val abcScreen = ConfirmedExternalPayment(
                    txId = 9704L,
                    provider = "payment_auto:${PaymentApps.ALIPAY}",
                    amountCents = amount,
                    occurredAtMs = baseTime,
                    merchant = realStore,
                    direction = Direction.EXPENSE,
                    bankId = "bank_abc",
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = amount,
                    incomingOccurredAtMs = baseTime + 8_000L,
                    incomingMerchant = "南京银行储蓄卡消费",
                    recentTransactions = listOf(abcScreen),
                    incomingBankId = "bank_sms_generic",
                ) shouldBe BankCrossSourceDecision.AllowNew

                // Wallet receipt placeholder ("微信收款" / "支付宝收款") merges with concrete payer screen capture.
                val receiptFirst = ConfirmedExternalPayment(
                    txId = 9705L,
                    provider = "bank_notify:${PaymentApps.ALIPAY}",
                    amountCents = amount,
                    occurredAtMs = baseTime,
                    merchant = "支付宝收款",
                    direction = Direction.INCOME,
                )
                val screenAfterReceipt = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = false,
                    incomingOrigin = "payment_auto:${PaymentApps.ALIPAY}",
                    incomingDirection = Direction.INCOME,
                    incomingAmountCents = amount,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = realStore,
                    recentTransactions = listOf(receiptFirst),
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                screenAfterReceipt.existingTxId shouldBe 9705L
                screenAfterReceipt.enrichedMerchantIfBetter shouldBe Normalizer.normalize(realStore, Normalizer.Form.NFKC)
            }
        }

    @Test
    fun `A04 bankConfirmed is true iff either side is bank tier across equal-amount and 30s forward discount merges`() =
        runBugProperty(
            bugId = "A04",
            testName = "bank_confirmed_flag_equal_amount_and_forward_discount",
        ) { config ->
            val walletPkgArb = Arb.element(PaymentApps.ALIPAY, PaymentApps.WECHAT)
            val bankSourceArb = Arb.element(
                Triple("bank_notify:com.icbc", "bank_icbc", "工商银行消费"),
                Triple("bank_notify:cmb.pb", "bank_cmb", "招商银行信用卡消费"),
                Triple("bank_notify:com.oplus.mms", "bank_icbc", "中国工商银行消费"),
            )
            val origCentsArb = Arb.long(500L..100_000L).withEdgecases(1_500L, 2_850L)
            val discountCentsArb = Arb.long(1L..250L).withEdgecases(106L)
            val tailArb = Arb.int(1000..9999)

            checkAll(
                config,
                walletPkgArb,
                bankSourceArb,
                origCentsArb,
                discountCentsArb,
                tailArb,
                SyntheticArbs.syntheticBranchStore(),
            ) { walletPkg, bankTriple, origCents, discountCents, tailNum, realStore ->
                val (bankOrigin, bankId, bankMerchant) = bankTriple
                val tail = tailNum.toString()
                val actualCents = origCents - discountCents
                val screenOrigin = "payment_auto:$walletPkg"
                val walletNotifyOrigin = "bank_notify:$walletPkg"
                val walletGenericMerchant = if (walletPkg == PaymentApps.ALIPAY) "支付宝支出" else "微信支出"

                val screenExisting = ConfirmedExternalPayment(
                    txId = 9801L,
                    provider = screenOrigin,
                    amountCents = origCents,
                    occurredAtMs = baseTime,
                    merchant = realStore,
                    direction = Direction.EXPENSE,
                    capturedAtMs = baseTime,
                )
                val walletNotifyExisting = ConfirmedExternalPayment(
                    txId = 9802L,
                    provider = walletNotifyOrigin,
                    amountCents = origCents,
                    occurredAtMs = baseTime,
                    merchant = walletGenericMerchant,
                    direction = Direction.EXPENSE,
                    capturedAtMs = baseTime,
                )
                val bankExisting = ConfirmedExternalPayment(
                    txId = 9803L,
                    provider = bankOrigin,
                    amountCents = origCents,
                    occurredAtMs = baseTime,
                    merchant = bankMerchant,
                    direction = Direction.EXPENSE,
                    cardTail = tail,
                    bankId = bankId,
                    capturedAtMs = baseTime,
                )

                // 1. SCREEN_CAPTURE <-> WALLET_NOTIFY (both orders) => bankConfirmed == false
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = walletNotifyOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = origCents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = walletGenericMerchant,
                    recentTransactions = listOf(screenExisting),
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                    .bankConfirmed.shouldBeFalse()

                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = false,
                    incomingOrigin = screenOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = origCents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = realStore,
                    recentTransactions = listOf(walletNotifyExisting),
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                    .bankConfirmed.shouldBeFalse()

                // 2. 30s forward discount SCREEN_CAPTURE -> same-wallet WALLET_NOTIFY => bankConfirmed == false
                val walletDiscountMerge = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = walletNotifyOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = baseTime + 6_000L,
                    incomingMerchant = walletGenericMerchant,
                    recentTransactions = listOf(screenExisting),
                    incomingReceivedAtMs = baseTime + 6_000L,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                walletDiscountMerge.correctedAmountCents shouldBe actualCents
                walletDiscountMerge.bankConfirmed.shouldBeFalse()

                // 3. Any equal-amount merge with BANK_APP or BANK_SMS on either side => bankConfirmed == true
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = bankOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = origCents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = bankMerchant,
                    recentTransactions = listOf(screenExisting),
                    incomingCardTail = tail,
                    incomingBankId = bankId,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                    .bankConfirmed.shouldBeTrue()

                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = false,
                    incomingOrigin = screenOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = origCents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = realStore,
                    recentTransactions = listOf(bankExisting),
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                    .bankConfirmed.shouldBeTrue()

                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = bankOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = origCents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = bankMerchant,
                    recentTransactions = listOf(walletNotifyExisting),
                    incomingCardTail = tail,
                    incomingBankId = bankId,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                    .bankConfirmed.shouldBeTrue()

                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = walletNotifyOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = origCents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = walletGenericMerchant,
                    recentTransactions = listOf(bankExisting),
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                    .bankConfirmed.shouldBeTrue()

                // 4. BANK_APP <-> BANK_SMS (both orders) => bankConfirmed == true
                val bankAppExisting = ConfirmedExternalPayment(
                    txId = 9804L,
                    provider = "bank_notify:com.icbc",
                    amountCents = origCents,
                    occurredAtMs = baseTime,
                    merchant = "工商银行消费",
                    direction = Direction.EXPENSE,
                    cardTail = tail,
                    bankId = "bank_icbc",
                )
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = origCents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = "中国工商银行消费",
                    recentTransactions = listOf(bankAppExisting),
                    incomingCardTail = tail,
                    incomingBankId = "bank_icbc",
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                    .bankConfirmed.shouldBeTrue()

                val bankSmsExisting = bankAppExisting.copy(txId = 9805L, provider = "bank_notify:com.oplus.mms")
                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.icbc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = origCents,
                    incomingOccurredAtMs = baseTime + 5_000L,
                    incomingMerchant = "工商银行消费",
                    recentTransactions = listOf(bankSmsExisting),
                    incomingCardTail = tail,
                    incomingBankId = "bank_icbc",
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                    .bankConfirmed.shouldBeTrue()

                // 5. 30s forward discount from BANK_APP or BANK_SMS onto anchored screen/wallet => bankConfirmed == true
                val anchoredScreen = screenExisting.copy(cardTail = tail, bankId = bankId)
                val bankDiscountScreen = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = bankOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = baseTime + 6_000L,
                    incomingMerchant = bankMerchant,
                    recentTransactions = listOf(anchoredScreen),
                    incomingCardTail = tail,
                    incomingBankId = bankId,
                    incomingReceivedAtMs = baseTime + 6_000L,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                bankDiscountScreen.correctedAmountCents shouldBe actualCents
                bankDiscountScreen.bankConfirmed.shouldBeTrue()

                val anchoredWallet = walletNotifyExisting.copy(cardTail = tail, bankId = bankId)
                val bankDiscountWallet = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = bankOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = actualCents,
                    incomingOccurredAtMs = baseTime + 6_000L,
                    incomingMerchant = bankMerchant,
                    recentTransactions = listOf(anchoredWallet),
                    incomingCardTail = tail,
                    incomingBankId = bankId,
                    incomingReceivedAtMs = baseTime + 6_000L,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                bankDiscountWallet.correctedAmountCents shouldBe actualCents
                bankDiscountWallet.bankConfirmed.shouldBeTrue()
            }
        }

    @Test
    fun `A07 incoming explicit non-bank method blocks bank-tier merges while preserving wallet-notify and bank-app-sms dedup`() =
        runBugProperty(
            bugId = "A07",
            testName = "incoming_explicit_non_bank_method_guardrail",
        ) { config ->
            val walletPkgArb = Arb.element(PaymentApps.ALIPAY, PaymentApps.WECHAT)
            val bankOriginArb = Arb.element("bank_notify:com.icbc", "bank_notify:com.oplus.mms")
            val tailArb = Arb.int(1000..9999)

            checkAll(
                config,
                walletPkgArb,
                bankOriginArb,
                SyntheticArbs.realisticBillCents(),
                tailArb,
                SyntheticArbs.syntheticBranchStore(),
            ) { walletPkg, bankOrigin, amountCents, tailNum, realStore ->
                val tail = tailNum.toString()
                val screenOrigin = "payment_auto:$walletPkg"
                val walletNotifyOrigin = "bank_notify:$walletPkg"
                val walletGenericMerchant = if (walletPkg == PaymentApps.ALIPAY) "支付宝支出" else "微信支出"

                val bankExisting = ConfirmedExternalPayment(
                    txId = 9901L,
                    provider = bankOrigin,
                    amountCents = amountCents,
                    occurredAtMs = baseTime,
                    merchant = "工商银行消费",
                    direction = Direction.EXPENSE,
                    cardTail = tail,
                    bankId = "bank_icbc",
                )

                // 1. Existing BANK_APP or BANK_SMS + incomingHasExplicitNonBankMethod = true => AllowNew at 0s, 119s, 121s
                for (deltaMs in listOf(0L, 119_000L, 121_000L)) {
                    CrossAppDedupCoordinator.evaluateBankCrossSource(
                        incomingIsBankNotification = false,
                        incomingOrigin = screenOrigin,
                        incomingDirection = Direction.EXPENSE,
                        incomingAmountCents = amountCents,
                        incomingOccurredAtMs = baseTime + deltaMs,
                        incomingMerchant = realStore,
                        recentTransactions = listOf(bankExisting),
                        incomingHasExplicitNonBankMethod = true,
                    ) shouldBe BankCrossSourceDecision.AllowNew

                    CrossAppDedupCoordinator.evaluateBankCrossSource(
                        incomingIsBankNotification = true,
                        incomingOrigin = walletNotifyOrigin,
                        incomingDirection = Direction.EXPENSE,
                        incomingAmountCents = amountCents,
                        incomingOccurredAtMs = baseTime + deltaMs,
                        incomingMerchant = walletGenericMerchant,
                        recentTransactions = listOf(bankExisting),
                        incomingHasExplicitNonBankMethod = true,
                    ) shouldBe BankCrossSourceDecision.AllowNew
                }

                // 2. incomingHasExplicitNonBankMethod = false => MergeIntoExisting at 119s, AllowNew at 121s
                val boundCardAt119s = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = false,
                    incomingOrigin = screenOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = amountCents,
                    incomingOccurredAtMs = baseTime + 119_000L,
                    incomingMerchant = realStore,
                    recentTransactions = listOf(bankExisting),
                    incomingHasExplicitNonBankMethod = false,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                boundCardAt119s.existingTxId shouldBe 9901L
                boundCardAt119s.bankConfirmed.shouldBeTrue()

                CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = false,
                    incomingOrigin = screenOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = amountCents,
                    incomingOccurredAtMs = baseTime + 121_000L,
                    incomingMerchant = realStore,
                    recentTransactions = listOf(bankExisting),
                    incomingHasExplicitNonBankMethod = false,
                ) shouldBe BankCrossSourceDecision.AllowNew

                // 3. Non-bank pair SCREEN_CAPTURE <-> WALLET_NOTIFY STILL merges even with explicit non-bank method
                val walletExisting = ConfirmedExternalPayment(
                    txId = 9902L,
                    provider = walletNotifyOrigin,
                    amountCents = amountCents,
                    occurredAtMs = baseTime,
                    merchant = walletGenericMerchant,
                    direction = Direction.EXPENSE,
                    hasExplicitNonBankMethod = true,
                )
                val screenAfterWallet = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = false,
                    incomingOrigin = screenOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = amountCents,
                    incomingOccurredAtMs = baseTime + 119_000L,
                    incomingMerchant = realStore,
                    recentTransactions = listOf(walletExisting),
                    incomingHasExplicitNonBankMethod = true,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                screenAfterWallet.existingTxId shouldBe 9902L
                screenAfterWallet.bankConfirmed.shouldBeFalse()

                val screenExisting = ConfirmedExternalPayment(
                    txId = 9903L,
                    provider = screenOrigin,
                    amountCents = amountCents,
                    occurredAtMs = baseTime,
                    merchant = realStore,
                    direction = Direction.EXPENSE,
                    hasExplicitNonBankMethod = true,
                )
                val walletAfterScreen = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = walletNotifyOrigin,
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = amountCents,
                    incomingOccurredAtMs = baseTime + 119_000L,
                    incomingMerchant = walletGenericMerchant,
                    recentTransactions = listOf(screenExisting),
                    incomingHasExplicitNonBankMethod = true,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                walletAfterScreen.existingTxId shouldBe 9903L
                walletAfterScreen.bankConfirmed.shouldBeFalse()

                // 4. BANK_APP <-> BANK_SMS STILL merges even if either or both carry hasExplicitNonBankMethod = true
                val bankAppWithMention = ConfirmedExternalPayment(
                    txId = 9904L,
                    provider = "bank_notify:com.icbc",
                    amountCents = amountCents,
                    occurredAtMs = baseTime,
                    merchant = "工商银行消费",
                    direction = Direction.EXPENSE,
                    cardTail = tail,
                    bankId = "bank_icbc",
                    hasExplicitNonBankMethod = true,
                )
                val smsAfterApp = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.oplus.mms",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = amountCents,
                    incomingOccurredAtMs = baseTime + 119_000L,
                    incomingMerchant = "中国工商银行消费",
                    recentTransactions = listOf(bankAppWithMention),
                    incomingCardTail = tail,
                    incomingBankId = "bank_icbc",
                    incomingHasExplicitNonBankMethod = true,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                smsAfterApp.existingTxId shouldBe 9904L
                smsAfterApp.bankConfirmed.shouldBeTrue()

                val bankSmsWithMention = bankAppWithMention.copy(txId = 9905L, provider = "bank_notify:com.oplus.mms")
                val appAfterSms = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = true,
                    incomingOrigin = "bank_notify:com.icbc",
                    incomingDirection = Direction.EXPENSE,
                    incomingAmountCents = amountCents,
                    incomingOccurredAtMs = baseTime + 119_000L,
                    incomingMerchant = "工商银行消费",
                    recentTransactions = listOf(bankSmsWithMention),
                    incomingCardTail = tail,
                    incomingBankId = "bank_icbc",
                    incomingHasExplicitNonBankMethod = true,
                ).shouldBeInstanceOf<BankCrossSourceDecision.MergeIntoExisting>()
                appAfterSms.existingTxId shouldBe 9905L
                appAfterSms.bankConfirmed.shouldBeTrue()
            }
        }

    @Test
    fun `A07 SubChannelResolver hasExplicitNonBankMethod detects balance and sub-channels while ignoring default wallets cards and promos`() =
        runBugProperty(
            bugId = "A07",
            testName = "sub_channel_resolver_has_explicit_non_bank_method",
        ) { config ->
            val positiveRowArb = Arb.element(
                "付款方式：余额",
                "支付方式：零钱",
                "付款方式：花呗",
                "付款方式：余额宝",
                "付款方式\n余额",
                "支付方式\n零钱",
                "支付方式：零钱通",
                "付款方式：微信分付",
                "付款方式：京东白条",
                "付款方式：美团月付",
                "付款方式：抖音月付",
            )
            val negativeRowArb = Arb.element(
                "付款方式：支付宝",
                "支付方式：微信支付",
                "付款方式：建设银行储蓄卡(1234)",
                "支付成功",
                "花呗立减5元",
                "余额不足请充值",
                "账户余额：888.00元",
            )

            checkAll(config, positiveRowArb, negativeRowArb) { positiveRow, negativeRow ->
                SubChannelResolver.hasExplicitNonBankMethod(positiveRow).shouldBeTrue()
                SubChannelResolver.hasExplicitNonBankMethod("支付成功\n瑞幸咖啡\n¥20.00\n$positiveRow").shouldBeTrue()

                SubChannelResolver.hasExplicitNonBankMethod(negativeRow).shouldBeFalse()
                SubChannelResolver.hasExplicitNonBankMethod("支付成功\n瑞幸咖啡\n¥20.00\n$negativeRow").shouldBeFalse()

                // Account metadata SSOT: sub-channel aliases trigger; default wallet names & bank cards do not.
                SubChannelResolver.hasExplicitNonBankMethod("支付成功", accountName = "花呗").shouldBeTrue()
                SubChannelResolver.hasExplicitNonBankMethod("支付成功", accountNote = "余额宝").shouldBeTrue()
                SubChannelResolver.hasExplicitNonBankMethod("支付成功", accountName = "支付宝").shouldBeFalse()
                SubChannelResolver.hasExplicitNonBankMethod("支付成功", accountName = "微信零钱").shouldBeFalse()
                SubChannelResolver.hasExplicitNonBankMethod("支付成功", accountName = "建设银行储蓄卡(1234)").shouldBeFalse()
            }
        }
}
