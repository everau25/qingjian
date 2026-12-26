/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Installs SQLite integrity triggers enforcing CHECK constraints and NULL-aware partial/expression
 * uniqueness that Room annotations do not represent directly without breaking schema validation:
 * - `transactions`: `amount_cents > 0`, `account_id <> to_account_id`, `discount_cents >= 0`,
 *   `type <> 'EXPENSE' => discount_cents = 0`, non-null recurring uniqueness
 *   (complementing `idx_tx_recurring_once`).
 * - `budgets`: `limit_cents > 0`, unique `(ledger_id, COALESCE(category_id, -1), period_type, year_month)`.
 * - `recurring_rules`: `amount_cents > 0`, `interval_count >= 1`, `account_id <> to_account_id`.
 * - `categories`: unique `(direction, name)` where `parent_id IS NULL`.
 */
internal object DatabaseConstraints {
    private const val SENTINEL_TRIGGER = "trg_qj_v4_tx_discount_upd"

    fun ensureInstalled(db: SupportSQLiteDatabase) {
        if (db.isReadOnly) return
        if (hasTrigger(db, SENTINEL_TRIGGER)) return
        TRIGGER_DDL.forEach(db::execSQL)
    }

    private fun hasTrigger(db: SupportSQLiteDatabase, name: String): Boolean {
        db.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'trigger' AND name = ? LIMIT 1",
            arrayOf(name),
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private val TRIGGER_DDL: List<String> = listOf(
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v1_tx_check_ins
        BEFORE INSERT ON transactions
        BEGIN
            SELECT CASE
                WHEN NEW.amount_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: amount_cents > 0')
                WHEN NEW.account_id IS NOT NULL AND NEW.to_account_id IS NOT NULL
                    AND NEW.account_id = NEW.to_account_id
                    THEN RAISE(ABORT, 'CHECK failed: account_id <> to_account_id')
            END;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v1_tx_check_upd
        BEFORE UPDATE ON transactions
        BEGIN
            SELECT CASE
                WHEN NEW.amount_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: amount_cents > 0')
                WHEN NEW.account_id IS NOT NULL AND NEW.to_account_id IS NOT NULL
                    AND NEW.account_id = NEW.to_account_id
                    THEN RAISE(ABORT, 'CHECK failed: account_id <> to_account_id')
            END;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v1_recurring_check_ins
        BEFORE INSERT ON recurring_rules
        BEGIN
            SELECT CASE
                WHEN NEW.amount_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: amount_cents > 0')
                WHEN NEW.interval_count < 1 THEN RAISE(ABORT, 'CHECK failed: interval_count >= 1')
                WHEN NEW.to_account_id IS NOT NULL AND NEW.account_id = NEW.to_account_id
                    THEN RAISE(ABORT, 'CHECK failed: account_id <> to_account_id')
            END;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v1_recurring_check_upd
        BEFORE UPDATE ON recurring_rules
        BEGIN
            SELECT CASE
                WHEN NEW.amount_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: amount_cents > 0')
                WHEN NEW.interval_count < 1 THEN RAISE(ABORT, 'CHECK failed: interval_count >= 1')
                WHEN NEW.to_account_id IS NOT NULL AND NEW.account_id = NEW.to_account_id
                    THEN RAISE(ABORT, 'CHECK failed: account_id <> to_account_id')
            END;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v1_cat_root_unique_ins
        BEFORE INSERT ON categories
        WHEN NEW.parent_id IS NULL
        BEGIN
            SELECT CASE
                WHEN EXISTS (
                    SELECT 1 FROM categories
                    WHERE parent_id IS NULL
                      AND direction = NEW.direction
                      AND name = NEW.name
                ) THEN RAISE(ABORT, 'UNIQUE failed: root category (direction, name)')
            END;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v1_cat_root_unique_upd
        BEFORE UPDATE ON categories
        WHEN NEW.parent_id IS NULL
        BEGIN
            SELECT CASE
                WHEN EXISTS (
                    SELECT 1 FROM categories
                    WHERE id <> NEW.id
                      AND parent_id IS NULL
                      AND direction = NEW.direction
                      AND name = NEW.name
                ) THEN RAISE(ABORT, 'UNIQUE failed: root category (direction, name)')
            END;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v1_budgets_unique_ins
        BEFORE INSERT ON budgets
        BEGIN
            SELECT CASE
                WHEN NEW.limit_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: limit_cents > 0')
                WHEN EXISTS (
                    SELECT 1 FROM budgets
                    WHERE ledger_id = NEW.ledger_id
                      AND COALESCE(category_id, -1) = COALESCE(NEW.category_id, -1)
                      AND period_type = NEW.period_type
                      AND year_month = NEW.year_month
                ) THEN RAISE(ABORT, 'UNIQUE failed: budget scope')
            END;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v1_budgets_unique_upd
        BEFORE UPDATE ON budgets
        BEGIN
            SELECT CASE
                WHEN NEW.limit_cents <= 0 THEN RAISE(ABORT, 'CHECK failed: limit_cents > 0')
                WHEN EXISTS (
                    SELECT 1 FROM budgets
                    WHERE id <> NEW.id
                      AND ledger_id = NEW.ledger_id
                      AND COALESCE(category_id, -1) = COALESCE(NEW.category_id, -1)
                      AND period_type = NEW.period_type
                      AND year_month = NEW.year_month
                ) THEN RAISE(ABORT, 'UNIQUE failed: budget scope')
            END;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v4_tx_discount_ins
        BEFORE INSERT ON transactions
        BEGIN
            SELECT CASE
                WHEN NEW.discount_cents < 0
                    THEN RAISE(ABORT, 'CHECK failed: discount_cents >= 0')
                WHEN NEW.type <> 'EXPENSE' AND NEW.discount_cents <> 0
                    THEN RAISE(ABORT, 'CHECK failed: discount_cents only allowed for EXPENSE')
            END;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS trg_qj_v4_tx_discount_upd
        BEFORE UPDATE ON transactions
        BEGIN
            SELECT CASE
                WHEN NEW.discount_cents < 0
                    THEN RAISE(ABORT, 'CHECK failed: discount_cents >= 0')
                WHEN NEW.type <> 'EXPENSE' AND NEW.discount_cents <> 0
                    THEN RAISE(ABORT, 'CHECK failed: discount_cents only allowed for EXPENSE')
            END;
        END
        """.trimIndent(),
    )
}
