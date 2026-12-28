/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.MerchantRuleMatcher
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.MerchantRuleRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.state.saveMerchantRuleValidated
import com.evenau25.qingjian.ui.state.saveTransactionWithLearning
import com.evenau25.qingjian.ui.state.shouldLearnMerchantCategoryOnSave
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Unit & property-based tests covering `BUG-030b`:
 * - New pure "merchant -> account" rules default `selectedCatId` to `null` (never force-selecting the 1st category),
 *   and editing an existing pure-account rule preserves `null` while direction switches reset to `null`.
 * - Editing a merchant rule (rename / direction / matchMode) so its normalized key collides with another rule
 *   fails upfront with [DomainValidationException] and leaves BOTH rules intact (never silently destroying
 *   the colliding rule via Room `OnConflictStrategy.REPLACE`).
 * - `LedgerMutations.saveTransaction` only learns merchant category preference when the user actually selected
 *   or modified the category (or switched type into EXPENSE/INCOME with a category); note/amount/account/time/merchant-only
 *   edits never overwrite or reinforce existing learned rules.
 */
class MerchantRuleAndLearningBug030bPropertyTest {

    private class FakeTxRunner : TransactionRunner {
        override suspend fun <T> inTransaction(block: suspend () -> T): T = block()
    }

    /**
     * Room-faithful fake repository simulating SQLite `@Insert(onConflict = OnConflictStrategy.REPLACE)`
     * on BOTH primary key `id` AND unique index `(direction, matchMode, patternNormalized)`:
     * without upfront validation, colliding inserts would silently delete the colliding row.
     */
    private class RoomReplaceFakeMerchantRuleRepo(
        initial: List<MerchantRule> = emptyList(),
    ) : MerchantRuleRepositoryPort {
        val rows = linkedMapOf<Long, MerchantRule>()
        private var nextId = 100L

        init {
            initial.forEach {
                rows[it.id] = it
                nextId = maxOf(nextId, it.id + 1L)
            }
        }

        override fun observeAll(): Flow<List<MerchantRule>> = flowOf(rows.values.toList())
        override suspend fun getAll(): List<MerchantRule> = rows.values.toList()
        override suspend fun getByDirection(direction: Direction): List<MerchantRule> =
            rows.values.filter { it.direction == direction }

        override suspend fun findByKey(
            direction: Direction,
            matchMode: MerchantMatchMode,
            patternNormalized: String,
        ): MerchantRule? = rows.values.firstOrNull {
            it.direction == direction &&
                it.matchMode == matchMode &&
                it.patternNormalized == patternNormalized
        }

        override suspend fun upsert(rule: MerchantRule): Long {
            val id = if (rule.id > 0L) rule.id else nextId++
            // Simulate SQLite REPLACE deleting any other row conflicting on the unique index.
            val conflictingIds = rows.values
                .filter {
                    it.id != id &&
                        it.direction == rule.direction &&
                        it.matchMode == rule.matchMode &&
                        it.patternNormalized == rule.patternNormalized
                }
                .map { it.id }
            conflictingIds.forEach { rows.remove(it) }
            rows[id] = rule.copy(id = id)
            return id
        }

        override suspend fun deleteById(id: Long) { rows.remove(id) }
        override suspend fun clearAll() { rows.clear() }
    }

    private class FakeTxRepo(initial: List<Transaction> = emptyList()) : TransactionRepositoryPort {
        val rows = linkedMapOf<Long, Transaction>()
        private var nextId = 500L

        init {
            initial.forEach { rows[it.id] = it }
        }

