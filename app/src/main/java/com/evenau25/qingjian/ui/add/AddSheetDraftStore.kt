/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.runtime.Immutable
import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.ui.state.MainUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Request payload opening [AddTransactionSheet]. */
@Immutable
data class AddSheetRequest(
    val key: Long,
    val editTxId: Long? = null,
    val refundOfTxId: Long? = null,
    val presetEpochDay: Long? = null,
    val prefill: CaptureAddPrefill? = null,
)

/** Transient in-memory draft retained when the user closes a non-empty new-entry sheet. */
@Immutable
data class SavedAddDraft(
    val kind: TransactionKind,
    val amountCents: Long,
    val categoryId: Long?,
    val accountId: Long?,
    val toAccountId: Long?,
    val ledgerId: Long?,
    val refundOfId: Long?,
    val merchant: String,
    val note: String,
    val occurredAtMs: Long,
    val discountCents: Long = 0L,
) {
    val hasContent: Boolean
        get() = amountCents > 0L || discountCents > 0L || merchant.isNotBlank() || note.isNotBlank() || refundOfId != null
}

/** Versioned standalone manual draft snapshot so only the consumer of this exact version may clear it. */
@Immutable
data class VersionedAddDraft(
    val version: Long,
    val draft: SavedAddDraft,
)

/**
 * Single-use, thread-safe settlement handle for a claimed standalone manual draft (F04).
 * Allows the non-UI save execution block and UI result callback to settle the exact claimed
 * version idempotently at most once.
 */
class ClaimedDraftHandle internal constructor(
    val version: Long,
    private val storage: AddSheetDraftStorage,
) {
    private val settled = AtomicBoolean(false)

    fun commit(): Boolean =
        if (settled.compareAndSet(false, true)) storage.commitClaim(version) else false

    fun release(): Boolean =
        if (settled.compareAndSet(false, true)) storage.releaseClaim(version) else false

    val isSettled: Boolean
        get() = settled.get()
}

/** Storage seam for transient standalone manual drafts with monotonic version tokens. */
interface AddSheetDraftStorage {
    fun peek(): SavedAddDraft? = peekVersioned()?.draft
    fun peekVersioned(): VersionedAddDraft?
    fun save(draft: SavedAddDraft?): Long?
    fun saveIfAbsent(draft: SavedAddDraft): Long?
    fun clearIfVersion(expectedVersion: Long): Boolean
    /** Atomically claims [expectedVersion] for an in-flight commit so new sheets cannot restore it. */
    fun claimForCommit(expectedVersion: Long): Boolean = false
    /** Atomically claims [expectedVersion] and returns a single-use [ClaimedDraftHandle], or `null`. */
    fun claimHandleForCommit(expectedVersion: Long): ClaimedDraftHandle? =
        if (claimForCommit(expectedVersion)) ClaimedDraftHandle(expectedVersion, this) else null
    /** Permanently consumes a previously claimed [expectedVersion] once its commit succeeds. */
    fun commitClaim(expectedVersion: Long): Boolean = clearIfVersion(expectedVersion)
    /** Returns a claimed [expectedVersion] back to storage on failure if not superseded or cleared. */
    fun releaseClaim(expectedVersion: Long): Boolean = false
    fun clear()
}

/** Thread-safe in-memory versioned draft store backing [AddDraftStore] and isolated JVM tests. */
class InMemoryAddSheetDraftStorage(initial: SavedAddDraft? = null) : AddSheetDraftStorage {
    private val lock = Any()
    private var versionSeq: Long = 0L
    private var cached: VersionedAddDraft? = initial?.takeIf { it.hasContent }?.let {
        VersionedAddDraft(version = ++versionSeq, draft = it)
    }
    private val claimed = mutableMapOf<Long, VersionedAddDraft>()

    override fun peekVersioned(): VersionedAddDraft? = synchronized(lock) {
        cached?.takeIf { it.draft.hasContent }
    }

    override fun save(draft: SavedAddDraft?): Long? = synchronized(lock) {
        val nonEmpty = draft?.takeIf { it.hasContent }
        if (nonEmpty == null) {
            cached = null
            claimed.clear()
            versionSeq += 1L
            null
        } else {
            val nextVersion = ++versionSeq
            cached = VersionedAddDraft(version = nextVersion, draft = nonEmpty)
            nextVersion
        }
    }

