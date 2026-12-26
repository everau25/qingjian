/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.usecase.AccountChannelResolver
import com.evenau25.qingjian.domain.usecase.LedgerManagementUseCase
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.set
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.util.Locale

/**
 * Pure-JVM property-based tests for T2 channel-default management in [LedgerManagementUseCase]:
 * - Switching a channel's default account atomically overwrites the old binding without duplicates.
 * - Passing `null` cleanly unbinds the channel (idempotent) without disturbing other channels or `"default"`.
 * - Binding archived or non-existent accounts is rejected without mutating existing bindings.
 * - Illegal channel keys (including `"default"`, blank, unknown keys) are rejected for both bind and unbind.
 * - Archiving a referenced account via `deleteOrArchiveAccount` automatically clears its non-`default` bindings,
 *   while hard-deleting an unreferenced account removes all its channel bindings cleanly.
 */
class ChannelDefaultManagementPropertyTest {

    private val baseMs = Instant.parse("2026-12-26T10:00:00Z").toEpochMilli()
    private val configurableChannels = listOf(
        LedgerManagementUseCase.CHANNEL_WECHAT,
        LedgerManagementUseCase.CHANNEL_ALIPAY,
        LedgerManagementUseCase.CHANNEL_ABC,
    )

    private data class ChannelOp(
        val rawChannel: String,
        val canonicalChannel: String,
        val targetSlot: Int?, // 0..2 -> active account index, null -> unbind
    )

    @Test
    fun `T2 setChannelDefault atomically overwrites bindings unbinds cleanly on null and preserves sibling channels`() =
        runBugProperty(
            bugId = "T2",
            testName = "setChannelDefaultAtomicOverwriteAndNullUnbind",
            iterations = 80,
        ) { config ->
            val channelVariantArb = Arb.element(
                "wechat" to "wechat",
                " wechat " to "wechat",
                "WECHAT" to "wechat",
                "alipay" to "alipay",
                "Alipay" to "alipay",
                "abc" to "abc",
                " ABC " to "abc",
            )
            val opArb = Arb.bind(
                channelVariantArb,
                Arb.element(0, 1, 2).orNull(nullProbability = 0.25),
            ) { (raw, canonical), slot -> ChannelOp(raw, canonical, slot) }

            checkAll(config, Arb.list(opArb, 1..20)) { ops ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val accounts = listOf(
                    db.seedAccount("acc_wx", "微信零钱", AccountType.ASSET, 50_000L),
                    db.seedAccount("acc_ali", "支付宝", AccountType.ASSET, 80_000L),
                    db.seedAccount("acc_cmb", "招商银行", AccountType.ASSET, 120_000L),
                )
                db.channelDefaultRepo.setChannelDefault(AccountChannelResolver.CHANNEL_DEFAULT, accounts[0].id)

                val expected = linkedMapOf(
                    AccountChannelResolver.CHANNEL_DEFAULT to accounts[0].id,
                )

                for (op in ops) {
                    val targetId = op.targetSlot?.let { accounts[it].id }
                    fixture.manage.setChannelDefault(op.rawChannel, targetId)
                    if (targetId == null) {
                        expected.remove(op.canonicalChannel)
                    } else {
                        expected[op.canonicalChannel] = targetId
                    }

                    val actualAll = db.channelDefaultRepo.getAll()
                    // Primary key uniqueness invariant: each channel appears at most once.
                    actualAll.map { it.channel }.distinct().size shouldBe actualAll.size
                    actualAll.associate { it.channel to it.accountId } shouldBe expected
                    db.channelDefaultRepo.getAccountId(op.canonicalChannel) shouldBe expected[op.canonicalChannel]
                    db.channelDefaultRepo.getAccountId(AccountChannelResolver.CHANNEL_DEFAULT) shouldBe accounts[0].id
                }

                // Idempotent unbind on already unbound channels never throws.
                for (ch in configurableChannels) {
                    fixture.manage.setChannelDefault(ch, null)
                    fixture.manage.setChannelDefault(ch, null)
                    db.channelDefaultRepo.getAccountId(ch).shouldBeNull()
                }
                db.channelDefaultRepo.getAccountId(AccountChannelResolver.CHANNEL_DEFAULT) shouldBe accounts[0].id
            }
        }

    @Test
    fun `T2 setChannelDefault rejects archived or missing accounts without mutating existing binding`() =
        runBugProperty(
            bugId = "T2",
            testName = "setChannelDefaultRejectsArchivedAndMissingAccounts",
            iterations = 60,
        ) { config ->
            checkAll(
                config,
                Arb.element(configurableChannels),
                Arb.enum<AccountType>(),
                Arb.int(10_000..999_999),
            ) { channel, accType, missingId ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()

                val active = db.seedAccount("acc_active", "主力账户", AccountType.ASSET, 100_000L)
                val toArchive = db.seedAccount("acc_old", "旧卡", accType, 20_000L)
                fixture.manage.setChannelDefault(channel, active.id)

                // Post a tx so deleteOrArchiveAccount archives `toArchive`.
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_500L,
                        categoryId = basics.foodCategoryId,
                        accountId = toArchive.id,
                        occurredAtMs = baseMs,
                    ),
                )
                fixture.manage.deleteOrArchiveAccount(toArchive.id).shouldBeFalse()
                db.accountRepo.getById(toArchive.id).shouldNotBeNull().isArchived.shouldBeTrue()

                val snapBefore = db.snapshot()

                // Binding archived account MUST be rejected and preserve previous binding.
                shouldThrow<DomainValidationException> {
                    fixture.manage.setChannelDefault(channel, toArchive.id)
                }.message.shouldNotBeNull().shouldContain("已归档")
                db.snapshot() shouldBe snapBefore
                db.channelDefaultRepo.getAccountId(channel) shouldBe active.id

