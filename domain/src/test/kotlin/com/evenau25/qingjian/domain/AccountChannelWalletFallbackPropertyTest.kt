/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.usecase.AccountChannelResolver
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
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * Property-based tests for WeChat / Alipay wallet fallback in [AccountChannelResolver]:
 * - Even when `account_channel_defaults` is completely empty (or points to archived/missing IDs),
 *   both screen captures (`payment_auto:*`) and wallet notifications (`bank_notify:*`) resolve
 *   automatically to an active unarchived account by `kind` (`wechat`/`alipay`) or name keyword
 *   (`微信`/`零钱`, `支付宝`), while never hijacking sub-channel accounts (`零钱通`/`分付`/`花呗`/`余额宝`),
 *   never matching archived accounts, and never auto-creating accounts.
 * - Explicit active `account_channel_defaults` bindings (e.g. from JSON restore), 4-digit card
 *   tails, and explicit sub-channels still take strict precedence over wallet fallback.
 */
class AccountChannelWalletFallbackPropertyTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    private enum class MappingState {
        EMPTY_TABLE,
        ARCHIVED_TARGET,
        MISSING_TARGET,
    }

    private enum class WalletAccountSetup {
        ACTIVE_BY_KIND_RENAMED,
        ACTIVE_BY_NAME_KEYWORD,
        KIND_BEATS_NAME_KEYWORD,
        SUBCHANNEL_AND_ARCHIVED_ONLY,
    }

    @Test
    fun `empty or stale channel_defaults auto-routes WeChat and Alipay screenshots and wallet notifications cleanly`() =
        runBugProperty(
            bugId = "WALLET-FALLBACK",
            testName = "empty_or_stale_channel_defaults_routes_wechat_and_alipay_screen_and_notify",
        ) { config ->
            val channelArb = Arb.element(
                PaymentApps.WECHAT to "wechat",
                PaymentApps.ALIPAY to "alipay",
            )
            val mappingArb = Arb.element(MappingState.entries)
            val setupArb = Arb.element(WalletAccountSetup.entries)
            val wechatKeywordNameArb = Arb.element("微信", "微信零钱", "我的零钱", "日常零钱袋")
            val alipayKeywordNameArb = Arb.element("支付宝", "支付宝余额", "日常支付宝")

            checkAll(
                config,
                channelArb,
                mappingArb,
                setupArb,
                Arb.boolean(),
                wechatKeywordNameArb,
                alipayKeywordNameArb,
                SyntheticArbs.realisticBillCents(),
            ) { (pkg, channel), mappingState, setup, isWalletNotify, wxName, aliName, cents ->
                val nowMs = Instant.parse("2026-12-27T02:00:00Z").toEpochMilli()
                val clock = TestClockPort(nowMs, zone)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                db.seedBasicLedgerAndCategories()

                // Distractor accounts that MUST NOT steal wallet routing: cash, bank with "微信/支付宝" in note,
                // and active sub-channel accounts (零钱通/微信分付/支付宝花呗/支付宝余额宝).
                db.seedAccount("acc_cash", "现金", AccountType.ASSET, 50_000L)
                db.accountRepo.upsert(
                    Account(
                        uid = "acc_bank_note",
                        name = "招商储蓄卡",
                        nameNormalized = normalizeAccountName("招商储蓄卡"),
                        accountType = AccountType.ASSET,
                        kind = "bank",
                        note = "已绑定微信和支付宝快捷支付",
                        sortOrder = 0,
                    ),
                )
                db.accountRepo.upsert(
                    Account(
                        uid = "acc_lqt",
                        name = "微信零钱通",
                        nameNormalized = normalizeAccountName("微信零钱通"),
                        accountType = AccountType.ASSET,
                        kind = "invest",
                        sortOrder = 1,
                    ),
                )
                db.accountRepo.upsert(
                    Account(
                        uid = "acc_fenfu",
                        name = "微信分付",
                        nameNormalized = normalizeAccountName("微信分付"),
                        accountType = AccountType.LIABILITY,
                        kind = "credit_card",
                        sortOrder = 2,
                    ),
                )
                db.accountRepo.upsert(
                    Account(
                        uid = "acc_huabei",
                        name = "支付宝花呗",
                        nameNormalized = normalizeAccountName("支付宝花呗"),
                        accountType = AccountType.LIABILITY,
                        kind = "credit_huabei",
                        sortOrder = 3,
                    ),
                )
                db.accountRepo.upsert(
                    Account(
                        uid = "acc_yuebao",
                        name = "支付宝余额宝",
                        nameNormalized = normalizeAccountName("支付宝余额宝"),
                        accountType = AccountType.ASSET,
                        kind = "invest",
                        sortOrder = 4,
                    ),
                )

                // Archived wallet account must never be picked by fallback.
                val archivedWalletId = db.accountRepo.upsert(
                    Account(
                        uid = "acc_archived_wallet",
                        name = if (channel == "wechat") "旧微信零钱" else "旧支付宝",
                        nameNormalized = normalizeAccountName(if (channel == "wechat") "旧微信零钱" else "旧支付宝"),
                        accountType = AccountType.ASSET,
                        kind = channel,
                        isArchived = true,
                        sortOrder = 0,
                    ),
                )

                when (mappingState) {
                    MappingState.EMPTY_TABLE -> Unit
                    MappingState.ARCHIVED_TARGET -> db.channelDefaultRepo.setChannelDefault(channel, archivedWalletId)
                    MappingState.MISSING_TARGET -> db.channelDefaultRepo.setChannelDefault(channel, 888_888L)
                }

                val keywordName = if (channel == "wechat") wxName else aliName
                val expectedAccountId: Long? = when (setup) {
                    WalletAccountSetup.ACTIVE_BY_KIND_RENAMED -> {
                        db.accountRepo.upsert(
                            Account(
                                uid = "acc_kind_only",
                                name = "日常小金库",
                                nameNormalized = normalizeAccountName("日常小金库"),
                                accountType = AccountType.ASSET,
                                kind = channel,
                                sortOrder = 10,
                            ),
                        )
                    }
                    WalletAccountSetup.ACTIVE_BY_NAME_KEYWORD -> {
                        db.accountRepo.upsert(
                            Account(
                                uid = "acc_name_kw",
                                name = keywordName,
                                nameNormalized = normalizeAccountName(keywordName),
                                accountType = AccountType.ASSET,
                                kind = "ewallet",
                                sortOrder = 10,
                            ),
                        )
                    }
                    WalletAccountSetup.KIND_BEATS_NAME_KEYWORD -> {
                        // Even with worse sortOrder and generic name, explicit kind takes precedence over name keyword.
                        db.accountRepo.upsert(
                            Account(
                                uid = "acc_kw_first",
                                name = keywordName,
                                nameNormalized = normalizeAccountName(keywordName),
                                accountType = AccountType.ASSET,
                                kind = "ewallet",
                                sortOrder = 1,
                            ),
                        )
                        db.accountRepo.upsert(
                            Account(
                                uid = "acc_kind_second",
                                name = "主力钱包",
                                nameNormalized = normalizeAccountName("主力钱包"),
                                accountType = AccountType.ASSET,
                                kind = channel,
                                sortOrder = 20,
                            ),
                        )
                    }
                    WalletAccountSetup.SUBCHANNEL_AND_ARCHIVED_ONLY -> null
                }

                val initialAccountCount = db.accountRepo.getAll(includeArchived = true).size

                val (capture, bill, eventKey) = if (isWalletNotify) {
                    val parsed = if (channel == "wechat") {
                        BankNotificationParser.parse(
                            packageName = PaymentApps.WECHAT,
                            title = "微信支付",
                            body = "微信支付凭证：已支付¥${Money.format(cents)}，商户：星辰便利店",
                            postedAtMs = nowMs,
                            zoneId = zone,
                        ).parsed.shouldNotBeNull()
                    } else {
                        BankNotificationParser.parse(
                            packageName = PaymentApps.ALIPAY,
                            title = "交易提醒",
                            body = "你有一笔${Money.format(cents)}元的支出",
                            postedAtMs = nowMs,
                            zoneId = zone,
                        ).parsed.shouldNotBeNull()
                    }
                    Triple(parsed.toCapture(nowMs), parsed.toParsedBill(), parsed.eventIdentity)
                } else {
                    val screenText = "支付成功\n星辰便利店\n¥${Money.format(cents)}\n完成"
                    val cap = Capture(Source.OCR, "payment_auto:$pkg", screenText, nowMs)
                    val parsedBill = ParsedBill(cents, Direction.EXPENSE, "星辰便利店", "日用购物", nowMs, null, true, "ok")
                    Triple(cap, parsedBill, "wallet-fb:$channel:$mappingState:$setup:$cents")
                }

                val resolved = AccountChannelResolver.resolve(
                    origin = capture.origin,
                    rawText = capture.text,
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                resolved.channel shouldBe channel
                resolved.matchedByCardTail.shouldBeFalse()
                resolved.isSpecificBankCard.shouldBeFalse()
                if (expectedAccountId != null) {
                    resolved.account?.id shouldBe expectedAccountId
                } else {
                    resolved.account.shouldBeNull()
                }

                val prep = fixture.capture.prepareCandidate(
                    capture = capture,
                    bill = bill,
                    eventKey = eventKey,
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                prep.candidate.accountId shouldBe expectedAccountId
                db.accountRepo.getAll(includeArchived = true).size shouldBe initialAccountCount
            }
        }

    @Test
    fun `explicit binding card tail and sub-channel still beat wallet fallback while unmatched tail falls back to wallet`() =
        runBugProperty(
            bugId = "WALLET-FALLBACK",
            testName = "precedence_explicit_binding_card_tail_and_subchannel_over_wallet_fallback",
            iterations = 60,
        ) { config ->
            val walletArb = Arb.element(
                PaymentApps.WECHAT to "wechat",
                PaymentApps.ALIPAY to "alipay",
            )
            checkAll(config, walletArb, Arb.boolean(), SyntheticArbs.realisticBillCents()) { (pkg, channel), isNotify, cents ->
                val db = FakeDomainDatabase()
                val walletAccId = db.accountRepo.upsert(
                    Account(
                        uid = "acc_wallet",
                        name = if (channel == "wechat") "微信零钱" else "支付宝",
                        nameNormalized = normalizeAccountName(if (channel == "wechat") "微信零钱" else "支付宝"),
                        accountType = AccountType.ASSET,
                        kind = channel,
                        sortOrder = 0,
                    ),
                )
                val cardAccId = db.accountRepo.upsert(
                    Account(
                        uid = "acc_cmb_4321",
                        name = "招行信用卡 4321",
                        nameNormalized = normalizeAccountName("招行信用卡 4321"),
                        accountType = AccountType.LIABILITY,
                        kind = "credit_card",
                        sortOrder = 1,
                    ),
                )
                val subAccId = db.accountRepo.upsert(
                    Account(
                        uid = "acc_sub",
                        name = if (channel == "wechat") "零钱通" else "花呗",
                        nameNormalized = normalizeAccountName(if (channel == "wechat") "零钱通" else "花呗"),
                        accountType = if (channel == "wechat") AccountType.ASSET else AccountType.LIABILITY,
                        kind = if (channel == "wechat") "invest" else "credit_huabei",
                        sortOrder = 2,
                    ),
                )
                val customBoundId = db.accountRepo.upsert(
                    Account(
                        uid = "acc_custom_bound",
                        name = "专属结算卡",
                        nameNormalized = normalizeAccountName("专属结算卡"),
                        accountType = AccountType.ASSET,
                        kind = "bank",
                        sortOrder = 3,
                    ),
                )
                val origin = if (isNotify) "bank_notify:$pkg" else "payment_auto:$pkg"

                // 1. With empty channel_defaults: explicit 4-digit card tail still wins over wallet fallback.
                val tailResolved = AccountChannelResolver.resolve(
                    origin = origin,
                    rawText = "支付成功\n¥${Money.format(cents)}\n支付方式：招商银行信用卡(4321)",
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                tailResolved.account?.id shouldBe cardAccId
                tailResolved.matchedByCardTail.shouldBeTrue()
                tailResolved.isSpecificBankCard.shouldBeTrue()

                // 2. With empty channel_defaults: explicit sub-channel (零钱通 / 花呗) still wins over wallet fallback.
                val subText = if (channel == "wechat") {
                    "支付成功\n¥${Money.format(cents)}\n支付方式：零钱通"
                } else {
                    "支付成功\n¥${Money.format(cents)}\n付款方式：花呗"
                }
                val subResolved = AccountChannelResolver.resolve(
                    origin = origin,
                    rawText = subText,
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                subResolved.account?.id shouldBe subAccId
                subResolved.isSpecificBankCard.shouldBeTrue()

                // 3. With empty channel_defaults: wallet notification with unmatched card tail falls back to wallet
                //    while preserving unmatchedCardTail so user sees the tail hint.
                val unmatchedTailResolved = AccountChannelResolver.resolve(
                    origin = "bank_notify:$pkg",
                    rawText = "已支付${Money.format(cents)}元，使用尾号9876支付",
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                unmatchedTailResolved.account?.id shouldBe walletAccId
                unmatchedTailResolved.unmatchedCardTail shouldBe "9876"
                unmatchedTailResolved.isSpecificBankCard.shouldBeFalse()

                // 4. When channel_defaults IS explicitly configured (e.g. restored from JSON backup), it beats fallback.
                db.channelDefaultRepo.setChannelDefault(channel, customBoundId)
                val explicitResolved = AccountChannelResolver.resolve(
                    origin = origin,
                    rawText = "支付成功\n星辰咖啡\n¥${Money.format(cents)}\n完成",
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                explicitResolved.channel shouldBe channel
                explicitResolved.account?.id shouldBe customBoundId
                explicitResolved.isSpecificBankCard.shouldBeFalse()
            }
        }
}
