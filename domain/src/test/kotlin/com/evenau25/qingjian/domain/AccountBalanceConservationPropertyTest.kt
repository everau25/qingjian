/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.ReconcileMode
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import org.junit.Test
import java.math.BigInteger
import java.util.UUID

/**
 * `BUG-DOM-01`: Model-based property tests proving exact integer-cent account balance conservation
 * across `ASSET` & `LIABILITY` accounts, `delete(add(tx)) == identity`, same-account transfer
 * rejection/zero effect, and 100% atomic rollback on simulated mid-transaction DB failures.
 */
class AccountBalanceConservationPropertyTest {

    private sealed class LedgerCommand {
        data class AddStandard(
            val kind: TransactionKind,
            val accountIdx: Int?,
            val amountCents: Long,
            val reviewState: TransactionReviewState,
            val merchant: String,
        ) : LedgerCommand()

        data class AddTransfer(
            val fromIdx: Int,
            val toIdx: Int,
            val amountCents: Long,
            val reviewState: TransactionReviewState,
        ) : LedgerCommand()

        data class AddRefund(
            val expensePick: Int,
            val amountCents: Long,
            val accountIdx: Int?,
            val reviewState: TransactionReviewState,
        ) : LedgerCommand()

        data class UpdateTx(
            val txPick: Int,
            val newKind: TransactionKind,
            val fromIdx: Int,
            val toIdx: Int,
            val newAmountCents: Long,
            val newReviewState: TransactionReviewState,
        ) : LedgerCommand()

        data class DeleteTx(val txPick: Int, val cascadeRefunds: Boolean) : LedgerCommand()

        data class UndoTx(val txPick: Int, val wrongUid: Boolean, val cascadeRefunds: Boolean) : LedgerCommand()

        data class Reconcile(val accountIdx: Int, val targetBalanceCents: Long, val mode: ReconcileMode) : LedgerCommand()

        data class SimulatedFailure(val failAfterWrites: Int, val isTransfer: Boolean, val amountCents: Long) : LedgerCommand()
    }

    private fun commandArb(accountCount: Int): Arb<LedgerCommand> {
        val accIdx = Arb.int(0 until accountCount)
        val amount = Arb.choice(Arb.long(1L..500_000L), Arb.long(1L..10_000L))
        val review = Arb.enum<TransactionReviewState>()
        val addStd = Arb.int(0..1).map { it == 0 }.map { isExp ->
            if (isExp) TransactionKind.EXPENSE else TransactionKind.INCOME
        }.let { kindArb ->
            Arb.bind(kindArb, Arb.int(-1 until accountCount), amount, review, SyntheticArbs.syntheticMerchant()) { k, idx, amt, rev, m ->
                LedgerCommand.AddStandard(k, idx.takeIf { it >= 0 }, amt, rev, m)
            }
        }
        val addTransfer = Arb.bind(accIdx, accIdx, amount, review) { f, t, amt, rev ->
            LedgerCommand.AddTransfer(f, t, amt, rev)
        }
        val addRefund = Arb.bind(Arb.int(0..100), amount, Arb.int(-1 until accountCount), review) { pick, amt, idx, rev ->
            LedgerCommand.AddRefund(pick, amt, idx.takeIf { it >= 0 }, rev)
        }
        val updateTx = Arb.bind(
            Arb.int(0..100),
            Arb.element(TransactionKind.EXPENSE, TransactionKind.INCOME, TransactionKind.TRANSFER),
            accIdx,
            accIdx,
            amount,
            review,
        ) { pick, k, f, t, amt, rev ->
            LedgerCommand.UpdateTx(pick, k, f, t, amt, rev)
        }
        val deleteTx = Arb.bind(Arb.int(0..100), Arb.boolean()) { pick, cascade ->
            LedgerCommand.DeleteTx(pick, cascade)
        }
        val undoTx = Arb.bind(Arb.int(0..100), Arb.boolean(), Arb.boolean()) { pick, wrong, cascade ->
            LedgerCommand.UndoTx(pick, wrong, cascade)
        }
        val reconcile = Arb.bind(accIdx, Arb.long(-2_000_000L..2_000_000L), Arb.enum<ReconcileMode>()) { idx, target, mode ->
            LedgerCommand.Reconcile(idx, target, mode)
        }
        val simFail = Arb.bind(Arb.int(0..2), Arb.boolean(), amount) { step, isTr, amt ->
            LedgerCommand.SimulatedFailure(step, isTr, amt)
        }
        return Arb.choice(addStd, addStd, addTransfer, addRefund, updateTx, deleteTx, undoTx, reconcile, simFail)
    }

