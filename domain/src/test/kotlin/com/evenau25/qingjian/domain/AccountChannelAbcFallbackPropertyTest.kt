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
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.usecase.AccountChannelResolver
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant

/**
 * Property-based tests for T1 ABC screen-capture bank-name fallback routing (`BUG-T1-ABC`):
 * - When `channelMap["abc"]` is unconfigured (or points to an archived / non-existent account),
 *   ABC app screen captures (`payment_auto:com.android.bankabc`) match the user's active
 *   self-created ABC account (`农业银行` / `农行` / `中国农业银行` / `农行掌银` in name or note)
 *   before falling back to `CHANNEL_DEFAULT`.
 * - When no active ABC account exists (either absent or archived), resolution safely falls back
 *   to `CHANNEL_DEFAULT` with `isSpecificBankCard == false` and NEVER auto-creates any account.
 * - Bare `"农行"` / `"农业银行"` in WeChat/Alipay merchant or memo STILL never hijacks wallet routing
 *   even when an active self-created ABC account exists.
 */
class AccountChannelAbcFallbackPropertyTest {

    private enum class AbcMappingState {
        UNCONFIGURED,
        ARCHIVED_TARGET,
        MISSING_TARGET,
    }

    private enum class AbcUserAccountState {
        ABSENT,
        ARCHIVED_ONLY,
        ACTIVE_BY_NAME,
        ACTIVE_BY_NOTE,
    }

