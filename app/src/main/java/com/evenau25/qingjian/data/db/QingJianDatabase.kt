/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Registry of explicit forward-only SQLite schema migrations.
 * Always keep every historical step (`v1 -> v2`, `v2 -> v3`, ...) with schema replay coverage;
 * destructive resets are strictly prohibited across the entire codebase.
 */
object RoomMigrations {
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `templates`")
        }
    }

    val MIGRATION_2_3: Migration = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `merchant_rules` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`direction` TEXT NOT NULL, " +
                    "`match_mode` TEXT NOT NULL DEFAULT 'EXACT_MERCHANT', " +
                    "`pattern` TEXT NOT NULL, " +
                    "`pattern_normalized` TEXT NOT NULL, " +
                    "`category_id` INTEGER, " +
                    "`account_id` INTEGER, " +
                    "`is_auto_learned` INTEGER NOT NULL DEFAULT 1, " +
                    "`hit_count` INTEGER NOT NULL DEFAULT 1, " +
                    "`updated_at_ms` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`category_id`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , " +
                    "FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `idx_merchant_rules_unique` " +
                    "ON `merchant_rules` (`direction`, `match_mode`, `pattern_normalized`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `idx_merchant_rules_category` ON `merchant_rules` (`category_id`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `idx_merchant_rules_account` ON `merchant_rules` (`account_id`)",
            )
        }
    }

    val MIGRATION_3_4: Migration = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `transactions` ADD COLUMN `discount_cents` INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    val MIGRATION_4_5: Migration = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `trashed_transactions` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`uid` TEXT NOT NULL, " +
                    "`ledger_id` INTEGER NOT NULL, " +
                    "`ledger_name_snapshot` TEXT NOT NULL DEFAULT '', " +
                    "`type` TEXT NOT NULL, " +
                    "`amount_cents` INTEGER NOT NULL, " +
                    "`discount_cents` INTEGER NOT NULL DEFAULT 0, " +
                    "`category_id` INTEGER, " +
                    "`category_name_snapshot` TEXT NOT NULL DEFAULT '', " +
                    "`account_id` INTEGER, " +
                    "`account_name_snapshot` TEXT NOT NULL DEFAULT '', " +
                    "`to_account_id` INTEGER, " +
                    "`to_account_name_snapshot` TEXT NOT NULL DEFAULT '', " +
                    "`refund_of_id` INTEGER, " +
                    "`refund_of_uid` TEXT, " +
                    "`merchant` TEXT NOT NULL DEFAULT '', " +
                    "`note` TEXT NOT NULL DEFAULT '', " +
                    "`occurred_at_ms` INTEGER NOT NULL, " +
                    "`time_explicit` INTEGER NOT NULL DEFAULT 1, " +
                    "`source` TEXT NOT NULL, " +
                    "`origin` TEXT NOT NULL DEFAULT '', " +
                    "`external_tx_id` TEXT, " +
                    "`external_refund_id` TEXT, " +
                    "`review_state` TEXT NOT NULL DEFAULT 'POSTED', " +
                    "`duplicate_of_id` INTEGER, " +
                    "`recurring_rule_id` INTEGER, " +
                    "`recurring_due_day` INTEGER, " +
                    "`import_batch_id` INTEGER, " +
                    "`identities_serialized` TEXT NOT NULL DEFAULT '', " +
                    "`deleted_at_ms` INTEGER NOT NULL)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `idx_trashed_tx_deleted_at` " +
                    "ON `trashed_transactions` (`deleted_at_ms` DESC, `id` DESC)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `idx_trashed_tx_uid` " +
                    "ON `trashed_transactions` (`uid`)",
            )
        }
    }

    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
}

@Database(
    entities = [
        LedgerEntity::class,
        AccountEntity::class,
        CategoryEntity::class,
        TransactionEntity::class,
        BudgetEntity::class,
        RecurringRuleEntity::class,
        ImportBatchEntity::class,
        RecognitionTaskEntity::class,
        AccountChannelDefaultEntity::class,
        TransactionIdentityEntity::class,
        CaptureEventEntity::class,
        DiagnosticEventEntity::class,
        MerchantRuleEntity::class,
        TrashedTransactionEntity::class,
    ],
    version = QingJianDatabase.SCHEMA_VERSION,
    exportSchema = true,
)
abstract class QingJianDatabase : RoomDatabase() {
    abstract fun ledgerDao(): LedgerDao
    abstract fun accountDao(): AccountDao
    abstract fun categoryDao(): CategoryDao
    abstract fun transactionDao(): TransactionDao
    abstract fun budgetDao(): BudgetDao
    abstract fun recurringRuleDao(): RecurringRuleDao
    abstract fun importBatchDao(): ImportBatchDao
    abstract fun recognitionTaskDao(): RecognitionTaskDao
    abstract fun channelDefaultDao(): ChannelDefaultDao
    abstract fun identityDao(): IdentityDao
    abstract fun captureEventDao(): CaptureEventDao
    abstract fun diagnosticEventDao(): DiagnosticEventDao
    abstract fun merchantRuleDao(): MerchantRuleDao
    abstract fun trashedTransactionDao(): TrashedTransactionDao

    companion object {
        const val DB_NAME: String = "qingjian.db"
        const val SCHEMA_VERSION: Int = 5

        fun open(
            context: Context,
            dbName: String = DB_NAME,
            migrations: Array<Migration> = RoomMigrations.ALL,
            allowMainThreadQueries: Boolean = false,
        ): QingJianDatabase {
            val builder = Room.databaseBuilder(
                context.applicationContext,
                QingJianDatabase::class.java,
                dbName,
            )
                .addMigrations(*migrations)
                .addCallback(IntegrityCallback)
            if (allowMainThreadQueries) {
                builder.allowMainThreadQueries()
            }
            return builder.build()
        }

        private object IntegrityCallback : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                DatabaseConstraints.ensureInstalled(db)
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                DatabaseConstraints.ensureInstalled(db)
            }
        }
    }
}
