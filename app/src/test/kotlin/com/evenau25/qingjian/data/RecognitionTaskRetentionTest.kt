/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.db.RecognitionTaskEntity
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.ClockPort
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecognitionTaskRetentionTest {

    private companion object {
        val dbSeq = AtomicInteger(0)
        const val DAY_MS = 24L * 60L * 60L * 1_000L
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
    fun `P2-1 runStartupHousekeeping purges expired terminal recognition tasks trims excess and preserves active tasks`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val dbName = "qj_p2_1_retention_${System.nanoTime()}_${dbSeq.incrementAndGet()}.db"
        val cacheDir = File(context.cacheDir, "p2_1_task_imgs_${dbSeq.get()}").apply { mkdirs() }
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val db = QingJianDatabase.open(context, dbName = dbName)
        try {
            runBlocking {
                val nowMs = 1_780_000_000_000L
                val fixedClock = object : ClockPort {
                    override fun nowMillis(): Long = nowMs
                    override fun today(zoneId: ZoneId): LocalDate =
                        Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
                    override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
                    override fun elapsedRealtimeMs(): Long = 10_000L
                }
                val dataStore = FakePreferencesDataStore()
                val prefsRepo = AppPreferencesRepository(dataStore = dataStore, scope = prefsScope)
                val imageStorage = FileTaskImageStorage(cacheDir)
                val layer = QingJianDataLayer(
                    database = db,
                    preferencesRepository = prefsRepo,
                    appLockRepository = DataStoreAppLockRepository(dataStore),
                    alarmScheduler = AlarmScheduler(context),
                    diagnosticExporter = DiagnosticBundleExporter.forContext(context),
                    taskImageStorage = imageStorage,
                    clock = fixedClock,
                )

                val dao = db.recognitionTaskDao()

                // 1. Active QUEUED task older than 31 days with valid cached image: MUST survive.
                val activeQueuedId = dao.insert(
                    RecognitionTaskEntity(
                        source = "auto",
                        origin = "payment_auto:com.tencent.mm",
                        status = RecognitionTaskStatus.QUEUED.name,
                        message = "排队中",
                        createdAtMs = nowMs - 40L * DAY_MS,
                        updatedAtMs = nowMs - 40L * DAY_MS,
                    ),
                )
                imageStorage.write(activeQueuedId, byteArrayOf(1, 2, 3, 4))

                // 2. Expired terminal tasks (>30 days old): MUST be purged.
                val expiredStatuses = listOf(
                    RecognitionTaskStatus.SUCCEEDED,
                    RecognitionTaskStatus.FAILED,
                    RecognitionTaskStatus.CANCELLED,
                    RecognitionTaskStatus.NO_BILL,
                )
                val expiredIds = expiredStatuses.mapIndexed { idx, status ->
                    dao.insert(
                        RecognitionTaskEntity(
                            source = "auto",
                            origin = "payment_auto:com.eg.android.alipaygphone",
                            status = status.name,
                            message = "expired-$idx",
                            createdAtMs = nowMs - (31L + idx) * DAY_MS,
                            updatedAtMs = nowMs - (31L + idx) * DAY_MS,
                        ),
                    )
                }

                // 3. 210 fresh terminal tasks (within 30 days): MUST be trimmed to latest 200.
                val freshTerminalStatuses = listOf(
                    RecognitionTaskStatus.SUCCEEDED,
                    RecognitionTaskStatus.DUPLICATE,
                    RecognitionTaskStatus.DISMISSED,
                    RecognitionTaskStatus.SKIPPED,
                    RecognitionTaskStatus.REVIEW,
                )
                val freshIdsByAgeOldestFirst = (0 until 210).map { idx ->
                    val ts = nowMs - (210 - idx) * 60_000L
                    dao.insert(
                        RecognitionTaskEntity(
                            source = "auto",
                            origin = "payment_auto:com.tencent.mm",
                            status = freshTerminalStatuses[idx % freshTerminalStatuses.size].name,
                            message = "fresh-$idx",
                            createdAtMs = ts,
                            updatedAtMs = ts,
                        ),
                    )
                }

                layer.runStartupHousekeeping()

                val surviving = dao.getRecent(500)
                val survivingIds = surviving.map { it.id }
                val survivingTerminal = surviving.filter {
                    it.status !in setOf(
                        RecognitionTaskStatus.CAPTURING.name,
                        RecognitionTaskStatus.QUEUED.name,
                        RecognitionTaskStatus.RECOGNIZING.name,
                        RecognitionTaskStatus.PENDING_OVERLAY.name,
                    )
                }

                // Active task survives even though older than retention window.
                survivingIds shouldContain activeQueuedId
                dao.getById(activeQueuedId)?.status shouldBe RecognitionTaskStatus.QUEUED.name

                // Every expired terminal task is purged.
                for (expiredId in expiredIds) {
                    survivingIds shouldNotContain expiredId
                }

                // Fresh terminal tasks trimmed to exact 200 cap, dropping oldest 10 and keeping newest 200.
                survivingTerminal.size shouldBe 200
                for (oldestDroppedId in freshIdsByAgeOldestFirst.take(10)) {
                    survivingIds shouldNotContain oldestDroppedId
                }
                for (newestKeptId in freshIdsByAgeOldestFirst.drop(10)) {
                    survivingIds shouldContain newestKeptId
                }
            }
        } finally {
            prefsScope.cancel()
            db.close()
            context.deleteDatabase(dbName)
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `P2-1 pruneTerminalTasks never deletes any active recognition task status even when maxRows is zero`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val dbName = "qj_p2_1_active_guard_${System.nanoTime()}_${dbSeq.incrementAndGet()}.db"
        val cacheDir = File(context.cacheDir, "p2_1_active_imgs_${dbSeq.get()}").apply { mkdirs() }
        val db = QingJianDatabase.open(context, dbName = dbName)
        try {
            runBlocking {
                val nowMs = 1_780_000_000_000L
                val dao = db.recognitionTaskDao()
                val port = com.evenau25.qingjian.data.repo.RoomRecognitionTaskPort(
                    database = db,
                    imageStorage = FileTaskImageStorage(cacheDir),
                )
                val activeStatuses = listOf(
                    RecognitionTaskStatus.CAPTURING,
                    RecognitionTaskStatus.QUEUED,
                    RecognitionTaskStatus.RECOGNIZING,
                    RecognitionTaskStatus.PENDING_OVERLAY,
                )
                val activeIds = activeStatuses.map { status ->
                    dao.insert(
                        RecognitionTaskEntity(
                            source = "auto",
                            origin = "payment_auto:com.tencent.mm",
                            status = status.name,
                            message = "active-${status.name}",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    )
                }
                val terminalId = dao.insert(
                    RecognitionTaskEntity(
                        source = "auto",
                        origin = "payment_auto:com.tencent.mm",
                        status = RecognitionTaskStatus.SUCCEEDED.name,
                        message = "done",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                )

                val deleted = port.pruneTerminalTasks(cutoffMs = nowMs + DAY_MS, maxRows = 0)
                deleted shouldBe 1
                val survivingIds = dao.getRecent(50).map { it.id }
                for (id in activeIds) {
                    survivingIds shouldContain id
                }
                survivingIds shouldNotContain terminalId
            }
        } finally {
            db.close()
            context.deleteDatabase(dbName)
            cacheDir.deleteRecursively()
        }
    }
}
