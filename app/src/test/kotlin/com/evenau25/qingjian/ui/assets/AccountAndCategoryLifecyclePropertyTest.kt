/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.assets

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.components.AllAccountBrandSpecs
import com.evenau25.qingjian.ui.components.resolveAccountBrandSpec
import com.evenau25.qingjian.ui.manage.formatCategoryDeleteSnackbar
import com.evenau25.qingjian.ui.state.accountGroupLabel
import com.evenau25.qingjian.ui.state.accountKindGroupKey
import com.evenau25.qingjian.ui.state.restoreAccountById
import com.evenau25.qingjian.ui.state.restoreCategoryById
import com.evenau25.qingjian.ui.state.saveAccountValidated
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.collection
import io.kotest.property.exhaustive.enum
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File

/**
 * Unit & property-based tests covering `BUG-024`:
 * - Accounts with historical transactions (as `accountId` or `toAccountId`) cannot switch
 *   `AccountType.ASSET <-> LIABILITY`, protecting historical `accountEffectCents` and balance invariants.
 * - Switching from `LIABILITY` with invalid `limitText` / `billDayText` / `repayDayText` back to
 *   `ASSET` clears hidden liability validation errors and unlocks `canSave`.
 * - Archived accounts & categories can be restored cleanly and delete/archive feedback is distinct.
 */
@OptIn(ExperimentalKotest::class)
class AccountAndCategoryLifecyclePropertyTest {

    private class FakeTxRunner : TransactionRunner {
        override suspend fun <T> inTransaction(block: suspend () -> T): T = block()
    }

    private class FakeAccountRepo(initial: List<Account> = emptyList()) : AccountRepositoryPort {
        val items = linkedMapOf<Long, Account>()
        private var nextId = 100L

        init {
            initial.forEach { items[it.id] = it }
        }

        override fun observeAll(includeArchived: Boolean): Flow<List<Account>> =
            MutableStateFlow(items.values.filter { includeArchived || !it.isArchived })

        override suspend fun getAll(includeArchived: Boolean): List<Account> =
            items.values.filter { includeArchived || !it.isArchived }

        override suspend fun getById(id: Long): Account? = items[id]
        override suspend fun getByUid(uid: String): Account? = items.values.firstOrNull { it.uid == uid }
        override suspend fun getByNormalizedName(nameNormalized: String): Account? =
            items.values.firstOrNull { it.nameNormalized == nameNormalized }

        override suspend fun upsert(account: Account): Long {
            val id = if (account.id > 0L) account.id else nextId++
            items[id] = account.copy(id = id)
            return id
        }

        override suspend fun applyBalanceDelta(accountId: Long, deltaCents: Long, updatedAtMs: Long) = Unit
        override suspend fun updateOpeningAndBalance(
            accountId: Long,
            newInitialBalanceCents: Long,
            newBalanceCents: Long,
            updatedAtMs: Long,
        ) = Unit

        override suspend fun rename(accountId: Long, newName: String, newNameNormalized: String, updatedAtMs: Long) = Unit
        override suspend fun deleteById(id: Long) { items.remove(id) }
        override suspend fun clearAll() { items.clear() }
    }

    private class FakeCategoryRepo(initial: List<Category> = emptyList()) : CategoryRepositoryPort {
        val items = linkedMapOf<Long, Category>()

        init {
            initial.forEach { items[it.id] = it }
        }

        override fun observeAll(includeArchived: Boolean): Flow<List<Category>> =
            flowOf(items.values.filter { includeArchived || !it.isArchived })

        override suspend fun getAll(includeArchived: Boolean): List<Category> =
            items.values.filter { includeArchived || !it.isArchived }

        override suspend fun getById(id: Long): Category? = items[id]
        override suspend fun getByUid(uid: String): Category? = items.values.firstOrNull { it.uid == uid }
        override suspend fun findByDirectionAndName(direction: Direction, name: String): Category? =
            items.values.firstOrNull { it.direction == direction && it.name == name }

        override suspend fun getFallbackCategory(direction: Direction): Category? = null
        override suspend fun upsert(category: Category): Long {
            items[category.id] = category
            return category.id
        }

