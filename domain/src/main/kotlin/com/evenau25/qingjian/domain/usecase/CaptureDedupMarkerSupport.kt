/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort

/** Snapshot of persisted & in-memory internal dedup markers for recent capture transactions. */
internal data class PersistedDedupMarkers(
    val bankConfirmedIds: Set<Long>,
    val explicitNonBankIds: Set<Long>,
)

/**
 * Single source of truth for internal capture dedup markers (`bank_confirmed` and `explicit_non_bank`)
 * persisted in `transaction_identities` without participating in external identity dedup lookups.
 */
internal object CaptureDedupMarkerSupport {
    val BANK_CONFIRMED_IDENTITY = TransactionIdentity(
        scope = TransactionIdentities.BANK_CONFIRMED_SCOPE,
        value = TransactionIdentities.BANK_CONFIRMED_VALUE,
    )

    val EXPLICIT_NON_BANK_IDENTITY = TransactionIdentity(
        scope = TransactionIdentities.EXPLICIT_NON_BANK_SCOPE,
        value = TransactionIdentities.EXPLICIT_NON_BANK_VALUE,
    )

    fun hasBankConfirmedMarker(identities: Collection<TransactionIdentity>): Boolean =
        identities.any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }

    fun hasExplicitNonBankMarker(identities: Collection<TransactionIdentity>): Boolean =
        identities.any { it.scope == TransactionIdentities.EXPLICIT_NON_BANK_SCOPE }

    fun isExplicitNonBankCapture(
        type: TransactionKind,
        origin: String,
        rawText: String,
    ): Boolean = type == TransactionKind.EXPENSE &&
        !CrossAppDedupCoordinator.isBankTierOrigin(origin) &&
        SubChannelResolver.hasExplicitNonBankMethod(rawText)

    fun withInternalMarkers(
        base: Collection<TransactionIdentity>,
        bankConfirmed: Boolean = false,
        explicitNonBank: Boolean = false,
    ): List<TransactionIdentity> = buildList(base.size + 2) {
        addAll(base)
        if (bankConfirmed) add(BANK_CONFIRMED_IDENTITY)
        if (explicitNonBank) add(EXPLICIT_NON_BANK_IDENTITY)
    }.distinct()

    suspend fun loadPersistedMarkers(
        recentTxs: List<Transaction>,
        inMemoryBankConfirmedIds: Set<Long>,
        inMemoryExplicitNonBankIds: Set<Long>,
        identityRepo: IdentityRepositoryPort,
    ): PersistedDedupMarkers {
        val confirmed = inMemoryBankConfirmedIds.toMutableSet()
        val explicitNonBank = inMemoryExplicitNonBankIds.toMutableSet()
        for (tx in recentTxs) {
            if (tx.id in confirmed && tx.id in explicitNonBank) continue
            if (tx.type != TransactionKind.EXPENSE && tx.type != TransactionKind.INCOME) continue
            val ids = identityRepo.getByTransactionId(tx.id)
            if (hasBankConfirmedMarker(ids)) confirmed.add(tx.id)
            if (hasExplicitNonBankMarker(ids)) explicitNonBank.add(tx.id)
        }
        return PersistedDedupMarkers(confirmed, explicitNonBank)
    }
}