        override fun observeByLedger(ledgerId: Long, startMs: Long, endExclusiveMs: Long): Flow<List<Transaction>> =
            flowOf(rows.values.toList())
        override fun observeByAccount(accountId: Long): Flow<List<Transaction>> = flowOf(rows.values.toList())
        override suspend fun getAll(): List<Transaction> = rows.values.toList()
        override suspend fun getById(id: Long): Transaction? = rows[id]
        override suspend fun getByUid(uid: String): Transaction? = rows.values.firstOrNull { it.uid == uid }
        override suspend fun getByLedgerAndPeriod(ledgerId: Long, startMs: Long, endExclusiveMs: Long): List<Transaction> =
            rows.values.toList()
        override suspend fun getRecent(sinceMs: Long, limit: Int): List<Transaction> = rows.values.take(limit)
        override suspend fun getByImportBatch(batchId: Long): List<Transaction> = emptyList()
        override suspend fun getLinkedRefunds(originalTxId: Long): List<Transaction> = emptyList()
        override suspend fun sumLinkedRefunds(originalTxId: Long): Long = 0L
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

    private fun sampleRule(
        id: Long,
        direction: Direction,
        matchMode: MerchantMatchMode,
        pattern: String,
        categoryId: Long?,
        accountId: Long?,
        isAutoLearned: Boolean = false,
        hitCount: Int = 3,
    ): MerchantRule {
        val norm = if (matchMode == MerchantMatchMode.CONTAINS_KEYWORD) {
            MerchantRuleMatcher.normalizeKeywordKey(pattern)
        } else {
            MerchantRuleMatcher.normalizeMerchantKey(pattern)
        }
        return MerchantRule(
            id = id,
            direction = direction,
            matchMode = matchMode,
            pattern = pattern,
            patternNormalized = norm,
            categoryId = categoryId,
            accountId = accountId,
            isAutoLearned = isAutoLearned,
            hitCount = hitCount,
            updatedAtMs = 1_000L,
        )
    }

    private fun sampleTx(
        id: Long,
        type: TransactionKind = TransactionKind.EXPENSE,
        amountCents: Long = 2_800L,
        categoryId: Long? = 10L,
        accountId: Long? = 1L,
        merchant: String = "瑞幸咖啡",
        note: String = "",
        occurredAtMs: Long = 1_700_000_000_000L,
    ) = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = 1L,
        type = type,
        amountCents = amountCents,
        categoryId = categoryId,
        accountId = accountId,
        merchant = merchant,
        note = note,
        occurredAtMs = occurredAtMs,
        reviewState = TransactionReviewState.POSTED,
    )

    private fun toDraft(tx: Transaction) = TransactionDraft(
        uid = tx.uid,
        ledgerId = tx.ledgerId,
        type = tx.type,
        amountCents = tx.amountCents,
        categoryId = tx.categoryId,
        accountId = tx.accountId,
        toAccountId = tx.toAccountId,
        refundOfId = tx.refundOfId,
        merchant = tx.merchant,
        note = tx.note,
        occurredAtMs = tx.occurredAtMs,
        timeExplicit = tx.timeExplicit,
        source = tx.source,
        origin = tx.origin,
        reviewState = tx.reviewState,
    )

    @Test
    fun `BUG-030b initial rule category never force-selects a category for new or pure-account rules`() =
        runBugProperty(
            bugId = "BUG-030b",
            testName = "initialRuleCategoryDefaultsNullAndPreservesPureAccountRule",
            iterations = 50,
        ) { config ->
            checkAll(
                config,
                Arb.enum<Direction>(),
                Arb.enum<MerchantMatchMode>(),
                Arb.long(1L..50L),
            ) { dir, mode, catId ->
                val oppositeDir = if (dir == Direction.EXPENSE) Direction.INCOME else Direction.EXPENSE

                // New rule MUST default to null (never force-select 1st category).
                resolveInitialRuleCategoryId(initial = null, direction = dir).shouldBeNull()

                // Existing pure "merchant -> account" rule preserves null when editing in same direction.
                val pureAccountRule = sampleRule(1L, dir, mode, "国家电网", categoryId = null, accountId = 5L)
                resolveInitialRuleCategoryId(initial = pureAccountRule, direction = dir).shouldBeNull()

                // Existing rule with category preserves its category in same direction, resets to null on switch.
                val catRule = sampleRule(2L, dir, mode, "瑞幸", categoryId = catId, accountId = null)
                resolveInitialRuleCategoryId(initial = catRule, direction = dir) shouldBe catId
                resolveInitialRuleCategoryId(initial = catRule, direction = oppositeDir).shouldBeNull()
            }
        }