        override suspend fun deleteById(id: Long) { items.remove(id) }
        override suspend fun clearAll() { items.clear() }
    }

    private class FakeTransactionRepo(private val rows: List<Transaction>) : TransactionRepositoryPort {
        override fun observeByLedger(ledgerId: Long, startMs: Long, endExclusiveMs: Long): Flow<List<Transaction>> = flowOf(rows)
        override fun observeByAccount(accountId: Long): Flow<List<Transaction>> =
            flowOf(rows.filter { it.accountId == accountId || it.toAccountId == accountId })

        override suspend fun getAll(): List<Transaction> = rows
        override suspend fun getById(id: Long): Transaction? = rows.firstOrNull { it.id == id }
        override suspend fun getByUid(uid: String): Transaction? = rows.firstOrNull { it.uid == uid }
        override suspend fun getByLedgerAndPeriod(ledgerId: Long, startMs: Long, endExclusiveMs: Long): List<Transaction> = rows
        override suspend fun getRecent(sinceMs: Long, limit: Int): List<Transaction> = rows.take(limit)
        override suspend fun getByImportBatch(batchId: Long): List<Transaction> = emptyList()
        override suspend fun getLinkedRefunds(originalTxId: Long): List<Transaction> = emptyList()
        override suspend fun sumLinkedRefunds(originalTxId: Long): Long = 0L
        override suspend fun hasAnyForAccount(accountId: Long): Boolean =
            rows.any { it.accountId == accountId || it.toAccountId == accountId }
        override suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean = false
        override suspend fun findByExternalTxId(externalTxId: String): List<Transaction> = emptyList()
        override suspend fun insert(transaction: Transaction): Long = transaction.id
        override suspend fun update(transaction: Transaction) = Unit
        override suspend fun updateMerchant(transactionId: Long, newMerchant: String, updatedAtMs: Long) = Unit
        override suspend fun deleteById(id: Long) = Unit
        override suspend fun clearAll() = Unit
    }

    private fun sampleAccount(
        id: Long,
        name: String = "测试账户",
        type: AccountType = AccountType.ASSET,
        initialCents: Long = 10_000L,
        balanceCents: Long = 8_000L,
        isArchived: Boolean = false,
    ) = Account(
        id = id,
        uid = "acc-$id",
        name = name,
        nameNormalized = normalizeAccountName(name),
        accountType = type,
        initialBalanceCents = initialCents,
        balanceCents = balanceCents,
        creditLimitCents = if (type == AccountType.LIABILITY) 500_000L else null,
        billDay = if (type == AccountType.LIABILITY) 10 else null,
        repayDay = if (type == AccountType.LIABILITY) 25 else null,
        isArchived = isArchived,
    )

    @Test
    fun `BUG-024 switching from LIABILITY with invalid liability fields back to ASSET unlocks canSave`() =
        runBugProperty(
            bugId = "BUG-024",
            testName = "hiddenLiabilityErrorsNeverLockAssetSave",
            iterations = 80,
        ) { config ->
            val badLimitArb = Arb.element("abc", "-100", "1.234", "999999999999999")
            val badDayArb = Arb.element("0", "32", "99", "-5", "abc")

            checkAll(config, badLimitArb, badDayArb, badDayArb, Arb.boolean()) { badLimit, badBill, badRepay, isEdit ->
                val liabilityResult = validateAccountEdit(
                    AccountEditFormInput(
                        name = "招行卡",
                        existingAccountId = if (isEdit) 1L else null,
                        originalType = AccountType.LIABILITY,
                        accountType = AccountType.LIABILITY,
                        initialText = "0.00",
                        limitText = badLimit,
                        billDayText = badBill,
                        repayDayText = badRepay,
                        hasTransactions = false,
                        allAccounts = emptyList(),
                        saving = false,
                    ),
                )
                liabilityResult.limitError.shouldNotBeNull()
                liabilityResult.billError.shouldNotBeNull()
                liabilityResult.repayError.shouldNotBeNull()
                liabilityResult.canSave.shouldBeFalse()

                val assetResult = validateAccountEdit(
                    AccountEditFormInput(
                        name = "招行卡",
                        existingAccountId = if (isEdit) 1L else null,
                        originalType = AccountType.ASSET,
                        accountType = AccountType.ASSET,
                        initialText = "0.00",
                        limitText = badLimit,
                        billDayText = badBill,
                        repayDayText = badRepay,
                        hasTransactions = false,
                        allAccounts = emptyList(),
                        saving = false,
                    ),
                )
                assetResult.limitError.shouldBeNull()
                assetResult.billError.shouldBeNull()
                assetResult.repayError.shouldBeNull()
                assetResult.parsedLimit.shouldBeNull()
                assetResult.parsedBillDay.shouldBeNull()
                assetResult.parsedRepayDay.shouldBeNull()
                assetResult.canSave.shouldBeTrue()
            }
        }