    override fun saveIfAbsent(draft: SavedAddDraft): Long? = synchronized(lock) {
        if (!draft.hasContent || cached?.draft?.hasContent == true || claimed.containsKey(versionSeq)) {
            return null
        }
        val nextVersion = ++versionSeq
        cached = VersionedAddDraft(version = nextVersion, draft = draft)
        nextVersion
    }

    override fun clearIfVersion(expectedVersion: Long): Boolean = synchronized(lock) {
        val current = cached ?: return false
        if (current.version != expectedVersion) return false
        cached = null
        true
    }

    override fun claimForCommit(expectedVersion: Long): Boolean = synchronized(lock) {
        val current = cached?.takeIf { it.draft.hasContent } ?: return false
        if (current.version != expectedVersion) return false
        cached = null
        claimed[expectedVersion] = current
        true
    }

    override fun commitClaim(expectedVersion: Long): Boolean = synchronized(lock) {
        claimed.remove(expectedVersion) != null
    }

    override fun releaseClaim(expectedVersion: Long): Boolean = synchronized(lock) {
        val entry = claimed.remove(expectedVersion) ?: return false
        if (cached != null || versionSeq != expectedVersion || !entry.draft.hasContent) return false
        cached = entry
        true
    }

    override fun clear() {
        synchronized(lock) {
            cached = null
            claimed.clear()
            versionSeq += 1L
        }
    }
}

/** Process-local draft holder (never touches disk during composition, never used in edit mode). */
object AddDraftStore : AddSheetDraftStorage by InMemoryAddSheetDraftStorage()

internal fun shouldRestoreSavedDraft(request: AddSheetRequest): Boolean =
    request.editTxId == null &&
        request.refundOfTxId == null &&
        request.prefill == null &&
        request.presetEpochDay == null

/**
 * Only plain manual new-entry requests (or follow-up entries created after "保存并再记一笔")
 * may write into the shared [AddDraftStore]. Contextual requests (`editTxId`, `prefill`,
 * `refundOfTxId`, `presetEpochDay`) must never overwrite or pollute an existing manual draft.
 */
internal fun canPersistAddSheetDraft(
    request: AddSheetRequest,
    continuedAfterKeepOpen: Boolean = false,
): Boolean = shouldRestoreSavedDraft(request) || continuedAfterKeepOpen

/** Reason for dismissing an active [AddTransactionSheet] request. */
enum class AddSheetDismissReason {
    USER_CANCEL,
    SAVE_COMPLETED,
}

/**
 * ViewModel-scoped transient controller cache keyed by [AddSheetRequest.key].
 * Preserves in-flight form and calculator edits across configuration changes (rotation / theme
 * toggle) and app-lock relocks without touching [AddDraftStore], and clears on dismissal.
 */
internal class AddSheetSessionCache {
    private var cached: AddSheetStateController? = null

    fun getOrCreate(
        request: AddSheetRequest,
        mainState: MainUiState,
        zoneId: ZoneId,
        nowMs: Long = System.currentTimeMillis(),
        draftStorage: AddSheetDraftStorage = AddDraftStore,
    ): AddSheetStateController {
        val existing = cached
        if (existing != null && existing.request.key == request.key) {
            return existing
        }
        val created = AddSheetStateController.create(
            request = request,
            mainState = mainState,
            zoneId = zoneId,
            nowMs = nowMs,
            draftStorage = draftStorage,
        )
        cached = created
        return created
    }

    fun activeControllerFor(key: Long): AddSheetStateController? =
        cached?.takeIf { it.request.key == key }

    fun clear() {
        cached?.clearStateObserver()
        cached = null
    }

    fun flushAndClear() {
        val cur = cached ?: return
        cached = null
        cur.clearStateObserver()
        cur.onDispose(retainInSession = false)
    }
}

/**
 * Pure-Kotlin coordinator pairing the active [AddSheetRequest] flow with [AddSheetSessionCache],
 * request-key-scoped dismissal, and lifecycle hooks for contextual handoffs (e.g. overlay full-edit).
 */