    @Test
    fun `BUG-030b pure merchant-to-account rule persists with null category and colliding edits never destroy other rules`() =
        runBugProperty(
            bugId = "BUG-030b",
            testName = "merchantRuleCollisionValidationPreventsSilentReplace",
            iterations = 60,
        ) { config ->
            val renameVariantArb = Arb.element("瑞幸咖啡", " 瑞幸咖啡 ", "瑞幸咖啡(高新店)", "瑞幸咖啡（万象城分店）")
            checkAll(
                config,
                Arb.enum<Direction>(),
                Arb.enum<MerchantMatchMode>(),
                Arb.boolean(),
                renameVariantArb,
            ) { dir, mode, targetAutoLearned, renameVariant ->
                val ruleA = sampleRule(
                    id = 1L,
                    direction = dir,
                    matchMode = mode,
                    pattern = if (mode == MerchantMatchMode.CONTAINS_KEYWORD) "瑞幸" else "瑞幸咖啡",
                    categoryId = 10L,
                    accountId = 2L,
                    isAutoLearned = targetAutoLearned,
                    hitCount = 7,
                )
                val ruleB = sampleRule(
                    id = 2L,
                    direction = dir,
                    matchMode = mode,
                    pattern = "星巴克",
                    categoryId = null,
                    accountId = 5L,
                    isAutoLearned = false,
                    hitCount = 4,
                )
                val repo = RoomReplaceFakeMerchantRuleRepo(listOf(ruleA, ruleB))
                val txRunner = FakeTxRunner()

                // 1. Pure "merchant -> account" rule (categoryId = null) MUST save cleanly.
                val pureId = saveMerchantRuleValidated(
                    id = 0L,
                    direction = dir,
                    matchMode = MerchantMatchMode.CONTAINS_KEYWORD,
                    pattern = "国家电网",
                    categoryId = null,
                    accountId = 9L,
                    txRunner = txRunner,
                    merchantRuleRepository = repo,
                    nowMs = 2_000L,
                )
                val savedPure = repo.rows[pureId].shouldNotBeNull()
                savedPure.categoryId.shouldBeNull()
                savedPure.accountId shouldBe 9L
                savedPure.isAutoLearned.shouldBeFalse()

                // 2. Editing Rule B to collide with Rule A's normalized key MUST fail upfront and leave BOTH intact.
                val collidingPattern = if (mode == MerchantMatchMode.CONTAINS_KEYWORD) " 瑞幸 " else renameVariant
                val collisionErr = shouldThrow<DomainValidationException> {
                    saveMerchantRuleValidated(
                        id = ruleB.id,
                        direction = dir,
                        matchMode = mode,
                        pattern = collidingPattern,
                        categoryId = 11L,
                        accountId = 6L,
                        txRunner = txRunner,
                        merchantRuleRepository = repo,
                        nowMs = 3_000L,
                    )
                }
                collisionErr.message.shouldNotBeNull().shouldContain("已存在相同")
                repo.rows[ruleA.id] shouldBe ruleA
                repo.rows[ruleB.id] shouldBe ruleB

                // 3. Creating a duplicate rule (id = 0) with Rule A's key MUST also fail upfront without overwriting Rule A.
                shouldThrow<DomainValidationException> {
                    saveMerchantRuleValidated(
                        id = 0L,
                        direction = dir,
                        matchMode = mode,
                        pattern = collidingPattern,
                        categoryId = 12L,
                        accountId = null,
                        txRunner = txRunner,
                        merchantRuleRepository = repo,
                        nowMs = 4_000L,
                    )
                }
                repo.rows[ruleA.id] shouldBe ruleA

                // 4. Editing Rule B in-place (same key or brand-new non-colliding key) succeeds and preserves hitCount.
                saveMerchantRuleValidated(
                    id = ruleB.id,
                    direction = dir,
                    matchMode = mode,
                    pattern = "霸王茶姬",
                    categoryId = null,
                    accountId = 8L,
                    txRunner = txRunner,
                    merchantRuleRepository = repo,
                    nowMs = 5_000L,
                )
                repo.rows[ruleA.id] shouldBe ruleA
                val updatedB = repo.rows[ruleB.id].shouldNotBeNull()
                updatedB.pattern shouldBe "霸王茶姬"
                updatedB.categoryId.shouldBeNull()
                updatedB.accountId shouldBe 8L
                updatedB.hitCount shouldBe 4
            }
        }

