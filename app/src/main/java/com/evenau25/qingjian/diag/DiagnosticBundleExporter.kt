/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.evenau25.qingjian.BuildConfig
import com.evenau25.qingjian.core.ColorOsGuidance
import com.evenau25.qingjian.data.AtomicFileWriter
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.RecognitionTask
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.OutputStream

@Serializable
data class DiagnosticAppVersion(
    val versionName: String,
    val versionCode: Int,
    val applicationId: String,
    val ocrEngine: String = BuildConfig.LOCAL_OCR_ENGINE,
)

@Serializable
data class DiagnosticDeviceInfo(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
) {
    companion object {
        fun current(): DiagnosticDeviceInfo = DiagnosticDeviceInfo(
            manufacturer = ColorOsGuidance.sanitize(Build.MANUFACTURER.orEmpty(), 40),
            brand = ColorOsGuidance.sanitize(Build.BRAND.orEmpty(), 40),
            model = ColorOsGuidance.sanitize(Build.MODEL.orEmpty(), 64),
            androidVersion = ColorOsGuidance.sanitize(Build.VERSION.RELEASE.orEmpty(), 24),
            sdkInt = Build.VERSION.SDK_INT,
        )
    }
}

/** Pure data snapshot of Pure-Root runtime status (decoupled from `root/` concrete classes). */
@Serializable
data class DiagnosticRootStatus(
    val authorized: Boolean = false,
    val serviceRunning: Boolean = false,
    val streamConnected: Boolean = false,
    val healthStatus: String = "UNKNOWN",
    val enabledAppsCount: Int = 0,
    val enabledAppIds: List<String> = emptyList(),
    val extra: Map<String, String> = emptyMap(),
)

@Serializable
data class SanitizedDiagnosticEvent(
    val id: Long,
    val atMs: Long,
    val channel: String,
    val stage: String,
    val outcome: String,
    val detailsJson: String,
)

/** Zero-PII summary of a `recognition_tasks` row (omits `paymentIdentity` and scrubs all free text/JSON). */
@Serializable
data class SanitizedRecognitionTaskSummary(
    val id: Long,
    val source: String,
    val origin: String,
    val status: String,
    val message: String,
    val hasTransaction: Boolean,
    val allowIncome: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val diagnosticJson: String,
)

@Serializable
data class DiagnosticBundle(
    val schemaVersion: Int = SCHEMA_VERSION,
    val exportedAtMs: Long,
    val fullRedaction: Boolean,
    val appVersion: DiagnosticAppVersion,
    val device: DiagnosticDeviceInfo,
    val rootStatus: DiagnosticRootStatus,
    val recentTrace: List<String>,
    val diagnosticEvents: List<SanitizedDiagnosticEvent>,
    val recentCrashes: List<CrashLogEntry>,
    val recentRecognitionTasks: List<SanitizedRecognitionTaskSummary> = emptyList(),
) {
    companion object {
        const val SCHEMA_VERSION: Int = 1
    }
}

/**
 * Assembles Zero-PII diagnostic JSON bundles and writes them to [outputDir] (defaulting to
 * `filesDir/diag/`, which matches `res/xml/file_paths.xml`'s `diag_files` root for `FileProvider`)
 * or directly to a user-selected SAF [OutputStream].
 */
