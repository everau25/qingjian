/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.repo

import androidx.room.withTransaction
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.data.db.AccountChannelDefaultEntity
import com.evenau25.qingjian.data.db.CaptureEventDao
import com.evenau25.qingjian.data.db.CaptureEventEntity
import com.evenau25.qingjian.data.db.ChannelDefaultDao
import com.evenau25.qingjian.data.db.DiagnosticEventDao
import com.evenau25.qingjian.data.db.IdentityDao
import com.evenau25.qingjian.data.db.MerchantRuleDao
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.db.TransactionIdentityEntity
import com.evenau25.qingjian.data.db.TrashedTransactionDao
import com.evenau25.qingjian.data.db.toDomain
import com.evenau25.qingjian.data.db.toEntity
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.TrashedTransaction
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.DiagnosticRepositoryPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.MerchantRuleRepositoryPort
import com.evenau25.qingjian.domain.port.TrashedTransactionRepositoryPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomChannelDefaultRepository(
    private val dao: ChannelDefaultDao,
) : ChannelDefaultRepositoryPort {
    constructor(database: QingJianDatabase) : this(database.channelDefaultDao())

    override fun observeAll(): Flow<List<ChannelDefaultAccount>> =
        dao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(): List<ChannelDefaultAccount> = dao.getAll().map { it.toDomain() }

    override suspend fun getAccountId(channel: String): Long? = dao.getAccountId(channel)

    override suspend fun setChannelDefault(channel: String, accountId: Long) {
        dao.upsert(AccountChannelDefaultEntity(channel = channel, accountId = accountId))
    }

    override suspend fun clearChannelDefault(channel: String) = dao.deleteByChannel(channel)

    override suspend fun clearAll() = dao.clearAll()
}

class RoomIdentityRepository(
    private val dao: IdentityDao,
) : IdentityRepositoryPort {
    constructor(database: QingJianDatabase) : this(database.identityDao())

    override suspend fun getByTransactionId(transactionId: Long): List<TransactionIdentity> =
        dao.getByTransactionId(transactionId).map { it.toDomain() }

    override suspend fun getAllGroupedByTransactionId(): Map<Long, List<TransactionIdentity>> {
        val grouped = LinkedHashMap<Long, MutableList<TransactionIdentity>>()
        for (row in dao.getAll()) {
            grouped.getOrPut(row.transactionId) { mutableListOf() }.add(row.toDomain())
        }
        return grouped
    }

    override suspend fun findTransactionIdByIdentity(scope: String, value: String): Long? =
        dao.findTransactionIdByIdentity(scope, value)

    override suspend fun upsertAll(transactionId: Long, identities: List<TransactionIdentity>) {
        if (identities.isEmpty()) return
        dao.upsertAll(
            identities.map { id ->
                TransactionIdentityEntity(
                    transactionId = transactionId,
                    scope = id.scope,
                    value = id.value,
                )
            },
        )
    }

    override suspend fun deleteByTransactionId(transactionId: Long) =
        dao.deleteByTransactionId(transactionId)

    override suspend fun clearAll() = dao.clearAll()
}

class RoomCaptureEventRepository(
    private val dao: CaptureEventDao,
) : CaptureEventRepositoryPort {
    constructor(database: QingJianDatabase) : this(database.captureEventDao())

    override suspend fun exists(eventKey: String): Boolean = dao.exists(eventKey)

    override suspend fun remember(eventKey: String, receivedAtMs: Long) {
        dao.insertIgnore(CaptureEventEntity(eventKey = eventKey, receivedAtMs = receivedAtMs))
    }

    override suspend fun purgeOlderThan(cutoffMs: Long): Int = dao.purgeOlderThan(cutoffMs)

    override suspend fun clearAll() = dao.clearAll()
}

/** Room-backed diagnostic event ring buffer strictly capped at [maxRows] (default 300). */
class RoomDiagnosticRepository(
    private val database: QingJianDatabase,
    private val dao: DiagnosticEventDao = database.diagnosticEventDao(),
    private val maxRows: Int = MAX_DIAGNOSTIC_ROWS,
) : DiagnosticRepositoryPort {
    init {
        require(maxRows >= 1) { "maxRows must be >= 1, got $maxRows" }
    }

    override suspend fun append(event: DiagnosticEvent) {
        database.withTransaction {
            dao.insert(event.copy(id = 0L).toEntity())
            dao.trimToLatest(maxRows)
        }
    }

    override suspend fun getRecent(limit: Int): List<DiagnosticEvent> =
        dao.getRecent(limit.coerceIn(0, maxRows)).map { it.toDomain() }

    companion object {
        const val MAX_DIAGNOSTIC_ROWS: Int = 300
    }
}

class RoomMerchantRuleRepository(
    private val dao: MerchantRuleDao,
) : MerchantRuleRepositoryPort {
    constructor(database: QingJianDatabase) : this(database.merchantRuleDao())

    override fun observeAll(): Flow<List<MerchantRule>> =
        dao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(): List<MerchantRule> = dao.getAll().map { it.toDomain() }

    override suspend fun getByDirection(direction: Direction): List<MerchantRule> =
        dao.getByDirection(direction.name).map { it.toDomain() }

    override suspend fun findByKey(
        direction: Direction,
        matchMode: MerchantMatchMode,
        patternNormalized: String,
    ): MerchantRule? = dao.findByKey(direction.name, matchMode.name, patternNormalized)?.toDomain()

    override suspend fun upsert(rule: MerchantRule): Long = dao.upsert(rule.toEntity())

    override suspend fun deleteById(id: Long) = dao.deleteById(id)

    override suspend fun clearAll() = dao.clearAll()
}

class RoomTrashedTransactionRepository(
    private val dao: TrashedTransactionDao,
) : TrashedTransactionRepositoryPort {
    constructor(database: QingJianDatabase) : this(database.trashedTransactionDao())

    override fun observeAll(): Flow<List<TrashedTransaction>> =
        dao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(): List<TrashedTransaction> = dao.getAll().map { it.toDomain() }

    override suspend fun getById(id: Long): TrashedTransaction? = dao.getById(id)?.toDomain()

    override suspend fun findLatestByUid(uid: String): TrashedTransaction? =
        dao.findLatestByUid(uid)?.toDomain()

    override suspend fun insert(item: TrashedTransaction): Long = dao.insert(item.toEntity())

    override suspend fun deleteById(id: Long) = dao.deleteById(id)

    override suspend fun purgeOlderThan(cutoffMs: Long): Int = dao.purgeOlderThan(cutoffMs)

    override suspend fun clearAll(): Int = dao.clearAll()
}
