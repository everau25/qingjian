/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data

import com.evenau25.qingjian.data.db.DatabaseSeeder
import com.evenau25.qingjian.data.db.DbMeta
import com.evenau25.qingjian.data.db.DbOpenDecision
import com.evenau25.qingjian.data.db.DbSnapshotManager
import com.evenau25.qingjian.data.db.PreUpgradeDbGuard
import com.evenau25.qingjian.data.db.PropertiesDbMetaStore
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.db.RoomMigrations
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

/**
 * Property-based tests for [DbSnapshotManager], [PreUpgradeDbGuard], and Room v1 schema
 * integrity covering `BUG-DOM-13`.
 */
class DbMigrationAndSnapshotPropertyTest {

    private data class VersionStep(
        val dbVerDelta: Int,
        val appCodeDelta: Int,
        val includeWal: Boolean,
    )

    private fun sqliteBytesWithUserVersion(userVersion: Int, payloadTag: Int): ByteArray {
        val bytes = ByteArray(128)
        val magic = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        magic.copyInto(bytes, 0)
        // 4-byte big-endian user_version at offset 60
        bytes[60] = ((userVersion ushr 24) and 0xFF).toByte()
        bytes[61] = ((userVersion ushr 16) and 0xFF).toByte()
        bytes[62] = ((userVersion ushr 8) and 0xFF).toByte()
        bytes[63] = (userVersion and 0xFF).toByte()
        // Deterministic unique payload bytes at tail
        for (i in 100 until bytes.size) {
            bytes[i] = ((payloadTag * 31 + i) and 0xFF).toByte()
        }
        return bytes
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("qingjian-pbt-db-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun upgradeSequencesSnapshotBeforeOpenAndCapAtFiveWhileBlockingDowngrades() = runBugProperty(
        bugId = "BUG-DOM-13",
        testName = "upgradeSequencesSnapshotBeforeOpenAndCapAtFiveWhileBlockingDowngrades",
        iterations = 100,
    ) { config ->
        val stepArb = Arb.bind(
            Arb.int(-2..2).withEdgecases(-1, 0, 1),
            Arb.int(-1..3).withEdgecases(-1, 0, 1),
            Arb.boolean(),
        ) { dDb, dApp, wal -> VersionStep(dDb, dApp, wal) }
        val seqArb = Arb.list(stepArb, 1..15).withEdgecases(
            List(10) { VersionStep(0, 1, it % 2 == 0) },
            listOf(VersionStep(1, 1, true), VersionStep(-1, 0, false), VersionStep(0, 1, false)),
            List(7) { VersionStep(1, 1, false) },
        )

        checkAll(config, Arb.int(1..5), Arb.int(1..10), seqArb) { initDb, initApp, steps ->
            withTempDir { root ->
                val dbFile = File(root, QingJianDatabase.DB_NAME)
                val walFile = File("${dbFile.path}-wal")
                val snapshotDir = File(root, PreUpgradeDbGuard.SNAPSHOT_DIR_NAME)
                val metaStore = PropertiesDbMetaStore(File(root, PreUpgradeDbGuard.META_FILE_NAME))
                val clock = AtomicLong(1_760_000_000_000L)
                var checkpointCalls = 0
                val manager = DbSnapshotManager(
                    dbFile = dbFile,
                    snapshotDir = snapshotDir,
                    maxSnapshots = DbSnapshotManager.DEFAULT_MAX_SNAPSHOTS,
                    clockMs = clock::get,
                    checkpoint = { checkpointCalls += 1 },
                )
                val guard = PreUpgradeDbGuard(manager, metaStore)

                // Initial open on fresh directory creates no snapshot
                var curDb = initDb
                var curApp = initApp
                var tag = 1
                val firstDecision = guard.evaluate(curDb, curApp)
                firstDecision.shouldBeInstanceOf<DbOpenDecision.AllowOpen>().snapshotFile.shouldBeNull()
                dbFile.writeBytes(sqliteBytesWithUserVersion(curDb, tag))
                guard.recordOpened(curDb, curApp)

                val createdSnapshotsInOrder = ArrayList<Pair<File, ByteArray>>()

                for (step in steps) {
                    val targetDb = (curDb + step.dbVerDelta).coerceAtLeast(1)
                    val targetApp = (curApp + step.appCodeDelta).coerceAtLeast(1)
                    if (step.includeWal) {
                        walFile.writeBytes(byteArrayOf(0x37, 0x7F, 0x06, 0x82.toByte(), (tag and 0xFF).toByte()))
                    } else if (walFile.exists()) {
                        walFile.delete()
                    }
                    val beforeDbBytes = dbFile.readBytes()
                    val beforeWalBytes = if (walFile.exists()) walFile.readBytes() else null
                    val beforeMeta = guard.currentMeta()
                    val beforeCheckpoints = checkpointCalls
                    val beforeCount = manager.listSnapshots().size

                    clock.addAndGet(1_000L)
                    val decision = guard.evaluate(targetDb, targetApp)

                    if (targetDb < curDb) {
                        val blocked = decision.shouldBeInstanceOf<DbOpenDecision.DowngradeBlocked>()
                        blocked.installedDbVersion shouldBe targetDb
                        blocked.existingDbVersion shouldBe curDb
                        // Original DB, WAL, metadata, and snapshots must be bit-for-bit untouched
                        dbFile.readBytes().contentEquals(beforeDbBytes).shouldBeTrue()
                        if (beforeWalBytes != null) {
                            walFile.readBytes().contentEquals(beforeWalBytes).shouldBeTrue()
                        }
                        guard.currentMeta() shouldBe beforeMeta
                        manager.listSnapshots().size shouldBe beforeCount
                        checkpointCalls shouldBe beforeCheckpoints
                    } else {
                        val allowed = decision.shouldBeInstanceOf<DbOpenDecision.AllowOpen>()
                        val isUpgrade = targetDb > curDb || targetApp > curApp
                        if (isUpgrade) {
                            val snap = allowed.snapshotFile.shouldNotBeNull()
                            snap.isFile.shouldBeTrue()
                            snap.readBytes().contentEquals(beforeDbBytes).shouldBeTrue()
                            checkpointCalls shouldBe (beforeCheckpoints + 1)
                            if (beforeWalBytes != null) {
                                File("${snap.path}-wal").readBytes().contentEquals(beforeWalBytes).shouldBeTrue()
                            }
                            createdSnapshotsInOrder.add(snap to beforeDbBytes)
                        } else {
                            allowed.snapshotFile.shouldBeNull()
                            manager.listSnapshots().size shouldBe beforeCount
                        }

                        // Simulate successful Room open + write
                        curDb = targetDb
                        curApp = targetApp
                        tag += 1
                        dbFile.writeBytes(sqliteBytesWithUserVersion(curDb, tag))
                        guard.recordOpened(curDb, curApp)
                    }

                    val surviving = manager.listSnapshots()
                    surviving.size shouldBeLessThanOrEqual DbSnapshotManager.DEFAULT_MAX_SNAPSHOTS
                    val expectedRetained = createdSnapshotsInOrder.takeLast(DbSnapshotManager.DEFAULT_MAX_SNAPSHOTS)
                    surviving.size shouldBe expectedRetained.size
                    // Surviving snapshots are newest-first and match the last <= 5 created snapshots
                    for (i in expectedRetained.indices) {
                        val (expectedFile, expectedBytes) = expectedRetained[expectedRetained.lastIndex - i]
                        surviving[i].name shouldBe expectedFile.name
                        surviving[i].readBytes().contentEquals(expectedBytes).shouldBeTrue()
                    }
                    // Evicted oldest snapshots and their WAL sidecars must be deleted
                    for ((evicted, _) in createdSnapshotsInOrder.dropLast(DbSnapshotManager.DEFAULT_MAX_SNAPSHOTS)) {
                        evicted.exists() shouldBe false
                        File("${evicted.path}-wal").exists() shouldBe false
                    }
                }
            }
        }
    }

    @Test
    fun missingMetaStillBlocksDowngradeUsingSqliteHeaderUserVersion() = runBugProperty(
        bugId = "BUG-DOM-13",
        testName = "missingMetaStillBlocksDowngradeUsingSqliteHeaderUserVersion",
    ) { config ->
        checkAll(config, Arb.int(2..50), Arb.int(1..49)) { headerVer, rawInstalled ->
            val installedVer = rawInstalled.coerceAtMost(headerVer - 1)
            withTempDir { root ->
                val dbFile = File(root, QingJianDatabase.DB_NAME)
                val original = sqliteBytesWithUserVersion(headerVer, headerVer * 7)
                dbFile.writeBytes(original)
                val metaStore = PropertiesDbMetaStore(File(root, PreUpgradeDbGuard.META_FILE_NAME))
                metaStore.read() shouldBe DbMeta(0, 0)

                val manager = DbSnapshotManager(dbFile, File(root, PreUpgradeDbGuard.SNAPSHOT_DIR_NAME))
                val guard = PreUpgradeDbGuard(manager, metaStore)
                val decision = guard.evaluate(installedVer, currentVersionCode = 1)
                val blocked = decision.shouldBeInstanceOf<DbOpenDecision.DowngradeBlocked>()
                blocked.installedDbVersion shouldBe installedVer
                blocked.existingDbVersion shouldBe headerVer
                dbFile.readBytes().contentEquals(original).shouldBeTrue()
                manager.listSnapshots().size shouldBe 0
            }
        }
    }

    @Test
    fun sameTimestampSnapshotsReceiveUniqueSequentialNamesAndRespectCap() = runBugProperty(
        bugId = "BUG-DOM-13",
        testName = "sameTimestampSnapshotsReceiveUniqueSequentialNamesAndRespectCap",
        iterations = 40,
    ) { config ->
        checkAll(config, Arb.int(1..12).withEdgecases(1, 5, 6, 12)) { count ->
            withTempDir { root ->
                val dbFile = File(root, QingJianDatabase.DB_NAME)
                val manager = DbSnapshotManager(
                    dbFile = dbFile,
                    snapshotDir = File(root, PreUpgradeDbGuard.SNAPSHOT_DIR_NAME),
                    maxSnapshots = DbSnapshotManager.DEFAULT_MAX_SNAPSHOTS,
                    clockMs = { 1_760_000_000_000L },
                )
                val seenNames = HashSet<String>()
                repeat(count) { idx ->
                    dbFile.writeBytes(sqliteBytesWithUserVersion(1, idx + 1))
                    val snap = manager.createSnapshot(dbVersion = 1, versionCode = 1).shouldNotBeNull()
                    seenNames.add(snap.name).shouldBeTrue()
                    snap.isFile.shouldBeTrue()
                    manager.listSnapshots().first().name shouldBe snap.name
                    manager.listSnapshots().size shouldBeLessThanOrEqual DbSnapshotManager.DEFAULT_MAX_SNAPSHOTS
                }
                manager.listSnapshots().size shouldBe minOf(count, DbSnapshotManager.DEFAULT_MAX_SNAPSHOTS)
            }
        }
    }

    @Test
    fun roomV1SchemaJsonExistsIsValidAndDeclaresAll13Tables() {
        val rel = "schemas/com.evenau25.qingjian.data.db.QingJianDatabase/1.json"
        val candidates = listOf(File(rel), File("app/$rel"), File("qingjian/app/$rel"))
        val schemaFile = candidates.firstOrNull(File::isFile)
            ?: error("Room schema 1.json not found from cwd=${File(".").absolutePath}")

        val root = Json.parseToJsonElement(schemaFile.readText(Charsets.UTF_8)).jsonObject
        root["formatVersion"]!!.jsonPrimitive.int shouldBe 1
        val database = root["database"]!!.jsonObject
        database["version"]!!.jsonPrimitive.int shouldBe QingJianDatabase.SCHEMA_VERSION
        QingJianDatabase.SCHEMA_VERSION shouldBe 1
        RoomMigrations.ALL.size shouldBe 0

        val tableNames = database["entities"]!!.jsonArray
            .map { it.jsonObject["tableName"]!!.jsonPrimitive.content }
        tableNames.size shouldBe 13
        tableNames shouldContainAll listOf(
            "ledgers",
            "accounts",
            "categories",
            "transactions",
            "templates",
            "budgets",
            "recurring_rules",
            "import_batches",
            "recognition_tasks",
            "account_channel_defaults",
            "transaction_identities",
            "capture_events",
            "diagnostic_events",
        )

        // Verify DatabaseSeeder stable system UIDs remain non-blank and distinct
        val seederUids = listOf(
            DatabaseSeeder.DEFAULT_LEDGER_UID,
            DatabaseSeeder.OTHER_EXPENSE_UID,
            DatabaseSeeder.OTHER_INCOME_UID,
        )
        seederUids.distinct().size shouldBe 3
    }
}
