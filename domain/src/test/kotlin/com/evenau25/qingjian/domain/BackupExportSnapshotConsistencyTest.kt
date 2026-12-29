/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.MerchantRuleRepositoryPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.usecase.BackupRestoreUseCase
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugPropertySuspend
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Test
import java.time.ZoneId

/**
 * `B01` deterministic concurrency & transaction-boundary tests for [BackupRestoreUseCase.exportSnapshot] /
 * [BackupRestoreUseCase.exportJson]:
 * - Forward debit interleaving between `accountRepo.getAll` and `txRepo.getAll`.
 * - Reverse interleaving (concurrent delete between reads AND mid-write pause between balance update and tx insert).
 * - Concurrent account + category creation with referencing transactions between `categoryRepo.getAll` and `txRepo.getAll`.
 * - Proof that all 9 table reads run inside a single `txRunner.inTransaction` while `PlainBackupCodec.validateSnapshot`
 *   and `PlainBackupCodec.encode` run strictly outside the transaction.
 */
class BackupExportSnapshotConsistencyTest {

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun buildBackupUseCase(
        db: FakeDomainDatabase,
        clock: ClockPort,
        txRunner: TransactionRunner = db.txRunner,
        ledgerRepo: LedgerRepositoryPort = db.ledgerRepo,
        accountRepo: AccountRepositoryPort = db.accountRepo,
        categoryRepo: CategoryRepositoryPort = db.categoryRepo,
        channelDefaultRepo: ChannelDefaultRepositoryPort = db.channelDefaultRepo,
        budgetRepo: BudgetRepositoryPort = db.budgetRepo,
        recurringRepo: RecurringRepositoryPort = db.recurringRepo,
        merchantRuleRepo: MerchantRuleRepositoryPort = db.merchantRuleRepo,
        txRepo: TransactionRepositoryPort = db.txRepo,
        identityRepo: IdentityRepositoryPort = db.identityRepo,
    ): BackupRestoreUseCase = BackupRestoreUseCase(
        txRunner = txRunner,
        ledgerRepo = ledgerRepo,
        accountRepo = accountRepo,
        categoryRepo = categoryRepo,
        channelDefaultRepo = channelDefaultRepo,
        budgetRepo = budgetRepo,
        recurringRepo = recurringRepo,
        txRepo = txRepo,
        identityRepo = identityRepo,
        clock = clock,
        merchantRuleRepo = merchantRuleRepo,
        importBatchRepo = db.importBatchRepo,
        captureEventRepo = db.captureEventRepo,
        clearRecognitionTasks = { db.recognitionTaskRepo.clearAll() },
        clearTrashedTransactions = { db.trashRepo.clearAll() },
    )

