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
 * Always keep every historical step (`v1 -> v2`, `v2 -> v3`, ...) with `MigrationTestHelper`
 * coverage; destructive resets are strictly prohibited across the entire codebase.
 */
object RoomMigrations {
    val ALL: Array<Migration> = emptyArray()
}

@Database(
    entities = [
        LedgerEntity::class,
        AccountEntity::class,
        CategoryEntity::class,
        TransactionEntity::class,
        TemplateEntity::class,
        BudgetEntity::class,
        RecurringRuleEntity::class,
        ImportBatchEntity::class,
        RecognitionTaskEntity::class,
        AccountChannelDefaultEntity::class,
        TransactionIdentityEntity::class,
        CaptureEventEntity::class,
        DiagnosticEventEntity::class,
    ],
    version = QingJianDatabase.SCHEMA_VERSION,
    exportSchema = true,
)
abstract class QingJianDatabase : RoomDatabase() {
    abstract fun ledgerDao(): LedgerDao
    abstract fun accountDao(): AccountDao
    abstract fun categoryDao(): CategoryDao
    abstract fun transactionDao(): TransactionDao
    abstract fun templateDao(): TemplateDao
    abstract fun budgetDao(): BudgetDao
    abstract fun recurringRuleDao(): RecurringRuleDao
    abstract fun importBatchDao(): ImportBatchDao
    abstract fun recognitionTaskDao(): RecognitionTaskDao
    abstract fun channelDefaultDao(): ChannelDefaultDao
    abstract fun identityDao(): IdentityDao
    abstract fun captureEventDao(): CaptureEventDao
    abstract fun diagnosticEventDao(): DiagnosticEventDao

    companion object {
        const val DB_NAME: String = "qingjian.db"
        const val SCHEMA_VERSION: Int = 1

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

        fun createInMemory(
            context: Context,
            allowMainThreadQueries: Boolean = false,
        ): QingJianDatabase {
            val builder = Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                QingJianDatabase::class.java,
            )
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
