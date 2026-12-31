/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.assets

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.ReconcileMode
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.usecase.CommitTransactionUseCase
import com.evenau25.qingjian.domain.usecase.ReconcileAccountUseCase
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Unit & property-based tests covering `BUG-030a`:
 * - Account detail orphan refund check verifies parent existence across ALL ledgers and accounts,
 *   never falsely labeling cross-ledger refunds as orphaned when another ledger is active.
 * - Reactive `observeAccountDetailTransactionsFlow` emits transactions and verified parent IDs
 *   atomically and updates when a cross-account parent is deleted.
 * - Reconciliation diff color semantics (`resolveReconcileDiffTone`) and labels match
 *   `ReconcileAccountUseCase` for both `ASSET` and `LIABILITY` accounts (never green for liability increase).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountDetailBug030aPropertyTest {

    private class FakeTxRepo(initial: List<Transaction> = emptyList()) : TransactionRepositoryPort {
        val rows = linkedMapOf<Long, Transaction>()
        val getByIdCalls = mutableListOf<Long>()
        val accountInvalidations = MutableSharedFlow<List<Transaction>>(replay = 1, extraBufferCapacity = 8)
        private var nextId = 1_000L

        init {
            initial.forEach { rows[it.id] = it }
        }

        fun emitAccountRows(accountId: Long) {
            accountInvalidations.tryEmit(rows.values.filter { it.accountId == accountId || it.toAccountId == accountId })
        }

        override fun observeByLedger(ledgerId: Long, startMs: Long, endExclusiveMs: Long): Flow<List<Transaction>> =
            flowOf(rows.values.filter { it.ledgerId == ledgerId })

        override fun observeByAccount(accountId: Long): Flow<List<Transaction>> = accountInvalidations

        override suspend fun getAll(): List<Transaction> = rows.values.toList()
        override suspend fun getById(id: Long): Transaction? {
            getByIdCalls += id
            return rows[id]
        }

        override suspend fun getByUid(uid: String): Transaction? = rows.values.firstOrNull { it.uid == uid }
        override suspend fun getByLedgerAndPeriod(ledgerId: Long, startMs: Long, endExclusiveMs: Long): List<Transaction> =
            rows.values.filter { it.ledgerId == ledgerId }

        override suspend fun getRecent(sinceMs: Long, limit: Int): List<Transaction> = rows.values.take(limit)
        override suspend fun getByImportBatch(batchId: Long): List<Transaction> = emptyList()
        override suspend fun getLinkedRefunds(originalTxId: Long): List<Transaction> =
            rows.values.filter { it.refundOfId == originalTxId }

        override suspend fun sumLinkedRefunds(originalTxId: Long): Long =
            rows.values.filter { it.refundOfId == originalTxId }.sumOf { it.amountCents }

        override suspend fun hasAnyForAccount(accountId: Long): Boolean =
            rows.values.any { it.accountId == accountId || it.toAccountId == accountId }

        override suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean = false
        override suspend fun findByExternalTxId(externalTxId: String): List<Transaction> = emptyList()
        override suspend fun insert(transaction: Transaction): Long {
            val id = if (transaction.id > 0L) transaction.id else nextId++
            rows[id] = transaction.copy(id = id)
            return id
        }

        override suspend fun update(transaction: Transaction) { rows[transaction.id] = transaction }
        override suspend fun updateMerchant(transactionId: Long, newMerchant: String, updatedAtMs: Long) = Unit
        override suspend fun deleteById(id: Long) { rows.remove(id) }
        override suspend fun clearAll() { rows.clear() }
    }

    private fun sampleTx(
        id: Long,
        ledgerId: Long,
        accountId: Long,
        type: TransactionKind,
        amountCents: Long = 5_000L,
        refundOfId: Long? = null,
    ) = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = ledgerId,
        type = type,
        amountCents = amountCents,
        accountId = accountId,
        refundOfId = refundOfId,
        occurredAtMs = 1_700_000_000_000L + id,
        reviewState = TransactionReviewState.POSTED,
    )

    @Test
    fun `BUG-030a cross-ledger refunds are never falsely marked orphan regardless of active ledger or account`() =
        runBugProperty(
            bugId = "BUG-030a",
            testName = "crossLedgerRefundParentExistenceAcrossAllLedgers",
            iterations = 60,
        ) { config ->
            checkAll(
                config,
                Arb.long(1L..5L),
                Arb.long(10L..20L),
                Arb.boolean(),
            ) { refundLedgerId, otherAccountId, includeActiveLedgerTx ->
                val targetAccountId = 1L
                val sameAccountParent = sampleTx(
                    id = 101L,
                    ledgerId = refundLedgerId,
                    accountId = targetAccountId,
                    type = TransactionKind.EXPENSE,
                )
                val sameAccountRefund = sampleTx(
                    id = 102L,
                    ledgerId = refundLedgerId,
                    accountId = targetAccountId,
                    type = TransactionKind.REFUND,
                    refundOfId = sameAccountParent.id,
                )
                val crossAccountParent = sampleTx(
                    id = 201L,
                    ledgerId = refundLedgerId,
                    accountId = otherAccountId,
                    type = TransactionKind.EXPENSE,
                )
                val crossAccountRefund = sampleTx(
                    id = 202L,
                    ledgerId = refundLedgerId,
                    accountId = targetAccountId,
                    type = TransactionKind.REFUND,
                    refundOfId = crossAccountParent.id,
                )
                val trueOrphanRefund = sampleTx(
                    id = 302L,
                    ledgerId = refundLedgerId,
                    accountId = targetAccountId,
                    type = TransactionKind.REFUND,
                    refundOfId = 999L,
                )
                val standaloneRefund = sampleTx(
                    id = 402L,
                    ledgerId = refundLedgerId,
                    accountId = targetAccountId,
                    type = TransactionKind.REFUND,
                    refundOfId = null,
                )
                val activeLedgerOtherTx = sampleTx(
                    id = 501L,
                    ledgerId = refundLedgerId + 100L,
                    accountId = otherAccountId,
                    type = TransactionKind.EXPENSE,
                )

                val allRows = buildList {
                    add(sameAccountParent)
                    add(sameAccountRefund)
                    add(crossAccountParent)
                    add(crossAccountRefund)
                    add(trueOrphanRefund)
                    add(standaloneRefund)
                    if (includeActiveLedgerTx) add(activeLedgerOtherTx)
                }
                val repo = FakeTxRepo(allRows)
                val accountTxs = allRows.filter { it.accountId == targetAccountId || it.toAccountId == targetAccountId }

                val resolved = resolveAccountDetailTransactions(accountTxs, repo)

                // Both cross-ledger parents MUST be recognized as existing (NOT orphan) with full Transaction cached.
                resolved.existingRefundParentIds shouldContainExactlyInAnyOrder setOf(
                    sameAccountParent.id,
                    crossAccountParent.id,
                )
                resolved.refundParentsById[sameAccountParent.id] shouldBe sameAccountParent
                resolved.refundParentsById[crossAccountParent.id] shouldBe crossAccountParent
                resolved.refundParentsById[999L].shouldBeNull()
                isOrphanedAccountRefund(sameAccountRefund, resolved.existingRefundParentIds).shouldBeFalse()
                isOrphanedAccountRefund(crossAccountRefund, resolved.existingRefundParentIds).shouldBeFalse()
                // Missing parent MUST be marked orphan; non-linked refund MUST NOT be marked orphan.
                isOrphanedAccountRefund(trueOrphanRefund, resolved.existingRefundParentIds).shouldBeTrue()
                isOrphanedAccountRefund(standaloneRefund, resolved.existingRefundParentIds).shouldBeFalse()
                // Same-account parent hits in-memory fast path without extra DB query.
                (sameAccountParent.id in repo.getByIdCalls).shouldBeFalse()
                (crossAccountParent.id in repo.getByIdCalls).shouldBeTrue()
            }
        }

    @Test
    fun `BUG-030a observeAccountDetailTransactionsFlow updates atomically when cross-account parent is deleted`() =
        runTest {
            val targetAccountId = 1L
            val parent = sampleTx(id = 20L, ledgerId = 2L, accountId = 9L, type = TransactionKind.EXPENSE)
            val refund = sampleTx(id = 21L, ledgerId = 2L, accountId = targetAccountId, type = TransactionKind.REFUND, refundOfId = parent.id)
            val repo = FakeTxRepo(listOf(parent, refund))
            val dispatcher = UnconfinedTestDispatcher(testScheduler)

            val emissions = mutableListOf<AccountDetailTransactions>()
            val job = backgroundScope.launch(dispatcher) {
                observeAccountDetailTransactionsFlow(targetAccountId, repo, dispatcher).collect { emissions += it }
            }

            repo.emitAccountRows(targetAccountId)
            emissions.last().transactions shouldBe listOf(refund)
            isOrphanedAccountRefund(refund, emissions.last().existingRefundParentIds).shouldBeFalse()

            // Parent deleted in another ledger/account triggers Room invalidation on transactions table.
            repo.deleteById(parent.id)
            repo.emitAccountRows(targetAccountId)
            emissions.last().transactions shouldBe listOf(refund)
            isOrphanedAccountRefund(refund, emissions.last().existingRefundParentIds).shouldBeTrue()

            job.cancel()
        }

    @Test
    fun `BUG-030a reconcile diff tone and labels match ReconcileAccountUseCase semantics for ASSET and LIABILITY`() =
        runBugProperty(
            bugId = "BUG-030a",
            testName = "reconcileDiffToneMatchesLiabilityAndAssetEconomics",
            iterations = 80,
        ) { config ->
            val centsArb = Arb.long(-10_000_000L..10_000_000L)
            checkAll(config, Arb.enum<AccountType>(), centsArb, centsArb) { type, bookCents, actualCents ->
                val diff = safeReconcileDiffCents(actualCents, bookCents).shouldNotBeNull()
                val tone = resolveReconcileDiffTone(type, diff)
                val label = formatReconcileDiffLabel(type, diff)

                when {
                    diff == 0L -> {
                        tone shouldBe ReconcileDiffTone.NEUTRAL
                        label shouldBe "与当前账面一致，无需调整"
                    }
                    type == AccountType.LIABILITY && diff > 0L -> {
                        // Balance owed increased -> MUST be unfavorable expense (never green income!)
                        tone shouldBe ReconcileDiffTone.UNFAVORABLE_EXPENSE
                        label shouldStartWith "待还增加 +"
                    }
                    type == AccountType.LIABILITY && diff < 0L -> {
                        // Balance owed decreased -> favorable income
                        tone shouldBe ReconcileDiffTone.FAVORABLE_INCOME
                        label shouldStartWith "待还减少 -"
                    }
                    type == AccountType.ASSET && diff > 0L -> {
                        tone shouldBe ReconcileDiffTone.FAVORABLE_INCOME
                        label shouldStartWith "差额 +"
                    }
                    else -> {
                        tone shouldBe ReconcileDiffTone.UNFAVORABLE_EXPENSE
                        label shouldStartWith "差额 -"
                    }
                }
            }
        }

    @Test
    fun `BUG-030a reconcile diff tone agrees 1-to-1 with ReconcileAccountUseCase adjustment transaction kind`() =
        runTest {
            val txRunner = object : TransactionRunner {
                override suspend fun <T> inTransaction(block: suspend () -> T): T = block()
            }
            val ledger = Ledger(id = 1L, uid = "l-1", name = "默认账本", isDefault = true)
            val ledgerRepo = object : LedgerRepositoryPort {
                override fun observeAll(): Flow<List<Ledger>> = flowOf(listOf(ledger))
                override suspend fun getAll(): List<Ledger> = listOf(ledger)
                override suspend fun getById(id: Long): Ledger? = ledger.takeIf { it.id == id }
                override suspend fun getByUid(uid: String): Ledger? = ledger.takeIf { it.uid == uid }
                override suspend fun getDefault(): Ledger = ledger
                override suspend fun upsert(ledger: Ledger): Long = ledger.id
                override suspend fun deleteById(id: Long) = Unit
                override suspend fun clearAll() = Unit
            }
            val categoryRepo = object : CategoryRepositoryPort {
                val cats = listOf(
                    Category(id = 1L, uid = "c-exp", name = "其他", direction = Direction.EXPENSE, isSystem = true),
                    Category(id = 2L, uid = "c-inc", name = "其他收入", direction = Direction.INCOME, isSystem = true),
                )
                override fun observeAll(includeArchived: Boolean): Flow<List<Category>> = flowOf(cats)
                override suspend fun getAll(includeArchived: Boolean): List<Category> = cats
                override suspend fun getById(id: Long): Category? = cats.firstOrNull { it.id == id }
                override suspend fun getByUid(uid: String): Category? = cats.firstOrNull { it.uid == uid }
                override suspend fun findByDirectionAndName(direction: Direction, name: String): Category? = null
                override suspend fun getFallbackCategory(direction: Direction): Category? =
                    cats.firstOrNull { it.direction == direction }
                override suspend fun upsert(category: Category): Long = category.id
                override suspend fun deleteById(id: Long) = Unit
                override suspend fun clearAll() = Unit
            }
            val identityRepo = object : IdentityRepositoryPort {
                override suspend fun getByTransactionId(transactionId: Long): List<TransactionIdentity> = emptyList()
                override suspend fun getAllGroupedByTransactionId(): Map<Long, List<TransactionIdentity>> = emptyMap()
                override suspend fun findTransactionIdByIdentity(scope: String, value: String): Long? = null
                override suspend fun upsertAll(transactionId: Long, identities: List<TransactionIdentity>) = Unit
                override suspend fun deleteByTransactionId(transactionId: Long) = Unit
                override suspend fun clearAll() = Unit
            }

            val scenarios = listOf(
                Triple(AccountType.LIABILITY, 10_000L, 15_000L), // liability owed +50 -> EXPENSE
                Triple(AccountType.LIABILITY, 10_000L, 6_000L),  // liability owed -40 -> INCOME
                Triple(AccountType.ASSET, 10_000L, 15_000L),     // asset +50 -> INCOME
                Triple(AccountType.ASSET, 10_000L, 6_000L),      // asset -40 -> EXPENSE
            )
            for ((type, book, actual) in scenarios) {
                val accounts = linkedMapOf(
                    1L to Account(
                        id = 1L,
                        uid = "a-1",
                        name = "测试账户",
                        nameNormalized = normalizeAccountName("测试账户"),
                        accountType = type,
                        initialBalanceCents = book,
                        balanceCents = book,
                    ),
                )
                val accountRepo = object : AccountRepositoryPort {
                    override fun observeAll(includeArchived: Boolean): Flow<List<Account>> = MutableStateFlow(accounts.values.toList())
                    override suspend fun getAll(includeArchived: Boolean): List<Account> = accounts.values.toList()
                    override suspend fun getById(id: Long): Account? = accounts[id]
                    override suspend fun getByUid(uid: String): Account? = accounts.values.firstOrNull { it.uid == uid }
                    override suspend fun getByNormalizedName(nameNormalized: String): Account? = null
                    override suspend fun upsert(account: Account): Long { accounts[account.id] = account; return account.id }
                    override suspend fun applyBalanceDelta(accountId: Long, deltaCents: Long, updatedAtMs: Long) {
                        val cur = accounts[accountId]!!
                        accounts[accountId] = cur.copy(balanceCents = cur.balanceCents + deltaCents)
                    }
                    override suspend fun updateOpeningAndBalance(accountId: Long, newInitialBalanceCents: Long, newBalanceCents: Long, updatedAtMs: Long) = Unit
                    override suspend fun rename(accountId: Long, newName: String, newNameNormalized: String, updatedAtMs: Long) = Unit
                    override suspend fun deleteById(id: Long) = Unit
                    override suspend fun clearAll() = Unit
                }
                val txRepo = FakeTxRepo()
                val commitUseCase = CommitTransactionUseCase(txRunner, ledgerRepo, accountRepo, txRepo, identityRepo)
                val reconcileUseCase = ReconcileAccountUseCase(txRunner, accountRepo, ledgerRepo, categoryRepo, commitUseCase)

                val result = reconcileUseCase.reconcile(
                    accountId = 1L,
                    actualBalanceCents = actual,
                    mode = ReconcileMode.POST_ADJUSTMENT_TRANSACTION,
                    ledgerId = ledger.id,
                )
                val expectedTone = when (result.adjustmentTransaction!!.type) {
                    TransactionKind.INCOME -> ReconcileDiffTone.FAVORABLE_INCOME
                    TransactionKind.EXPENSE -> ReconcileDiffTone.UNFAVORABLE_EXPENSE
                    else -> error("Unexpected adjustment kind")
                }
                resolveReconcileDiffTone(type, result.diffCents) shouldBe expectedTone
            }

            // Overflow guard on extreme Long inputs never throws ArithmeticException.
            safeReconcileDiffCents(Long.MAX_VALUE, -1L).shouldBeNull()
        }

    @Test
    fun `P2-2 AccountDetailScreen binds cross-ledger accountDetail refundedByOriginalId instead of active-ledger state map`() {
        val current: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").canonicalFile
        val repoRoot = generateSequence(current) { it.parentFile }.firstNotNullOfOrNull { dir ->
            when {
                java.io.File(dir, "settings.gradle.kts").isFile && java.io.File(dir, "app/build.gradle.kts").isFile -> dir
                java.io.File(dir, "qingjian/settings.gradle.kts").isFile &&
                    java.io.File(dir, "qingjian/app/build.gradle.kts").isFile -> java.io.File(dir, "qingjian")
                else -> null
            }
        } ?: error("Unable to locate qingjian repository root")

        val screenSrc = java.io.File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/assets/AccountDetailScreen.kt",
        ).readText(Charsets.UTF_8)
        screenSrc.contains("accountDetail.refundedByOriginalId[tx.id]").shouldBeTrue()
        screenSrc.contains("state.refundedByOriginalId[tx.id]").shouldBeFalse()

        // Behavioral verification: secondary-ledger expense on account 1 refunded across same AND another account.
        runTest {
            val secondaryLedgerExpense = sampleTx(
                id = 501L,
                ledgerId = 2L,
                accountId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 10_000L,
            )
            val sameAccountPartialRefund = sampleTx(
                id = 502L,
                ledgerId = 2L,
                accountId = 1L,
                type = TransactionKind.REFUND,
                amountCents = 2_500L,
                refundOfId = 501L,
            )
            val crossAccountPartialRefund = sampleTx(
                id = 503L,
                ledgerId = 2L,
                accountId = 9L,
                type = TransactionKind.REFUND,
                amountCents = 1_500L,
                refundOfId = 501L,
            )
            val unrefundedExpense = sampleTx(
                id = 504L,
                ledgerId = 1L,
                accountId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 3_000L,
            )
            val txRepo = FakeTxRepo(
                listOf(
                    secondaryLedgerExpense,
                    sameAccountPartialRefund,
                    crossAccountPartialRefund,
                    unrefundedExpense,
                ),
            )
            val account1Txs = listOf(secondaryLedgerExpense, sameAccountPartialRefund, unrefundedExpense)
            val resolved = resolveAccountDetailTransactions(account1Txs, txRepo)
            resolved.refundedByOriginalId[501L] shouldBe 4_000L
            resolved.refundedByOriginalId[504L].shouldBeNull()
        }
    }
}