    @Test
    fun `B01 forward debit interleaving between accountRepo getAll and txRepo getAll never produces torn snapshot or corrupted initialBalanceCents`() =
        runTest {
            runBugPropertySuspend(
                bugId = "B01",
                testName = "forward_debit_interleaving_snapshot_consistency",
                iterations = 40,
            ) { config ->
                checkAll(
                    config,
                    SyntheticArbs.realisticBillCents().withEdgecases(10_000L, 500_000L),
                    SyntheticArbs.realisticBillCents().withEdgecases(2_000L, 1_500L),
                    Arb.of(AccountType.ASSET, AccountType.LIABILITY),
                ) { openingCents, debitCents, accountType ->
                    val clock = TestClockPort(1_750_000_000_000L, shanghai)
                    val db = FakeDomainDatabase()
                    val fixture = db.useCases(clock)
                    val basics = db.seedBasicLedgerAndCategories()
                    val acc = db.seedAccount("acc_main", "主账户", accountType, openingCents)

                    val expectedPostDebitBalance = openingCents + BookkeepingMath.computeAccountEffect(
                        TransactionKind.EXPENSE,
                        debitCents,
                        accountType,
                    ).fromAccountDeltaCents

                    val accountsRead = CompletableDeferred<Unit>()
                    val writerEntered = CompletableDeferred<Unit>()
                    val gatedAccountRepo = object : AccountRepositoryPort by db.accountRepo {
                        override suspend fun getAll(includeArchived: Boolean): List<Account> {
                            val rows = db.accountRepo.getAll(includeArchived)
                            accountsRead.complete(Unit)
                            writerEntered.await()
                            repeat(4) { yield() }
                            return rows
                        }
                    }
                    val backup = buildBackupUseCase(db, clock, accountRepo = gatedAccountRepo)

                    val exportedJson = coroutineScope {
                        val writerJob = async {
                            accountsRead.await()
                            writerEntered.complete(Unit)
                            fixture.commit.add(
                                TransactionDraft(
                                    uid = "b01-fwd-$openingCents-$debitCents-$accountType",
                                    ledgerId = basics.ledgerId,
                                    type = TransactionKind.EXPENSE,
                                    amountCents = debitCents,
                                    categoryId = basics.foodCategoryId,
                                    accountId = acc.id,
                                    merchant = "并发扣款商户",
                                    occurredAtMs = clock.nowMillis(),
                                    identities = listOf(TransactionIdentity("wechat", "WX_${openingCents}_$debitCents")),
                                ),
                            )
                        }
                        val exporterJob = async { backup.exportJson("1.3.0") }
                        val json = exporterJob.await()
                        writerJob.await()
                        json
                    }

                    // Live DB completed the concurrent write cleanly.
                    db.accountRepo.getById(acc.id)!!.balanceCents shouldBe expectedPostDebitBalance
                    db.txRepo.getAll().size shouldBe 1

                    // Exported snapshot MUST be strictly serializable (either pre-debit OR post-debit, never mixed).
                    val snapshot = PlainBackupCodec.decode(exportedJson).snapshot
                    val exportedAcc = snapshot.accounts.single { it.id == "acc_main" }
                    val isPreDebit = snapshot.transactions.isEmpty() && exportedAcc.balanceCents == openingCents
                    val isPostDebit = snapshot.transactions.size == 1 &&
                        exportedAcc.balanceCents == expectedPostDebitBalance &&
                        snapshot.transactionIdentities.containsKey(snapshot.transactions.single().uid)
                    (isPreDebit || isPostDebit).shouldBeTrue()

                    // Restoring the snapshot MUST conserve exact opening balance and survive deleting all txs.
                    val dstDb = FakeDomainDatabase().apply { nextId = 4_000L }
                    val dst = dstDb.useCases(clock)
                    dst.backup.restoreFromJson(exportedJson)

                    val restoredAcc = dstDb.accountRepo.getByUid("acc_main")!!
                    restoredAcc.balanceCents shouldBe exportedAcc.balanceCents
                    restoredAcc.initialBalanceCents shouldBe openingCents

                    dstDb.txRepo.getAll().forEach { tx -> dst.commit.delete(tx.id) shouldBe true }
                    dstDb.accountRepo.getById(restoredAcc.id)!!.balanceCents shouldBe openingCents
                }
            }
        }