    @Test
    fun `BUG-T1-ABC unconfigured or stale abc channel falls back to active user ABC account or default without auto-creating`() =
        runBugProperty(
            bugId = "BUG-T1-ABC",
            testName = "abc_screen_capture_bank_name_fallback_and_safe_default",
        ) { config ->
            val abcAliasNameArb = Arb.element(
                "农业银行",
                "中国农业银行",
                "农行",
                "农行储蓄卡",
                "农业银行工资卡",
                "农行掌银账户",
            )
            val abcNoteAliasArb = Arb.element(
                "农业银行",
                "农行",
                "中国农业银行工资卡",
                "农行掌银",
            )
            val mappingStateArb = Arb.element(AbcMappingState.entries)
            val userAccStateArb = Arb.element(AbcUserAccountState.entries)

            checkAll(
                config,
                mappingStateArb,
                userAccStateArb,
                abcAliasNameArb,
                abcNoteAliasArb,
                SyntheticArbs.realisticBillCents(),
            ) { mappingState, userAccState, aliasName, noteAlias, cents ->
                val clock = TestClockPort(Instant.parse("2026-12-26T08:30:00Z").toEpochMilli())
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                db.seedBasicLedgerAndCategories()

                val wechat = db.seedAccount("acc_wechat", "微信零钱", AccountType.ASSET, 200_000L)
                val alipay = db.seedAccount("acc_alipay", "支付宝", AccountType.ASSET, 100_000L)
                db.seedAccount("acc_cash", "现金", AccountType.ASSET, 50_000L)
                db.channelDefaultRepo.setChannelDefault("wechat", wechat.id)
                db.channelDefaultRepo.setChannelDefault(AccountChannelResolver.CHANNEL_DEFAULT, wechat.id)
                db.channelDefaultRepo.setChannelDefault("alipay", alipay.id)

                when (mappingState) {
                    AbcMappingState.UNCONFIGURED -> Unit
                    AbcMappingState.ARCHIVED_TARGET -> {
                        val staleArchivedId = db.accountRepo.upsert(
                            Account(
                                uid = "acc_abc_stale",
                                name = "旧卡归档",
                                nameNormalized = normalizeAccountName("旧卡归档"),
                                accountType = AccountType.ASSET,
                                kind = "bank_abc",
                                isArchived = true,
                                sortOrder = 9,
                            ),
                        )
                        db.channelDefaultRepo.setChannelDefault("abc", staleArchivedId)
                    }
                    AbcMappingState.MISSING_TARGET -> {
                        db.channelDefaultRepo.setChannelDefault("abc", 999_999L)
                    }
                }

                val expectedActiveAbcId: Long? = when (userAccState) {
                    AbcUserAccountState.ABSENT -> null
                    AbcUserAccountState.ARCHIVED_ONLY -> {
                        db.accountRepo.upsert(
                            Account(
                                uid = "acc_abc_archived",
                                name = aliasName,
                                nameNormalized = normalizeAccountName(aliasName),
                                accountType = AccountType.ASSET,
                                kind = "bank",
                                isArchived = true,
                                sortOrder = 3,
                            ),
                        )
                        null
                    }
                    AbcUserAccountState.ACTIVE_BY_NAME -> {
                        db.accountRepo.upsert(
                            Account(
                                uid = "acc_abc_active",
                                name = aliasName,
                                nameNormalized = normalizeAccountName(aliasName),
                                accountType = AccountType.ASSET,
                                kind = "bank",
                                isArchived = false,
                                sortOrder = 3,
                            ),
                        )
                    }
                    AbcUserAccountState.ACTIVE_BY_NOTE -> {
                        db.accountRepo.upsert(
                            Account(
                                uid = "acc_abc_note",
                                name = "主力工资卡",
                                nameNormalized = normalizeAccountName("主力工资卡"),
                                accountType = AccountType.ASSET,
                                kind = "bank",
                                isArchived = false,
                                sortOrder = 3,
                                note = noteAlias,
                            ),
                        )
                    }
                }

                val initialAccountCount = db.accountRepo.getAll(includeArchived = true).size
                val screenText = "支付成功\n星辰便利店\n¥${Money.format(cents)}\n完成"
                val origin = "payment_auto:${PaymentApps.ABC_BANK}"

                val resolved = AccountChannelResolver.resolve(
                    origin = origin,
                    rawText = screenText,
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                resolved.channel shouldBe "abc"
                resolved.matchedByCardTail.shouldBeFalse()
                if (expectedActiveAbcId != null) {
                    resolved.account?.id shouldBe expectedActiveAbcId
                    resolved.isSpecificBankCard.shouldBeTrue()
                } else {
                    resolved.account?.id shouldBe wechat.id
                    resolved.isSpecificBankCard.shouldBeFalse()
                }

                // End-to-end CapturePipelineUseCase verification: routes cleanly & NEVER auto-creates accounts.
                val prep = fixture.capture.prepareCandidate(
                    capture = Capture(Source.OCR, origin, screenText, clock.nowMillis()),
                    bill = ParsedBill(cents, Direction.EXPENSE, "星辰便利店", "日用购物", clock.nowMillis(), null, true, "ok"),
                    eventKey = "t1-abc:$mappingState:$userAccState:$cents",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()

                prep.candidate.accountId shouldBe (expectedActiveAbcId ?: wechat.id)
                db.accountRepo.getAll(includeArchived = true).size shouldBe initialAccountCount
            }
        }

    @Test
    fun `BUG-T1-ABC cardKind hint disambiguates multiple active ABC accounts and explicit channelMap still takes priority`() =
        runBugProperty(
            bugId = "BUG-T1-ABC",
            testName = "abc_fallback_card_kind_disambiguation_and_explicit_binding_precedence",
        ) { config ->
            checkAll(config, Arb.boolean(), SyntheticArbs.realisticBillCents()) { isCreditHint, cents ->
                val db = FakeDomainDatabase()
                val wechat = db.seedAccount("acc_wechat", "微信零钱", AccountType.ASSET, 100_000L)
                db.channelDefaultRepo.setChannelDefault("wechat", wechat.id)
                db.channelDefaultRepo.setChannelDefault(AccountChannelResolver.CHANNEL_DEFAULT, wechat.id)

                val debitId = db.accountRepo.upsert(
                    Account(
                        uid = "acc_abc_debit",
                        name = "农业银行储蓄卡",
                        nameNormalized = normalizeAccountName("农业银行储蓄卡"),
                        accountType = AccountType.ASSET,
                        kind = "bank",
                        sortOrder = 1,
                    ),
                )
                val creditId = db.accountRepo.upsert(
                    Account(
                        uid = "acc_abc_credit",
                        name = "农业银行信用卡",
                        nameNormalized = normalizeAccountName("农业银行信用卡"),
                        accountType = AccountType.LIABILITY,
                        kind = "credit_card",
                        sortOrder = 2,
                    ),
                )

                // 1. Without channelMap["abc"], cardKind cue picks the matching debit or credit ABC account.
                val hintLine = if (isCreditHint) "付款方式：中国农业银行信用卡" else "付款方式：中国农业银行借记卡"
                val screenText = "支付成功\n星辰咖啡\n¥${Money.format(cents)}\n$hintLine\n完成"
                val fallbackResolved = AccountChannelResolver.resolve(
                    origin = "payment_auto:${PaymentApps.ABC_BANK}",
                    rawText = screenText,
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                fallbackResolved.channel shouldBe "abc"
                fallbackResolved.account?.id shouldBe (if (isCreditHint) creditId else debitId)
                fallbackResolved.isSpecificBankCard.shouldBeTrue()

                // 2. When channelMap["abc"] IS explicitly configured to an active account, it takes priority.
                val explicitCustomId = db.accountRepo.upsert(
                    Account(
                        uid = "acc_custom_abc",
                        name = "专属储蓄卡",
                        nameNormalized = normalizeAccountName("专属储蓄卡"),
                        accountType = AccountType.ASSET,
                        kind = "bank",
                        sortOrder = 3,
                    ),
                )
                db.channelDefaultRepo.setChannelDefault("abc", explicitCustomId)
                val explicitResolved = AccountChannelResolver.resolve(
                    origin = "payment_auto:${PaymentApps.ABC_BANK}",
                    rawText = screenText,
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                explicitResolved.channel shouldBe "abc"
                explicitResolved.account?.id shouldBe explicitCustomId
                explicitResolved.isSpecificBankCard.shouldBeTrue()
            }
        }

    @Test
    fun `BUG-T1-ABC active self-created ABC account still never lets bare 农行 hijack WeChat or Alipay routing`() =
        runBugProperty(
            bugId = "BUG-T1-ABC",
            testName = "active_abc_account_never_hijacks_wechat_or_alipay_screen_capture",
        ) { config ->
            val walletArb = Arb.element(
                PaymentApps.WECHAT to "wechat",
                PaymentApps.ALIPAY to "alipay",
            )
            val bareAbcTexts = Arb.element(
                "付款给 农行食堂\n支付成功\n¥18.50\n支付方式：零钱",
                "商户：农业银行大厦咖啡馆\n付款成功\n¥24.00\n付款方式：支付宝余额",
                "收款方：中国农业银行附近早餐店\n¥9.90",
            )
            checkAll(config, walletArb, bareAbcTexts) { (pkg, expectedChannel), rawText ->
                val db = FakeDomainDatabase()
                val wechat = db.seedAccount("acc_wechat", "微信零钱", AccountType.ASSET, 100_000L)
                val alipay = db.seedAccount("acc_alipay", "支付宝", AccountType.ASSET, 100_000L)
                db.seedAccount("acc_abc_user", "农业银行", AccountType.ASSET, 100_000L)
                db.channelDefaultRepo.setChannelDefault("wechat", wechat.id)
                db.channelDefaultRepo.setChannelDefault(AccountChannelResolver.CHANNEL_DEFAULT, wechat.id)
                db.channelDefaultRepo.setChannelDefault("alipay", alipay.id)

                val resolved = AccountChannelResolver.resolve(
                    origin = "payment_auto:$pkg",
                    rawText = rawText,
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                resolved.channel shouldBe expectedChannel
                resolved.account?.id shouldBe (if (expectedChannel == "wechat") wechat.id else alipay.id)
                resolved.isSpecificBankCard.shouldBeFalse()
            }
        }
}
