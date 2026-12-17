/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TransactionTemplate
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.usecase.AccountChannelResolver
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import org.junit.Test
import java.time.LocalDate

/**
 * `BUG-DOM-02`: Account rename cascade safety — Unicode & duplicate-swap renames never create
 * dangling references across transactions, transfers, recurring rules, templates, or channel
 * defaults; `iconKey` stays immutable; stats and subsequent delete rollbacks stay exact.
 */
class AccountRenameCascadePropertyTest {

    private sealed class RenameOp {
        data class Rename(val idx: Int, val rawName: String) : RenameOp()
        data class Swap(val idxA: Int, val idxB: Int) : RenameOp()
        data class DuplicateAttempt(val idx: Int, val targetIdx: Int, val upperCase: Boolean) : RenameOp()
        data class AddExpense(val idx: Int, val amountCents: Long) : RenameOp()
    }

    private val unicodeNameArb: Arb<String> = Arb.bind(
        Arb.element("零钱💳", "日常卡_Ω", "Café账户", "储蓄·主卡", "日本語財布", "한국어지갑", "Wallet-A", "备用金🌟", "家庭公账"),
        Arb.int(1..9999),
        Arb.element("", " ", "  "),
    ) { stem, n, pad -> "$pad$stem$n$pad" }

    private val renameOpArb: Arb<RenameOp> = Arb.choice(
        Arb.bind(Arb.int(0..2), unicodeNameArb) { i, name -> RenameOp.Rename(i, name) },
        Arb.bind(Arb.int(0..2), Arb.int(0..2)) { a, b -> RenameOp.Swap(a, b) },
        Arb.bind(Arb.int(0..2), Arb.int(0..2), Arb.int(0..1).map { it == 0 }) { a, b, u -> RenameOp.DuplicateAttempt(a, b, u) },
        Arb.bind(Arb.int(0..2), SyntheticArbs.realisticBillCents()) { i, amt -> RenameOp.AddExpense(i, amt) },
    )

