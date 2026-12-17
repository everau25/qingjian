/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.capture.CaptureProcessor
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.core.bank.BankNotificationParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Root UID-0 bank notification watcher (ZERO `BIND_NOTIFICATION_LISTENER_SERVICE`).
 * Triggered passively by `notification_enqueue` / `notification_posted` lines from the existing
 * `logcat -b events` watcher, debounces per package, reads active records via
 * `dumpsys notification --noredact`, parses them offline via [BankNotificationParser], and hands
 * valid transactions directly into [CaptureProcessor.processBankNotification].
 */
internal class RootBankNotificationWatcher(
    private val host: CaptureRuntimeHost,
    private val scope: CoroutineScope,
    private val shouldStayActive: () -> Boolean,
    private val shell: ShellRunner = SuShellRunner,
    private val nowWallMs: () -> Long = System::currentTimeMillis,
    private val debounceMs: Long = DEBOUNCE_MS,
) {
    private val processor = CaptureProcessor(host)
    private val pendingJobs = ConcurrentHashMap<String, Job>()
    private val seenLock = Any()
    private val seenKeys = object : LinkedHashMap<String, Long>(MAX_SEEN_KEYS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MAX_SEEN_KEYS
    }

    fun onNotificationEvent(event: RootNotificationEvent) {
        if (!shouldStayActive()) return
        val enabledPkgs = host.settingsSnapshot().enabledBankNotifyPackages()
        if (event.packageName !in enabledPkgs) return

        host.manualDebugRecorder?.record(
            kind = "bank_notify_event",
            pkg = event.packageName,
            outcome = "queued",
            extra = mapOf("userId" to event.userId.toString(), "notifId" to event.notificationId.toString()),
            liveHint = "收到银行通知 · ${event.packageName.substringAfterLast('.')}",
        )

        pendingJobs.remove(event.packageName)?.cancel()
        val job = scope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            inspectPackageNotifications(event.packageName)
        }
        pendingJobs[event.packageName] = job
    }

    fun cancelAll() {
        val jobs = pendingJobs.values.toList()
        pendingJobs.clear()
        jobs.forEach { it.cancel() }
    }

    internal suspend fun inspectPackageNotifications(packageName: String) {
        if (!shouldStayActive()) return
        val enabledPkgs = host.settingsSnapshot().enabledBankNotifyPackages()
        if (packageName !in enabledPkgs) return

        val startMs = nowWallMs()
        val dumpRes = shell.runBytes(
            command = RootEventCommandBuilder.buildNotificationDumpCommand(),
            timeoutMs = DUMP_TIMEOUT_MS,
            maxBytes = MAX_DUMP_BYTES,
        )
        val elapsedMs = (nowWallMs() - startMs).coerceAtLeast(0L)
        if (!dumpRes.ok || dumpRes.bytes.isEmpty()) {
            host.diagnostics.recordEvent(
                category = "bank_notify",
                stage = "dumpsys",
                outcome = "failed",
                detailJson = JSONObject()
                    .put("pkg", packageName)
                    .put("exitCode", dumpRes.exitCode)
                    .put("timedOut", dumpRes.timedOut)
                    .toString(),
            )
            host.manualDebugRecorder?.record(
                kind = "bank_notify_dump",
                pkg = packageName,
                outcome = "failed",
                reason = dumpRes.stderr.ifBlank { "exit_${dumpRes.exitCode}" },
                durationMs = elapsedMs,
            )
            return
        }

        val dumpText = dumpRes.bytes.toString(Charsets.UTF_8)
        val records = RootNotificationDumpParser.parseActiveNotifications(dumpText, packageName)
        val now = nowWallMs()

        for (record in records) {
            if (record.postTimeMs > 0L && (now - record.postTimeMs) > FRESH_NOTIFICATION_WINDOW_MS) {
                continue
            }
            val body = record.bestBody
            val seenFingerprint = "${record.packageName}|${record.postTimeMs}|${record.title}|$body"
            if (!markSeenIfNew(seenFingerprint, now)) continue

            val result = BankNotificationParser.parse(
                packageName = record.packageName,
                title = record.title,
                body = body,
                postedAtMs = record.postTimeMs.takeIf { it > 0L } ?: now,
            )
            val parsed = result.parsed
            if (parsed == null) {
                host.manualDebugRecorder?.record(
                    kind = "bank_notify_parse",
                    pkg = record.packageName,
                    outcome = "ignored",
                    reason = result.reason,
                    durationMs = elapsedMs,
                    rawLines = listOf(record.title, body).filter(String::isNotBlank),
                    liveHint = "银行通知跳过 · ${result.reason}",
                )
                continue
            }

            host.diagnostics.recordEvent(
                category = "bank_notify",
                stage = "parse",
                outcome = "matched",
                detailJson = JSONObject()
                    .put("pkg", record.packageName)
                    .put("bankId", parsed.bankId)
                    .put("direction", parsed.direction.name)
                    .put("hasTail", parsed.cardTail != null)
                    .toString(),
            )
            host.manualDebugRecorder?.record(
                kind = "bank_notify_parse",
                pkg = record.packageName,
                outcome = "matched",
                reason = "${parsed.bankName} ${parsed.direction.name} tail=${parsed.cardTail ?: "none"}",
                durationMs = elapsedMs,
                rawLines = listOf(record.title, body).filter(String::isNotBlank),
                liveHint = "${parsed.bankName} 命中通知",
            )

            runCatching {
                processor.processBankNotification(
                    parsed = parsed,
                    allowed = { shouldStayActive() && packageName in host.settingsSnapshot().enabledBankNotifyPackages() },
                )
            }.onFailure { error ->
                host.diagnostics.recordEvent(
                    category = "bank_notify",
                    stage = "ingest",
                    outcome = "error",
                    detailJson = JSONObject().put("errorType", error.javaClass.simpleName).toString(),
                )
            }
        }
    }

    private fun markSeenIfNew(key: String, now: Long): Boolean = synchronized(seenLock) {
        if (seenKeys.containsKey(key)) return false
        seenKeys[key] = now
        true
    }

    companion object {
        private const val DEBOUNCE_MS = 280L
        private const val DUMP_TIMEOUT_MS = 3_500L
        private const val MAX_DUMP_BYTES = 2 * 1024 * 1024
        private const val FRESH_NOTIFICATION_WINDOW_MS = 5 * 60_000L
        private const val MAX_SEEN_KEYS = 256
    }
}