                // Binding missing account MUST be rejected and preserve previous binding.
                shouldThrow<DomainValidationException> {
                    fixture.manage.setChannelDefault(channel, missingId.toLong())
                }.message.shouldNotBeNull().shouldContain("不存在")
                db.snapshot() shouldBe snapBefore
                db.channelDefaultRepo.getAccountId(channel) shouldBe active.id

                // Restoring the archived account re-enables channel default binding.
                fixture.manage.restoreAccount(toArchive.id)
                fixture.manage.setChannelDefault(channel, toArchive.id)
                db.channelDefaultRepo.getAccountId(channel) shouldBe toArchive.id
            }
        }

    @Test
    fun `T2 setChannelDefault rejects illegal channels including default blank and arbitrary names`() =
        runBugProperty(
            bugId = "T2",
            testName = "setChannelDefaultRejectsIllegalChannels",
            iterations = 80,
        ) { config ->
            val illegalEdgecases = listOf(
                "",
                "   ",
                AccountChannelResolver.CHANNEL_DEFAULT,
                "DEFAULT",
                " default ",
                "cash",
                "bank",
                "icbc",
                "meituan",
                "wechat_pay",
                "alipay_hk",
                "abc_bank",
                "unknown",
            )
            val illegalChannelArb = Arb.string(minSize = 0, maxSize = 18)
                .withEdgecases(illegalEdgecases)

            checkAll(config, illegalChannelArb, Arb.boolean()) { candidate, passNull ->
                val normalized = candidate.trim().lowercase(Locale.ROOT)
                if (normalized in LedgerManagementUseCase.CONFIGURABLE_CHANNELS) return@checkAll

                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val acc = db.seedAccount("acc_1", "微信零钱", AccountType.ASSET, 10_000L)
                db.channelDefaultRepo.setChannelDefault(AccountChannelResolver.CHANNEL_DEFAULT, acc.id)
                fixture.manage.setChannelDefault(LedgerManagementUseCase.CHANNEL_WECHAT, acc.id)
                val snapBefore = db.snapshot()

                shouldThrow<DomainValidationException> {
                    fixture.manage.setChannelDefault(candidate, if (passNull) null else acc.id)
                }.message.shouldNotBeNull().shouldContain("不支持")

                db.snapshot() shouldBe snapBefore
            }
        }

    @Test
    fun `T2 deleteOrArchiveAccount clears non-default channel bindings on archive while keeping sibling accounts intact`() =
        runBugProperty(
            bugId = "T2",
            testName = "archiveAccountClearsNonDefaultChannelBindings",
            iterations = 60,
        ) { config ->
            val channelSubsetArb = Arb.set(Arb.element(configurableChannels), 0..configurableChannels.size)

            checkAll(
                config,
                channelSubsetArb,
                Arb.boolean(),
                Arb.enum<AccountType>(),
            ) { targetChannels, bindDefaultToTarget, targetType ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()

                val targetAcc = db.seedAccount("acc_target", "待归档账户", targetType, 30_000L)
                val siblingAcc = db.seedAccount("acc_sibling", "保留账户", AccountType.ASSET, 40_000L)
                val freeAcc = db.seedAccount("acc_free", "无流水账户", AccountType.ASSET, 0L)

                if (bindDefaultToTarget) {
                    db.channelDefaultRepo.setChannelDefault(AccountChannelResolver.CHANNEL_DEFAULT, targetAcc.id)
                } else {
                    db.channelDefaultRepo.setChannelDefault(AccountChannelResolver.CHANNEL_DEFAULT, siblingAcc.id)
                }

                val siblingChannels = configurableChannels - targetChannels
                for (ch in targetChannels) {
                    fixture.manage.setChannelDefault(ch, targetAcc.id)
                }
                for (ch in siblingChannels) {
                    fixture.manage.setChannelDefault(ch, siblingAcc.id)
                }

                // Reference targetAcc in a transaction -> deleteOrArchiveAccount archives it (returns false).
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 2_000L,
                        categoryId = basics.foodCategoryId,
                        accountId = targetAcc.id,
                        occurredAtMs = baseMs,
                    ),
                )

                fixture.manage.deleteOrArchiveAccount(targetAcc.id).shouldBeFalse()
                db.accountRepo.getById(targetAcc.id).shouldNotBeNull().isArchived.shouldBeTrue()

                // Every non-default channel bound to the archived account MUST be cleared.
                for (ch in targetChannels) {
                    db.channelDefaultRepo.getAccountId(ch).shouldBeNull()
                }
                // Sibling account bindings MUST remain completely intact.
                for (ch in siblingChannels) {
                    db.channelDefaultRepo.getAccountId(ch) shouldBe siblingAcc.id
                }
                // Internal "default" slot is not a user-configured non-default binding; resolver skips archived default safely.
                val expectedDefaultId = if (bindDefaultToTarget) targetAcc.id else siblingAcc.id
                db.channelDefaultRepo.getAccountId(AccountChannelResolver.CHANNEL_DEFAULT) shouldBe expectedDefaultId

                // Hard-deleting an unreferenced account removes all channel bindings via cascade.
                fixture.manage.setChannelDefault(LedgerManagementUseCase.CHANNEL_WECHAT, freeAcc.id)
                fixture.manage.deleteOrArchiveAccount(freeAcc.id).shouldBeTrue()
                db.accountRepo.getById(freeAcc.id).shouldBeNull()
                db.channelDefaultRepo.getAccountId(LedgerManagementUseCase.CHANNEL_WECHAT).shouldBeNull()
            }
        }
}
