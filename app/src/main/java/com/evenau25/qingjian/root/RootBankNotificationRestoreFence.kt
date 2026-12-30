/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.capture.CaptureProcessOutcome
import com.evenau25.qingjian.capture.CaptureProcessor
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.BankNotificationParseResult
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.util.runSuspendCatching

/**
 * Thread-safe restore-fencing state and debug-parse logging helpers for [RootBankNotificationWatcher] (R05).
 * Tracks packages whose notification events arrived (or were cancelled mid-debounce/mid-scan) while
 * full JSON restore was in progress so:
 * - On restore success, ONLY confirmed pre-floor (`postTimeMs in 1L..restoreFloorMs`) notifications
 *   are baseline-seeded; post-floor records and dirty events during seeding are drained and scanned
 *   atomically once unpaused (F02).
 * - On restore failure/rollback, paused AND interrupted packages are re-scheduled without loss (F03).
 */
internal class RootBankNotificationRestoreFence {
    private val lock = Any()
    @Volatile
    var isPaused: Boolean = false
        private set
    private val dirtyDuringRestore = LinkedHashSet<String>()

    fun beginPause() {
        synchronized(lock) {
            isPaused = true
        }
    }

    fun recordIfPaused(packageName: String, externallyPaused: Boolean = false): Boolean = synchronized(lock) {
        if (!isPaused && !externallyPaused) return@synchronized false
        dirtyDuringRestore.add(packageName)
        true
    }

    /** Preserves package names whose debouncing or in-flight workers were cancelled when pausing for restore (F03). */
    fun recordInterruptedPackages(packages: Collection<String>) {
        if (packages.isEmpty()) return
        synchronized(lock) {
            dirtyDuringRestore.addAll(packages)
        }
    }

    fun takeDirtyPackages(): Set<String> = synchronized(lock) {
        if (dirtyDuringRestore.isEmpty()) return@synchronized emptySet()
        LinkedHashSet(dirtyDuringRestore).also { dirtyDuringRestore.clear() }
    }

    /** Atomically clears local pause and drains every dirty package accumulated during seeding/pause (F02/F03). */
    fun endPauseAndTakeDirtyPackages(): Set<String> = synchronized(lock) {
        isPaused = false
        if (dirtyDuringRestore.isEmpty()) return@synchronized emptySet()
        LinkedHashSet(dirtyDuringRestore).also { dirtyDuringRestore.clear() }
    }

    fun endPause() {
        synchronized(lock) {
            isPaused = false
        }
    }

    companion object {
        fun defaultIngestWithAck(
            host: CaptureRuntimeHost,
        ): suspend (ParsedBankNotification, Long, () -> Boolean) -> Boolean {
            val processor = CaptureProcessor(host)
            return { parsed, captureGen, allowed ->
                if (!host.isDatabaseAvailable || host.isCapturePausedForRestore()) {
                    false
                } else {
                    when (
                        val outcome = processor.processBankNotification(
                            parsed = parsed,
                            allowed = allowed,
                            expectedGeneration = captureGen,
                        )
                    ) {
                        is CaptureProcessOutcome.Skipped ->
                            outcome.reason != CaptureProcessor.DATABASE_UNAVAILABLE_MESSAGE &&
                                outcome.reason != CaptureProcessor.NOTIFY_DISABLED_MESSAGE &&
                                outcome.reason != CaptureGenerationPort.RESTORE_FENCE_MESSAGE
                        else -> host.isDatabaseAvailable && !host.isCapturePausedForRestore()
                    }
                }
            }
        }

        /**
         * Seeds ONLY records confirmed at or before [restoreFloorMs] (`postTimeMs in 1L..restoreFloorMs`)
         * via scan-generation-fenced `seedStaleRecord` so concurrent cancellations and existing folded
         * line histories are respected (F02). Returns `true` when the dump contains any record with
         * `postTimeMs > restoreFloorMs`, missing timestamp (`postTimeMs <= 0L`), or a failed/degraded
         * dump that requires normal post-unpause incremental scanning.
         */
        suspend fun seedPackageBaselineOnly(
            packageName: String,
            restoreFloorMs: Long,
            shell: ShellRunner,
            lineTracker: FoldedNotificationLineTracker,
            dumpTimeoutMs: Long,
        ): Boolean {
            val isWechat = packageName == PaymentApps.WECHAT
            val isEcommerce = BankNotificationApp.byPackage(packageName)?.isEcommerceNotify == true
            val cmd = RootEventCommandBuilder.buildScopedNotificationDumpCommand(
                targetPackage = packageName,
                wechatPaymentKeywordFilter = isWechat,
                ecommerceRefundKeywordFilter = isEcommerce,
            )
            val scanGen = lineTracker.beginScan()
            val dumpRes = shell.run(command = cmd, timeoutMs = dumpTimeoutMs)
            if (!dumpRes.ok) return true
            if (dumpRes.stdout.isBlank()) return dumpRes.stderr.isNotBlank()
            val records = RootNotificationDumpParser.parseActiveNotifications(dumpRes.stdout, packageName)
            if (records.isEmpty()) {
                return !RootNotificationDumpParser.hasValidDumpHeader(dumpRes.stdout)
            }
            var needsPostRestoreScan = false
            for (record in records) {
                val bodies = record.expandedBodies()
                if (bodies.isEmpty()) continue
                if (restoreFloorMs > 0L && record.postTimeMs in 1L..restoreFloorMs) {
                    lineTracker.seedStaleRecord(record, bodies, scanGen)
                } else {
                    needsPostRestoreScan = true
                }
            }
            return needsPostRestoreScan
        }

        /** Seeds pre-floor baselines for [dirtyPackages] and collects any packages needing post-unpause scan. */
        suspend fun seedDirtyPackagesForRestoreSuccess(
            dirtyPackages: Set<String>,
            enabledPackages: Set<String>,
            restoreFloorMs: Long,
            shell: ShellRunner,
            lineTracker: FoldedNotificationLineTracker,
            dumpTimeoutMs: Long,
            postFloorPackages: MutableSet<String>,
        ) {
            for (pkg in dirtyPackages) {
                if (pkg !in enabledPackages) continue
                val needsScan = runSuspendCatching {
                    seedPackageBaselineOnly(pkg, restoreFloorMs, shell, lineTracker, dumpTimeoutMs)
                }.getOrDefault(true)
                if (needsScan) postFloorPackages.add(pkg)
            }
        }

        /**
         * Records a bank/wallet/SMS notification parse outcome into [ManualDebugRecorder] AFTER
         * [com.evenau25.qingjian.core.bank.BankNotificationParser.parse] has consumed the raw text.
         * Sensitive bank/SMS packages and OTP/auth texts always drop `rawLines` (`isSensitive=true`).
         */
        fun recordDebugNotificationParse(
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
