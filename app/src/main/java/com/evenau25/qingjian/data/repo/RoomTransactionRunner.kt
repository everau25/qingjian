/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.repo

import androidx.room.withTransaction
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.domain.port.TransactionRunner

/** Room-backed atomic transaction boundary implementing `:domain`'s [TransactionRunner]. */
class RoomTransactionRunner(
    private val database: QingJianDatabase,
) : TransactionRunner {
    override suspend fun <T> inTransaction(block: suspend () -> T): T =
        database.withTransaction { block() }
}
