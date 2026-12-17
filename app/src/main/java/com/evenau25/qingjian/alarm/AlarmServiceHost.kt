/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.alarm

import android.content.Context
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.repo.RoomTransactionRepository
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.usecase.RunRecurringUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Dependency host implemented by `QingJianApp` (via [QingJianAppHost]) so manifest-registered
 * alarm receivers remain decoupled from UI classes and work cleanly when cold-started.
 */
interface AlarmServiceHost {
    val isDatabaseAvailable: Boolean
    val runRecurringUseCase: RunRecurringUseCase?
    val recurringRepository: RecurringRepositoryPort?
    val transactionRepository: RoomTransactionRepository?
    val preferencesRepository: AppPreferencesRepository
    val alarmScheduler: AlarmScheduler
    val clock: ClockPort
        get() = SystemClockPort
    val ioDispatcher: CoroutineDispatcher
        get() = Dispatchers.IO

    companion object {
        fun from(context: Context): AlarmServiceHost? =
            (context.applicationContext as? AlarmServiceHost) ?: (context as? AlarmServiceHost)
    }
}

/** Top-level application contract implemented by `QingJianApp` in Wave 3. */
interface QingJianAppHost : AlarmServiceHost