    @Test
    fun `BUG-024 blocks ASSET-LIABILITY conversion whenever historical transactions exist`() =
        runBugProperty(
            bugId = "BUG-024",
            testName = "historicalTransactionsBlockAccountTypeSwitch",
            iterations = 60,
        ) { config ->
            val typeArb = Arb.enum<AccountType>()
            val kindArb = Arb.enum<TransactionKind>()
            val reviewArb = Arb.enum<TransactionReviewState>()

            checkAll(config, typeArb, kindArb, reviewArb, Arb.boolean()) { origType, txKind, reviewState, asToAccount ->
                val targetType = if (origType == AccountType.ASSET) AccountType.LIABILITY else AccountType.ASSET
                val account = sampleAccount(id = 7L, name = "主力卡", type = origType, initialCents = 10_000L, balanceCents = 7_500L)
                val tx = Transaction(
                    id = 1L,
                    uid = "tx-1",
                    ledgerId = 1L,
                    type = txKind,
                    amountCents = 2_500L,
                    accountId = if (asToAccount) 99L else account.id,
                    toAccountId = if (asToAccount) account.id else null,
                    occurredAtMs = 1_700_000_000_000L,
                    reviewState = reviewState,
                )
                val accountRepo = FakeAccountRepo(listOf(account))
                val txRepo = FakeTransactionRepo(listOf(tx))

                // Domain save guard must reject the conversion and leave persisted account intact.
                val err = shouldThrow<DomainValidationException> {
                    saveAccountValidated(
                        account = account.copy(accountType = targetType),
                        txRunner = FakeTxRunner(),
                        accountRepository = accountRepo,
                        transactionRepository = txRepo,
                        nowMs = 2_000L,
                    )
                }
                err.message.shouldNotBeNull().shouldContain("历史流水")
                accountRepo.getById(account.id)!!.accountType shouldBe origType
                accountRepo.getById(account.id)!!.balanceCents shouldBe 7_500L

                // UI validation guard must also block saving.
                val uiValidation = validateAccountEdit(
                    AccountEditFormInput(
                        name = account.name,
                        existingAccountId = account.id,
                        originalType = origType,
                        accountType = targetType,
                        initialText = "100.00",
                        limitText = "",
                        billDayText = "",
                        repayDayText = "",
                        hasTransactions = true,
                        allAccounts = listOf(account),
                        saving = false,
                    ),
                )
                uiValidation.typeChangeError.shouldNotBeNull()
                uiValidation.canSave.shouldBeFalse()
            }
        }

    @Test
    fun `BUG-024 allows ASSET-LIABILITY conversion with zero history and strips liability fields on ASSET`() =
        runTest {
            val account = sampleAccount(
                id = 9L,
                name = "新信用卡",
                type = AccountType.LIABILITY,
                initialCents = 5_000L,
                balanceCents = 5_000L,
            )
            val accountRepo = FakeAccountRepo(listOf(account))
            val txRepo = FakeTransactionRepo(emptyList())

            saveAccountValidated(
                account = account.copy(
                    accountType = AccountType.ASSET,
                    initialBalanceCents = 8_000L,
                    creditLimitCents = 500_000L,
                    billDay = 10,
                    repayDay = 25,
                ),
                txRunner = FakeTxRunner(),
                accountRepository = accountRepo,
                transactionRepository = txRepo,
                nowMs = 3_000L,
            )

            val saved = accountRepo.getById(9L).shouldNotBeNull()
            saved.accountType shouldBe AccountType.ASSET
            saved.initialBalanceCents shouldBe 8_000L
            saved.balanceCents shouldBe 8_000L
            saved.creditLimitCents.shouldBeNull()
            saved.billDay.shouldBeNull()
            saved.repayDay.shouldBeNull()
        }

