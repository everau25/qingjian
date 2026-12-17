/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.repo

import androidx.room.withTransaction
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.data.db.AccountDao
import com.evenau25.qingjian.data.db.BudgetDao
import com.evenau25.qingjian.data.db.CategoryDao
import com.evenau25.qingjian.data.db.DatabaseSeeder
import com.evenau25.qingjian.data.db.ImportBatchDao
import com.evenau25.qingjian.data.db.LedgerDao
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.db.RecurringRuleDao
import com.evenau25.qingjian.data.db.TemplateDao
import com.evenau25.qingjian.data.db.toDomain
import com.evenau25.qingjian.data.db.toEntity
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.TransactionTemplate
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ImportBatchRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.TemplateRepositoryPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomLedgerRepository(
    private val database: QingJianDatabase,
    private val dao: LedgerDao = database.ledgerDao(),
) : LedgerRepositoryPort {
    override fun observeAll(): Flow<List<Ledger>> =
        dao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(): List<Ledger> = dao.getAll().map { it.toDomain() }

    override suspend fun getById(id: Long): Ledger? = dao.getById(id)?.toDomain()

    override suspend fun getByUid(uid: String): Ledger? = dao.getByUid(uid)?.toDomain()

    override suspend fun getDefault(): Ledger? = dao.getDefault()?.toDomain()

    override suspend fun upsert(ledger: Ledger): Long = database.withTransaction {
        val entity = ledger.toEntity()
        if (entity.id > 0L) {
            dao.update(entity)
            entity.id
        } else {
            val existing = dao.getByUid(entity.uid)
            if (existing != null) {
                dao.update(entity.copy(id = existing.id))
                existing.id
            } else {
                dao.insert(entity)
            }
        }
    }

    override suspend fun deleteById(id: Long) = dao.deleteById(id)

    override suspend fun clearAll() = dao.clearAll()
}

class RoomAccountRepository(
    private val database: QingJianDatabase,
    private val dao: AccountDao = database.accountDao(),
) : AccountRepositoryPort {
    override fun observeAll(includeArchived: Boolean): Flow<List<Account>> =
        dao.observeAll(includeArchived).map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(includeArchived: Boolean): List<Account> =
        dao.getAll(includeArchived).map { it.toDomain() }

    override suspend fun getById(id: Long): Account? = dao.getById(id)?.toDomain()

    override suspend fun getByUid(uid: String): Account? = dao.getByUid(uid)?.toDomain()

    override suspend fun getByNormalizedName(nameNormalized: String): Account? =
        dao.getByNormalizedName(nameNormalized)?.toDomain()

    override suspend fun upsert(account: Account): Long = database.withTransaction {
        val entity = account.toEntity()
        if (entity.id > 0L) {
            dao.update(entity)
            entity.id
        } else {
            val existing = dao.getByUid(entity.uid)
            if (existing != null) {
                dao.update(entity.copy(id = existing.id))
                existing.id
            } else {
                dao.insert(entity)
            }
        }
    }

    override suspend fun applyBalanceDelta(accountId: Long, deltaCents: Long, updatedAtMs: Long) {
        dao.applyBalanceDelta(accountId, deltaCents, updatedAtMs)
    }

    override suspend fun updateOpeningAndBalance(
        accountId: Long,
        newInitialBalanceCents: Long,
        newBalanceCents: Long,
        updatedAtMs: Long,
    ) {
        dao.updateOpeningAndBalance(accountId, newInitialBalanceCents, newBalanceCents, updatedAtMs)
    }

    override suspend fun rename(
        accountId: Long,
        newName: String,
        newNameNormalized: String,
        updatedAtMs: Long,
    ) {
        dao.rename(accountId, newName, newNameNormalized, updatedAtMs)
    }

    override suspend fun deleteById(id: Long) = dao.deleteById(id)

    override suspend fun clearAll() = dao.clearAll()
}

class RoomCategoryRepository(
    private val database: QingJianDatabase,
    private val dao: CategoryDao = database.categoryDao(),
) : CategoryRepositoryPort {
    override fun observeAll(includeArchived: Boolean): Flow<List<Category>> =
        dao.observeAll(includeArchived).map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(includeArchived: Boolean): List<Category> =
        dao.getAll(includeArchived).map { it.toDomain() }

    override suspend fun getById(id: Long): Category? = dao.getById(id)?.toDomain()

    override suspend fun getByUid(uid: String): Category? = dao.getByUid(uid)?.toDomain()

    override suspend fun findByDirectionAndName(direction: Direction, name: String): Category? =
        dao.findByDirectionAndName(direction.name, name)?.toDomain()

    override suspend fun getFallbackCategory(direction: Direction): Category? {
        val preferredUid = when (direction) {
            Direction.EXPENSE -> DatabaseSeeder.OTHER_EXPENSE_UID
            Direction.INCOME -> DatabaseSeeder.OTHER_INCOME_UID
        }
        return dao.getFallbackCategory(direction.name, preferredUid)?.toDomain()
    }

    override suspend fun upsert(category: Category): Long = database.withTransaction {
        val entity = category.toEntity()
        if (entity.id > 0L) {
            dao.update(entity)
            entity.id
        } else {
            val existing = dao.getByUid(entity.uid)
            if (existing != null) {
                dao.update(entity.copy(id = existing.id))
                existing.id
            } else {
                dao.insert(entity)
            }
        }
    }

    override suspend fun deleteById(id: Long) = dao.deleteById(id)

    /** Deletes leaf categories iteratively so self-referencing `ON DELETE RESTRICT` never fails. */
    override suspend fun clearAll() {
        database.withTransaction {
            while (dao.deleteLeafCategories() > 0) {
                // Keep peeling leaf levels until the hierarchy is empty.
            }
        }
    }
}