internal class AddSheetHostCoordinator(
    private val session: AddSheetSessionCache = AddSheetSessionCache(),
    private val draftStorage: AddSheetDraftStorage = AddDraftStore,
    private val onRequestOpened: (AddSheetRequest) -> Unit = {},
    private val onRequestCancelled: (request: AddSheetRequest, wasSaving: Boolean) -> Unit = { _, _ -> },
    private val onRequestAbandoned: (request: AddSheetRequest, wasSaving: Boolean) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val _request = MutableStateFlow<AddSheetRequest?>(null)
    val request: StateFlow<AddSheetRequest?> = _request.asStateFlow()

    fun open(
        editTxId: Long? = null,
        refundOfTxId: Long? = null,
        presetEpochDay: Long? = null,
        prefill: CaptureAddPrefill? = null,
    ): AddSheetRequest {
        var displaced: Pair<AddSheetRequest, Boolean>? = null
        val next = synchronized(lock) {
            val prev = _request.value
            if (prev != null) {
                val wasSaving = session.activeControllerFor(prev.key)?.state?.saving == true
                displaced = prev to wasSaving
            }
            session.flushAndClear()
            AddSheetRequest(
                key = seq.incrementAndGet(),
                editTxId = editTxId,
                refundOfTxId = refundOfTxId,
                presetEpochDay = presetEpochDay,
                prefill = prefill,
            ).also { _request.value = it }
        }
        displaced?.let { (prevReq, wasSaving) -> onRequestAbandoned(prevReq, wasSaving) }
        onRequestOpened(next)
        return next
    }

    fun dismiss(
        expectedKey: Long? = null,
        reason: AddSheetDismissReason = AddSheetDismissReason.USER_CANCEL,
    ): Boolean {
        var cancelled: Pair<AddSheetRequest, Boolean>? = null
        val dismissed = synchronized(lock) {
            val current = _request.value
            if (current == null) {
                if (expectedKey == null) session.clear()
                return@synchronized false
            }
            if (expectedKey != null && current.key != expectedKey) return@synchronized false
            val wasSaving = session.activeControllerFor(current.key)?.state?.saving == true
            _request.value = null
            session.clear()
            if (reason == AddSheetDismissReason.USER_CANCEL) {
                cancelled = current to wasSaving
            }
            true
        }
        cancelled?.let { (req, wasSaving) -> onRequestCancelled(req, wasSaving) }
        return dismissed
    }

    fun acquireController(
        request: AddSheetRequest,
        mainState: MainUiState,
        zoneId: ZoneId,
        nowMs: Long = System.currentTimeMillis(),
    ): AddSheetStateController = synchronized(lock) {
        session.getOrCreate(
            request = request,
            mainState = mainState,
            zoneId = zoneId,
            nowMs = nowMs,
            draftStorage = draftStorage,
        )
    }

    fun isRequestActive(key: Long): Boolean = _request.value?.key == key

    /**
     * Applies an async save result for [controller], retiring only its consumed draft version and
     * dismissing only if `controller.request.key` is still the active sheet request.
     */
    fun completeSave(
        controller: AddSheetStateController,
        result: Result<Transaction>,
        keepOpen: Boolean,
        privacyMask: Boolean,
    ): Boolean {
        val active = isRequestActive(controller.request.key)
        val shouldDismiss = controller.onSaveResult(
            result = result,
            keepOpen = keepOpen,
            privacyMask = privacyMask,
            isRequestActive = active,
        )
        return if (shouldDismiss) {
            dismiss(
                expectedKey = controller.request.key,
                reason = AddSheetDismissReason.SAVE_COMPLETED,
            )
        } else {
            false
        }
    }

    fun clearOnHostCleared() {
        var abandoned: Pair<AddSheetRequest, Boolean>? = null
        synchronized(lock) {
            val current = _request.value
            if (current != null) {
                val wasSaving = session.activeControllerFor(current.key)?.state?.saving == true
                abandoned = current to wasSaving
                _request.value = null
            }
            session.flushAndClear()
        }
        abandoned?.let { (req, wasSaving) -> onRequestAbandoned(req, wasSaving) }
    }
}
