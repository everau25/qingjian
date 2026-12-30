/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import com.evenau25.qingjian.capture.RestoreCaptureCoordinator
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.ui.add.AddDraftStore
import com.evenau25.qingjian.ui.add.AddSheetDraftStorage
import com.evenau25.qingjian.ui.components.DurableOperationGate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.atomic.AtomicBoolean

private val ALLOWED_RESTORE_CLEANUP_STAGES: Set<String> = setOf(
    "purge_images",
    "remap_prefs",
    "reschedule_alarms",
    "clear_transient_ui",
)

private val SAFE_ERROR_TYPE_REGEX: Regex = Regex("""^[A-Za-z][A-Za-z0-9_$]{0,63}$""")

/**
 * Builds a strictly Zero-PII compact JSON object for post-commit backup restore cleanup
 * diagnostics. Never reads [error.message] and never emits a free-text `summary` field:
 * only a whitelisted `stage` and a regex-validated `errorType` class name.
 */
internal fun formatBackupRestoreCleanupErrorJson(stage: String, error: Throwable): String {
    val safeStage = stage.takeIf { it in ALLOWED_RESTORE_CLEANUP_STAGES } ?: "unknown"
    val safeErrorType = error.javaClass.simpleName
        .takeIf { SAFE_ERROR_TYPE_REGEX.matches(it) }
        ?: "Throwable"
    return """{"stage":"$safeStage","errorType":"$safeErrorType"}"""
}

/**
 * Production UI notice channel and deduplicated restore runner for [DataBackupImportScreen].
 * Keeps post-commit partial-cleanup notices independent of the restore work coroutine so
 * cancellation during post-commit cleanup still informs an alive UI exactly once, while
 * preventing duplicate snackbars on ordinary cleanup exceptions.
 */
internal object DataBackupRestoreSupport {
    private val _partialCleanupNotices = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val partialCleanupNotices: SharedFlow<String> = _partialCleanupNotices.asSharedFlow()

    fun runBackupRestoreExclusive(
        appScope: CoroutineScope,
        uiScope: CoroutineScope,
        data: QingJianDataLayer?,
        decoded: DecodedBackup,
        restoreCoordinator: RestoreCaptureCoordinator?,
        onClearFilters: () -> Unit,
        onRefreshUi: () -> Unit,
        onUiMessage: suspend (String) -> Unit,
        gate: DurableOperationGate = DataBackupImportActions.gate,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        draftStorage: AddSheetDraftStorage = AddDraftStore,
        partialNoticeChannel: MutableSharedFlow<String> = _partialCleanupNotices,
    ): Deferred<Result<String>>? {
        val noticeDelivered = AtomicBoolean(false)
        return gate.runExclusive(
            appScope = appScope,
            uiScope = uiScope,
            dispatcher = dispatcher,
            work = {
                DataBackupImportActions.restoreBackup(
                    data = data,
                    decoded = decoded,
                    draftStorage = draftStorage,
                    restoreCoordinator = restoreCoordinator,
                    onClearFilters = onClearFilters,
                    onRefreshUi = onRefreshUi,
                    onPartialCleanupNotice = { notice ->
                        if (partialNoticeChannel.subscriptionCount.value > 0 &&
                            noticeDelivered.compareAndSet(false, true)
                        ) {
                            partialNoticeChannel.tryEmit(notice)
                        }
                    },
                )
            },
            onUiResult = { res ->
                if (res.isFailure) {
                    onRefreshUi()
                }
                if (noticeDelivered.compareAndSet(false, true)) {
                    onUiMessage(res.getOrElse { "恢复失败：${it.message}" })
                }
            },
        )
    }
}