    @Test
    fun `BUG-024 restores archived accounts and categories and distinguishes delete vs archive snackbar`() =
        runBugProperty(
            bugId = "BUG-024",
            testName = "archiveRestoreAndDeleteSnackbarDistinction",
            iterations = 40,
        ) { config ->
            checkAll(config, Arb.long(1L..1_000_000L), Arb.enum<Direction>()) { balance, dir ->
                val archivedAccount = sampleAccount(
                    id = 21L,
                    name = "旧银行卡",
                    balanceCents = balance,
                    isArchived = true,
                )
                val accountRepo = FakeAccountRepo(listOf(archivedAccount))
                val restoredAcc = restoreAccountById(archivedAccount.id, accountRepo, nowMs = 9_999L)
                restoredAcc.isArchived.shouldBeFalse()
                restoredAcc.balanceCents shouldBe balance
                accountRepo.getById(archivedAccount.id)!!.isArchived.shouldBeFalse()

                // Duplicate hint mentions recovery when colliding with an archived account.
                val dupValidation = validateAccountEdit(
                    AccountEditFormInput(
                        name = "旧银行卡",
                        existingAccountId = null,
                        originalType = AccountType.ASSET,
                        accountType = AccountType.ASSET,
                        initialText = "0",
                        limitText = "",
                        billDayText = "",
                        repayDayText = "",
                        hasTransactions = false,
                        allAccounts = listOf(archivedAccount),
                        saving = false,
                    ),
                )
                dupValidation.nameError.shouldNotBeNull().shouldContain("已归档")

                val archivedCategory = Category(
                    id = 31L,
                    uid = "cat-31",
                    name = "奶茶",
                    direction = dir,
                    isArchived = true,
                )
                val categoryRepo = FakeCategoryRepo(listOf(archivedCategory))
                val restoredCat = restoreCategoryById(archivedCategory.id, categoryRepo)
                restoredCat.isArchived.shouldBeFalse()
                categoryRepo.getById(archivedCategory.id)!!.isArchived.shouldBeFalse()

                formatCategoryDeleteSnackbar("奶茶", deleted = true) shouldContain "已删除分类"
                formatCategoryDeleteSnackbar("奶茶", deleted = false) shouldContain "已归档分类"
            }
        }

    @Test
    fun `T3 five account type presets map cleanly to valid brand icons colors and accountKindGroupKey`() =
        runBugProperty(
            bugId = "T3",
            testName = "fiveAccountTypePresetsValidBrandIconsAndGroupMapping",
            iterations = 60,
        ) { config ->
            AccountTypePresets.map { it.groupKey } shouldContainExactly listOf(
                "mobile",
                "bank",
                "cash",
                "liability",
                "other",
            )
            AccountTypePresets.map { it.title } shouldContainExactly listOf(
                "移动支付",
                "银行储蓄",
                "现金",
                "信用负债",
                "理财与其他",
            )

            val validIconKeys = AllAccountBrandSpecs.map { it.iconKey }.toSet()
            val colorHexRegex = Regex("^#[0-9A-Fa-f]{6}$")

            checkAll(
                config.copy(iterations = AccountTypePresets.size),
                Exhaustive.collection(AccountTypePresets),
            ) { preset ->
                (preset.iconKey in validIconKeys).shouldBeTrue()
                colorHexRegex.matches(preset.defaultColorHex).shouldBeTrue()

                val brandSpec = resolveAccountBrandSpec(iconKey = preset.iconKey)
                brandSpec.iconKey shouldBe preset.iconKey
                brandSpec.defaultColorHex shouldBe preset.defaultColorHex

                val created = sampleAccount(id = 1L, name = preset.title, type = preset.accountType).copy(
                    kind = preset.kind,
                    iconKey = preset.iconKey,
                    colorHex = preset.defaultColorHex,
                )
                accountKindGroupKey(created) shouldBe preset.groupKey
                accountGroupLabel(preset.groupKey) shouldBe preset.title
                resolveAccountTypePreset(preset.accountType, preset.kind) shouldBe preset

                val summary = formatAccountTypeSummary(preset.accountType, preset.kind)
                summary shouldContain preset.title
                summary shouldContain if (preset.accountType == AccountType.LIABILITY) "负债账户" else "资产账户"
            }

            // Legacy kinds (e.g., wechat/alipay/bank_abc/credit_huabei/custom) resolve to the matching preset & same AccountType.
            val legacyKindArb = Arb.element("wechat", "alipay", "ewallet", "bank", "bank_abc", "cash", "credit_card", "credit_huabei", "invest", "custom", "")
            checkAll(config, Arb.enum<AccountType>(), legacyKindArb) { type, kind ->
                val resolved = resolveAccountTypePreset(type, kind)
                resolved.accountType shouldBe type
            }
        }

