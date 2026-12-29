/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.db.AccountChannelDefaultEntity
import com.evenau25.qingjian.data.db.AccountEntity
import com.evenau25.qingjian.data.db.BudgetEntity
import com.evenau25.qingjian.data.db.CategoryEntity
import com.evenau25.qingjian.data.db.DatabaseSeeder
import com.evenau25.qingjian.data.db.DbOpenDecision
import com.evenau25.qingjian.data.db.ImportBatchEntity
import com.evenau25.qingjian.data.db.LedgerEntity
import com.evenau25.qingjian.data.db.MerchantRuleEntity
import com.evenau25.qingjian.data.db.PreUpgradeDbGuard
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.db.RecognitionTaskEntity
import com.evenau25.qingjian.data.db.RecurringRuleEntity
import com.evenau25.qingjian.data.db.RoomMigrations
import com.evenau25.qingjian.data.db.TransactionEntity
import com.evenau25.qingjian.data.db.TransactionIdentityEntity
import com.evenau25.qingjian.data.db.TrashedTransactionEntity
import com.evenau25.qingjian.data.repo.RoomAccountRepository
import com.evenau25.qingjian.data.repo.RoomCategoryRepository
import com.evenau25.qingjian.data.repo.RoomLedgerRepository
import com.evenau25.qingjian.data.repo.RoomTransactionRepository
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.DomainConstraintException
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.ClockPort
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real native-SQLite Room integration tests covering schema migrations (`v1 -> v2 -> v3` and
 * standalone `v2 -> v3`), `DatabaseConstraints` CHECK/UNIQUE triggers, foreign-key RESTRICT /
 * SET NULL / CASCADE behavior, multi-leg account queries, `DatabaseSeeder`, and `PreUpgradeDbGuard`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RealSqliteRoomIntegrationTest {

    private companion object {
        val EXPECTED_TRIGGERS: Set<String> = setOf(
            "trg_qj_v1_tx_check_ins",
            "trg_qj_v1_tx_check_upd",
            "trg_qj_v1_recurring_check_ins",
            "trg_qj_v1_recurring_check_upd",
            "trg_qj_v1_cat_root_unique_ins",
            "trg_qj_v1_cat_root_unique_upd",
            "trg_qj_v1_budgets_unique_ins",
            "trg_qj_v1_budgets_unique_upd",
            "trg_qj_v4_tx_discount_ins",
            "trg_qj_v4_tx_discount_upd",
        )

        val EXPECTED_V4_TABLES: Set<String> = setOf(
            "ledgers",
            "accounts",
            "categories",
            "transactions",
            "budgets",
            "recurring_rules",
            "import_batches",
            "recognition_tasks",
            "account_channel_defaults",
            "transaction_identities",
            "capture_events",
            "diagnostic_events",
            "merchant_rules",
        )

        val EXPECTED_V5_TABLES: Set<String> = EXPECTED_V4_TABLES + "trashed_transactions"

        val EXPECTED_TRASH_INDICES: Set<String> = setOf(
            "idx_trashed_tx_deleted_at",
            "idx_trashed_tx_uid",
        )

        val EXPECTED_MERCHANT_RULE_INDICES: Set<String> = setOf(
            "idx_merchant_rules_unique",
            "idx_merchant_rules_category",
            "idx_merchant_rules_account",
        )

        val dbSequence = AtomicInteger(0)
    }

    private val appContext: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun migrationV1ToV2ToV3DropsTemplatesCreatesMerchantRulesAndPreservesAllLiveRows() {
        runBlocking {
            val dbName = uniqueDbName()
            createDatabaseFromSchemaJson(dbName = dbName, version = 1) { sqlite ->
                seedAllCoreLiveRows(sqlite, tag = "v1")
                sqlite.execSQL(
                    "INSERT INTO templates (" +
                        "id, uid, name, ledger_id, type, amount_cents, category_id, account_id, " +
                        "to_account_id, merchant, note, sort_order, usage_count" +
                        ") VALUES (1, 'tpl-v1', '早餐模板', 1, 'EXPENSE', 1500, 1, 1, NULL, '包子铺', 'legacy', 0, 5)",
                )
            }

            val db = QingJianDatabase.open(
                context = appContext,
                dbName = dbName,
                migrations = RoomMigrations.ALL,
                allowMainThreadQueries = true,
            )
            try {
                val sqlDb = db.openHelper.writableDatabase
                queryUserVersion(sqlDb) shouldBe QingJianDatabase.SCHEMA_VERSION
                val tables = queryUserTableNames(sqlDb)
                tables shouldNotContain "templates"
                tables shouldContainExactlyInAnyOrder EXPECTED_V5_TABLES
                queryIndexNames(sqlDb, "merchant_rules") shouldContainExactlyInAnyOrder EXPECTED_MERCHANT_RULE_INDICES
                queryIndexNames(sqlDb, "trashed_transactions") shouldContainExactlyInAnyOrder EXPECTED_TRASH_INDICES
                queryTriggerNames(sqlDb) shouldContainExactlyInAnyOrder EXPECTED_TRIGGERS

                assertAllCoreLiveRowsPreserved(db, tag = "v1")

                val ruleId = db.merchantRuleDao().upsert(
                    MerchantRuleEntity(
                        direction = Direction.EXPENSE.name,
                        matchMode = MerchantMatchMode.EXACT_MERCHANT.name,
                        pattern = "瑞幸咖啡",
                        patternNormalized = "瑞幸咖啡",
                        categoryId = 2L,
                        accountId = 1L,
                        isAutoLearned = true,
                        hitCount = 3,
                        updatedAtMs = 1_700_000_009_000L,
                    ),
                )
                val storedRule = db.merchantRuleDao().findByKey(
                    direction = Direction.EXPENSE.name,
                    matchMode = MerchantMatchMode.EXACT_MERCHANT.name,
                    patternNormalized = "瑞幸咖啡",
                ).shouldNotBeNull()
                storedRule.id shouldBe ruleId
                storedRule.categoryId shouldBe 2L
                storedRule.accountId shouldBe 1L
                storedRule.hitCount shouldBe 3

                // Verify idx_merchant_rules_unique actually rejects duplicate keys at the SQLite layer.
                expectThrows<SQLiteConstraintException> {
                    sqlDb.execSQL(
                        "INSERT INTO merchant_rules (" +
                            "direction, match_mode, pattern, pattern_normalized, category_id, " +
                            "account_id, is_auto_learned, hit_count, updated_at_ms" +
                            ") VALUES ('EXPENSE', 'EXACT_MERCHANT', '瑞幸咖啡', '瑞幸咖啡', 2, 1, 1, 1, 1700000010000)",
                    )
                }
            } finally {
                db.close()
                appContext.deleteDatabase(dbName)
            }
        }
    }

    @Test
    fun migrationV2ToV3StandaloneCreatesMerchantRulesAndPreservesLiveData() {
        runBlocking {
            val dbName = uniqueDbName()
            createDatabaseFromSchemaJson(dbName = dbName, version = 2) { sqlite ->
                seedAllCoreLiveRows(sqlite, tag = "v2")
            }

            val db = QingJianDatabase.open(
                context = appContext,
                dbName = dbName,
                migrations = arrayOf(
                    RoomMigrations.MIGRATION_2_3,
                    RoomMigrations.MIGRATION_3_4,
                    RoomMigrations.MIGRATION_4_5,
                ),
                allowMainThreadQueries = true,
            )
            try {
                val sqlDb = db.openHelper.writableDatabase
                queryUserVersion(sqlDb) shouldBe QingJianDatabase.SCHEMA_VERSION
                queryUserTableNames(sqlDb) shouldContainExactlyInAnyOrder EXPECTED_V5_TABLES
                queryIndexNames(sqlDb, "merchant_rules") shouldContainExactlyInAnyOrder EXPECTED_MERCHANT_RULE_INDICES
                queryIndexNames(sqlDb, "trashed_transactions") shouldContainExactlyInAnyOrder EXPECTED_TRASH_INDICES
                queryTriggerNames(sqlDb) shouldContainExactlyInAnyOrder EXPECTED_TRIGGERS

                assertAllCoreLiveRowsPreserved(db, tag = "v2")

                db.merchantRuleDao().upsert(
                    MerchantRuleEntity(
                        direction = Direction.INCOME.name,
                        matchMode = MerchantMatchMode.CONTAINS_KEYWORD.name,
                        pattern = "工资",
                        patternNormalized = "工资",
                        categoryId = 1L,
                        accountId = 2L,
                        isAutoLearned = false,
                        hitCount = 1,
                        updatedAtMs = 1_700_000_012_000L,
                    ),
                )
                val loaded = db.merchantRuleDao().getByDirection(Direction.INCOME.name)
                loaded shouldHaveSize 1
                loaded.single().pattern shouldBe "工资"
                loaded.single().accountId shouldBe 2L
            } finally {
                db.close()
                appContext.deleteDatabase(dbName)
            }
        }
    }

    @Test
    fun migrationV3ToV4StandaloneUpgradesWithPreExistingV1TriggersPreUpgradeGuardAndDiscountConstraints() {
        runBlocking {
            val dbName = uniqueDbName()
            val dbFile = appContext.getDatabasePath(dbName)
            val snapshotDir = File(appContext.filesDir, PreUpgradeDbGuard.SNAPSHOT_DIR_NAME)
            val metaFile = File(appContext.filesDir, PreUpgradeDbGuard.META_FILE_NAME)
            snapshotDir.deleteRecursively()
            metaFile.delete()
            appContext.deleteDatabase(dbName)

            try {
                createDatabaseFromSchemaJson(dbName = dbName, version = 3) { sqlite ->
                    seedAllCoreLiveRows(sqlite, tag = "v3")
                    sqlite.execSQL(
                        "INSERT INTO categories (" +
                            "id, uid, name, direction, icon_key, color_hex, parent_id, is_system, is_archived, sort_order" +
                            ") VALUES (3, 'cat-v3-inc', '工资薪酬', 'INCOME', 'category_salary', '#168557', NULL, 0, 0, 0)",
                    )
                    sqlite.execSQL(
                        "INSERT INTO transactions (" +
                            "id, uid, ledger_id, type, amount_cents, category_id, account_id, to_account_id, " +
                            "account_effect_cents, to_account_effect_cents, refund_of_id, merchant, note, " +
                            "occurred_at_ms, time_explicit, source, origin, external_tx_id, external_refund_id, " +
                            "review_state, duplicate_of_id, recurring_rule_id, recurring_due_day, import_batch_id, " +
                            "created_at_ms, updated_at_ms" +
                            ") VALUES " +
                            "(3, 'tx-v3-inc', 1, 'INCOME', 80000, 3, 1, NULL, 80000, 0, NULL, '发薪', 'note-inc', " +
                            "1700000004000, 1, 'MANUAL', '', NULL, NULL, 'POSTED', NULL, NULL, NULL, NULL, " +
                            "1700000004000, 1700000004000), " +
                            "(4, 'tx-v3-xfer', 1, 'TRANSFER', 12000, NULL, 1, 2, -12000, 12000, NULL, '互转', '', " +
                            "1700000005000, 1, 'MANUAL', '', NULL, NULL, 'POSTED', NULL, NULL, NULL, NULL, " +
                            "1700000005000, 1700000005000)",
                    )
                    sqlite.execSQL(
                        "INSERT INTO merchant_rules (" +
                            "id, direction, match_mode, pattern, pattern_normalized, category_id, account_id, " +
                            "is_auto_learned, hit_count, updated_at_ms" +
                            ") VALUES (1, 'EXPENSE', 'EXACT_MERCHANT', '瑞幸咖啡', '瑞幸咖啡', 2, 1, 1, 4, 1700000006000)",
                    )
                    // Pre-install all 8 legacy v1 triggers (including old sentinel trg_qj_v1_budgets_unique_upd)
                    // to prove real upgraded v3 databases still install the 2 new v4 discount triggers on open!
                    installLegacyV1Triggers(sqlite)
                }

                PreUpgradeDbGuard.readSqliteUserVersionReadOnly(dbFile) shouldBe 3
                val guard = PreUpgradeDbGuard.forContext(appContext, dbName = dbName)
                guard.recordOpened(currentDbVersion = 3, currentVersionCode = 5)

                // PreUpgradeDbGuard must snapshot the v3 DB before Room migrates to v4.
                val preUpgrade = guard.evaluate(currentDbVersion = 4, currentVersionCode = 6)
                    .shouldBeInstanceOf<DbOpenDecision.AllowOpen>()
                val snapshotFile = preUpgrade.snapshotFile.shouldNotBeNull()
                snapshotFile.isFile.shouldBeTrue()
                PreUpgradeDbGuard.readSqliteUserVersionReadOnly(snapshotFile) shouldBe 3
                SQLiteDatabase.openDatabase(snapshotFile.path, null, SQLiteDatabase.OPEN_READONLY).use { snapDb ->
                    queryScalarLong(snapDb, "SELECT COUNT(*) FROM transactions") shouldBe 4L
                    queryScalarLong(snapDb, "SELECT COUNT(*) FROM merchant_rules") shouldBe 1L
                }

                val db = QingJianDatabase.open(
                    context = appContext,
                    dbName = dbName,
                    migrations = arrayOf(RoomMigrations.MIGRATION_3_4, RoomMigrations.MIGRATION_4_5),
                    allowMainThreadQueries = true,
                )
                try {
                    val sqlDb = db.openHelper.writableDatabase
                    queryUserVersion(sqlDb) shouldBe QingJianDatabase.SCHEMA_VERSION
                    queryUserTableNames(sqlDb) shouldContainExactlyInAnyOrder EXPECTED_V5_TABLES
                    queryTriggerNames(sqlDb) shouldContainExactlyInAnyOrder EXPECTED_TRIGGERS

                    // Verify all v3 rows survived intact with discount_cents defaulted to 0.
                    assertAllCoreLiveRowsPreserved(db, tag = "v3", expectedCategoryCount = 3)
                    db.transactionDao().getByUid("tx-v3-exp").shouldNotBeNull().discountCents shouldBe 0L
                    db.transactionDao().getByUid("tx-v3-ref").shouldNotBeNull().discountCents shouldBe 0L
                    db.transactionDao().getByUid("tx-v3-inc").shouldNotBeNull().discountCents shouldBe 0L
                    db.transactionDao().getByUid("tx-v3-xfer").shouldNotBeNull().discountCents shouldBe 0L
                    db.merchantRuleDao().findByKey("EXPENSE", "EXACT_MERCHANT", "瑞幸咖啡")
                        .shouldNotBeNull().hitCount shouldBe 4

                    // EXPENSE with discountCents > amountCents (e.g. heavy coupon: actual ¥5.00, discount ¥25.00) succeeds.
                    val discountedId = db.transactionDao().insert(
                        sampleTransaction(
                            uid = "tx-v4-heavy-discount",
                            ledgerId = 1L,
                            type = TransactionKind.EXPENSE.name,
                            amountCents = 500L,
                            categoryId = 2L,
                            accountId = 1L,
                            discountCents = 2500L,
                        ),
                    )
                    val loadedDiscounted = db.transactionDao().getById(discountedId).shouldNotBeNull()
                    loadedDiscounted.amountCents shouldBe 500L
                    loadedDiscounted.discountCents shouldBe 2500L

                    // Updating EXPENSE discountCents succeeds.
                    db.transactionDao().update(loadedDiscounted.copy(discountCents = 1200L))
                    db.transactionDao().getById(discountedId).shouldNotBeNull().discountCents shouldBe 1200L

                    // INSERT trigger rejects negative discountCents and non-zero discountCents on INCOME/TRANSFER/REFUND.
                    expectThrows<SQLiteConstraintException> {
                        db.transactionDao().insert(
                            sampleTransaction(
                                uid = "tx-v4-neg-discount",
                                ledgerId = 1L,
                                amountCents = 1000L,
                                categoryId = 2L,
                                accountId = 1L,
                                discountCents = -1L,
                            ),
                        )
                    }.message.orEmpty() shouldContain "discount_cents >= 0"

                    for (badKind in listOf(TransactionKind.INCOME, TransactionKind.TRANSFER, TransactionKind.REFUND)) {
                        expectThrows<SQLiteConstraintException> {
                            db.transactionDao().insert(
                                sampleTransaction(
                                    uid = "tx-v4-bad-${badKind.name}",
                                    ledgerId = 1L,
                                    type = badKind.name,
                                    amountCents = 1000L,
                                    categoryId = if (badKind == TransactionKind.TRANSFER) null else 2L,
                                    accountId = 1L,
                                    toAccountId = if (badKind == TransactionKind.TRANSFER) 2L else null,
                                    refundOfId = if (badKind == TransactionKind.REFUND) 1L else null,
                                    discountCents = 50L,
                                ),
                            )
                        }.message.orEmpty() shouldContain "discount_cents only allowed for EXPENSE"
                    }

                    // UPDATE trigger rejects negative discountCents and retyping discounted EXPENSE without zeroing discount.
                    val currentDiscounted = db.transactionDao().getById(discountedId).shouldNotBeNull()
                    expectThrows<SQLiteConstraintException> {
                        db.transactionDao().update(currentDiscounted.copy(discountCents = -10L))
                    }.message.orEmpty() shouldContain "discount_cents >= 0"

                    expectThrows<SQLiteConstraintException> {
                        db.transactionDao().update(currentDiscounted.copy(type = TransactionKind.INCOME.name))
                    }.message.orEmpty() shouldContain "discount_cents only allowed for EXPENSE"

                    val incRow = db.transactionDao().getByUid("tx-v3-inc").shouldNotBeNull()
                    expectThrows<SQLiteConstraintException> {
                        db.transactionDao().update(incRow.copy(discountCents = 1L))
                    }.message.orEmpty() shouldContain "discount_cents only allowed for EXPENSE"

                    db.transactionDao().getById(discountedId).shouldNotBeNull().discountCents shouldBe 1200L
                } finally {
                    db.close()
                }

                // After upgrading to v5, PreUpgradeDbGuard blocks downgrading back to v3 without modifying a single byte.
                guard.recordOpened(currentDbVersion = QingJianDatabase.SCHEMA_VERSION, currentVersionCode = 8)
                PreUpgradeDbGuard.readSqliteUserVersionReadOnly(dbFile) shouldBe QingJianDatabase.SCHEMA_VERSION
                val v5Bytes = dbFile.readBytes()
                val blocked = guard.evaluate(currentDbVersion = 3, currentVersionCode = 5)
                    .shouldBeInstanceOf<DbOpenDecision.DowngradeBlocked>()
                blocked.installedDbVersion shouldBe 3
                blocked.existingDbVersion shouldBe QingJianDatabase.SCHEMA_VERSION
                dbFile.readBytes().contentEquals(v5Bytes).shouldBeTrue()
            } finally {
                snapshotDir.deleteRecursively()
                metaFile.delete()
                appContext.deleteDatabase(dbName)
            }
        }
    }

    @Test
    fun migrationV4ToV5StandaloneCreatesTrashedTransactionsAndPreservesLiveData() {
        runBlocking {
            val dbName = uniqueDbName()
            val dbFile = appContext.getDatabasePath(dbName)
            val snapshotDir = File(appContext.filesDir, PreUpgradeDbGuard.SNAPSHOT_DIR_NAME)
            val metaFile = File(appContext.filesDir, PreUpgradeDbGuard.META_FILE_NAME)
            snapshotDir.deleteRecursively()
            metaFile.delete()
            appContext.deleteDatabase(dbName)

            try {
                createDatabaseFromSchemaJson(dbName = dbName, version = 4) { sqlite ->
                    seedAllCoreLiveRows(sqlite, tag = "v4")
                }

                PreUpgradeDbGuard.readSqliteUserVersionReadOnly(dbFile) shouldBe 4
                val guard = PreUpgradeDbGuard.forContext(appContext, dbName = dbName)
                guard.recordOpened(currentDbVersion = 4, currentVersionCode = 7)
                val preUpgrade = guard.evaluate(currentDbVersion = 5, currentVersionCode = 8)
                    .shouldBeInstanceOf<DbOpenDecision.AllowOpen>()
                preUpgrade.snapshotFile.shouldNotBeNull().isFile.shouldBeTrue()

                val db = QingJianDatabase.open(
                    context = appContext,
                    dbName = dbName,
                    migrations = arrayOf(RoomMigrations.MIGRATION_4_5),
                    allowMainThreadQueries = true,
                )
                try {
                    val sqlDb = db.openHelper.writableDatabase
                    queryUserVersion(sqlDb) shouldBe 5
                    queryUserTableNames(sqlDb) shouldContainExactlyInAnyOrder EXPECTED_V5_TABLES
                    queryIndexNames(sqlDb, "trashed_transactions") shouldContainExactlyInAnyOrder EXPECTED_TRASH_INDICES
                    queryTriggerNames(sqlDb) shouldContainExactlyInAnyOrder EXPECTED_TRIGGERS

                    assertAllCoreLiveRowsPreserved(db, tag = "v4")

                    val oldId = db.trashedTransactionDao().insert(
                        TrashedTransactionEntity(
                            uid = "trash-old",
                            ledgerId = 1L,
                            ledgerNameSnapshot = "日常账本",
                            type = TransactionKind.EXPENSE.name,
                            amountCents = 1500L,
                            discountCents = 200L,
                            categoryId = 2L,
                            categoryNameSnapshot = "餐饮",
                            accountId = 1L,
                            accountNameSnapshot = "微信零钱",
                            merchant = "老店",
                            occurredAtMs = 1_700_000_000_000L,
                            source = TransactionSource.MANUAL.name,
                            identitiesSerialized = "alipay\t20261201",
                            deletedAtMs = 1_700_000_001_000L,
                        ),
                    )
                    val freshId = db.trashedTransactionDao().insert(
                        TrashedTransactionEntity(
                            uid = "trash-fresh",
                            ledgerId = 1L,
                            type = TransactionKind.REFUND.name,
                            amountCents = 500L,
                            refundOfUid = "tx-v4-exp",
                            merchant = "新店",
                            occurredAtMs = 1_700_000_050_000L,
                            source = TransactionSource.OCR.name,
                            deletedAtMs = 1_700_000_100_000L,
                        ),
                    )
                    db.trashedTransactionDao().getAll().map { it.id } shouldBe listOf(freshId, oldId)
                    db.trashedTransactionDao().findLatestByUid("trash-fresh").shouldNotBeNull().refundOfUid shouldBe "tx-v4-exp"
                    db.trashedTransactionDao().purgeOlderThan(1_700_000_050_000L) shouldBe 1
                    db.trashedTransactionDao().getAll().map { it.id } shouldBe listOf(freshId)
                    db.trashedTransactionDao().clearAll() shouldBe 1
                    db.trashedTransactionDao().getAll().shouldBeEmpty()
                } finally {
                    db.close()
                }
            } finally {
                snapshotDir.deleteRecursively()
                metaFile.delete()
                appContext.deleteDatabase(dbName)
            }
        }
    }

    @Test
    fun transactionTriggersRejectNonPositiveAmountAndSelfTransferOnInsertAndUpdate() {
        runBlocking {
            withFreshDb { db, _ ->
                val ledgerId = db.ledgerDao().insert(sampleLedger("l-tx"))
                val acc1 = db.accountDao().insert(sampleAccount("a-tx-1", "微信零钱"))
                val acc2 = db.accountDao().insert(sampleAccount("a-tx-2", "支付宝"))
                val catId = db.categoryDao().insert(sampleCategory("c-tx-1", "餐饮"))

                expectThrows<SQLiteConstraintException> {
                    db.transactionDao().insert(
                        sampleTransaction(
                            uid = "tx-zero",
                            ledgerId = ledgerId,
                            amountCents = 0L,
                            categoryId = catId,
                            accountId = acc1,
                        ),
                    )
                }.message.orEmpty() shouldContain "amount_cents > 0"

                expectThrows<SQLiteConstraintException> {
                    db.transactionDao().insert(
                        sampleTransaction(
                            uid = "tx-neg",
                            ledgerId = ledgerId,
                            amountCents = -250L,
                            categoryId = catId,
                            accountId = acc1,
                        ),
                    )
                }.message.orEmpty() shouldContain "amount_cents > 0"

                expectThrows<SQLiteConstraintException> {
                    db.transactionDao().insert(
                        sampleTransaction(
                            uid = "tx-self-xfer",
                            ledgerId = ledgerId,
                            type = TransactionKind.TRANSFER.name,
                            amountCents = 1000L,
                            categoryId = null,
                            accountId = acc1,
                            toAccountId = acc1,
                        ),
                    )
                }.message.orEmpty() shouldContain "account_id <> to_account_id"

                val expenseId = db.transactionDao().insert(
                    sampleTransaction(
                        uid = "tx-valid-exp",
                        ledgerId = ledgerId,
                        amountCents = 1800L,
                        categoryId = catId,
                        accountId = acc1,
                    ),
                )
                val transferId = db.transactionDao().insert(
                    sampleTransaction(
                        uid = "tx-valid-xfer",
                        ledgerId = ledgerId,
                        type = TransactionKind.TRANSFER.name,
                        amountCents = 5000L,
                        categoryId = null,
                        accountId = acc1,
                        toAccountId = acc2,
                    ),
                )

                val validExpense = db.transactionDao().getById(expenseId).shouldNotBeNull()
                val validTransfer = db.transactionDao().getById(transferId).shouldNotBeNull()

                expectThrows<SQLiteConstraintException> {
                    db.transactionDao().update(validExpense.copy(amountCents = 0L))
                }.message.orEmpty() shouldContain "amount_cents > 0"

                expectThrows<SQLiteConstraintException> {
                    db.transactionDao().update(validExpense.copy(amountCents = -1L))
                }.message.orEmpty() shouldContain "amount_cents > 0"

                expectThrows<SQLiteConstraintException> {
                    db.transactionDao().update(validTransfer.copy(toAccountId = acc1))
                }.message.orEmpty() shouldContain "account_id <> to_account_id"

                db.transactionDao().getById(expenseId).shouldNotBeNull().amountCents shouldBe 1800L
                db.transactionDao().getById(transferId).shouldNotBeNull().toAccountId shouldBe acc2
            }
        }
    }

    @Test
    fun recurringRuleTriggersRejectInvalidAmountIntervalAndSelfTransferOnInsertAndUpdate() {
        runBlocking {
            withFreshDb { db, _ ->
                val ledgerId = db.ledgerDao().insert(sampleLedger("l-rec"))
                val acc1 = db.accountDao().insert(sampleAccount("a-rec-1", "工资卡"))
                val acc2 = db.accountDao().insert(sampleAccount("a-rec-2", "储蓄卡"))
                val catId = db.categoryDao().insert(sampleCategory("c-rec-1", "居住"))

                expectThrows<SQLiteConstraintException> {
                    db.recurringRuleDao().insert(
                        sampleRecurringRule(
                            uid = "rr-amt-0",
                            ledgerId = ledgerId,
                            categoryId = catId,
                            accountId = acc1,
                            amountCents = 0L,
                        ),
                    )
                }.message.orEmpty() shouldContain "amount_cents > 0"

                expectThrows<SQLiteConstraintException> {
                    db.recurringRuleDao().insert(
                        sampleRecurringRule(
                            uid = "rr-amt-neg",
                            ledgerId = ledgerId,
                            categoryId = catId,
                            accountId = acc1,
                            amountCents = -100L,
                        ),
                    )
                }.message.orEmpty() shouldContain "amount_cents > 0"

                expectThrows<SQLiteConstraintException> {
                    db.recurringRuleDao().insert(
                        sampleRecurringRule(
                            uid = "rr-int-0",
                            ledgerId = ledgerId,
                            categoryId = catId,
                            accountId = acc1,
                            intervalCount = 0,
                        ),
                    )
                }.message.orEmpty() shouldContain "interval_count >= 1"

                expectThrows<SQLiteConstraintException> {
                    db.recurringRuleDao().insert(
                        sampleRecurringRule(
                            uid = "rr-self",
                            ledgerId = ledgerId,
                            type = TransactionKind.TRANSFER.name,
                            categoryId = null,
                            accountId = acc1,
                            toAccountId = acc1,
                        ),
                    )
                }.message.orEmpty() shouldContain "account_id <> to_account_id"

                val ruleId = db.recurringRuleDao().insert(
                    sampleRecurringRule(
                        uid = "rr-valid",
                        ledgerId = ledgerId,
                        type = TransactionKind.TRANSFER.name,
                        categoryId = null,
                        accountId = acc1,
                        toAccountId = acc2,
                        amountCents = 300_000L,
                        intervalCount = 1,
                    ),
                )
                val stored = db.recurringRuleDao().getById(ruleId).shouldNotBeNull()

                expectThrows<SQLiteConstraintException> {
                    db.recurringRuleDao().update(stored.copy(amountCents = 0L))
                }.message.orEmpty() shouldContain "amount_cents > 0"

                expectThrows<SQLiteConstraintException> {
                    db.recurringRuleDao().update(stored.copy(intervalCount = 0))
                }.message.orEmpty() shouldContain "interval_count >= 1"

                expectThrows<SQLiteConstraintException> {
                    db.recurringRuleDao().update(stored.copy(toAccountId = acc1))
                }.message.orEmpty() shouldContain "account_id <> to_account_id"

                val afterRejected = db.recurringRuleDao().getById(ruleId).shouldNotBeNull()
                afterRejected.amountCents shouldBe 300_000L
                afterRejected.intervalCount shouldBe 1
                afterRejected.toAccountId shouldBe acc2
            }
        }
    }

    @Test
    fun recurringRuleDaoGetDueRulesEnforcesStartEpochDayLowerBound() {
        runBlocking {
            withFreshDb { db, _ ->
                val ledgerId = db.ledgerDao().insert(sampleLedger("l-b07"))
                val acc1 = db.accountDao().insert(sampleAccount("a-b07-1", "工资卡"))
                val catId = db.categoryDao().insert(sampleCategory("c-b07-1", "居住"))

                val todayDay = 20_619L
                val tomorrowDay = todayDay + 1L

                val futureStartId = db.recurringRuleDao().insert(
                    sampleRecurringRule(
                        uid = "rr-b07-future-start",
                        ledgerId = ledgerId,
                        categoryId = catId,
                        accountId = acc1,
                    ).copy(
                        startEpochDay = tomorrowDay,
                        nextDueEpochDay = todayDay,
                        isEnabled = true,
                    ),
                )
                val validDueId = db.recurringRuleDao().insert(
                    sampleRecurringRule(
                        uid = "rr-b07-valid-due",
                        ledgerId = ledgerId,
                        categoryId = catId,
                        accountId = acc1,
                    ).copy(
                        startEpochDay = todayDay,
                        nextDueEpochDay = todayDay,
                        isEnabled = true,
                    ),
                )
                db.recurringRuleDao().insert(
                    sampleRecurringRule(
                        uid = "rr-b07-disabled",
                        ledgerId = ledgerId,
                        categoryId = catId,
                        accountId = acc1,
                    ).copy(
                        startEpochDay = todayDay,
                        nextDueEpochDay = todayDay,
                        isEnabled = false,
                    ),
                )

                db.recurringRuleDao().getDueRules(todayDay).map { it.id } shouldBe listOf(validDueId)
                db.recurringRuleDao().getDueRules(tomorrowDay).map { it.id } shouldContainExactlyInAnyOrder
                    listOf(validDueId, futureStartId)
            }
        }
    }

    @Test
    fun categoryRootUniqueTriggersEnforceNullParentScopeWhileAllowingOtherDirectionsAndChildren() {
        runBlocking {
            withFreshDb { db, _ ->
                val rootExpId = db.categoryDao().insert(
                    sampleCategory(uid = "c-root-exp", name = "餐饮", direction = Direction.EXPENSE.name),
                )

                // Duplicate root (direction, name) with parent_id IS NULL must fail on INSERT.
                expectThrows<SQLiteConstraintException> {
                    db.categoryDao().insert(
                        sampleCategory(uid = "c-root-exp-dup", name = "餐饮", direction = Direction.EXPENSE.name),
                    )
                }.message.orEmpty() shouldContain "root category (direction, name)"

                // Same name under a different direction is allowed.
                val rootIncId = db.categoryDao().insert(
                    sampleCategory(uid = "c-root-inc", name = "餐饮", direction = Direction.INCOME.name),
                )
                db.categoryDao().getById(rootIncId).shouldNotBeNull().direction shouldBe Direction.INCOME.name

                // Same direction and name under a non-null parent_id is allowed.
                val childExpId = db.categoryDao().insert(
                    sampleCategory(
                        uid = "c-child-exp",
                        name = "餐饮",
                        direction = Direction.EXPENSE.name,
                        parentId = rootExpId,
                    ),
                )
                db.categoryDao().getById(childExpId).shouldNotBeNull().parentId shouldBe rootExpId

                // Updating the existing root row's own metadata must succeed (id <> NEW.id).
                val rootExp = db.categoryDao().getById(rootExpId).shouldNotBeNull()
                db.categoryDao().update(rootExp.copy(colorHex = "#112233"))
                db.categoryDao().getById(rootExpId).shouldNotBeNull().colorHex shouldBe "#112233"

                // Renaming another root to collide on UPDATE must fail.
                val otherRootId = db.categoryDao().insert(
                    sampleCategory(uid = "c-root-other", name = "交通", direction = Direction.EXPENSE.name),
                )
                val otherRoot = db.categoryDao().getById(otherRootId).shouldNotBeNull()
                expectThrows<SQLiteConstraintException> {
                    db.categoryDao().update(otherRoot.copy(name = "餐饮"))
                }.message.orEmpty() shouldContain "root category (direction, name)"

                // Promoting a same-named child to root (parent_id = NULL) must fail on UPDATE.
                val childExp = db.categoryDao().getById(childExpId).shouldNotBeNull()
                expectThrows<SQLiteConstraintException> {
                    db.categoryDao().update(childExp.copy(parentId = null))
                }.message.orEmpty() shouldContain "root category (direction, name)"

                db.categoryDao().getById(otherRootId).shouldNotBeNull().name shouldBe "交通"
                db.categoryDao().getById(childExpId).shouldNotBeNull().parentId shouldBe rootExpId
            }
        }
    }

    @Test
    fun budgetTriggersEnforcePositiveLimitAndNullAwareScopeUniquenessOnInsertAndUpdate() {
        runBlocking {
            withFreshDb { db, _ ->
                val ledgerId = db.ledgerDao().insert(sampleLedger("l-bud"))
                val catId = db.categoryDao().insert(sampleCategory("c-bud", "购物"))

                expectThrows<SQLiteConstraintException> {
                    db.budgetDao().insert(
                        BudgetEntity(
                            ledgerId = ledgerId,
                            categoryId = null,
                            periodType = BudgetPeriodType.MONTHLY.name,
                            yearMonth = 202605,
                            limitCents = 0L,
                            updatedAtMs = 1_700_000_000_000L,
                        ),
                    )
                }.message.orEmpty() shouldContain "limit_cents > 0"

                expectThrows<SQLiteConstraintException> {
                    db.budgetDao().insert(
                        BudgetEntity(
                            ledgerId = ledgerId,
                            categoryId = catId,
                            periodType = BudgetPeriodType.MONTHLY.name,
                            yearMonth = 202605,
                            limitCents = -100L,
                            updatedAtMs = 1_700_000_000_000L,
                        ),
                    )
                }.message.orEmpty() shouldContain "limit_cents > 0"

                val totalBudgetId = db.budgetDao().insert(
                    BudgetEntity(
                        ledgerId = ledgerId,
                        categoryId = null,
                        periodType = BudgetPeriodType.MONTHLY.name,
                        yearMonth = 202605,
                        limitCents = 500_000L,
                        updatedAtMs = 1_700_000_000_000L,
                    ),
                )

                // Duplicate total budget (category_id IS NULL) must be rejected via COALESCE(category_id, -1).
                expectThrows<SQLiteConstraintException> {
                    db.budgetDao().insert(
                        BudgetEntity(
                            ledgerId = ledgerId,
                            categoryId = null,
                            periodType = BudgetPeriodType.MONTHLY.name,
                            yearMonth = 202605,
                            limitCents = 300_000L,
                            updatedAtMs = 1_700_000_001_000L,
                        ),
                    )
                }.message.orEmpty() shouldContain "budget scope"

                val catBudgetId = db.budgetDao().insert(
                    BudgetEntity(
                        ledgerId = ledgerId,
                        categoryId = catId,
                        periodType = BudgetPeriodType.MONTHLY.name,
                        yearMonth = 202605,
                        limitCents = 120_000L,
                        updatedAtMs = 1_700_000_002_000L,
                    ),
                )

                expectThrows<SQLiteConstraintException> {
                    db.budgetDao().insert(
                        BudgetEntity(
                            ledgerId = ledgerId,
                            categoryId = catId,
                            periodType = BudgetPeriodType.MONTHLY.name,
                            yearMonth = 202605,
                            limitCents = 150_000L,
                            updatedAtMs = 1_700_000_003_000L,
                        ),
                    )
                }.message.orEmpty() shouldContain "budget scope"

                val nextMonthTotalId = db.budgetDao().insert(
                    BudgetEntity(
                        ledgerId = ledgerId,
                        categoryId = null,
                        periodType = BudgetPeriodType.MONTHLY.name,
                        yearMonth = 202606,
                        limitCents = 450_000L,
                        updatedAtMs = 1_700_000_004_000L,
                    ),
                )

                // Self-update on same scope must succeed; non-positive limit or colliding scope must fail.
                val totalBudget = db.budgetDao().findByScope(ledgerId, null, BudgetPeriodType.MONTHLY.name, 202605)
                    .shouldNotBeNull()
                totalBudget.id shouldBe totalBudgetId
                db.budgetDao().update(totalBudget.copy(limitCents = 600_000L))
                db.budgetDao().findByScope(ledgerId, null, BudgetPeriodType.MONTHLY.name, 202605)
                    .shouldNotBeNull().limitCents shouldBe 600_000L

                expectThrows<SQLiteConstraintException> {
                    db.budgetDao().update(totalBudget.copy(limitCents = 0L))
                }.message.orEmpty() shouldContain "limit_cents > 0"

                val catBudget = db.budgetDao().findByScope(ledgerId, catId, BudgetPeriodType.MONTHLY.name, 202605)
                    .shouldNotBeNull()
                catBudget.id shouldBe catBudgetId
                expectThrows<SQLiteConstraintException> {
                    db.budgetDao().update(catBudget.copy(categoryId = null))
                }.message.orEmpty() shouldContain "budget scope"

                val nextMonthTotal = db.budgetDao().findByScope(ledgerId, null, BudgetPeriodType.MONTHLY.name, 202606)
                    .shouldNotBeNull()
                nextMonthTotal.id shouldBe nextMonthTotalId
                expectThrows<SQLiteConstraintException> {
                    db.budgetDao().update(nextMonthTotal.copy(yearMonth = 202605))
                }.message.orEmpty() shouldContain "budget scope"
            }
        }
    }

    @Test
    fun foreignKeyRestrictBlocksDeletingReferencedLedgerAccountCategoryAndParentExpense() {
        runBlocking {
            withFreshDb { db, _ ->
                val ledgerId = db.ledgerDao().insert(sampleLedger("l-fk"))
                val acc1 = db.accountDao().insert(sampleAccount("a-fk-1", "主卡"))
                val acc2 = db.accountDao().insert(sampleAccount("a-fk-2", "副卡"))
                val parentCatId = db.categoryDao().insert(sampleCategory("c-fk-parent", "餐饮"))
                val childCatId = db.categoryDao().insert(
                    sampleCategory("c-fk-child", "正餐", parentId = parentCatId),
                )

                val parentExpenseId = db.transactionDao().insert(
                    sampleTransaction(
                        uid = "tx-fk-parent",
                        ledgerId = ledgerId,
                        amountCents = 8800L,
                        categoryId = childCatId,
                        accountId = acc1,
                    ),
                )
                val refundId = db.transactionDao().insert(
                    sampleTransaction(
                        uid = "tx-fk-refund",
                        ledgerId = ledgerId,
                        type = TransactionKind.REFUND.name,
                        amountCents = 2000L,
                        categoryId = childCatId,
                        accountId = acc1,
                        refundOfId = parentExpenseId,
                    ),
                )
                db.transactionDao().insert(
                    sampleTransaction(
                        uid = "tx-fk-transfer",
                        ledgerId = ledgerId,
                        type = TransactionKind.TRANSFER.name,
                        amountCents = 5000L,
                        categoryId = null,
                        accountId = acc1,
                        toAccountId = acc2,
                    ),
                )

                // Direct DAO deletes throw SQLiteConstraintException on every RESTRICT FK.
                expectThrows<SQLiteConstraintException> { db.ledgerDao().deleteById(ledgerId) }
                expectThrows<SQLiteConstraintException> { db.accountDao().deleteById(acc1) }
                expectThrows<SQLiteConstraintException> { db.accountDao().deleteById(acc2) }
                expectThrows<SQLiteConstraintException> { db.categoryDao().deleteById(childCatId) }
                expectThrows<SQLiteConstraintException> { db.categoryDao().deleteById(parentCatId) }
                expectThrows<SQLiteConstraintException> { db.transactionDao().deleteById(parentExpenseId) }

                // Room repositories translate SQLiteConstraintException into DomainConstraintException.
                val ledgerRepo = RoomLedgerRepository(db)
                val accountRepo = RoomAccountRepository(db)
                val categoryRepo = RoomCategoryRepository(db)

                expectThrows<DomainConstraintException> { ledgerRepo.deleteById(ledgerId) }
                    .cause.shouldBeInstanceOf<SQLiteConstraintException>()
                expectThrows<DomainConstraintException> { accountRepo.deleteById(acc1) }
                    .cause.shouldBeInstanceOf<SQLiteConstraintException>()
                expectThrows<DomainConstraintException> { accountRepo.deleteById(acc2) }
                    .cause.shouldBeInstanceOf<SQLiteConstraintException>()
                expectThrows<DomainConstraintException> { categoryRepo.deleteById(childCatId) }
                    .cause.shouldBeInstanceOf<SQLiteConstraintException>()
                expectThrows<DomainConstraintException> { categoryRepo.deleteById(parentCatId) }
                    .cause.shouldBeInstanceOf<SQLiteConstraintException>()

                // Deleting the linked refund unblocks deleting the parent expense.
                db.transactionDao().deleteById(refundId)
                db.transactionDao().deleteById(parentExpenseId)
                db.transactionDao().getById(parentExpenseId).shouldBeNull()
            }
        }
    }

    @Test
    fun foreignKeySetNullPreservesChildrenWhenDeletingRecurringRuleImportBatchCategoryOrAccount() {
        runBlocking {
            withFreshDb { db, _ ->
                val ledgerId = db.ledgerDao().insert(sampleLedger("l-sn"))
                val txAccountId = db.accountDao().insert(sampleAccount("a-sn-tx", "日常卡"))
                val ruleAccountId = db.accountDao().insert(sampleAccount("a-sn-rule", "规则专用卡"))
                val txCategoryId = db.categoryDao().insert(sampleCategory("c-sn-tx", "日常消费"))
                val ruleCategoryId = db.categoryDao().insert(sampleCategory("c-sn-rule", "规则专用类"))

                val recurringRuleId = db.recurringRuleDao().insert(
                    sampleRecurringRule(
                        uid = "rr-sn-1",
                        ledgerId = ledgerId,
                        categoryId = txCategoryId,
                        accountId = txAccountId,
                    ),
                )
                val importBatchId = db.importBatchDao().insert(
                    ImportBatchEntity(
                        format = ImportBatchFormat.ALIPAY_CSV.name,
                        fileName = "alipay.csv",
                        fileSha256 = "sha-sn-01",
                        totalRows = 1,
                        importedCount = 1,
                        duplicateCount = 0,
                        skippedCount = 0,
                        errorCount = 0,
                        createdAtMs = 1_700_000_000_000L,
                    ),
                )
                val txId = db.transactionDao().insert(
                    sampleTransaction(
                        uid = "tx-sn-1",
                        ledgerId = ledgerId,
                        amountCents = 4200L,
                        categoryId = txCategoryId,
                        accountId = txAccountId,
                        recurringRuleId = recurringRuleId,
                        recurringDueDay = 20_001L,
                        importBatchId = importBatchId,
                    ),
                )
                val taskId = db.recognitionTaskDao().insert(
                    RecognitionTaskEntity(
                        source = "OCR",
                        origin = "com.tencent.mm",
                        status = RecognitionTaskStatus.SUCCEEDED.name,
                        message = "done",
                        transactionId = txId,
                        createdAtMs = 1_700_000_000_000L,
                        updatedAtMs = 1_700_000_001_000L,
                    ),
                )
                db.merchantRuleDao().upsert(
                    MerchantRuleEntity(
                        direction = Direction.EXPENSE.name,
                        matchMode = MerchantMatchMode.EXACT_MERCHANT.name,
                        pattern = "星巴克",
                        patternNormalized = "星巴克",
                        categoryId = ruleCategoryId,
                        accountId = ruleAccountId,
                        isAutoLearned = true,
                        hitCount = 2,
                        updatedAtMs = 1_700_000_002_000L,
                    ),
                )

                // Deleting recurring_rules sets transactions.recurring_rule_id -> NULL while keeping tx intact.
                db.recurringRuleDao().deleteById(recurringRuleId)
                val txAfterRuleDelete = db.transactionDao().getById(txId).shouldNotBeNull()
                txAfterRuleDelete.recurringRuleId.shouldBeNull()
                txAfterRuleDelete.importBatchId shouldBe importBatchId
                txAfterRuleDelete.amountCents shouldBe 4200L

                // Deleting import_batches sets transactions.import_batch_id -> NULL while keeping tx intact.
                db.importBatchDao().deleteById(importBatchId)
                val txAfterBatchDelete = db.transactionDao().getById(txId).shouldNotBeNull()
                txAfterBatchDelete.importBatchId.shouldBeNull()
                txAfterBatchDelete.amountCents shouldBe 4200L

                // Deleting categories / accounts sets merchant_rules.category_id / account_id -> NULL.
                db.categoryDao().deleteById(ruleCategoryId)
                val ruleAfterCatDelete = db.merchantRuleDao().findByKey(
                    Direction.EXPENSE.name,
                    MerchantMatchMode.EXACT_MERCHANT.name,
                    "星巴克",
                ).shouldNotBeNull()
                ruleAfterCatDelete.categoryId.shouldBeNull()
                ruleAfterCatDelete.accountId shouldBe ruleAccountId

                db.accountDao().deleteById(ruleAccountId)
                val ruleAfterAccDelete = db.merchantRuleDao().findByKey(
                    Direction.EXPENSE.name,
                    MerchantMatchMode.EXACT_MERCHANT.name,
                    "星巴克",
                ).shouldNotBeNull()
                ruleAfterAccDelete.categoryId.shouldBeNull()
                ruleAfterAccDelete.accountId.shouldBeNull()
                ruleAfterAccDelete.pattern shouldBe "星巴克"

                // Deleting the transaction also sets recognition_tasks.transaction_id -> NULL.
                db.transactionDao().deleteById(txId)
                db.recognitionTaskDao().getById(taskId).shouldNotBeNull().transactionId.shouldBeNull()
            }
        }
    }

    @Test
    fun foreignKeyCascadeDeletesTransactionIdentitiesBudgetsAndChannelDefaults() {
        runBlocking {
            withFreshDb { db, _ ->
                val ledger1 = db.ledgerDao().insert(sampleLedger("l-cas-1"))
                val ledger2 = db.ledgerDao().insert(sampleLedger("l-cas-2", name = "旅行账本"))
                val accountId = db.accountDao().insert(sampleAccount("a-cas-1", "微信"))
                val cat1 = db.categoryDao().insert(sampleCategory("c-cas-1", "餐饮"))
                val cat2 = db.categoryDao().insert(sampleCategory("c-cas-2", "酒店"))

                val txId = db.transactionDao().insert(
                    sampleTransaction(
                        uid = "tx-cas-1",
                        ledgerId = ledger1,
                        amountCents = 3300L,
                        categoryId = cat1,
                        accountId = accountId,
                    ),
                )
                db.identityDao().upsertAll(
                    listOf(
                        TransactionIdentityEntity(txId, "wechat_order", "wx-cas-001"),
                        TransactionIdentityEntity(txId, "merchant_order", "mch-cas-001"),
                    ),
                )
                db.budgetDao().insert(
                    BudgetEntity(
                        ledgerId = ledger1,
                        categoryId = null,
                        periodType = BudgetPeriodType.MONTHLY.name,
                        yearMonth = 202605,
                        limitCents = 200_000L,
                        updatedAtMs = 1_700_000_000_000L,
                    ),
                )
                db.budgetDao().insert(
                    BudgetEntity(
                        ledgerId = ledger1,
                        categoryId = cat1,
                        periodType = BudgetPeriodType.MONTHLY.name,
                        yearMonth = 202605,
                        limitCents = 50_000L,
                        updatedAtMs = 1_700_000_000_000L,
                    ),
                )
                db.budgetDao().insert(
                    BudgetEntity(
                        ledgerId = ledger2,
                        categoryId = cat2,
                        periodType = BudgetPeriodType.MONTHLY.name,
                        yearMonth = 202605,
                        limitCents = 80_000L,
                        updatedAtMs = 1_700_000_000_000L,
                    ),
                )
                db.budgetDao().insert(
                    BudgetEntity(
                        ledgerId = ledger2,
                        categoryId = null,
                        periodType = BudgetPeriodType.MONTHLY.name,
                        yearMonth = 202605,
                        limitCents = 300_000L,
                        updatedAtMs = 1_700_000_000_000L,
                    ),
                )
                db.channelDefaultDao().upsert(AccountChannelDefaultEntity("wechat", accountId))
                db.channelDefaultDao().upsert(AccountChannelDefaultEntity("default", accountId))

                // 1) Deleting transaction cascades to transaction_identities.
                db.identityDao().getByTransactionId(txId) shouldHaveSize 2
                db.transactionDao().deleteById(txId)
                db.identityDao().getByTransactionId(txId).shouldBeEmpty()

                // 2) Deleting ledger1 cascades to all budgets belonging to ledger1 (ledger2 budgets remain).
                db.budgetDao().getByLedger(ledger1) shouldHaveSize 2
                db.ledgerDao().deleteById(ledger1)
                db.budgetDao().getByLedger(ledger1).shouldBeEmpty()
                db.budgetDao().getByLedger(ledger2) shouldHaveSize 2

                // 3) Deleting category cat2 cascades only to cat2's budget, preserving ledger2's total budget.
                db.categoryDao().deleteById(cat2)
                val remainingL2Budgets = db.budgetDao().getByLedger(ledger2)
                remainingL2Budgets shouldHaveSize 1
                remainingL2Budgets.single().categoryId.shouldBeNull()

                // 4) Deleting account cascades to account_channel_defaults.
                db.channelDefaultDao().getAll() shouldHaveSize 2
                db.accountDao().deleteById(accountId)
                db.channelDefaultDao().getAll().shouldBeEmpty()
                db.channelDefaultDao().getAccountId("wechat").shouldBeNull()
            }
        }
    }

    @Test
    fun transactionDaoHasAnyForAccountMatchesBothAccountIdAndToAccountIdLegs() {
        runBlocking {
            withFreshDb { db, _ ->
                val ledgerId = db.ledgerDao().insert(sampleLedger("l-has"))
                val fromAcc = db.accountDao().insert(sampleAccount("a-has-from", "转出卡"))
                val toAcc = db.accountDao().insert(sampleAccount("a-has-to", "转入卡"))
                val expenseAcc = db.accountDao().insert(sampleAccount("a-has-exp", "消费卡"))
                val unusedAcc = db.accountDao().insert(sampleAccount("a-has-unused", "闲置卡"))
                val catId = db.categoryDao().insert(sampleCategory("c-has-1", "日用"))
                val txRepo = RoomTransactionRepository(db)

                db.transactionDao().hasAnyForAccount(fromAcc).shouldBeFalse()
                db.transactionDao().hasAnyForAccount(toAcc).shouldBeFalse()
                db.transactionDao().hasAnyForAccount(expenseAcc).shouldBeFalse()
                db.transactionDao().hasAnyForAccount(unusedAcc).shouldBeFalse()

                val transferId = db.transactionDao().insert(
                    sampleTransaction(
                        uid = "tx-has-xfer",
                        ledgerId = ledgerId,
                        type = TransactionKind.TRANSFER.name,
                        amountCents = 20_000L,
                        categoryId = null,
                        accountId = fromAcc,
                        toAccountId = toAcc,
                    ),
                )
                db.transactionDao().hasAnyForAccount(fromAcc).shouldBeTrue()
                db.transactionDao().hasAnyForAccount(toAcc).shouldBeTrue()
                txRepo.hasAnyForAccount(toAcc).shouldBeTrue()
                db.transactionDao().hasAnyForAccount(expenseAcc).shouldBeFalse()
                db.transactionDao().hasAnyForAccount(unusedAcc).shouldBeFalse()

                db.transactionDao().insert(
                    sampleTransaction(
                        uid = "tx-has-exp",
                        ledgerId = ledgerId,
                        amountCents = 990L,
                        categoryId = catId,
                        accountId = expenseAcc,
                    ),
                )
                db.transactionDao().hasAnyForAccount(expenseAcc).shouldBeTrue()
                db.transactionDao().hasAnyForAccount(unusedAcc).shouldBeFalse()

                db.transactionDao().deleteById(transferId)
                db.transactionDao().hasAnyForAccount(fromAcc).shouldBeFalse()
                db.transactionDao().hasAnyForAccount(toAcc).shouldBeFalse()
                db.transactionDao().hasAnyForAccount(expenseAcc).shouldBeTrue()
                db.transactionDao().hasAnyForAccount(unusedAcc).shouldBeFalse()
            }
        }
    }

    @Test
    fun databaseSeederPreUpgradeGuardUserVersionAndWalCheckpointWorkOnRealSqliteFile() {
        runBlocking {
            val dbName = uniqueDbName()
            val dbFile = appContext.getDatabasePath(dbName)
            val snapshotDir = File(appContext.filesDir, PreUpgradeDbGuard.SNAPSHOT_DIR_NAME)
            val metaFile = File(appContext.filesDir, PreUpgradeDbGuard.META_FILE_NAME)
            snapshotDir.deleteRecursively()
            metaFile.delete()
            appContext.deleteDatabase(dbName)

            val fixedClock = object : ClockPort {
                override fun nowMillis(): Long = 1_760_000_000_000L
                override fun today(zoneId: ZoneId): LocalDate =
                    Instant.ofEpochMilli(nowMillis()).atZone(zoneId).toLocalDate()
                override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
                override fun elapsedRealtimeMs(): Long = 123_456L
            }

            try {
                val db = QingJianDatabase.open(
                    context = appContext,
                    dbName = dbName,
                    allowMainThreadQueries = true,
                )
                try {
                    DatabaseSeeder.seedIfEmpty(db, fixedClock)
                    DatabaseSeeder.seedIfEmpty(db, fixedClock)

                    val ledgers = db.ledgerDao().getAll()
                    ledgers shouldHaveSize 1
                    ledgers.single().uid shouldBe DatabaseSeeder.DEFAULT_LEDGER_UID
                    ledgers.single().isDefault.shouldBeTrue()

                    val accounts = db.accountDao().getAll(includeArchived = true)
                    accounts shouldHaveSize 3
                    accounts.map { it.name } shouldBe listOf("微信零钱", "支付宝", "现金")
                    accounts.map { it.sortOrder } shouldBe listOf(0, 1, 2)
                    val channelDefaults = db.channelDefaultDao().getAll()
                    channelDefaults shouldHaveSize 3
                    channelDefaults.map { it.channel } shouldContainExactlyInAnyOrder listOf("wechat", "default", "alipay")
                    db.channelDefaultDao().getAccountId("abc").shouldBeNull()

                    val categories = db.categoryDao().getAll(includeArchived = true)
                    categories shouldHaveSize 21
                    categories.map { it.uid } shouldContain DatabaseSeeder.OTHER_EXPENSE_UID
                    categories.map { it.uid } shouldContain DatabaseSeeder.OTHER_INCOME_UID

                    val diningCat = db.categoryDao()
                        .findByDirectionAndName(Direction.EXPENSE.name, "餐饮美食")
                        .shouldNotBeNull()
                    db.transactionDao().insert(
                        sampleTransaction(
                            uid = "tx-snap-verify",
                            ledgerId = ledgers.single().id,
                            amountCents = 2850L,
                            categoryId = diningCat.id,
                            accountId = accounts.first().id,
                            merchant = "冷备验真咖啡",
                        ),
                    )

                    // Exercise a real SQLite WAL TRUNCATE checkpoint on the open database.
                    db.openHelper.writableDatabase
                        .query("PRAGMA wal_checkpoint(TRUNCATE)")
                        .use { cursor ->
                            cursor.moveToFirst().shouldBeTrue()
                            val busy = cursor.getInt(0)
                            val logFrames = cursor.getInt(1)
                            val checkpointedFrames = cursor.getInt(2)
                            busy shouldBe 0
                            checkpointedFrames shouldBe logFrames
                        }
                } finally {
                    db.close()
                }

                dbFile.isFile.shouldBeTrue()
                PreUpgradeDbGuard.readSqliteUserVersionReadOnly(dbFile) shouldBe QingJianDatabase.SCHEMA_VERSION

                val guard = PreUpgradeDbGuard.forContext(appContext, dbName = dbName)
                guard.recordOpened(
                    currentDbVersion = QingJianDatabase.SCHEMA_VERSION,
                    currentVersionCode = 5,
                )

                // Downgrade must be blocked without altering a single byte of the real SQLite file.
                val originalBytes = dbFile.readBytes()
                val blocked = guard.evaluate(currentDbVersion = 2, currentVersionCode = 4)
                    .shouldBeInstanceOf<DbOpenDecision.DowngradeBlocked>()
                blocked.installedDbVersion shouldBe 2
                blocked.existingDbVersion shouldBe QingJianDatabase.SCHEMA_VERSION
                dbFile.readBytes().contentEquals(originalBytes).shouldBeTrue()

                // Version-code upgrade triggers a real cold snapshot of the SQLite file.
                val allowed = guard.evaluate(
                    currentDbVersion = QingJianDatabase.SCHEMA_VERSION,
                    currentVersionCode = 6,
                ).shouldBeInstanceOf<DbOpenDecision.AllowOpen>()
                val snapshotFile = allowed.snapshotFile.shouldNotBeNull()
                snapshotFile.isFile.shouldBeTrue()
                PreUpgradeDbGuard.readSqliteUserVersionReadOnly(snapshotFile) shouldBe QingJianDatabase.SCHEMA_VERSION

                // Open the cold snapshot itself with native SQLite and verify live rows survived intact.
                SQLiteDatabase.openDatabase(snapshotFile.path, null, SQLiteDatabase.OPEN_READONLY).use { snapDb ->
                    queryScalarLong(snapDb, "SELECT COUNT(*) FROM ledgers") shouldBe 1L
                    queryScalarLong(snapDb, "SELECT COUNT(*) FROM accounts") shouldBe 3L
                    queryScalarLong(snapDb, "SELECT COUNT(*) FROM categories") shouldBe 21L
                    queryScalarString(
                        snapDb,
                        "SELECT merchant FROM transactions WHERE uid = 'tx-snap-verify'",
                    ) shouldBe "冷备验真咖啡"
                }
            } finally {
                snapshotDir.deleteRecursively()
                metaFile.delete()
                appContext.deleteDatabase(dbName)
            }
        }
    }

    /**
     * Keeps DB filenames short so `<robolectricTempDir>/.../databases/<name>-journal` stays well
     * below Windows `MAX_PATH` (260 chars) during native SQLite `PRAGMA journal_mode=WAL`.
     */
    private fun uniqueDbName(): String = "t${dbSequence.incrementAndGet()}.db"

    private suspend fun withFreshDb(
        block: suspend (QingJianDatabase, String) -> Unit,
    ) {
        val dbName = uniqueDbName()
        appContext.deleteDatabase(dbName)
        val db = QingJianDatabase.open(
            context = appContext,
            dbName = dbName,
            allowMainThreadQueries = true,
        )
        try {
            block(db, dbName)
        } finally {
            db.close()
            appContext.deleteDatabase(dbName)
        }
    }

    private fun createDatabaseFromSchemaJson(
        dbName: String,
        version: Int,
        seedRows: (SQLiteDatabase) -> Unit,
    ): File {
        val dbFile = appContext.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        appContext.deleteDatabase(dbName)

        val schemaFile = locateSchemaFile(version)
        val dbObj = Json.parseToJsonElement(schemaFile.readText(Charsets.UTF_8))
            .jsonObject["database"]!!.jsonObject
        dbObj["version"]!!.jsonPrimitive.int shouldBe version

        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            sqlite.beginTransaction()
            try {
                for (entityEl in dbObj["entities"]!!.jsonArray) {
                    val entityObj = entityEl.jsonObject
                    val tableName = entityObj["tableName"]!!.jsonPrimitive.content
                    val createSql = entityObj["createSql"]!!.jsonPrimitive.content
                        .replace("\${TABLE_NAME}", tableName)
                    sqlite.execSQL(createSql)
                    for (idxEl in entityObj["indices"]?.jsonArray.orEmpty()) {
                        val idxSql = idxEl.jsonObject["createSql"]!!.jsonPrimitive.content
                            .replace("\${TABLE_NAME}", tableName)
                        sqlite.execSQL(idxSql)
                    }
                }
                for (setupEl in dbObj["setupQueries"]!!.jsonArray) {
                    sqlite.execSQL(setupEl.jsonPrimitive.content)
                }
                sqlite.version = version
                sqlite.setTransactionSuccessful()
            } finally {
                sqlite.endTransaction()
            }

            // Enable FK checks outside a transaction before populating live rows.
            sqlite.execSQL("PRAGMA foreign_keys = ON")
            sqlite.beginTransaction()
            try {
                seedRows(sqlite)
                sqlite.setTransactionSuccessful()
            } finally {
                sqlite.endTransaction()
            }
        } finally {
            sqlite.close()
        }
        return dbFile
    }

    private fun seedAllCoreLiveRows(sqlite: SQLiteDatabase, tag: String) {
        sqlite.execSQL(
            "INSERT INTO ledgers (id, uid, name, icon_key, color_hex, is_default, sort_order, created_at_ms) " +
                "VALUES (1, 'ledger-$tag', '日常账本-$tag', 'ledger_default', '#1A7F72', 1, 0, 1700000000000)",
        )
        sqlite.execSQL(
            "INSERT INTO accounts (" +
                "id, uid, name, name_normalized, account_type, kind, icon_key, color_hex, " +
                "initial_balance_cents, balance_cents, credit_limit_cents, bill_day, repay_day, " +
                "include_in_net_worth, is_archived, sort_order, note, created_at_ms, updated_at_ms" +
                ") VALUES " +
                "(1, 'acc-$tag-1', '微信零钱', '微信零钱', 'ASSET', 'wechat', 'account_wechat', '#1E9E5A', " +
                "50000, 47500, NULL, NULL, NULL, 1, 0, 0, 'note-$tag', 1700000000000, 1700000001000), " +
                "(2, 'acc-$tag-2', '招商银行', '招商银行', 'ASSET', 'bank', 'account_bank', '#C9443F', " +
                "100000, 100000, NULL, NULL, NULL, 1, 0, 1, '', 1700000000000, 1700000001000)",
        )
        sqlite.execSQL(
            "INSERT INTO categories (" +
                "id, uid, name, direction, icon_key, color_hex, parent_id, is_system, is_archived, sort_order" +
                ") VALUES " +
                "(1, 'cat-$tag-root', '餐饮美食', 'EXPENSE', 'category_dining', '#D97742', NULL, 0, 0, 0), " +
                "(2, 'cat-$tag-child', '咖啡茶饮', 'EXPENSE', 'category_dining', '#D97742', 1, 0, 0, 1)",
        )
        sqlite.execSQL(
            "INSERT INTO recurring_rules (" +
                "id, uid, name, ledger_id, type, amount_cents, category_id, account_id, to_account_id, " +
                "merchant, note, frequency, interval_count, day_of_week, day_of_month, month_of_year, " +
                "time_of_day_minutes, start_epoch_day, end_epoch_day, next_due_epoch_day, " +
                "last_executed_epoch_day, auto_post, is_enabled, created_at_ms" +
                ") VALUES (1, 'rec-$tag', '每月房租', 1, 'EXPENSE', 250000, 1, 1, NULL, '房东', 'note-$tag', " +
                "'MONTHLY', 1, NULL, 1, NULL, 540, 19700, NULL, 19731, 19700, 1, 1, 1700000000000)",
        )
        sqlite.execSQL(
            "INSERT INTO import_batches (" +
                "id, format, file_name, file_sha256, total_rows, imported_count, duplicate_count, " +
                "skipped_count, error_count, created_at_ms" +
                ") VALUES (1, 'WECHAT_CSV', 'wechat-$tag.csv', 'sha-$tag', 10, 8, 1, 1, 0, 1700000000000)",
        )
        sqlite.execSQL(
            "INSERT INTO transactions (" +
                "id, uid, ledger_id, type, amount_cents, category_id, account_id, to_account_id, " +
                "account_effect_cents, to_account_effect_cents, refund_of_id, merchant, note, " +
                "occurred_at_ms, time_explicit, source, origin, external_tx_id, external_refund_id, " +
                "review_state, duplicate_of_id, recurring_rule_id, recurring_due_day, import_batch_id, " +
                "created_at_ms, updated_at_ms" +
                ") VALUES " +
                "(1, 'tx-$tag-exp', 1, 'EXPENSE', 3500, 2, 1, NULL, -3500, 0, NULL, '瑞幸咖啡', '拿铁-$tag', " +
                "1700000002000, 1, 'OCR', 'com.tencent.mm', 'wx-ext-$tag', NULL, 'POSTED', NULL, 1, 19700, 1, " +
                "1700000002000, 1700000002000), " +
                "(2, 'tx-$tag-ref', 1, 'REFUND', 1000, 2, 1, NULL, 1000, 0, 1, '瑞幸咖啡', '退款-$tag', " +
                "1700000003000, 1, 'MANUAL', '', NULL, 'wx-ref-$tag', 'POSTED', NULL, NULL, NULL, NULL, " +
                "1700000003000, 1700000003000)",
        )
        sqlite.execSQL(
            "INSERT INTO budgets (" +
                "id, ledger_id, category_id, period_type, year_month, limit_cents, alert_threshold_pct, updated_at_ms" +
                ") VALUES (1, 1, 1, 'MONTHLY', 202505, 150000, 80, 1700000000000)",
        )
        sqlite.execSQL(
            "INSERT INTO recognition_tasks (" +
                "id, source, origin, status, message, transaction_id, allow_income, payment_identity, " +
                "live_payment_at_ms, diagnostic_json, created_at_ms, updated_at_ms" +
                ") VALUES (1, 'OCR', 'com.tencent.mm', 'SUCCEEDED', '识别成功-$tag', 1, 0, 'pay-$tag', " +
                "1700000002000, '{\"ok\":true}', 1700000002000, 1700000002500)",
        )
        sqlite.execSQL(
            "INSERT INTO account_channel_defaults (channel, account_id) VALUES ('wechat', 1)",
        )
        sqlite.execSQL(
            "INSERT INTO transaction_identities (transaction_id, scope, value) " +
                "VALUES (1, 'wechat_order', 'order-$tag-001')",
        )
        sqlite.execSQL(
            "INSERT INTO capture_events (event_key, received_at_ms) VALUES ('evt-$tag-001', 1700000002000)",
        )
        sqlite.execSQL(
            "INSERT INTO diagnostic_events (id, at_ms, channel, stage, outcome, details_json) " +
                "VALUES (1, 1700000002000, 'ocr', 'parse', 'ok', '{\"tag\":\"$tag\"}')",
        )
    }

    private suspend fun assertAllCoreLiveRowsPreserved(
        db: QingJianDatabase,
        tag: String,
        expectedCategoryCount: Int = 2,
    ) {
        val ledger = db.ledgerDao().getByUid("ledger-$tag").shouldNotBeNull()
        ledger.name shouldBe "日常账本-$tag"
        ledger.isDefault.shouldBeTrue()

        db.accountDao().getAll(includeArchived = true) shouldHaveSize 2
        val acc1 = db.accountDao().getByUid("acc-$tag-1").shouldNotBeNull()
        acc1.balanceCents shouldBe 47_500L
        acc1.note shouldBe "note-$tag"

        db.categoryDao().getAll(includeArchived = true) shouldHaveSize expectedCategoryCount
        db.categoryDao().getByUid("cat-$tag-child").shouldNotBeNull().parentId shouldBe 1L

        val rule = db.recurringRuleDao().getByUid("rec-$tag").shouldNotBeNull()
        rule.amountCents shouldBe 250_000L
        rule.nextDueEpochDay shouldBe 19_731L

        val batch = db.importBatchDao().getById(1L).shouldNotBeNull()
        batch.fileName shouldBe "wechat-$tag.csv"
        batch.importedCount shouldBe 8

        val expense = db.transactionDao().getByUid("tx-$tag-exp").shouldNotBeNull()
        expense.amountCents shouldBe 3500L
        expense.discountCents shouldBe 0L
        expense.merchant shouldBe "瑞幸咖啡"
        expense.recurringRuleId shouldBe 1L
        expense.importBatchId shouldBe 1L

        val refund = db.transactionDao().getByUid("tx-$tag-ref").shouldNotBeNull()
        refund.refundOfId shouldBe 1L
        refund.amountCents shouldBe 1000L
        refund.discountCents shouldBe 0L

        val budget = db.budgetDao().findByScope(1L, 1L, BudgetPeriodType.MONTHLY.name, 202505).shouldNotBeNull()
        budget.limitCents shouldBe 150_000L

        val task = db.recognitionTaskDao().getById(1L).shouldNotBeNull()
        task.transactionId shouldBe 1L
        task.message shouldBe "识别成功-$tag"

        db.channelDefaultDao().getAccountId("wechat") shouldBe 1L
        db.identityDao().findTransactionIdByIdentity("wechat_order", "order-$tag-001") shouldBe 1L
        db.captureEventDao().exists("evt-$tag-001").shouldBeTrue()

        val diagEvents = db.diagnosticEventDao().getRecent(10)
        diagEvents shouldHaveSize 1
        diagEvents.single().detailsJson shouldBe "{\"tag\":\"$tag\"}"
    }

    private fun locateSchemaFile(version: Int): File {
        val rel = "schemas/com.evenau25.qingjian.data.db.QingJianDatabase/$version.json"
        val directCandidates = listOf(File(rel), File("app/$rel"), File("qingjian/app/$rel"))
        directCandidates.firstOrNull(File::isFile)?.let { return it }

        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            listOf(File(dir, rel), File(dir, "app/$rel"), File(dir, "qingjian/app/$rel"))
                .firstOrNull(File::isFile)
                ?.let { return it }
            dir = dir.parentFile
        }
        error("Room schema $version.json not found from user.dir=${System.getProperty("user.dir")}")
    }

    private fun queryUserVersion(db: SupportSQLiteDatabase): Int =
        db.query("PRAGMA user_version").use { cursor ->
            cursor.moveToFirst().shouldBeTrue()
            cursor.getInt(0)
        }

    private fun queryUserTableNames(db: SupportSQLiteDatabase): Set<String> =
        db.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' " +
                "AND name NOT LIKE 'sqlite_%' " +
                "AND name NOT IN ('android_metadata', 'room_master_table')",
        ).use { cursor ->
            val names = LinkedHashSet<String>()
            while (cursor.moveToNext()) {
                names += cursor.getString(0)
            }
            names
        }

    private fun queryIndexNames(db: SupportSQLiteDatabase, tableName: String): Set<String> =
        db.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' " +
                "AND tbl_name = ? AND name NOT LIKE 'sqlite_%'",
            arrayOf(tableName),
        ).use { cursor ->
            val names = LinkedHashSet<String>()
            while (cursor.moveToNext()) {
                names += cursor.getString(0)
            }
            names
        }

    private fun queryTriggerNames(db: SupportSQLiteDatabase): Set<String> =
        db.query("SELECT name FROM sqlite_master WHERE type = 'trigger'").use { cursor ->
            val names = LinkedHashSet<String>()
            while (cursor.moveToNext()) {
                names += cursor.getString(0)
            }
            names
        }

    private fun queryScalarLong(db: SQLiteDatabase, sql: String): Long =
        db.rawQuery(sql, null).use { cursor ->
            cursor.moveToFirst().shouldBeTrue()
            cursor.getLong(0)
        }

    private fun queryScalarString(db: SQLiteDatabase, sql: String): String =
        db.rawQuery(sql, null).use { cursor ->
            cursor.moveToFirst().shouldBeTrue()
            cursor.getString(0)
        }

    private fun sampleLedger(uid: String, name: String = "日常账本"): LedgerEntity = LedgerEntity(
        uid = uid,
        name = name,
        iconKey = "ledger_default",
        colorHex = "#1A7F72",
        isDefault = true,
        sortOrder = 0,
        createdAtMs = 1_700_000_000_000L,
    )

    private fun sampleAccount(uid: String, name: String): AccountEntity = AccountEntity(
        uid = uid,
        name = name,
        nameNormalized = name.trim().lowercase(),
        accountType = AccountType.ASSET.name,
        kind = "custom",
        iconKey = "wallet",
        colorHex = "#1A7F72",
        initialBalanceCents = 0L,
        balanceCents = 0L,
        includeInNetWorth = true,
        isArchived = false,
        sortOrder = 0,
        note = "",
        createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L,
    )

    private fun sampleCategory(
        uid: String,
        name: String,
        direction: String = Direction.EXPENSE.name,
        parentId: Long? = null,
    ): CategoryEntity = CategoryEntity(
        uid = uid,
        name = name,
        direction = direction,
        iconKey = "category_other",
        colorHex = "#1A7F72",
        parentId = parentId,
        isSystem = false,
        isArchived = false,
        sortOrder = 0,
    )

    private fun sampleTransaction(
        uid: String,
        ledgerId: Long,
        type: String = TransactionKind.EXPENSE.name,
        amountCents: Long,
        categoryId: Long?,
        accountId: Long?,
        toAccountId: Long? = null,
        refundOfId: Long? = null,
        recurringRuleId: Long? = null,
        recurringDueDay: Long? = null,
        importBatchId: Long? = null,
        merchant: String = "测试商户",
        discountCents: Long = 0L,
    ): TransactionEntity = TransactionEntity(
        uid = uid,
        ledgerId = ledgerId,
        type = type,
        amountCents = amountCents,
        categoryId = categoryId,
        accountId = accountId,
        toAccountId = toAccountId,
        accountEffectCents = -amountCents,
        toAccountEffectCents = if (toAccountId != null) amountCents else 0L,
        refundOfId = refundOfId,
        merchant = merchant,
        note = "",
        occurredAtMs = 1_700_000_005_000L,
        timeExplicit = true,
        source = TransactionSource.MANUAL.name,
        origin = "",
        recurringRuleId = recurringRuleId,
        recurringDueDay = recurringDueDay,
        importBatchId = importBatchId,
        createdAtMs = 1_700_000_005_000L,
        updatedAtMs = 1_700_000_005_000L,
        discountCents = discountCents,
    )

    private fun installLegacyV1Triggers(sqlite: SQLiteDatabase) {
        val v1Triggers = listOf(
            "CREATE TRIGGER IF NOT EXISTS trg_qj_v1_tx_check_ins BEFORE INSERT ON transactions BEGIN SELECT CASE WHEN NEW.amount_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: amount_cents > 0') WHEN NEW.account_id IS NOT NULL AND NEW.to_account_id IS NOT NULL AND NEW.account_id = NEW.to_account_id THEN RAISE(ABORT, 'CHECK failed: account_id <> to_account_id') END; END",
            "CREATE TRIGGER IF NOT EXISTS trg_qj_v1_tx_check_upd BEFORE UPDATE ON transactions BEGIN SELECT CASE WHEN NEW.amount_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: amount_cents > 0') WHEN NEW.account_id IS NOT NULL AND NEW.to_account_id IS NOT NULL AND NEW.account_id = NEW.to_account_id THEN RAISE(ABORT, 'CHECK failed: account_id <> to_account_id') END; END",
            "CREATE TRIGGER IF NOT EXISTS trg_qj_v1_recurring_check_ins BEFORE INSERT ON recurring_rules BEGIN SELECT CASE WHEN NEW.amount_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: amount_cents > 0') WHEN NEW.interval_count < 1 THEN RAISE(ABORT, 'CHECK failed: interval_count >= 1') WHEN NEW.to_account_id IS NOT NULL AND NEW.account_id = NEW.to_account_id THEN RAISE(ABORT, 'CHECK failed: account_id <> to_account_id') END; END",
            "CREATE TRIGGER IF NOT EXISTS trg_qj_v1_recurring_check_upd BEFORE UPDATE ON recurring_rules BEGIN SELECT CASE WHEN NEW.amount_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: amount_cents > 0') WHEN NEW.interval_count < 1 THEN RAISE(ABORT, 'CHECK failed: interval_count >= 1') WHEN NEW.to_account_id IS NOT NULL AND NEW.account_id = NEW.to_account_id THEN RAISE(ABORT, 'CHECK failed: account_id <> to_account_id') END; END",
            "CREATE TRIGGER IF NOT EXISTS trg_qj_v1_cat_root_unique_ins BEFORE INSERT ON categories WHEN NEW.parent_id IS NULL BEGIN SELECT CASE WHEN EXISTS (SELECT 1 FROM categories WHERE parent_id IS NULL AND direction = NEW.direction AND name = NEW.name) THEN RAISE(ABORT, 'UNIQUE failed: root category (direction, name)') END; END",
            "CREATE TRIGGER IF NOT EXISTS trg_qj_v1_cat_root_unique_upd BEFORE UPDATE ON categories WHEN NEW.parent_id IS NULL BEGIN SELECT CASE WHEN EXISTS (SELECT 1 FROM categories WHERE id <> NEW.id AND parent_id IS NULL AND direction = NEW.direction AND name = NEW.name) THEN RAISE(ABORT, 'UNIQUE failed: root category (direction, name)') END; END",
            "CREATE TRIGGER IF NOT EXISTS trg_qj_v1_budgets_unique_ins BEFORE INSERT ON budgets BEGIN SELECT CASE WHEN NEW.limit_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: limit_cents > 0') WHEN EXISTS (SELECT 1 FROM budgets WHERE ledger_id = NEW.ledger_id AND COALESCE(category_id, -1) = COALESCE(NEW.category_id, -1) AND period_type = NEW.period_type AND year_month = NEW.year_month) THEN RAISE(ABORT, 'UNIQUE failed: budget scope') END; END",
            "CREATE TRIGGER IF NOT EXISTS trg_qj_v1_budgets_unique_upd BEFORE UPDATE ON budgets BEGIN SELECT CASE WHEN NEW.limit_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: limit_cents > 0') WHEN EXISTS (SELECT 1 FROM budgets WHERE id <> NEW.id AND ledger_id = NEW.ledger_id AND COALESCE(category_id, -1) = COALESCE(NEW.category_id, -1) AND period_type = NEW.period_type AND year_month = NEW.year_month) THEN RAISE(ABORT, 'UNIQUE failed: budget scope') END; END",
        )
        v1Triggers.forEach(sqlite::execSQL)
    }

    private fun sampleRecurringRule(
        uid: String,
        ledgerId: Long,
        type: String = TransactionKind.EXPENSE.name,
        categoryId: Long?,
        accountId: Long,
        toAccountId: Long? = null,
        amountCents: Long = 10_000L,
        intervalCount: Int = 1,
    ): RecurringRuleEntity = RecurringRuleEntity(
        uid = uid,
        name = "周期规则-$uid",
        ledgerId = ledgerId,
        type = type,
        amountCents = amountCents,
        categoryId = categoryId,
        accountId = accountId,
        toAccountId = toAccountId,
        merchant = "周期商户",
        note = "",
        frequency = RecurrenceFrequency.MONTHLY.name,
        intervalCount = intervalCount,
        dayOfMonth = 1,
        timeOfDayMinutes = 540,
        startEpochDay = 20_000L,
        nextDueEpochDay = 20_030L,
        autoPost = true,
        isEnabled = true,
        createdAtMs = 1_700_000_000_000L,
    )

    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return e
            throw AssertionError(
                "Expected ${T::class.java.simpleName}, but caught ${e.javaClass.name}: ${e.message}",
                e,
            )
        }
        throw AssertionError("Expected ${T::class.java.simpleName}, but block completed normally")
    }
}