    @Test
    fun `BUG-DOM-01 100-step random command sequence preserves exact balance conservation and atomic rollback`() = runBugProperty(
        bugId = "BUG-DOM-01",
        testName = "model_based_100_step_balance_conservation",
    ) { config ->
        val accountSpecsArb = Arb.list(
            Arb.bind(Arb.enum<AccountType>(), Arb.long(-500_000L..1_000_000L)) { t, init -> t to init },
            2..5,
        )
        checkAll(config, accountSpecsArb, Arb.list(commandArb(5), 1..100)) { accountSpecs, commands ->
            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val accounts = accountSpecs.mapIndexed { i, (type, init) ->
                db.seedAccount(uid = "acc_$i", name = "账户$i", type = type, initialBalanceCents = init)
            }
            val accIds = accounts.map { it.id }

            // Model mirrors exact expected initial balance per account; active effects come from posted rows.
            val modelInitial = accounts.associate { it.id to it.initialBalanceCents }.toMutableMap()
            var stepCounter = 0

            suspend fun assertConservation(label: String) {
                val allAccounts = db.accountRepo.getAll(includeArchived = true)
                val allTxs = db.txRepo.getAll()
                val accById = allAccounts.associateBy { it.id }

                for (tx in allTxs) {
                    val expectedEffect = if (tx.reviewState != TransactionReviewState.POSTED) {
                        0L to 0L
                    } else when (tx.type) {
                        TransactionKind.TRANSFER -> {
                            val from = accById.getValue(tx.accountId!!)
                            val to = accById.getValue(tx.toAccountId!!)
                            val eff = BookkeepingMath.computeAccountEffect(TransactionKind.TRANSFER, tx.amountCents, from.accountType, to.accountType)
                            eff.fromAccountDeltaCents to eff.toAccountDeltaCents
                        }
                        TransactionKind.EXPENSE, TransactionKind.INCOME, TransactionKind.REFUND -> {
                            val from = tx.accountId?.let(accById::get)
                            if (from == null) 0L to 0L
                            else BookkeepingMath.computeAccountEffect(tx.type, tx.amountCents, from.accountType).fromAccountDeltaCents to 0L
                        }
                    }
                    tx.accountEffectCents shouldBe expectedEffect.first
                    tx.toAccountEffectCents shouldBe expectedEffect.second
                }

                val effectSums = accIds.associateWith { BigInteger.ZERO }.toMutableMap()
                for (tx in allTxs) {
                    tx.accountId?.let { id ->
                        effectSums[id] = effectSums.getValue(id).add(BigInteger.valueOf(tx.accountEffectCents))
                    }
                    tx.toAccountId?.let { id ->
                        effectSums[id] = effectSums.getValue(id).add(BigInteger.valueOf(tx.toAccountEffectCents))
                    }
                }
                for (acc in allAccounts) {
                    acc.initialBalanceCents shouldBe modelInitial.getValue(acc.id)
                    val expectedBalance = BigInteger.valueOf(acc.initialBalanceCents).add(effectSums.getValue(acc.id)).longValueExact()
                    if (acc.balanceCents != expectedBalance) {
                        throw AssertionError("[$label] account=${acc.name} (${acc.accountType}) balance=${acc.balanceCents}, expected=$expectedBalance")
                    }
                }
            }

            assertConservation("initial")

            for (cmd in commands) {
                stepCounter += 1
                clock.advanceMillis(1_000L)
                val beforeSnap = db.snapshot()
                val uid = UUID.nameUUIDFromBytes("step-$stepCounter-${cmd.hashCode()}".toByteArray()).toString()

                when (cmd) {
                    is LedgerCommand.AddStandard -> {
                        val accId = cmd.accountIdx?.let { accIds[it % accIds.size] }
                        val catId = if (cmd.kind == TransactionKind.INCOME) basics.fallbackIncomeCategoryId else basics.foodCategoryId
                        fixture.commit.add(
                            TransactionDraft(
                                uid = uid,
                                ledgerId = basics.ledgerId,
                                type = cmd.kind,
                                amountCents = cmd.amountCents,
                                categoryId = catId,
                                accountId = accId,
                                merchant = cmd.merchant,
                                occurredAtMs = clock.nowMillis(),
                                reviewState = cmd.reviewState,
                            ),
                        )
                    }

                    is LedgerCommand.AddTransfer -> {
                        val fromId = accIds[cmd.fromIdx % accIds.size]
                        val toId = accIds[cmd.toIdx % accIds.size]
                        val draft = TransactionDraft(
                            uid = uid,
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.TRANSFER,
                            amountCents = cmd.amountCents,
                            accountId = fromId,
                            toAccountId = toId,
                            occurredAtMs = clock.nowMillis(),
                            reviewState = cmd.reviewState,
                        )
                        if (fromId == toId) {
                            shouldThrow<DomainValidationException> { fixture.commit.add(draft) }
                            db.snapshot() shouldBe beforeSnap
                        } else {
                            fixture.commit.add(draft)
                        }
                    }

                    is LedgerCommand.AddRefund -> {
                        val expenses = db.txRepo.getAll().filter { it.type == TransactionKind.EXPENSE && it.refundOfId == null }
                        if (expenses.isNotEmpty()) {
                            val orig = expenses[cmd.expensePick % expenses.size]
                            val linkedSum = db.txRepo.sumLinkedRefunds(orig.id)
                            val accId = cmd.accountIdx?.let { accIds[it % accIds.size] }
                            val draft = TransactionDraft(
                                uid = uid,
                                ledgerId = basics.ledgerId,
                                type = TransactionKind.REFUND,
                                amountCents = cmd.amountCents,
                                accountId = accId,
                                refundOfId = orig.id,
                                occurredAtMs = clock.nowMillis(),
                                reviewState = cmd.reviewState,
                            )
                            val expectReject =
                                (orig.reviewState == TransactionReviewState.REVIEW && cmd.reviewState == TransactionReviewState.POSTED) ||
                                    BigInteger.valueOf(linkedSum).add(BigInteger.valueOf(cmd.amountCents)) > BigInteger.valueOf(orig.amountCents)
                            if (expectReject) {
                                shouldThrow<DomainValidationException> { fixture.commit.add(draft) }
                                db.snapshot() shouldBe beforeSnap
                            } else {
                                fixture.commit.add(draft)
                            }
                        }
                    }

                    is LedgerCommand.UpdateTx -> {
                        val all = db.txRepo.getAll().filter { it.type != TransactionKind.REFUND }
                        if (all.isNotEmpty()) {
                            val target = all[cmd.txPick % all.size]
                            val fromId = accIds[cmd.fromIdx % accIds.size]
                            val toId = if (cmd.newKind == TransactionKind.TRANSFER) accIds[cmd.toIdx % accIds.size] else null
                            val linkedRefunds = db.txRepo.getLinkedRefunds(target.id)
                            val linkedSum = linkedRefunds.sumOf { it.amountCents }
                            val hasPostedRefund = linkedRefunds.any { it.reviewState == TransactionReviewState.POSTED }
                            val draft = TransactionDraft(
                                uid = target.uid,
                                ledgerId = basics.ledgerId,
                                type = cmd.newKind,
                                amountCents = cmd.newAmountCents,
                                categoryId = if (cmd.newKind == TransactionKind.TRANSFER) null else basics.foodCategoryId,
                                accountId = fromId,
                                toAccountId = toId,
                                occurredAtMs = clock.nowMillis(),
                                reviewState = cmd.newReviewState,
                            )
                            val expectReject = (cmd.newKind == TransactionKind.TRANSFER && fromId == toId) ||
                                (linkedSum > 0L && (cmd.newKind != TransactionKind.EXPENSE || cmd.newAmountCents < linkedSum)) ||
                                (hasPostedRefund && cmd.newReviewState == TransactionReviewState.REVIEW)
                            if (expectReject) {
                                shouldThrow<DomainValidationException> { fixture.commit.update(target.id, draft) }
                                db.snapshot() shouldBe beforeSnap
                            } else {
                                fixture.commit.update(target.id, draft)
                            }
                        }
                    }

                    is LedgerCommand.DeleteTx -> {
                        val all = db.txRepo.getAll()
                        if (all.isNotEmpty()) {
                            val target = all[cmd.txPick % all.size]
                            val hasRefunds = db.txRepo.getLinkedRefunds(target.id).isNotEmpty()
                            if (hasRefunds && !cmd.cascadeRefunds) {
                                shouldThrow<DomainValidationException> { fixture.commit.delete(target.id, cascadeRefunds = false) }
                                db.snapshot() shouldBe beforeSnap
                            } else {
                                fixture.commit.delete(target.id, cascadeRefunds = cmd.cascadeRefunds).shouldBeTrue()
                            }
                        }
                    }

                    is LedgerCommand.UndoTx -> {
                        val all = db.txRepo.getAll()
                        if (all.isNotEmpty()) {
                            val target = all[cmd.txPick % all.size]
                            val hasRefunds = db.txRepo.getLinkedRefunds(target.id).isNotEmpty()
                            val providedUid = if (cmd.wrongUid) "wrong-${target.uid}" else target.uid
                            when {
                                cmd.wrongUid -> {
                                    fixture.commit.undo(target.id, providedUid, cmd.cascadeRefunds).shouldBeFalse()
                                    db.snapshot() shouldBe beforeSnap
                                }
                                hasRefunds && !cmd.cascadeRefunds -> {
                                    shouldThrow<DomainValidationException> { fixture.commit.undo(target.id, providedUid, false) }
                                    db.snapshot() shouldBe beforeSnap
                                }
                                else -> {
                                    fixture.commit.undo(target.id, providedUid, cmd.cascadeRefunds).shouldBeTrue()
                                }
                            }
                        }
                    }

                    is LedgerCommand.Reconcile -> {
                        val accId = accIds[cmd.accountIdx % accIds.size]
                        val cur = db.accountRepo.getById(accId)!!
                        val diff = cmd.targetBalanceCents - cur.balanceCents
                        val res = fixture.reconcile.reconcile(accId, cmd.targetBalanceCents, cmd.mode, basics.ledgerId)
                        res.account.balanceCents shouldBe cmd.targetBalanceCents
                        res.diffCents shouldBe diff
                        if (cmd.mode == ReconcileMode.ADJUST_OPENING_BALANCE && diff != 0L) {
                            modelInitial[accId] = modelInitial.getValue(accId) + diff
                            res.adjustmentTransaction shouldBe null
                        }
                    }

                    is LedgerCommand.SimulatedFailure -> {
                        db.failAfterWrites = cmd.failAfterWrites
                        val draft = if (cmd.isTransfer) {
                            TransactionDraft(
                                uid = uid,
                                ledgerId = basics.ledgerId,
                                type = TransactionKind.TRANSFER,
                                amountCents = cmd.amountCents,
                                accountId = accIds[0],
                                toAccountId = accIds[1],
                                occurredAtMs = clock.nowMillis(),
                            )
                        } else {
                            TransactionDraft(
                                uid = uid,
                                ledgerId = basics.ledgerId,
                                type = TransactionKind.EXPENSE,
                                amountCents = cmd.amountCents,
                                categoryId = basics.foodCategoryId,
                                accountId = accIds[0],
                                occurredAtMs = clock.nowMillis(),
                            )
                        }
                        val thrown = runCatching { fixture.commit.add(draft) }.exceptionOrNull()
                        if (thrown != null) {
                            // Mid-transaction failure MUST roll back 100% of balance + transaction state.
                            db.snapshot() shouldBe beforeSnap
                        }
                        db.failAfterWrites = null
                    }
                }

                assertConservation("step-$stepCounter-${cmd::class.simpleName}")
            }
        }
    }