    @Test
    fun `BUG-DOM-02 Unicode and swap renames preserve all FK links, immutable iconKey, stats, and delete rollbacks`() = runBugProperty(
        bugId = "BUG-DOM-02",
        testName = "unicode_and_swap_rename_cascade",
    ) { config ->
        checkAll(config, Arb.list(renameOpArb, 5..40)) { ops ->
            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()

            val accWechat = db.seedAccount("u_wx", "微信零钱", AccountType.ASSET, 500_000L, iconKey = "icon_wechat_custom")
            val accBank = db.seedAccount("u_bank", "储蓄主卡", AccountType.ASSET, 800_000L, iconKey = "icon_bank_custom")
            val accCard = db.seedAccount("u_card", "信用花销", AccountType.LIABILITY, 100_000L, iconKey = "icon_card_custom")
            val accIds = listOf(accWechat.id, accBank.id, accCard.id)
            val originalIcons = mapOf(
                accWechat.id to "icon_wechat_custom",
                accBank.id to "icon_bank_custom",
                accCard.id to "icon_card_custom",
            )

            // Seed cross-table references pointing by numeric surrogate FK `accountId`.
            val expTx = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 12_345L,
                    categoryId = basics.foodCategoryId,
                    accountId = accWechat.id,
                    occurredAtMs = clock.nowMillis(),
                ),
            )
            val trTx = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.TRANSFER,
                    amountCents = 25_000L,
                    accountId = accBank.id,
                    toAccountId = accCard.id,
                    occurredAtMs = clock.nowMillis(),
                ),
            )
            val today = clock.today()
            val ruleId = db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rule_1",
                    name = "房租",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.TRANSFER,
                    amountCents = 50_000L,
                    accountId = accBank.id,
                    toAccountId = accCard.id,
                    frequency = RecurrenceFrequency.MONTHLY,
                    dayOfMonth = 15,
                    startEpochDay = today.toEpochDay(),
                    nextDueEpochDay = today.plusMonths(1).toEpochDay(),
                ),
            )
            val tplId = db.templateRepo.upsert(
                TransactionTemplate(
                    uid = "tpl_1",
                    name = "常用还款",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.TRANSFER,
                    amountCents = 10_000L,
                    accountId = accWechat.id,
                    toAccountId = accCard.id,
                ),
            )
            db.channelDefaultRepo.setChannelDefault("wechat", accWechat.id)
            db.channelDefaultRepo.setChannelDefault("alipay", accBank.id)
            db.channelDefaultRepo.setChannelDefault("default", accWechat.id)

            val addedTxIds = mutableListOf<Long>()
            var tempSeq = 0

            suspend fun assertZeroDanglingAndIcons() {
                val allAccounts = db.accountRepo.getAll(includeArchived = true).associateBy { it.id }
                allAccounts.keys shouldBe accIds.toSet()
                for ((id, icon) in originalIcons) {
                    allAccounts.getValue(id).iconKey shouldBe icon
                }
                for (tx in db.txRepo.getAll()) {
                    tx.accountId?.let { (it in allAccounts).shouldBeTrue() }
                    tx.toAccountId?.let { (it in allAccounts).shouldBeTrue() }
                }
                val rule = db.recurringRepo.getById(ruleId).shouldNotBeNull()
                rule.accountId shouldBe accBank.id
                rule.toAccountId shouldBe accCard.id
                val tpl = db.templateRepo.getById(tplId).shouldNotBeNull()
                tpl.accountId shouldBe accWechat.id
                tpl.toAccountId shouldBe accCard.id
                for (ch in db.channelDefaultRepo.getAll()) {
                    (ch.accountId in allAccounts).shouldBeTrue()
                }
                val resolved = AccountChannelResolver.resolve(
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                    rawText = "微信支付成功",
                    channelDefaultRepo = db.channelDefaultRepo,
                    accountRepo = db.accountRepo,
                )
                resolved.account?.id shouldBe accWechat.id
                resolved.account?.name shouldBe allAccounts.getValue(accWechat.id).name
            }

            for (op in ops) {
                clock.advanceMillis(500L)
                when (op) {
                    is RenameOp.Rename -> {
                        val id = accIds[op.idx]
                        val clean = op.rawName.trim()
                        val norm = normalizeAccountName(clean)
                        val statsBefore = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, today)
                        val collision = db.accountRepo.getByNormalizedName(norm)?.let { it.id != id } == true
                        if (collision) {
                            val before = db.snapshot()
                            shouldThrow<IllegalStateException> {
                                db.accountRepo.rename(id, clean, norm, clock.nowMillis())
                            }
                            db.snapshot() shouldBe before
                        } else {
                            db.accountRepo.rename(id, clean, norm, clock.nowMillis())
                            db.accountRepo.getById(id)!!.name shouldBe clean
                        }
                        val statsAfter = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, today)
                        statsAfter.netExpenseCents shouldBe statsBefore.netExpenseCents
                        statsAfter.totalIncomeCents shouldBe statsBefore.totalIncomeCents
                        statsAfter.categoryBreakdown shouldBe statsBefore.categoryBreakdown
                    }

                    is RenameOp.Swap -> {
                        val idA = accIds[op.idxA]
                        val idB = accIds[op.idxB]
                        if (idA != idB) {
                            val nameA = db.accountRepo.getById(idA)!!.name
                            val nameB = db.accountRepo.getById(idB)!!.name
                            val tmp = "__swap_tmp_${++tempSeq}__"
                            val statsBefore = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, today)
                            db.txRunner.inTransaction {
                                db.accountRepo.rename(idA, tmp, normalizeAccountName(tmp), clock.nowMillis())
                                db.accountRepo.rename(idB, nameA, normalizeAccountName(nameA), clock.nowMillis())
                                db.accountRepo.rename(idA, nameB, normalizeAccountName(nameB), clock.nowMillis())
                            }
                            db.accountRepo.getById(idA)!!.name shouldBe nameB
                            db.accountRepo.getById(idB)!!.name shouldBe nameA
                            fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, today).netExpenseCents shouldBe statsBefore.netExpenseCents
                        }
                    }

                    is RenameOp.DuplicateAttempt -> {
                        val id = accIds[op.idx]
                        val otherId = accIds[op.targetIdx]
                        if (id != otherId) {
                            val otherName = db.accountRepo.getById(otherId)!!.name
                            val attempt = if (op.upperCase) "  ${otherName.uppercase()}  " else otherName
                            val before = db.snapshot()
                            shouldThrow<IllegalStateException> {
                                db.accountRepo.rename(id, attempt.trim(), normalizeAccountName(attempt), clock.nowMillis())
                            }
                            db.snapshot() shouldBe before
                        }
                    }

                    is RenameOp.AddExpense -> {
                        val created = fixture.commit.add(
                            TransactionDraft(
                                ledgerId = basics.ledgerId,
                                type = TransactionKind.EXPENSE,
                                amountCents = op.amountCents,
                                categoryId = basics.foodCategoryId,
                                accountId = accIds[op.idx],
                                occurredAtMs = clock.nowMillis(),
                            ),
                        )
                        addedTxIds += created.id
                    }
                }
                assertZeroDanglingAndIcons()
            }

            // Delete every single transaction AFTER arbitrary renames & swaps -> exact initial balances restored!
            for (txId in addedTxIds + listOf(trTx.id, expTx.id)) {
                fixture.commit.delete(txId).shouldBeTrue()
            }
            db.txRepo.getAll() shouldBe emptyList()
            db.accountRepo.getById(accWechat.id)!!.balanceCents shouldBe 500_000L
            db.accountRepo.getById(accBank.id)!!.balanceCents shouldBe 800_000L
            db.accountRepo.getById(accCard.id)!!.balanceCents shouldBe 100_000L

            // Recurring rule also executes cleanly against renamed accounts without dangling FKs.
            val runDate = LocalDate.ofEpochDay(today.plusMonths(1).toEpochDay())
            val runSummary = fixture.recurring.runDue(runDate)
            runSummary.createdCount shouldBe 1
            db.accountRepo.getById(accBank.id)!!.balanceCents shouldBe 750_000L
            db.accountRepo.getById(accCard.id)!!.balanceCents shouldBe 50_000L
        }
    }
}