    @Test
    fun `BUG-030b editing direction or matchMode into collision fails upfront and preserves both rules`() = runTest {
        val ruleA = sampleRule(1L, Direction.INCOME, MerchantMatchMode.EXACT_MERCHANT, "某公司工资", 20L, null)
        val ruleB = sampleRule(2L, Direction.EXPENSE, MerchantMatchMode.EXACT_MERCHANT, "某公司工资", 10L, null)
        val repo = RoomReplaceFakeMerchantRuleRepo(listOf(ruleA, ruleB))
        val txRunner = FakeTxRunner()

        // Changing Rule B's direction from EXPENSE -> INCOME collides with Rule A.
        shouldThrow<DomainValidationException> {
            saveMerchantRuleValidated(
                id = ruleB.id,
                direction = Direction.INCOME,
                matchMode = MerchantMatchMode.EXACT_MERCHANT,
                pattern = "某公司工资",
                categoryId = 21L,
                accountId = null,
                txRunner = txRunner,
                merchantRuleRepository = repo,
                nowMs = 6_000L,
            )
        }
        repo.rows[ruleA.id] shouldBe ruleA
        repo.rows[ruleB.id] shouldBe ruleB

        // Empty target (both category and account null) is rejected.
        shouldThrow<DomainValidationException> {
            saveMerchantRuleValidated(
                id = 0L,
                direction = Direction.EXPENSE,
                matchMode = MerchantMatchMode.CONTAINS_KEYWORD,
                pattern = "测试商户",
                categoryId = null,
                accountId = null,
                txRunner = txRunner,
                merchantRuleRepository = repo,
                nowMs = 6_100L,
            )
        }
    }

