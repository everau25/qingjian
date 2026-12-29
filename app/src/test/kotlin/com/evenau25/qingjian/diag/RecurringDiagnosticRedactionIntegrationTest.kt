/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.db.DiagnosticEventEntity
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.ui.manage.formatRecurringArchivedNotice
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end native SQLite integration regression test for `A05`:
 * - Cold-start `QingJianDataLayer.runStartupHousekeeping()` auto-pauses enabled due recurring rules
 *   bound to archived accounts (both pure English `AliceRent`/`AliceCard` and mixed Chinese-English
 *   `房租AliceRent`/`工资卡Bob_01`) and appends structured Zero-PII diagnostic events.
 * - Pre-existing legacy free-text `diagnostic_events` rows already persisted in SQLite (including
 *   deleted/renamed names, 120-char truncation, and malformed JSON) are also normalized/redacted on
 *   default `DiagnosticBundleExporter.buildBundle(fullRedaction = true)` export with empty dictionary.
 * - Local UI archived-account notices remain clear and human-readable with zero degradation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecurringDiagnosticRedactionIntegrationTest {

    private companion object {
        val dbSeq = AtomicInteger(0)
    }

    private class FakePreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    @Test
    fun `A05 cold-start housekeeping and legacy SQLite events leak zero custom names in exported redacted bundle while preserving local UI clarity`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_a05_diag_redaction_${System.nanoTime()}_$seq.db"
        val cacheDir = File(context.cacheDir, "a05_task_imgs_$seq").apply { mkdirs() }
        val diagDir = File(context.cacheDir, "a05_diag_bundles_$seq").apply { mkdirs() }
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = QingJianDatabase.open(context, dbName = dbName)
        try {
            runBlocking {
                val zone = ZoneId.of("Asia/Shanghai")
                val today = LocalDate.of(2026, 6, 15)
                val nowMs = ZonedDateTime.of(today, java.time.LocalTime.of(10, 0), zone).toInstant().toEpochMilli()
                val fixedClock = object : ClockPort {
                    override fun nowMillis(): Long = nowMs
                    override fun today(zoneId: ZoneId): LocalDate =
                        Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
                    override fun zoneId(): ZoneId = zone
                    override fun elapsedRealtimeMs(): Long = 10_000L
                }
                val dataStore = FakePreferencesDataStore()
                val prefsRepo = AppPreferencesRepository(dataStore = dataStore, scope = prefsScope)
                val exporter = DiagnosticBundleExporter(outputDir = diagDir, clockMs = { nowMs })
                val layer = QingJianDataLayer(
                    database = db,
                    preferencesRepository = prefsRepo,
                    appLockRepository = DataStoreAppLockRepository(dataStore),
                    alarmScheduler = AlarmScheduler(context),
                    diagnosticExporter = exporter,
                    taskImageStorage = FileTaskImageStorage(cacheDir),
                    clock = fixedClock,
                )

                // Seed initial default ledger/categories first, then add archived accounts & due rules.
                com.evenau25.qingjian.data.db.DatabaseSeeder.seedIfEmpty(db, fixedClock)
                val ledgerId = layer.ledgerRepository.getAll().first().id

                val aliceCardId = layer.accountRepository.upsert(
                    Account(
                        uid = "acc_alice_card",
                        name = "AliceCard",
                        nameNormalized = normalizeAccountName("AliceCard"),
                        accountType = AccountType.ASSET,
                        balanceCents = 100_000L,
                        isArchived = true,
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                )
                val bobCardId = layer.accountRepository.upsert(
                    Account(
                        uid = "acc_bob_card",
                        name = "工资卡Bob_01",
                        nameNormalized = normalizeAccountName("工资卡Bob_01"),
                        accountType = AccountType.ASSET,
                        balanceCents = 200_000L,
                        isArchived = true,
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                )

                val aliceRuleId = layer.recurringRepository.upsert(
                    RecurringRule(
                        uid = "rule_alice_rent",
                        name = "AliceRent",
                        ledgerId = ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 350_000L,
                        accountId = aliceCardId,
                        frequency = RecurrenceFrequency.MONTHLY,
                        dayOfMonth = today.dayOfMonth,
                        timeOfDayMinutes = 8 * 60,
                        startEpochDay = today.toEpochDay(),
                        nextDueEpochDay = today.toEpochDay(),
                        isEnabled = true,
                        createdAtMs = nowMs,
                    ),
                )
                val mixedRuleId = layer.recurringRepository.upsert(
                    RecurringRule(
                        uid = "rule_mixed_rent",
                        name = "房租AliceRent",
                        ledgerId = ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 420_000L,
                        accountId = bobCardId,
                        frequency = RecurrenceFrequency.MONTHLY,
                        dayOfMonth = today.dayOfMonth,
                        timeOfDayMinutes = 9 * 60,
                        startEpochDay = today.toEpochDay(),
                        nextDueEpochDay = today.toEpochDay(),
                        isEnabled = true,
                        createdAtMs = nowMs,
                    ),
                )

                // Pre-insert legacy persisted diagnostic_events rows in old free-text format
                // (including names of rules/accounts that are NOT even in current DB tables!).
                val diagDao = db.diagnosticEventDao()
                diagDao.insert(
                    DiagnosticEventEntity(
                        atMs = nowMs - 60_000L,
                        channel = "recurring",
                        stage = "run_due",
                        outcome = "partial_failure",
                        detailsJson = """{"failedCount":2,"failures":[{"ruleId":901,"reason":"周期规则「LegacyAliceRent」关联账户「LegacyAliceCard」已归档，已自动暂停"},{"ruleId":902,"reason":"周期规则「老房租LegacyRent」关联账户「老工资卡LegacyBob_02」已归档，已自动暂停"}]}""",
                    ),
                )
                diagDao.insert(
                    DiagnosticEventEntity(
                        atMs = nowMs - 30_000L,
                        channel = "recurring",
                        stage = "startup_run_due",
                        outcome = "partial_failure",
                        detailsJson = """{"failedCount":1,"failures":[{"ruleId":903,"reason":"SQLite failed on DeletedLegacyCard""",
                    ),
                )

                // Execute cold-start housekeeping (runs RunRecurringUseCase.runDue + persists startup_run_due event).
                layer.runStartupHousekeeping()

                // 1. Both archived-account rules were auto-paused with zero transactions created.
                layer.recurringRepository.getById(aliceRuleId).shouldNotBeNull().isEnabled.shouldBeFalse()
                layer.recurringRepository.getById(mixedRuleId).shouldNotBeNull().isEnabled.shouldBeFalse()
                layer.transactionRepository.getAll().size shouldBe 0

                // 2. Export default redacted diagnostic bundle (fullRedaction = true, empty extraSensitiveTerms).
                val recentEvents = layer.diagnosticRepository.getRecent(300)
                recentEvents.shouldNotBeEmpty()
                val bundle = exporter.buildBundle(
                    appVersion = DiagnosticAppVersion("1.3.0", 8, "com.evenau25.qingjian", "paddle-v6-tiny"),
                    device = DiagnosticDeviceInfo("DemoMfg", "DemoBrand", "TestPhone", "16", 36),
                    rootStatus = DiagnosticRootStatus(authorized = true),
                    recentTrace = emptyList(),
                    diagnosticEvents = recentEvents,
                    recentCrashes = emptyList(),
                    fullRedaction = true,
                )
                val exportedFile = exporter.exportToFile(bundle)
                val exportedJson = exportedFile.readText(Charsets.UTF_8)
                Json.parseToJsonElement(exportedJson)

                // 3. ZERO custom name leakage anywhere in the exported redacted bundle JSON!
                for (secret in listOf(
                    "AliceRent",
                    "AliceCard",
                    "房租",
                    "工资卡",
                    "Bob_01",
                    "LegacyAliceRent",
                    "LegacyAliceCard",
                    "老房租",
                    "LegacyRent",
                    "老工资卡",
                    "LegacyBob_02",
                    "DeletedLegacyCard",
                    "rule_alice_rent",
                    "rule_mixed_rent",
                )) {
                    exportedJson shouldNotContain secret
                }

                // 4. Verify structured diagnostic metadata is preserved for BOTH new and legacy rows.
                val startupNewEv = bundle.diagnosticEvents.first {
                    it.channel == "recurring" && it.stage == "startup_run_due" && it.atMs == nowMs
                }
                val startupNewObj = Json.parseToJsonElement(startupNewEv.detailsJson).jsonObject
                startupNewObj["failedCount"]!!.jsonPrimitive.int shouldBe 2
                val startupNewFailures = startupNewObj["failures"]!!.jsonArray
                startupNewFailures.size shouldBe 2
                startupNewFailures.map { it.jsonObject["ruleId"]!!.jsonPrimitive.long }.toSet() shouldBe
                    setOf(aliceRuleId, mixedRuleId)
                startupNewFailures.forEach { entry ->
                    entry.jsonObject["reasonCode"]!!.jsonPrimitive.content shouldBe "archived_account_auto_paused"
                    entry.jsonObject["errorType"]!!.jsonPrimitive.content shouldBe "DomainValidationException"
                    entry.jsonObject["reason"].shouldBeNull()
                }

                val legacyValidEv = bundle.diagnosticEvents.first {
                    it.channel == "recurring" && it.stage == "run_due" && it.atMs == nowMs - 60_000L
                }
                val legacyValidObj = Json.parseToJsonElement(legacyValidEv.detailsJson).jsonObject
                legacyValidObj["failedCount"]!!.jsonPrimitive.int shouldBe 2
                val legacyValidFailures = legacyValidObj["failures"]!!.jsonArray
                legacyValidFailures.map { it.jsonObject["ruleId"]!!.jsonPrimitive.long } shouldBe listOf(901L, 902L)
                legacyValidFailures.forEach { entry ->
                    entry.jsonObject["reasonCode"]!!.jsonPrimitive.content shouldBe "archived_account_auto_paused"
                    entry.jsonObject["reason"].shouldBeNull()
                }

                val legacyMalEv = bundle.diagnosticEvents.first {
                    it.channel == "recurring" && it.stage == "startup_run_due" && it.atMs == nowMs - 30_000L
                }
                val legacyMalObj = Json.parseToJsonElement(legacyMalEv.detailsJson).jsonObject
                legacyMalObj["legacyMalformed"]!!.jsonPrimitive.boolean.shouldBeTrue()
                legacyMalObj["reasonCode"]!!.jsonPrimitive.content shouldBe "legacy_redacted"

                // 5. Local UI archived-account notices remain clear and human-readable!
                val persistedAliceCard = layer.accountRepository.getById(aliceCardId).shouldNotBeNull()
                val persistedBobCard = layer.accountRepository.getById(bobCardId).shouldNotBeNull()
                val aliceNotice = formatRecurringArchivedNotice(persistedAliceCard, null, null).shouldNotBeNull()
                val bobNotice = formatRecurringArchivedNotice(persistedBobCard, null, null).shouldNotBeNull()
                aliceNotice shouldContain "AliceCard"
                aliceNotice shouldContain "已归档"
                bobNotice shouldContain "工资卡Bob_01"
                bobNotice shouldContain "已归档"
            }
        } finally {
            prefsScope.cancel()
            db.close()
            context.deleteDatabase(dbName)
            cacheDir.deleteRecursively()
            diagDir.deleteRecursively()
        }
    }
}