    @Test
    fun `BUG-DOM-01 delete(add(tx)) and undo(add(tx)) are exact balance and row identities`() = runBugProperty(
        bugId = "BUG-DOM-01",
        testName = "delete_and_undo_after_add_identity",
    ) { config ->
        checkAll(
            config,
            Arb.enum<AccountType>(),
            Arb.enum<AccountType>(),
            Arb.long(-1_000_000L..1_000_000L),
            Arb.long(-1_000_000L..1_000_000L),
            Arb.element(TransactionKind.EXPENSE, TransactionKind.INCOME, TransactionKind.TRANSFER),
            SyntheticArbs.realisticBillCents(),
            Arb.boolean(),
        ) { typeA, typeB, initA, initB, kind, amount, useUndo ->
            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val accA = db.seedAccount("a", "账户A", typeA, initA)
            val accB = db.seedAccount("b", "账户B", typeB, initB)

            val created: Transaction = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = kind,
                    amountCents = amount,
                    categoryId = if (kind == TransactionKind.TRANSFER) null else basics.foodCategoryId,
                    accountId = accA.id,
                    toAccountId = if (kind == TransactionKind.TRANSFER) accB.id else null,
                    occurredAtMs = clock.nowMillis(),
                ),
            )
            if (useUndo) {
                fixture.commit.undo(created.id, created.uid).shouldBeTrue()
            } else {
                fixture.commit.delete(created.id).shouldBeTrue()
            }
            db.txRepo.getAll() shouldBe emptyList()
            db.accountRepo.getById(accA.id)!!.balanceCents shouldBe initA
            db.accountRepo.getById(accB.id)!!.balanceCents shouldBe initB
            db.accountRepo.getById(accA.id)!!.initialBalanceCents shouldBe initA
            db.accountRepo.getById(accB.id)!!.initialBalanceCents shouldBe initB
        }
    }

    @Test
    fun `BUG-DOM-01 same-account transfer yields zero math effect and is strictly rejected by CommitTransactionUseCase`() = runBugProperty(
        bugId = "BUG-DOM-01",
        testName = "same_account_transfer_zero_effect_and_rejected",
    ) { config ->
        checkAll(config, Arb.enum<AccountType>(), Arb.long(-1_000_000L..1_000_000L), SyntheticArbs.realisticBillCents()) { type, init, amount ->
            val effect = BookkeepingMath.computeAccountEffect(TransactionKind.TRANSFER, amount, type, type, sameAccount = true)
            effect.fromAccountDeltaCents shouldBe 0L
            effect.toAccountDeltaCents shouldBe 0L

            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("a", "同账户", type, init)
            val before = db.snapshot()

            shouldThrow<DomainValidationException> {
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.TRANSFER,
                        amountCents = amount,
                        accountId = acc.id,
                        toAccountId = acc.id,
                        occurredAtMs = clock.nowMillis(),
                    ),
                )
            }
            db.snapshot() shouldBe before
        }
    }

    @Test
    fun `BUG-DOM-01 zero negative and above-MAX_CENTS amounts are rejected without mutating balances`() = runBugProperty(
        bugId = "BUG-DOM-01",
        testName = "out_of_range_amounts_rejected",
    ) { config ->
        val badAmountArb = Arb.choice(
            Arb.element(0L, -1L, -100L, Long.MIN_VALUE, Money.MAX_CENTS + 1L, Long.MAX_VALUE),
            Arb.long(Long.MIN_VALUE..0L),
            Arb.long(Money.MAX_CENTS + 1L..Money.MAX_CENTS + 10_000_000L),
        )
        checkAll(config, badAmountArb, Arb.enum<AccountType>()) { badAmount, type ->
            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("a", "钱包", type, 50_000L)
            val before = db.snapshot()

            shouldThrow<DomainValidationException> {
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = badAmount,
                        accountId = acc.id,
                        occurredAtMs = clock.nowMillis(),
                    ),
                )
            }
            db.snapshot() shouldBe before
        }
    }
}