    @Test
    fun `B01 reverse interleaving via concurrent delete and mid-write pause preserves snapshot consistency and opening balance`() =
        runTest {
            // Subcase A: delete existing debit between accountRepo.getAll and txRepo.getAll.
            for (accountType in listOf(AccountType.ASSET, AccountType.LIABILITY)) {
                val openingCents = 10_000L
                val debitCents = 2_000L
                val clock = TestClockPort(1_750_000_000_000L, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("acc_rev", "逆向测试户", accountType, openingCents)
                val existingTx = fixture.commit.add(
                    TransactionDraft(
                        uid = "b01-rev-del-$accountType",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = debitCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "待删消费",
                        occurredAtMs = clock.nowMillis(),
                    ),
                )
                val postDebitBalance = db.accountRepo.getById(acc.id)!!.balanceCents

                val accountsRead = CompletableDeferred<Unit>()
                val writerEntered = CompletableDeferred<Unit>()
                val gatedAccountRepo = object : AccountRepositoryPort by db.accountRepo {
                    override suspend fun getAll(includeArchived: Boolean): List<Account> {
                        val rows = db.accountRepo.getAll(includeArchived)
                        accountsRead.complete(Unit)
                        writerEntered.await()
                        repeat(4) { yield() }
                        return rows
                    }
                }
                val backup = buildBackupUseCase(db, clock, accountRepo = gatedAccountRepo)

                val exportedJson = coroutineScope {
                    val writerJob = async {
                        accountsRead.await()
                        writerEntered.complete(Unit)
                        fixture.commit.delete(existingTx.id) shouldBe true
                    }
                    val exporterJob = async { backup.exportJson("1.3.0") }
                    val json = exporterJob.await()
                    writerJob.await()
                    json
                }

                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe openingCents
                db.txRepo.getAll().isEmpty().shouldBeTrue()

                val snapshot = PlainBackupCodec.decode(exportedJson).snapshot
                val exportedAcc = snapshot.accounts.single { it.id == "acc_rev" }
                val isPreDelete = snapshot.transactions.size == 1 && exportedAcc.balanceCents == postDebitBalance
                val isPostDelete = snapshot.transactions.isEmpty() && exportedAcc.balanceCents == openingCents
                (isPreDelete || isPostDelete).shouldBeTrue()

                val dstDb = FakeDomainDatabase().apply { nextId = 5_000L }
                val dst = dstDb.useCases(clock)
                dst.backup.restoreFromJson(exportedJson)
                val restoredAcc = dstDb.accountRepo.getByUid("acc_rev")!!
                restoredAcc.initialBalanceCents shouldBe openingCents
                dstDb.txRepo.getAll().forEach { tx -> dst.commit.delete(tx.id) shouldBe true }
                dstDb.accountRepo.getById(restoredAcc.id)!!.balanceCents shouldBe openingCents
            }

            // Subcase B: writer holds txRunner.inTransaction and pauses after accounts.applyBalanceDelta,
            // right before transactions.insert; concurrent exportSnapshot MUST wait for commit instead of dirty-reading.
            run {
                val openingCents = 10_000L
                val debitCents = 2_000L
                val clock = TestClockPort(1_750_000_000_000L, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("acc_mid", "写中隔离户", AccountType.ASSET, openingCents)

                val writerAtMidTx = CompletableDeferred<Unit>()
                val exporterStarting = CompletableDeferred<Unit>()
                db.onBeforeWrite = { table, op ->
                    if (table == "transactions" && op == "insert") {
                        db.onBeforeWrite = null
                        writerAtMidTx.complete(Unit)
                        exporterStarting.await()
                        repeat(4) { yield() }
                    }
                }

                val exportedJson = coroutineScope {
                    val writerJob = async {
                        fixture.commit.add(
                            TransactionDraft(
                                uid = "b01-mid-tx-debit",
                                ledgerId = basics.ledgerId,
                                type = TransactionKind.EXPENSE,
                                amountCents = debitCents,
                                categoryId = basics.foodCategoryId,
                                accountId = acc.id,
                                merchant = "写中扣款商户",
                                occurredAtMs = clock.nowMillis(),
                                identities = listOf(TransactionIdentity("wechat", "WX_MID_TX_1")),
                            ),
                        )
                    }
                    val exporterJob = async {
                        writerAtMidTx.await()
                        exporterStarting.complete(Unit)
                        fixture.backup.exportJson("1.3.0")
                    }
                    val json = exporterJob.await()
                    writerJob.await()
                    json
                }

                val snapshot = PlainBackupCodec.decode(exportedJson).snapshot
                val exportedAcc = snapshot.accounts.single { it.id == "acc_mid" }
                exportedAcc.balanceCents shouldBe (openingCents - debitCents)
                snapshot.transactions.size shouldBe 1
                snapshot.transactions.single().uid shouldBe "b01-mid-tx-debit"
                snapshot.transactionIdentities["b01-mid-tx-debit"] shouldBe listOf(
                    TransactionIdentity("wechat", "WX_MID_TX_1"),
                )

                val dstDb = FakeDomainDatabase().apply { nextId = 6_000L }
                val dst = dstDb.useCases(clock)
                dst.backup.restoreFromJson(exportedJson)
                val restoredAcc = dstDb.accountRepo.getByUid("acc_mid")!!
                restoredAcc.balanceCents shouldBe (openingCents - debitCents)
                restoredAcc.initialBalanceCents shouldBe openingCents
                dst.commit.delete(dstDb.txRepo.getAll().single().id) shouldBe true
                dstDb.accountRepo.getById(restoredAcc.id)!!.balanceCents shouldBe openingCents
            }
        }

    @Test
    fun `B01 concurrent account and category creation with referencing transactions never yields dangling references`() =
        runTest {
            val clock = TestClockPort(1_750_000_000_000L, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val accA = db.seedAccount("acc_a", "原有账户", AccountType.ASSET, 50_000L)

            val configRead = CompletableDeferred<Unit>()
            val writerEntered = CompletableDeferred<Unit>()
            val gatedCategoryRepo = object : CategoryRepositoryPort by db.categoryRepo {
                override suspend fun getAll(includeArchived: Boolean): List<Category> {
                    val rows = db.categoryRepo.getAll(includeArchived)
                    configRead.complete(Unit)
                    writerEntered.await()
                    repeat(4) { yield() }
                    return rows
                }
            }
            val backup = buildBackupUseCase(db, clock, categoryRepo = gatedCategoryRepo)

            val firstExportJson = coroutineScope {
                val writerJob = async {
                    configRead.await()
                    writerEntered.complete(Unit)
                    val newAccId = fixture.manage.saveAccount(
                        Account(
                            uid = "acc_new",
                            name = "并发新卡",
                            nameNormalized = "并发新卡",
                            accountType = AccountType.ASSET,
                            initialBalanceCents = 20_000L,
                            balanceCents = 20_000L,
                        ),
                    )
                    val newCatId = fixture.manage.saveCategory(
                        Category(
                            uid = "cat_new",
                            name = "并发新分类",
                            direction = Direction.EXPENSE,
                        ),
                    )
                    fixture.commit.add(
                        TransactionDraft(
                            uid = "tx_new_exp",
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.EXPENSE,
                            amountCents = 3_000L,
                            categoryId = newCatId,
                            accountId = newAccId,
                            merchant = "新卡新分类消费",
                            occurredAtMs = clock.nowMillis(),
                            identities = listOf(TransactionIdentity("alipay", "ALI_CONC_1")),
                        ),
                    )
                    fixture.commit.add(
                        TransactionDraft(
                            uid = "tx_new_transfer",
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.TRANSFER,
                            amountCents = 1_500L,
                            accountId = accA.id,
                            toAccountId = newAccId,
                            occurredAtMs = clock.nowMillis() + 1_000L,
                        ),
                    )
                }
                val exporterJob = async { backup.exportJson("1.3.0") }
                val json = exporterJob.await()
                writerJob.await()
                json
            }

            // First export must be a clean pre-creation snapshot (zero dangling transfers or dropped account/category UIDs).
            val firstSnap = PlainBackupCodec.decode(firstExportJson).snapshot
            firstSnap.accounts.map { it.id } shouldBe listOf("acc_a")
            firstSnap.accounts.single().balanceCents shouldBe 50_000L
            firstSnap.transactions.isEmpty().shouldBeTrue()

            val dstPreDb = FakeDomainDatabase().apply { nextId = 7_000L }
            dstPreDb.useCases(clock).backup.restoreFromJson(firstExportJson)
            dstPreDb.accountRepo.getByUid("acc_a")!!.initialBalanceCents shouldBe 50_000L

            // Subsequent export after writer commits captures new account, category, expense, transfer, and identity cleanly.
            val secondExportJson = fixture.backup.exportJson("1.3.0")
            val secondSnap = PlainBackupCodec.decode(secondExportJson).snapshot
            secondSnap.accounts.map { it.id }.toSet() shouldBe setOf("acc_a", "acc_new")
            secondSnap.categories.any { it.id == "cat_new" }.shouldBeTrue()
            val expTx = secondSnap.transactions.single { it.uid == "tx_new_exp" }
            expTx.accountId shouldBe "acc_new"
            expTx.categoryId shouldBe "cat_new"
            val trTx = secondSnap.transactions.single { it.uid == "tx_new_transfer" }
            trTx.accountId shouldBe "acc_a"
            trTx.toAccountId shouldBe "acc_new"
            secondSnap.transactionIdentities["tx_new_exp"] shouldBe listOf(TransactionIdentity("alipay", "ALI_CONC_1"))

            val dstPostDb = FakeDomainDatabase().apply { nextId = 8_000L }
            dstPostDb.useCases(clock).backup.restoreFromJson(secondExportJson)
            dstPostDb.accountRepo.getByUid("acc_a")!!.initialBalanceCents shouldBe 50_000L
            dstPostDb.accountRepo.getByUid("acc_new")!!.initialBalanceCents shouldBe 20_000L
        }

    @Test
    fun `B01 exportSnapshot reads all 9 tables inside one transaction and runs validation and encoding strictly outside`() =
        runTest {
            val clock = TestClockPort(1_750_000_000_000L, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("acc_obs", "观测账户", AccountType.ASSET, 25_000L)
            fixture.commit.add(
                TransactionDraft(
                    uid = "tx_obs_1",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 1_200L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = clock.nowMillis(),
                    identities = listOf(TransactionIdentity("wechat", "WX_OBS_1")),
                ),
            )

            var inTxDepth = 0
            var txEnterCount = 0
            var txExitCount = 0
            var txFailed = false
            val readDepths = mutableListOf<Pair<String, Int>>()

            val observingTxRunner = object : TransactionRunner {
                override suspend fun <T> inTransaction(block: suspend () -> T): T {
                    txEnterCount += 1
                    inTxDepth += 1
                    return try {
                        db.txRunner.inTransaction(block)
                    } catch (t: Throwable) {
                        txFailed = true
                        throw t
                    } finally {
                        inTxDepth -= 1
                        txExitCount += 1
                    }
                }
            }

            val backup = buildBackupUseCase(
                db = db,
                clock = clock,
                txRunner = observingTxRunner,
                ledgerRepo = object : LedgerRepositoryPort by db.ledgerRepo {
                    override suspend fun getAll(): List<Ledger> {
                        readDepths += "ledgers" to inTxDepth
                        return db.ledgerRepo.getAll()
                    }
                },
                accountRepo = object : AccountRepositoryPort by db.accountRepo {
                    override suspend fun getAll(includeArchived: Boolean): List<Account> {
                        readDepths += "accounts" to inTxDepth
                        return db.accountRepo.getAll(includeArchived)
                    }
                },
                categoryRepo = object : CategoryRepositoryPort by db.categoryRepo {
                    override suspend fun getAll(includeArchived: Boolean): List<Category> {
                        readDepths += "categories" to inTxDepth
                        return db.categoryRepo.getAll(includeArchived)
                    }
                },
                channelDefaultRepo = object : ChannelDefaultRepositoryPort by db.channelDefaultRepo {
                    override suspend fun getAll(): List<ChannelDefaultAccount> {
                        readDepths += "channel_defaults" to inTxDepth
                        return db.channelDefaultRepo.getAll()
                    }
                },
                budgetRepo = object : BudgetRepositoryPort by db.budgetRepo {
                    override suspend fun getAll(): List<Budget> {
                        readDepths += "budgets" to inTxDepth
                        return db.budgetRepo.getAll()
                    }
                },
                recurringRepo = object : RecurringRepositoryPort by db.recurringRepo {
                    override suspend fun getAll(): List<RecurringRule> {
                        readDepths += "recurring_rules" to inTxDepth
                        return db.recurringRepo.getAll()
                    }
                },
                merchantRuleRepo = object : MerchantRuleRepositoryPort by db.merchantRuleRepo {
                    override suspend fun getAll(): List<MerchantRule> {
                        readDepths += "merchant_rules" to inTxDepth
                        return db.merchantRuleRepo.getAll()
                    }
                },
                txRepo = object : TransactionRepositoryPort by db.txRepo {
                    override suspend fun getAll(): List<Transaction> {
                        readDepths += "transactions" to inTxDepth
                        return db.txRepo.getAll()
                    }
                },
                identityRepo = object : IdentityRepositoryPort by db.identityRepo {
                    override suspend fun getAllGroupedByTransactionId(): Map<Long, List<TransactionIdentity>> {
                        readDepths += "identities" to inTxDepth
                        return db.identityRepo.getAllGroupedByTransactionId()
                    }
                },
            )

            val expectedTables = listOf(
                "ledgers",
                "accounts",
                "categories",
                "channel_defaults",
                "budgets",
                "recurring_rules",
                "merchant_rules",
                "transactions",
                "identities",
            )

            // 1. exportSnapshot opens exactly 1 transaction and reads all 9 tables inside it.
            backup.exportSnapshot("1.3.0")
            txEnterCount shouldBe 1
            txExitCount shouldBe 1
            inTxDepth shouldBe 0
            txFailed.shouldBeFalse()
            readDepths.map { it.first } shouldBe expectedTables
            readDepths.all { it.second == 1 }.shouldBeTrue()

            // 2. exportJson opens exactly 1 transaction and reads all 9 tables inside it.
            readDepths.clear()
            backup.exportJson("1.3.0")
            txEnterCount shouldBe 2
            txExitCount shouldBe 2
            inTxDepth shouldBe 0
            txFailed.shouldBeFalse()
            readDepths.map { it.first } shouldBe expectedTables
            readDepths.all { it.second == 1 }.shouldBeTrue()

            // 3. PlainBackupCodec.validateSnapshot failure happens strictly AFTER inTransaction exits cleanly
            //    (txFailed stays false and txExitCount advances before IllegalArgumentException is thrown).
            db.accounts[acc.id] = db.accounts.getValue(acc.id).copy(balanceCents = Money.MAX_CENTS + 1L)

            shouldThrow<IllegalArgumentException> { backup.exportSnapshot("1.3.0") }
            txEnterCount shouldBe 3
            txExitCount shouldBe 3
            inTxDepth shouldBe 0
            txFailed.shouldBeFalse()

            shouldThrow<IllegalArgumentException> { backup.exportJson("1.3.0") }
            txEnterCount shouldBe 4
            txExitCount shouldBe 4
            inTxDepth shouldBe 0
            txFailed.shouldBeFalse()
        }
}