    @Test
    fun `T3 preset reselection enforces ASSET-LIABILITY lock when transactions exist and preserves specific brand icons`() =
        runBugProperty(
            bugId = "T3",
            testName = "presetReselectionTransactionLockAndIconSync",
        ) { config ->
            checkAll(
                config.copy(iterations = AccountTypePresets.size * AccountType.entries.size * 2),
                Exhaustive.collection(AccountTypePresets),
                Exhaustive.enum<AccountType>(),
                Exhaustive.boolean(),
            ) { targetPreset, origType, hasTransactions ->
                val allowed = canSelectAccountTypePreset(targetPreset, origType, hasTransactions)
                val expectedAllowed = !hasTransactions || targetPreset.accountType == origType
                allowed shouldBe expectedAllowed

                val currentKind = if (origType == AccountType.LIABILITY) "credit_card" else "custom"
                val genericResult = applyAccountTypePresetReselection(
                    preset = targetPreset,
                    currentType = origType,
                    originalType = origType,
                    currentKind = currentKind,
                    currentIconKey = if (origType == AccountType.LIABILITY) "account_credit" else "account_invest",
                    currentColorHex = if (origType == AccountType.LIABILITY) "#E06B58" else "#2C8CE0",
                    hasTransactions = hasTransactions,
                )
                if (!expectedAllowed) {
                    genericResult.shouldBeNull()
                } else {
                    val applied = genericResult.shouldNotBeNull()
                    applied.accountType shouldBe targetPreset.accountType
                    if (resolveAccountTypePreset(origType, currentKind).groupKey != targetPreset.groupKey) {
                        applied.kind shouldBe targetPreset.kind
                        applied.iconKey shouldBe targetPreset.iconKey
                        applied.colorHex shouldBe targetPreset.defaultColorHex
                    }
                }

                // Specific brand icon (e.g., CMB bank) is preserved when switching between allowed presets.
                val brandResult = applyAccountTypePresetReselection(
                    preset = targetPreset,
                    currentType = origType,
                    originalType = origType,
                    currentKind = currentKind,
                    currentIconKey = "account_bank_cmb",
                    currentColorHex = "#C8161D",
                    hasTransactions = hasTransactions,
                )
                if (!expectedAllowed) {
                    brandResult.shouldBeNull()
                } else {
                    val applied = brandResult.shouldNotBeNull()
                    applied.iconKey shouldBe "account_bank_cmb"
                    applied.colorHex shouldBe "#C8161D"
                }
            }
        }