class DiagnosticBundleExporter(
    val outputDir: File,
    private val maxRetainedBundles: Int = DEFAULT_MAX_BUNDLES,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(maxRetainedBundles >= 1) { "maxRetainedBundles must be >= 1, got $maxRetainedBundles" }
    }

    fun buildBundle(
        appVersion: DiagnosticAppVersion,
        device: DiagnosticDeviceInfo,
        rootStatus: DiagnosticRootStatus,
        recentTrace: List<String>,
        diagnosticEvents: List<DiagnosticEvent>,
        recentCrashes: List<CrashLogEntry>,
        fullRedaction: Boolean = true,
        extraSensitiveTerms: Iterable<String> = emptyList(),
        recentRecognitionTasks: List<RecognitionTask> = emptyList(),
    ): DiagnosticBundle {
        val safeRoot = rootStatus.copy(
            healthStatus = ColorOsGuidance.sanitize(rootStatus.healthStatus, 48),
            enabledAppIds = rootStatus.enabledAppIds.map { ColorOsGuidance.sanitize(it, 64) },
            extra = rootStatus.extra.entries.associate { (k, v) ->
                ColorOsGuidance.sanitize(k, 48) to PiiScrubber.scrub(
                    input = v,
                    redactCjk = fullRedaction,
                    extraSensitiveTerms = extraSensitiveTerms,
                    maxLength = 160,
                )
            },
        )
        val safeTrace = recentTrace.takeLast(MAX_TRACE_LINES).map { line ->
            PiiScrubber.scrub(
                input = line,
                redactCjk = fullRedaction,
                extraSensitiveTerms = extraSensitiveTerms,
                maxLength = 512,
            )
        }
        val safeEvents = diagnosticEvents.map { ev ->
            SanitizedDiagnosticEvent(
                id = ev.id,
                atMs = ev.atMs,
                channel = ColorOsGuidance.sanitize(ev.channel, 48),
                stage = ColorOsGuidance.sanitize(ev.stage, 64),
                outcome = ColorOsGuidance.sanitize(ev.outcome, 64),
                detailsJson = PiiScrubber.scrubJson(
                    rawJson = normalizeEventDetailsForExport(ev),
                    redactCjk = fullRedaction,
                    extraSensitiveTerms = extraSensitiveTerms,
                ),
            )
        }
        val safeCrashes = recentCrashes.map { entry ->
            sanitizeCrashEntry(entry, fullRedaction, extraSensitiveTerms)
        }
        val safeTasks = recentRecognitionTasks
            .take(MAX_RECOGNITION_TASKS)
            .map { task -> sanitizeRecognitionTask(task, fullRedaction, extraSensitiveTerms) }
        return DiagnosticBundle(
            exportedAtMs = clockMs(),
            fullRedaction = fullRedaction,
            appVersion = appVersion.copy(
                versionName = ColorOsGuidance.sanitize(appVersion.versionName, 48),
                applicationId = ColorOsGuidance.sanitize(appVersion.applicationId, 96),
                ocrEngine = ColorOsGuidance.sanitize(appVersion.ocrEngine, 48),
            ),
            device = device.copy(
                manufacturer = ColorOsGuidance.sanitize(device.manufacturer, 40),
                brand = ColorOsGuidance.sanitize(device.brand, 40),
                model = ColorOsGuidance.sanitize(device.model, 64),
                androidVersion = ColorOsGuidance.sanitize(device.androidVersion, 24),
            ),
            rootStatus = safeRoot,
            recentTrace = safeTrace,
            diagnosticEvents = safeEvents,
            recentCrashes = safeCrashes,
            recentRecognitionTasks = safeTasks,
        )
    }

    private fun sanitizeRecognitionTask(
        task: RecognitionTask,
        fullRedaction: Boolean,
        extraSensitiveTerms: Iterable<String>,
    ): SanitizedRecognitionTaskSummary = SanitizedRecognitionTaskSummary(
        id = task.id,
        source = ColorOsGuidance.sanitize(task.source.name, 32),
        origin = PiiScrubber.scrub(
            input = task.origin,
            redactCjk = fullRedaction,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = 96,
        ),
        status = ColorOsGuidance.sanitize(task.status.name, 32),
        message = PiiScrubber.scrub(
            input = task.message,
            redactCjk = fullRedaction,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = 200,
        ),
        hasTransaction = task.transactionId != null,
        allowIncome = task.allowIncome,
        createdAtMs = task.createdAtMs,
        updatedAtMs = task.updatedAtMs,
        diagnosticJson = PiiScrubber.scrubJson(
            rawJson = task.diagnosticJson,
            redactCjk = fullRedaction,
            extraSensitiveTerms = extraSensitiveTerms,
        ),
    )

    private fun sanitizeCrashEntry(
        entry: CrashLogEntry,
        fullRedaction: Boolean,
        extraSensitiveTerms: Iterable<String>,
    ): CrashLogEntry = entry.copy(
        id = PiiScrubber.scrub(
            input = entry.id,
            redactCjk = fullRedaction,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = 64,
        ),
        versionName = ColorOsGuidance.sanitize(entry.versionName, 48),
        deviceModel = ColorOsGuidance.sanitize(entry.deviceModel, 64),
        threadName = PiiScrubber.scrub(
            input = entry.threadName,
            redactCjk = fullRedaction,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = 128,
        ),
        exceptionType = PiiScrubber.scrub(
            input = entry.exceptionType,
            redactCjk = fullRedaction,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = 256,
        ),
        summary = PiiScrubber.scrub(
            input = entry.summary,
            redactCjk = fullRedaction,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = 1_024,
        ),
        stackTrace = PiiScrubber.scrub(
            input = entry.stackTrace,
            redactCjk = fullRedaction,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = PiiScrubber.DEFAULT_MAX_LENGTH,
        ),
    )

    fun toJson(bundle: DiagnosticBundle): String = prettyJson.encodeToString(bundle) + "\n"

    /** Writes [bundle] atomically to [outputDir] and prunes older bundles beyond [maxRetainedBundles]. */
    fun exportToFile(bundle: DiagnosticBundle): File {
        outputDir.mkdirs()
        val target = allocateBundleFile(bundle.exportedAtMs)
        AtomicFileWriter.writeText(target, toJson(bundle))
        pruneOldBundles()
        return target
    }

    /** Writes [bundle] UTF-8 JSON to a user-chosen SAF [OutputStream] (caller owns closing). */
    fun exportToStream(bundle: DiagnosticBundle, outputStream: OutputStream) {
        outputStream.write(toJson(bundle).toByteArray(Charsets.UTF_8))
        outputStream.flush()
    }

    private fun allocateBundleFile(timestampMs: Long): File {
        val safeTs = timestampMs.coerceAtLeast(0L)
        val maxExistingSeq = outputDir.listFiles { file ->
            file.isFile && BUNDLE_NAME_REGEX.matches(file.name)
        }?.asSequence()
            ?.mapNotNull { BUNDLE_NAME_REGEX.matchEntire(it.name) }
            ?.filter { (it.groupValues[1].toLongOrNull() ?: -1L) == safeTs }
            ?.maxOfOrNull { it.groupValues[2].toIntOrNull() ?: 0 }
        if (maxExistingSeq == null) {
            val base = File(outputDir, "qingjian-diag-$safeTs.json")
            if (!base.exists()) return base
        }
        var seq = (maxExistingSeq ?: 0) + 1
        while (true) {
            val candidate = File(outputDir, "qingjian-diag-$safeTs-$seq.json")
            if (!candidate.exists()) return candidate
            seq += 1
        }
    }

    private fun pruneOldBundles() {
        val files = outputDir.listFiles { file ->
            file.isFile && BUNDLE_NAME_REGEX.matches(file.name)
        } ?: return
        if (files.size <= maxRetainedBundles) return
        files.sortedWith(BUNDLE_NEWEST_FIRST)
            .drop(maxRetainedBundles)
            .forEach { runCatching { it.delete() } }
    }

    companion object {
        const val DEFAULT_MAX_BUNDLES: Int = 5
        const val MAX_RECOGNITION_TASKS: Int = 50
        private const val MAX_TRACE_LINES = 200
        private const val ARCHIVED_ACCOUNT_REASON_CODE = "archived_account_auto_paused"
        private const val VALIDATION_FAILED_REASON_CODE = "validation_failed"
        private const val LEGACY_REDACTED_REASON_CODE = "legacy_redacted"
        private const val LEGACY_MALFORMED_RECURRING_JSON =
            """{"legacyMalformed":true,"reasonCode":"$LEGACY_REDACTED_REASON_CODE"}"""
        private val LEGACY_VALIDATION_MARKERS: List<String> = listOf("不存在", "无效", "超出", "不能相同", "不可", "必须")
        private val SAFE_REASON_CODE_REGEX: Regex = Regex("""^[a-z][a-z0-9_]{1,63}$""")
        private val SAFE_ERROR_TYPE_REGEX: Regex = Regex("""^[A-Za-z][A-Za-z0-9_$]{0,63}$""")
        private val BUNDLE_NAME_REGEX: Regex = Regex("""^qingjian-diag-(\d+)(?:-(\d+))?\.json$""")
        private val BUNDLE_NEWEST_FIRST: Comparator<File> = Comparator { a, b ->
            val ma = BUNDLE_NAME_REGEX.matchEntire(a.name)
            val mb = BUNDLE_NAME_REGEX.matchEntire(b.name)
            val ta = ma?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val tb = mb?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (ta != tb) return@Comparator tb.compareTo(ta)
            val sa = ma?.groupValues?.get(2)?.toIntOrNull() ?: 0
            val sb = mb?.groupValues?.get(2)?.toIntOrNull() ?: 0
            if (sa != sb) return@Comparator sb.compareTo(sa)
            b.name.compareTo(a.name)
        }

        private val prettyJson: Json = Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        private val compactJson: Json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        private fun normalizeEventDetailsForExport(event: DiagnosticEvent): String {
            if (!event.channel.equals("recurring", ignoreCase = true) ||
                !event.outcome.equals("partial_failure", ignoreCase = true)
            ) {
                return event.detailsJson
            }
            val parsed = try {
                compactJson.parseToJsonElement(event.detailsJson)
            } catch (_: Exception) {
                null
            }
            if (parsed !is JsonObject) {
                return LEGACY_MALFORMED_RECURRING_JSON
            }
            val failedCount = (parsed["failedCount"] as? JsonPrimitive)
                ?.takeIf { !it.isString }
                ?.longOrNull
            val rawFailures = parsed["failures"]
            val normalized = if (rawFailures is JsonArray) {
                val safeItems = rawFailures.map { sanitizeRecurringFailureEntry(it) }
                JsonObject(
                    mapOf(
                        "failedCount" to JsonPrimitive(failedCount ?: safeItems.size.toLong()),
                        "failures" to JsonArray(safeItems),
                    ),
                )
            } else {
                val existingCode = (parsed["reasonCode"] as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.contentOrNull
                    ?.takeIf { SAFE_REASON_CODE_REGEX.matches(it) }
                val topLevelReason = (parsed["reason"] as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.contentOrNull
                JsonObject(
                    buildMap {
                        if (failedCount != null) put("failedCount", JsonPrimitive(failedCount))
                        put("reasonCode", JsonPrimitive(existingCode ?: inferLegacyRecurringReasonCode(topLevelReason)))
                    },
                )
            }
            return compactJson.encodeToString(JsonElement.serializer(), normalized)
        }

        private fun sanitizeRecurringFailureEntry(entry: JsonElement): JsonObject {
            if (entry !is JsonObject) {
                return JsonObject(mapOf("reasonCode" to JsonPrimitive(LEGACY_REDACTED_REASON_CODE)))
            }
            val ruleId = (entry["ruleId"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            val existingCode = (entry["reasonCode"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.contentOrNull
                ?.takeIf { SAFE_REASON_CODE_REGEX.matches(it) }
            val legacyReason = (entry["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val safeErrorType = (entry["errorType"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.contentOrNull
                ?.takeIf { SAFE_ERROR_TYPE_REGEX.matches(it) }
            return JsonObject(
                buildMap(3) {
                    if (ruleId != null) put("ruleId", JsonPrimitive(ruleId))
                    put("reasonCode", JsonPrimitive(existingCode ?: inferLegacyRecurringReasonCode(legacyReason)))
                    if (safeErrorType != null) put("errorType", JsonPrimitive(safeErrorType))
                },
            )
        }

        private fun inferLegacyRecurringReasonCode(rawReason: String?): String {
            val text = rawReason?.trim().orEmpty()
            if (text.isEmpty()) return LEGACY_REDACTED_REASON_CODE
            if (text.contains("已归档")) return ARCHIVED_ACCOUNT_REASON_CODE
            if (LEGACY_VALIDATION_MARKERS.any { text.contains(it) }) return VALIDATION_FAILED_REASON_CODE
            return LEGACY_REDACTED_REASON_CODE
        }

        fun forContext(context: Context): DiagnosticBundleExporter =
            DiagnosticBundleExporter(File(context.applicationContext.filesDir, CrashBlackboxHandler.DIAG_DIR_NAME))

        fun currentAppVersion(context: Context): DiagnosticAppVersion = DiagnosticAppVersion(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            applicationId = context.packageName,
            ocrEngine = BuildConfig.LOCAL_OCR_ENGINE,
        )

        fun shareUri(context: Context, file: File): Uri =
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }
}
