/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureProcessOutcome
import com.evenau25.qingjian.capture.CaptureProcessor
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.CaptureSettingsSnapshot
import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.BankNotificationParseResult
import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.diag.ManualDebugRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Root UID-0 notification watcher (ZERO `BIND_NOTIFICATION_LISTENER_SERVICE`).
 *
 * - Runs a shell-pruned `dumpsys notification --noredact` command via the persistent interactive
 *   `su` shell (stopping immediately at `mArchive:`, piping ~2KB instead of 2–5MB).
 * - Tracks per-notification active lines via [FoldedNotificationLineTracker] so folded refreshes
 *   process only newly added lines while cleared notifications reset cleanly.
 * - Serializes scans per package without cancelling in-flight inspection; commits lines strictly
 *   after parse-ignore or successful ingestion.
 */
internal class RootBankNotificationWatcher private constructor(
    private val settingsProvider: () -> CaptureSettingsSnapshot,
    private val diagnostics: CaptureDiagnosticSink,
    private val manualDebugRecorderProvider: () -> ManualDebugRecorder?,
    private val scope: CoroutineScope,
    private val shouldStayActive: () -> Boolean,
    private val isDatabaseAvailable: () -> Boolean,
    private val ingestNotificationWithAck: suspend (ParsedBankNotification, () -> Boolean) -> Boolean,
    private val shell: ShellRunner = SuShellRunner,
    private val nowWallMs: () -> Long = System::currentTimeMillis,
    private val debounceMs: Long = DEBOUNCE_MS,
    private val wechatDebounceMs: Long = WECHAT_DEBOUNCE_MS,
    private val wechatCooldownMs: Long = WECHAT_COOLDOWN_MS,
) {
    constructor(
        settingsProvider: () -> CaptureSettingsSnapshot,
        diagnostics: CaptureDiagnosticSink,
        manualDebugRecorderProvider: () -> ManualDebugRecorder?,
        scope: CoroutineScope,
        shouldStayActive: () -> Boolean,
        ingestNotification: suspend (ParsedBankNotification, () -> Boolean) -> Unit,
        shell: ShellRunner = SuShellRunner,
        nowWallMs: () -> Long = System::currentTimeMillis,
        debounceMs: Long = DEBOUNCE_MS,
        wechatDebounceMs: Long = WECHAT_DEBOUNCE_MS,
        wechatCooldownMs: Long = WECHAT_COOLDOWN_MS,
        isDatabaseAvailable: () -> Boolean = { true },
    ) : this(
        settingsProvider, diagnostics, manualDebugRecorderProvider, scope, shouldStayActive, isDatabaseAvailable,
        { parsed, allowed -> ingestNotification(parsed, allowed); true },
        shell, nowWallMs, debounceMs, wechatDebounceMs, wechatCooldownMs,
    )

    constructor(
        host: CaptureRuntimeHost,
        scope: CoroutineScope,
        shouldStayActive: () -> Boolean,
        shell: ShellRunner = SuShellRunner,
        nowWallMs: () -> Long = System::currentTimeMillis,
        debounceMs: Long = DEBOUNCE_MS,
        wechatDebounceMs: Long = WECHAT_DEBOUNCE_MS,
        wechatCooldownMs: Long = WECHAT_COOLDOWN_MS,
        ingestNotification: (suspend (ParsedBankNotification, () -> Boolean) -> Unit)? = null,
    ) : this(
        host::settingsSnapshot, host.diagnostics, { host.manualDebugRecorder }, scope, shouldStayActive,
        { host.isDatabaseAvailable },
        ingestNotification?.let { fn -> { parsed, allowed -> fn(parsed, allowed); true } } ?: defaultIngestWithAck(host),
        shell, nowWallMs, debounceMs, wechatDebounceMs, wechatCooldownMs,
    )

    private class PackageWorkerState {
        var workerJob: Job? = null
        var dirty: Boolean = false
        var debounceSignal: CompletableDeferred<Unit>? = null
    }

    private val stateLock = Any()
    private val packageStates = HashMap<String, PackageWorkerState>()
    private val inspectMutexByPkg = ConcurrentHashMap<String, Mutex>()
    private val lastInspectWallByPkg = ConcurrentHashMap<String, Long>()
    private val lineTracker = FoldedNotificationLineTracker(watcherStartedAtMs = nowWallMs())

    fun seedActiveBaseline(records: List<ActiveNotificationRecord>) {
        lineTracker.seedBaseline(records)
    }

    internal fun trackedNotificationCount(): Int = lineTracker.trackedCount()

    fun onNotificationEvent(event: RootNotificationEvent) {
        if (event.isCancelAll) {
            lineTracker.onCancelAll(event.userId.takeIf { it >= 0 }, event.packageName.takeIf { it.isNotBlank() })
            return
        }
        if (event.isCancel) {
            lineTracker.onCancel(event.userId, event.packageName, event.notificationId)
            return
        }
        if (!isPackageAllowed(event.packageName)) return

        val isWechat = event.packageName == PaymentApps.WECHAT
        val isEcommerce = BankNotificationApp.byPackage(event.packageName)?.isEcommerceNotify == true
        if (!isWechat && !isEcommerce) {
            manualDebugRecorderProvider()?.record(
                kind = "bank_notify_event",
                pkg = event.packageName,
                outcome = "queued",
                extra = mapOf("userId" to event.userId.toString(), "notifId" to event.notificationId.toString()),
                liveHint = "收到动账通知 · ${event.packageName.substringAfterLast('.')}",
            )
        }

        schedulePackageScan(event.packageName)
    }

    fun cancelAll() {
        val jobsToCancel = synchronized(stateLock) {
            val jobs = ArrayList<Job>(packageStates.size)
            for (state in packageStates.values) {
                state.dirty = false
                state.debounceSignal = null
                state.workerJob?.let(jobs::add)
                state.workerJob = null
            }
            packageStates.clear()
            jobs
        }
        jobsToCancel.forEach { it.cancel() }
    }

    private fun schedulePackageScan(packageName: String) {
        var signalToWake: CompletableDeferred<Unit>? = null
        var jobToStart: Job? = null
        synchronized(stateLock) {
            val state = packageStates.getOrPut(packageName) { PackageWorkerState() }
            state.dirty = true
            signalToWake = state.debounceSignal
            state.debounceSignal = null
            val existing = state.workerJob
            val hasLiveWorker = existing != null && !existing.isCompleted && !existing.isCancelled
            if (!hasLiveWorker) {
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    runPackageWorker(packageName, state)
                }
                if (!job.isCancelled && !job.isCompleted) {
                    state.workerJob = job
                    jobToStart = job
                } else {
                    state.dirty = false
                    packageStates.remove(packageName, state)
                }
            }
        }
        signalToWake?.complete(Unit)
        jobToStart?.start()
    }

    private suspend fun runPackageWorker(packageName: String, state: PackageWorkerState) {
        val currentJob = currentCoroutineContext()[Job]
        val isWechat = packageName == PaymentApps.WECHAT
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val waitMs: Long
                val signal: CompletableDeferred<Unit>?
                synchronized(stateLock) {
                    if (!state.dirty) {
                        if (state.workerJob === currentJob) {
                            state.workerJob = null
                            state.debounceSignal = null
                            packageStates.remove(packageName, state)
                        }
                        return
                    }
                    state.dirty = false
                    waitMs = computeDelayMs(packageName, isWechat)
                    signal = if (waitMs > 0L) {
                        CompletableDeferred<Unit>().also { state.debounceSignal = it }
                    } else {
                        state.debounceSignal = null
                        null
                    }
                }

                if (signal != null) {
                    val wokeEarly = withTimeoutOrNull(waitMs) {
                        signal.await()
                        true
                    } == true
                    synchronized(stateLock) {
                        if (state.debounceSignal === signal) {
                            state.debounceSignal = null
                        }
                    }
                    if (wokeEarly) continue
                }

                val restartDebounce = synchronized(stateLock) { state.dirty }
                if (restartDebounce) continue

                inspectPackageNotifications(packageName)
            }
        } finally {
            synchronized(stateLock) {
                if (state.workerJob === currentJob) {
                    state.workerJob = null
                    state.debounceSignal = null
                    state.dirty = false
                    packageStates.remove(packageName, state)
                }
            }
        }
    }

    internal suspend fun inspectPackageNotifications(packageName: String) {
        if (!isPackageAllowed(packageName)) return
        val mutex = inspectMutexByPkg.computeIfAbsent(packageName) { Mutex() }
        mutex.withLock {
            if (!isPackageAllowed(packageName)) return
            inspectPackageNotificationsLocked(packageName)
        }
    }

    private suspend fun inspectPackageNotificationsLocked(packageName: String) {
        if (!isDatabaseAvailable()) return
        val isWechat = packageName == PaymentApps.WECHAT
        val isEcommerce = BankNotificationApp.byPackage(packageName)?.isEcommerceNotify == true
        val startMs = nowWallMs()
        lastInspectWallByPkg[packageName] = startMs

        val cmd = RootEventCommandBuilder.buildScopedNotificationDumpCommand(
            targetPackage = packageName,
            wechatPaymentKeywordFilter = isWechat,
            ecommerceRefundKeywordFilter = isEcommerce,
        )
        val scanGen = lineTracker.beginScan()
        val dumpRes = shell.run(command = cmd, timeoutMs = DUMP_TIMEOUT_MS)
        currentCoroutineContext().ensureActive()
        val elapsedMs = (nowWallMs() - startMs).coerceAtLeast(0L)
        if (!dumpRes.ok) {
            diagnostics.recordEvent(
                category = "bank_notify",
                stage = "dumpsys",
                outcome = "failed",
                detailJson = buildJsonObject {
                    put("pkg", packageName)
                    put("exitCode", dumpRes.exitCode)
                    put("timedOut", dumpRes.timedOut)
                }.toString(),
            )
            manualDebugRecorderProvider()?.record(
                kind = "bank_notify_dump",
                pkg = packageName,
                outcome = "failed",
                reason = dumpRes.stderr.ifBlank { "exit_${dumpRes.exitCode}" },
                durationMs = elapsedMs,
            )
            return
        }

        val dumpText = dumpRes.stdout
        if (dumpText.isBlank()) {
            // Blank stdout with stderr indicates a degraded command; never clear tracked state.
            if (dumpRes.stderr.isBlank()) {
                lineTracker.reconcilePackage(packageName, emptySet())
            }
            return
        }
        val records = RootNotificationDumpParser.parseActiveNotifications(dumpText, packageName)
        if (records.isEmpty()) {
            if (RootNotificationDumpParser.hasValidDumpHeader(dumpText)) {
                lineTracker.reconcilePackage(packageName, emptySet())
            }
            return
        }

        val activeKeys = HashSet<ActiveNotificationKey>(records.size)
        for (record in records) {
            activeKeys.add(ActiveNotificationKey.from(record))
        }
        lineTracker.reconcilePackage(packageName, activeKeys)
        val now = nowWallMs()

        for (record in records) {
            val bodies = record.expandedBodies()
            if (bodies.isEmpty()) continue
            if (record.postTimeMs > 0L && (now - record.postTimeMs) > FRESH_NOTIFICATION_WINDOW_MS) {
                lineTracker.seedStaleRecord(record, bodies, scanGen)
                continue
            }
            val plan = lineTracker.planDelta(record, bodies, scanGen)
            if (plan.deltaLines.isEmpty()) {
                plan.commitNoDeltaIfNeeded()
                continue
            }
            for (delta in plan.deltaLines) {
                currentCoroutineContext().ensureActive()
                if (!isPackageAllowed(packageName)) return

                val body = delta.body
                val result = BankNotificationParser.parse(
                    packageName = record.packageName,
                    title = record.title,
                    body = body,
                    postedAtMs = record.postTimeMs.takeIf { it > 0L } ?: now,
                )
                val baseParsed = result.parsed
                if (baseParsed == null) {
                    if (!isWechat && !isEcommerce) {
                        recordDebugNotificationParse(
                            recorder = manualDebugRecorderProvider(),
                            packageName = record.packageName,
                            title = record.title,
                            body = body,
                            result = result,
                            durationMs = elapsedMs,
                        )
                    }
                    plan.commitLine(delta)
                    continue
                }

                val parsed = baseParsed.disambiguateFoldedOccurrence(delta.occurrenceInNotification).let { c ->
                    if (delta.uncertainColdHistory && !c.timeExplicit) c.copy(requireReview = true) else c
                }

                diagnostics.recordEvent(
                    category = "bank_notify",
                    stage = "parse",
                    outcome = "matched",
                    detailJson = buildJsonObject {
                        put("pkg", record.packageName)
                        put("bankId", parsed.bankId)
                        put("direction", parsed.direction.name)
                        put("hasTail", parsed.cardTail != null)
                    }.toString(),
                )
                recordDebugNotificationParse(
                    recorder = manualDebugRecorderProvider(),
                    packageName = record.packageName,
                    title = record.title,
                    body = body,
                    result = result,
                    durationMs = elapsedMs,
                )

                val ingested = try {
                    ingestNotificationWithAck(parsed) { isPackageAllowed(packageName) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (error: Exception) {
                    diagnostics.recordEvent(
                        category = "bank_notify",
                        stage = "ingest",
                        outcome = "error",
                        detailJson = buildJsonObject {
                            put("errorType", error.javaClass.simpleName)
                        }.toString(),
                    )
                    false
                }
                if (ingested && isDatabaseAvailable()) {
                    plan.commitLine(delta)
                }
            }
        }
    }

    private fun isPackageAllowed(packageName: String): Boolean =
        isDatabaseAvailable() && shouldStayActive() && packageName in settingsProvider().enabledBankNotifyPackages()

    private fun computeDelayMs(packageName: String, isWechat: Boolean): Long {
        if (isWechat) {
            val last = lastInspectWallByPkg[packageName] ?: return wechatDebounceMs.coerceAtLeast(0L)
            val elapsed = (nowWallMs() - last).coerceAtLeast(0L)
            val remainingCooldown = (wechatCooldownMs - elapsed).coerceAtLeast(0L)
            return maxOf(wechatDebounceMs, remainingCooldown).coerceAtLeast(0L)
        }
        if (BankNotificationApp.byPackage(packageName)?.isEcommerceNotify == true) {
            val last = lastInspectWallByPkg[packageName] ?: return ECOMMERCE_DEBOUNCE_MS
            val elapsed = (nowWallMs() - last).coerceAtLeast(0L)
            val remainingCooldown = (ECOMMERCE_COOLDOWN_MS - elapsed).coerceAtLeast(0L)
            return maxOf(ECOMMERCE_DEBOUNCE_MS, remainingCooldown)
        }
        return debounceMs.coerceAtLeast(0L)
    }

    companion object {
        private const val DEBOUNCE_MS = 280L
        private const val WECHAT_DEBOUNCE_MS = 1_500L
        private const val WECHAT_COOLDOWN_MS = 3_000L
        private const val ECOMMERCE_DEBOUNCE_MS = 1_000L
        private const val ECOMMERCE_COOLDOWN_MS = 2_000L
        private const val DUMP_TIMEOUT_MS = 3_500L
        private const val FRESH_NOTIFICATION_WINDOW_MS = 5 * 60_000L

        private fun defaultIngestWithAck(
            host: CaptureRuntimeHost,
        ): suspend (ParsedBankNotification, () -> Boolean) -> Boolean {
            val processor = CaptureProcessor(host)
            return { parsed, allowed ->
                if (!host.isDatabaseAvailable) {
                    false
                } else {
                    when (val outcome = processor.processBankNotification(parsed = parsed, allowed = allowed)) {
                        is CaptureProcessOutcome.Skipped ->
                            outcome.reason != CaptureProcessor.DATABASE_UNAVAILABLE_MESSAGE &&
                                outcome.reason != CaptureProcessor.NOTIFY_DISABLED_MESSAGE
                        else -> host.isDatabaseAvailable
                    }
                }
            }
        }

        /**
         * Records a bank/wallet/SMS notification parse outcome into [ManualDebugRecorder] AFTER
         * [BankNotificationParser.parse] has already consumed the unmodified notification text.
         * Sensitive bank/SMS packages and OTP/auth texts always drop `rawLines` (`isSensitive=true`).
         */
        internal fun recordDebugNotificationParse(
            recorder: ManualDebugRecorder?,
            packageName: String,
            title: String,
            body: String,
            result: BankNotificationParseResult,
            durationMs: Long,
        ) {
            if (recorder == null || !recorder.isRecording) return
            val rawLines = listOf(title, body).filter(String::isNotBlank)
            val isSensitive = CapturePrivacy.isSensitiveForDebug(
                pkg = packageName,
                activity = "",
                texts = rawLines,
            )
            val parsed = result.parsed
            if (parsed == null) {
                recorder.record(
                    kind = "bank_notify_parse",
                    pkg = packageName,
                    outcome = "ignored",
                    reason = result.reason,
                    durationMs = durationMs,
                    rawLines = if (isSensitive) emptyList() else rawLines,
                    isSensitive = isSensitive,
                    liveHint = if (isSensitive) "通知跳过 · 敏感已脱敏" else "通知跳过 · ${result.reason}",
                )
            } else {
                recorder.record(
                    kind = "bank_notify_parse",
                    pkg = packageName,
                    outcome = "matched",
                    reason = "${parsed.bankId} ${parsed.direction.name} hasTail=${parsed.cardTail != null}",
                    durationMs = durationMs,
                    rawLines = if (isSensitive) emptyList() else rawLines,
                    isSensitive = isSensitive,
                    liveHint = "${parsed.bankId} 命中通知",
                )
            }
        }
    }
}