    @Test
    fun `T3 hasEffectiveAccountEditChanges handles icon color type and hidden liability fields accurately`() {
        // Unchanged baseline (including case-only color differences and hidden asset liability fields) -> false.
        hasEffectiveAccountEditChanges(
            name = "招行卡", origName = "招行卡",
            accountType = AccountType.ASSET, origType = AccountType.ASSET,
            kind = "bank", origKind = "bank",
            iconKey = "account_bank_cmb", origIcon = "account_bank_cmb",
            colorHex = "#c8161d", origColor = "#C8161D",
            initialText = "100.00", origInitialStr = "100.00",
            limitText = "9999", origLimitStr = "",
            billDayText = "15", origBillStr = "",
            repayDayText = "25", origRepayStr = "",
            includeInNetWorth = true, origInclude = true,
            note = "尾号8888", origNote = "尾号8888",
        ).shouldBeFalse()

        // Changing icon/brand color -> true.
        hasEffectiveAccountEditChanges(
            name = "招行卡", origName = "招行卡",
            accountType = AccountType.ASSET, origType = AccountType.ASSET,
            kind = "bank", origKind = "bank",
            iconKey = "account_bank_icbc", origIcon = "account_bank_cmb",
            colorHex = "#C7000B", origColor = "#C8161D",
            initialText = "100.00", origInitialStr = "100.00",
            limitText = "", origLimitStr = "",
            billDayText = "", origBillStr = "",
            repayDayText = "", origRepayStr = "",
            includeInNetWorth = true, origInclude = true,
            note = "", origNote = "",
        ).shouldBeTrue()

        // Changing includeInNetWorth or note -> true.
        hasEffectiveAccountEditChanges(
            name = "招行卡", origName = "招行卡",
            accountType = AccountType.ASSET, origType = AccountType.ASSET,
            kind = "bank", origKind = "bank",
            iconKey = "account_bank_cmb", origIcon = "account_bank_cmb",
            colorHex = "#C8161D", origColor = "#C8161D",
            initialText = "100.00", origInitialStr = "100.00",
            limitText = "", origLimitStr = "",
            billDayText = "", origBillStr = "",
            repayDayText = "", origRepayStr = "",
            includeInNetWorth = false, origInclude = true,
            note = "", origNote = "",
        ).shouldBeTrue()
    }

    @Test
    fun `T3 account edit UI removes preview card accent swatches channel defaults and filter chips while gating modals`() {
        val repoRoot = locateRepoRoot()
        val assetsDir = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/assets")
        val rootCenterDir = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/rootcenter")
        val presetFile = File(assetsDir, "AccountTypePresetPicker.kt")
        val iconPickerFile = File(assetsDir, "AccountEditIconPicker.kt")
        val editScreenFile = File(assetsDir, "AccountEditScreen.kt")
        val assetsScreenFile = File(assetsDir, "AssetsScreen.kt")
        val assetsRowsFile = File(assetsDir, "AssetsHeroAndRows.kt")
        val rootCenterScreenFile = File(rootCenterDir, "RootCenterScreen.kt")

        presetFile.isFile.shouldBeTrue()
        iconPickerFile.isFile.shouldBeTrue()
        editScreenFile.isFile.shouldBeTrue()
        assetsScreenFile.isFile.shouldBeTrue()
        assetsRowsFile.isFile.shouldBeTrue()
        rootCenterScreenFile.isFile.shouldBeTrue()
        File(rootCenterDir, "RootCenterChannelDefaultCard.kt").exists().shouldBeFalse()

        val presetText = presetFile.readText(Charsets.UTF_8)
        val iconPickerText = iconPickerFile.readText(Charsets.UTF_8)
        val editScreenText = editScreenFile.readText(Charsets.UTF_8)
        val assetsScreenText = assetsScreenFile.readText(Charsets.UTF_8)
        val assetsRowsText = assetsRowsFile.readText(Charsets.UTF_8)
        val rootCenterText = rootCenterScreenFile.readText(Charsets.UTF_8)

        presetText shouldContain "ModalBottomSheet("
        presetText shouldContain "LocalAppLocked.current"

        iconPickerText shouldContain "ModalBottomSheet("
        iconPickerText shouldContain "LocalAppLocked.current"
        iconPickerText shouldNotContain "AccountEditLivePreviewCard"
        iconPickerText shouldNotContain "AccountEditIconAndColorCard"
        iconPickerText shouldNotContain "SelectableAccentColors"
        iconPickerText shouldNotContain "主题色"
        iconPickerText shouldNotContain "AccountChannelDefaultDialog"

        editScreenText shouldContain "AccountTypePresetStep("
        editScreenText shouldContain "AccountTypePresetSheet("
        editScreenText shouldContain "AccountIconPickerSheet("
        editScreenText shouldContain "LocalAppLocked.current"
        editScreenText shouldNotContain "AccountEditLivePreviewCard"
        editScreenText shouldNotContain "AccountEditIconAndColorCard"
        editScreenText shouldNotContain "SelectableAccentColors"
        editScreenText shouldNotContain "FilterChip("
        editScreenText shouldNotContain "AccountChannelDefaultDialog"
        editScreenText shouldNotContain "自动记账默认渠道"

        assetsScreenText shouldNotContain "buildAccountChannelBadges"
        assetsScreenText shouldNotContain "formatAccountAutoDefaultBadge"
        assetsRowsText shouldNotContain "ChannelMicroBadge"

        rootCenterText shouldNotContain "RootCenterChannelDefaultCard"
        rootCenterText shouldContain "自动记账默认账本"
    }