    @Test
    fun `BUG-030b saveTransaction learns category ONLY when category or type changed, never on note or amount edits`() =
        runBugProperty(
            bugId = "BUG-030b",
            testName = "saveTransactionLearnsOnlyOnExplicitCategoryChange",
            iterations = 70,
        ) { config ->
            val kindArb = Arb.element(TransactionKind.EXPENSE, TransactionKind.INCOME)
            val amountArb = Arb.long(100L..500_000L)
            val noteArb = Arb.element("加冰少糖", "帮同事代买", "报销凭证", "")
            val merchantArb = Arb.element("瑞幸咖啡", "盒马鲜生", "乐刻健身")

            checkAll(config, kindArb, amountArb, noteArb, merchantArb) { kind, newAmount, newNote, merchant ->
                val original = sampleTx(
                    id = 42L,
                    type = kind,
                    amountCents = 1_800L,
                    categoryId = 10L,
                    accountId = 1L,
                    merchant = merchant,
                    note = "旧备注",
                )
                val txRepo = FakeTxRepo(listOf(original))
                val learnedCalls = mutableListOf<Triple<Direction, String, Long>>()

                // 1. Editing ONLY note, amount, account, timestamp, or merchant typo -> MUST NOT learn!
                val nonCategoryEdited = original.copy(
                    amountCents = newAmount,
                    note = newNote,
                    accountId = 2L,
                    occurredAtMs = original.occurredAtMs + 60_000L,
                    merchant = "${merchant}(门店)",
                )
                saveTransactionWithLearning(
                    draft = toDraft(nonCategoryEdited),
                    editTransactionId = original.id,
                    transactionRepository = txRepo,
                    commitAdd = { error("unexpected add") },
                    commitUpdate = { id, _ ->
                        txRepo.rows[id] = nonCategoryEdited
                        nonCategoryEdited
                    },
                    learnMerchantCategory = { dir, m, catId -> learnedCalls += Triple(dir, m, catId) },
                )
                learnedCalls.shouldBeEmpty()

                // 2. Modifying categoryId from 10L -> 25L -> MUST learn with exact direction and new categoryId!
                val categoryEdited = nonCategoryEdited.copy(categoryId = 25L)
                saveTransactionWithLearning(
                    draft = toDraft(categoryEdited),
                    editTransactionId = original.id,
                    transactionRepository = txRepo,
                    commitAdd = { error("unexpected add") },
                    commitUpdate = { id, _ ->
                        txRepo.rows[id] = categoryEdited
                        categoryEdited
                    },
                    learnMerchantCategory = { dir, m, catId -> learnedCalls += Triple(dir, m, catId) },
                )
                val expectedDir = if (kind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                learnedCalls shouldHaveSize 1
                learnedCalls.single() shouldBe Triple(expectedDir, categoryEdited.merchant, 25L)

                // 3. Adding a new transaction (editTransactionId = null) -> does not trigger edit-learning.
                learnedCalls.clear()
                saveTransactionWithLearning(
                    draft = toDraft(original),
                    editTransactionId = null,
                    transactionRepository = txRepo,
                    commitAdd = { original.copy(id = 999L) },
                    commitUpdate = { _, _ -> error("unexpected update") },
                    learnMerchantCategory = { dir, m, catId -> learnedCalls += Triple(dir, m, catId) },
                )
                learnedCalls.shouldBeEmpty()

                // 4. Selecting category on previously uncategorized or type-switched transaction -> learns!
                val uncategorized = original.copy(categoryId = null)
                val selectedCat = original.copy(categoryId = 33L)
                shouldLearnMerchantCategoryOnSave(uncategorized, selectedCat, original.id).shouldBeTrue()

                val oldTransfer = original.copy(type = TransactionKind.TRANSFER, categoryId = null)
                shouldLearnMerchantCategoryOnSave(oldTransfer, selectedCat, original.id).shouldBeTrue()

                // Changing to TRANSFER or REFUND never learns.
                val toRefund = original.copy(type = TransactionKind.REFUND, categoryId = 33L)
                shouldLearnMerchantCategoryOnSave(original, toRefund, original.id).shouldBeFalse()
            }
        }

    @Test
    fun `P1-12 MerchantRuleManageScreen passes full archived-aware categories and accounts into edit dialog`() =
        runBugProperty(
            bugId = "P1-12",
            testName = "merchantRuleArchivedSelectionLabelAndHintInvariants",
            iterations = 50,
        ) { config ->
            checkAll(
                config,
                Arb.enum<Direction>(),
                Arb.boolean(),
                Arb.boolean(),
            ) { dir, catArchived, accArchived ->
                val activeCat = Category(id = 1L, uid = "c1", name = "餐饮", direction = dir, isArchived = false)
                val targetCat = Category(id = 2L, uid = "c2", name = "咖啡", direction = dir, isArchived = catArchived)
                val otherArchivedCat = Category(id = 3L, uid = "c3", name = "旧分类", direction = dir, isArchived = true)
                val activeAcc = Account(
                    id = 10L,
                    uid = "a10",
                    name = "微信",
                    nameNormalized = normalizeAccountName("微信"),
                    accountType = AccountType.ASSET,
                    isArchived = false,
                )
                val targetAcc = Account(
                    id = 11L,
                    uid = "a11",
                    name = "旧招行卡",
                    nameNormalized = normalizeAccountName("旧招行卡"),
                    accountType = AccountType.ASSET,
                    isArchived = accArchived,
                )
                val otherArchivedAcc = Account(
                    id = 12L,
                    uid = "a12",
                    name = "已销卡",
                    nameNormalized = normalizeAccountName("已销卡"),
                    accountType = AccountType.ASSET,
                    isArchived = true,
                )

                val allCats = listOf(activeCat, targetCat, otherArchivedCat)
                val allAccs = listOf(activeAcc, targetAcc, otherArchivedAcc)

                // Selected archived item MUST be visible and prepended; unrelated archived items remain hidden.
                val visibleCats = selectableMerchantRuleCategories(allCats, dir, targetCat.id)
                visibleCats.any { it.id == targetCat.id }.shouldBeTrue()
                visibleCats.any { it.id == activeCat.id }.shouldBeTrue()
                visibleCats.none { it.id == otherArchivedCat.id }.shouldBeTrue()
                if (catArchived) {
                    visibleCats.first().id shouldBe targetCat.id
                    formatMerchantRuleCategoryLabel(targetCat) shouldBe "咖啡（已归档）"
                } else {
                    formatMerchantRuleCategoryLabel(targetCat) shouldBe "咖啡"
                }

                val visibleAccs = selectableMerchantRuleAccounts(allAccs, targetAcc.id)
                visibleAccs.any { it.id == targetAcc.id }.shouldBeTrue()
                visibleAccs.any { it.id == activeAcc.id }.shouldBeTrue()
                visibleAccs.none { it.id == otherArchivedAcc.id }.shouldBeTrue()
                if (accArchived) {
                    visibleAccs.first().id shouldBe targetAcc.id
                    formatMerchantRuleAccountLabel(targetAcc) shouldBe "旧招行卡（已归档）"
                } else {
                    formatMerchantRuleAccountLabel(targetAcc) shouldBe "旧招行卡"
                }

                // Card & dialog archived hints accurately distinguish active, partially archived, and fully archived targets.
                val cardHint = formatMerchantRuleArchivedHint(targetCat, targetAcc)
                val dialogHint = formatMerchantRuleDialogArchivedHint(targetCat, targetAcc)
                when {
                    catArchived && accArchived -> {
                        cardHint.shouldNotBeNull().shouldContain("请点击重选")
                        dialogHint.shouldNotBeNull().shouldContain("不会生效")
                    }
                    catArchived || accArchived -> {
                        cardHint.shouldNotBeNull().shouldContain("将被跳过")
                        dialogHint.shouldNotBeNull().shouldContain("不会生效")
                    }
                    else -> {
                        cardHint.shouldBeNull()
                        dialogHint.shouldBeNull()
                    }
                }

                // Single archived target with the other target null must also warn "请点击重选".
                if (catArchived) {
                    formatMerchantRuleArchivedHint(targetCat, null).shouldNotBeNull().shouldContain("请点击重选")
                }
                if (accArchived) {
                    formatMerchantRuleArchivedHint(null, targetAcc).shouldNotBeNull().shouldContain("请点击重选")
                }
            }

            val repoRoot = locateRepoRoot()
            val screenFile = java.io.File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/manage/MerchantRuleManageScreen.kt",
            )
            val screenText = screenFile.readText(Charsets.UTF_8)
            screenText shouldContain "allCategories = state.allCategories"
            screenText shouldContain "allAccounts = state.allAccounts"
            screenText shouldContain "selectableMerchantRuleCategories("
            screenText shouldContain "selectableMerchantRuleAccounts("
            screenText shouldContain "formatMerchantRuleCategoryLabel("
            screenText shouldContain "formatMerchantRuleAccountLabel("
            screenText shouldContain "formatMerchantRuleArchivedHint("
            screenText shouldContain "formatMerchantRuleDialogArchivedHint("
        }

    private fun locateRepoRoot(): java.io.File {
        var current: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (java.io.File(current, "settings.gradle.kts").isFile && java.io.File(current, "app/build.gradle.kts").isFile) {
                return current
            }
            val child = java.io.File(current, "qingjian")
            if (java.io.File(child, "settings.gradle.kts").isFile && java.io.File(child, "app/build.gradle.kts").isFile) {
                return child
            }
            current = current.parentFile
        }
        error("Unable to locate QingJian repository root")
    }
}