class RoomTemplateRepository(
    private val database: QingJianDatabase,
    private val dao: TemplateDao = database.templateDao(),
) : TemplateRepositoryPort {
    override fun observeByLedger(ledgerId: Long): Flow<List<TransactionTemplate>> =
        dao.observeByLedger(ledgerId).map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(): List<TransactionTemplate> = dao.getAll().map { it.toDomain() }

    override suspend fun getById(id: Long): TransactionTemplate? = dao.getById(id)?.toDomain()

    override suspend fun upsert(template: TransactionTemplate): Long = database.withTransaction {
        val entity = template.toEntity()
        if (entity.id > 0L) {
            dao.update(entity)
            entity.id
        } else {
            val existing = dao.getByUid(entity.uid)
            if (existing != null) {
                dao.update(entity.copy(id = existing.id))
                existing.id
            } else {
                dao.insert(entity)
            }
        }
    }

    override suspend fun incrementUsage(id: Long) = dao.incrementUsage(id)

    override suspend fun deleteById(id: Long) = dao.deleteById(id)

    override suspend fun clearAll() = dao.clearAll()
}

class RoomBudgetRepository(
    private val database: QingJianDatabase,
    private val dao: BudgetDao = database.budgetDao(),
) : BudgetRepositoryPort {
    override fun observeByLedger(ledgerId: Long): Flow<List<Budget>> =
        dao.observeByLedger(ledgerId).map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(): List<Budget> = dao.getAll().map { it.toDomain() }

    override suspend fun getByLedger(ledgerId: Long): List<Budget> =
        dao.getByLedger(ledgerId).map { it.toDomain() }

    override suspend fun getByLedgerAndPeriod(
        ledgerId: Long,
        periodType: BudgetPeriodType,
        yearMonth: Int,
    ): List<Budget> = dao.getByLedgerAndPeriod(ledgerId, periodType.name, yearMonth).map { it.toDomain() }

    override suspend fun upsert(budget: Budget): Long = database.withTransaction {
        val entity = budget.toEntity()
        if (entity.id > 0L) {
            dao.update(entity)
            entity.id
        } else {
            val existing = dao.findByScope(
                ledgerId = entity.ledgerId,
                categoryId = entity.categoryId,
                periodType = entity.periodType,
                yearMonth = entity.yearMonth,
            )
            if (existing != null) {
                dao.update(entity.copy(id = existing.id))
                existing.id
            } else {
                dao.insert(entity)
            }
        }
    }

    override suspend fun deleteById(id: Long) = dao.deleteById(id)

    override suspend fun clearAll() = dao.clearAll()
}

class RoomRecurringRepository(
    private val database: QingJianDatabase,
    private val dao: RecurringRuleDao = database.recurringRuleDao(),
) : RecurringRepositoryPort {
    override fun observeAll(): Flow<List<RecurringRule>> =
        dao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(): List<RecurringRule> = dao.getAll().map { it.toDomain() }

    override suspend fun getById(id: Long): RecurringRule? = dao.getById(id)?.toDomain()

    override suspend fun getDueRules(upToEpochDay: Long): List<RecurringRule> =
        dao.getDueRules(upToEpochDay).map { it.toDomain() }

    override suspend fun upsert(rule: RecurringRule): Long = database.withTransaction {
        val entity = rule.toEntity()
        if (entity.id > 0L) {
            dao.update(entity)
            entity.id
        } else {
            val existing = dao.getByUid(entity.uid)
            if (existing != null) {
                dao.update(entity.copy(id = existing.id))
                existing.id
            } else {
                dao.insert(entity)
            }
        }
    }

    override suspend fun advanceSchedule(
        ruleId: Long,
        nextDueEpochDay: Long,
        lastExecutedEpochDay: Long,
    ) {
        dao.advanceSchedule(ruleId, nextDueEpochDay, lastExecutedEpochDay)
    }

    override suspend fun deleteById(id: Long) = dao.deleteById(id)

    override suspend fun clearAll() = dao.clearAll()
}

class RoomImportBatchRepository(
    private val dao: ImportBatchDao,
) : ImportBatchRepositoryPort {
    constructor(database: QingJianDatabase) : this(database.importBatchDao())

    override fun observeAll(): Flow<List<ImportBatch>> =
        dao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(): List<ImportBatch> = dao.getAll().map { it.toDomain() }

    override suspend fun getById(id: Long): ImportBatch? = dao.getById(id)?.toDomain()

    override suspend fun insert(batch: ImportBatch): Long = dao.insert(batch.toEntity())

    override suspend fun update(batch: ImportBatch) = dao.update(batch.toEntity())

    override suspend fun deleteById(id: Long) = dao.deleteById(id)
}