    @Test
    fun `P1-8 account edit delete routes hard-delete back to AssetsRoute and surfaces archive-fallback feedback`() =
        runBugProperty(
            bugId = "P1-8",
            testName = "accountDeleteNavTargetAndArchiveFallbackFeedback",
            iterations = 40,
        ) { config ->
            val names = listOf("招行储蓄卡", "旧信用卡", "备用零钱", "现金钱包")
            checkAll(
                config,
                Arb.element(names),
                Arb.boolean(),
                Arb.boolean(),
            ) { name, wasArchived, deleted ->
                val outcome = resolveAccountDeleteOutcomeUi(
                    accountName = name,
                    wasArchived = wasArchived,
                    deleted = deleted,
                )
                outcome.snackbarMessage shouldContain name
                when {
                    deleted -> {
                        outcome.navTarget shouldBe AccountDeleteNavTarget.POP_TO_ASSETS
                        outcome.snackbarMessage shouldContain "已删除账户"
                    }
                    wasArchived -> {
                        outcome.navTarget shouldBe AccountDeleteNavTarget.POP_BACK_ONE
                        outcome.snackbarMessage shouldContain "历史流水"
                        outcome.snackbarMessage shouldContain "保留为归档状态"
                        outcome.snackbarMessage shouldContain "不可永久删除"
                    }
                    else -> {
                        outcome.navTarget shouldBe AccountDeleteNavTarget.POP_BACK_ONE
                        outcome.snackbarMessage shouldContain "历史流水"
                        outcome.snackbarMessage shouldContain "已自动归档"
                    }
                }
            }

            val repoRoot = locateRepoRoot()
            val editScreenText = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/assets/AccountEditScreen.kt",
            ).readText(Charsets.UTF_8)
            val appRootText = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/nav/AppRoot.kt",
            ).readText(Charsets.UTF_8)

            editScreenText shouldContain "onAccountDeletedOrArchived"
            editScreenText shouldContain "resolveAccountDeleteOutcomeUi("
            editScreenText shouldContain "formatAccountDeleteDialogMessage("
            appRootText shouldContain "onAccountDeletedOrArchived"
            appRootText shouldContain "popBackStack(AssetsRoute, inclusive = false)"
            appRootText shouldContain "outcome.snackbarMessage"

            // P1-13: archiving an account with active recurring rules reports exact pause count.
            val pausedWithTx = resolveAccountDeleteOutcomeUi(
                accountName = "招行卡",
                wasArchived = false,
                deleted = false,
                pausedRecurringCount = 2,
                hasTransactions = true,
            )
            pausedWithTx.navTarget shouldBe AccountDeleteNavTarget.POP_BACK_ONE
            pausedWithTx.snackbarMessage shouldContain "历史流水"
            pausedWithTx.snackbarMessage shouldContain "已自动暂停 2 条周期记账"

            val pausedRecurringOnly = resolveAccountDeleteOutcomeUi(
                accountName = "旧房租卡",
                wasArchived = false,
                deleted = false,
                pausedRecurringCount = 1,
                hasTransactions = false,
            )
            pausedRecurringOnly.snackbarMessage shouldContain "关联周期规则"
            pausedRecurringOnly.snackbarMessage shouldContain "已自动暂停 1 条周期记账"
            formatAccountDeleteDialogMessage(activeBoundRecurringCount = 2) shouldContain "2 条启用中周期记账"
            formatAccountDeleteDialogMessage(activeBoundRecurringCount = 0) shouldNotContain "自动暂停"
        }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").isFile && File(current, "app/build.gradle.kts").isFile) {
                return current
            }
            val child = File(current, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                return child
            }
            current = current.parentFile
        }
        error("Unable to locate QingJian repository root")
    }
}
