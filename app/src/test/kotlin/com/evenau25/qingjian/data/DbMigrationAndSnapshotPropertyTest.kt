/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data

import androidx.sqlite.db.SupportSQLiteDatabase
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
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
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
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

/**
 * Property-based tests for [DbSnapshotManager], [PreUpgradeDbGuard], and Room v1 -> v2
 * migration / schema integrity covering `BUG-DOM-13`.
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
    fun roomSchemasAndMigrations1To2To3AreValidAndNonDestructive() {
        fun locateSchema(version: Int): File {
            val rel = "schemas/com.evenau25.qingjian.data.db.QingJianDatabase/$version.json"
            val candidates = listOf(File(rel), File("app/$rel"), File("qingjian/app/$rel"))
            return candidates.firstOrNull(File::isFile)
                ?: error("Room schema $version.json not found from cwd=${File(".").absolutePath}")
        }

        QingJianDatabase.SCHEMA_VERSION shouldBe 5
        RoomMigrations.ALL.size shouldBe 4
        RoomMigrations.MIGRATION_1_2.startVersion shouldBe 1
        RoomMigrations.MIGRATION_1_2.endVersion shouldBe 2
        RoomMigrations.MIGRATION_2_3.startVersion shouldBe 2
        RoomMigrations.MIGRATION_2_3.endVersion shouldBe 3
        RoomMigrations.MIGRATION_3_4.startVersion shouldBe 3
        RoomMigrations.MIGRATION_3_4.endVersion shouldBe 4
        RoomMigrations.MIGRATION_4_5.startVersion shouldBe 4
        RoomMigrations.MIGRATION_4_5.endVersion shouldBe 5

        val v1Root = Json.parseToJsonElement(locateSchema(1).readText(Charsets.UTF_8)).jsonObject
        val v2Root = Json.parseToJsonElement(locateSchema(2).readText(Charsets.UTF_8)).jsonObject
        val v3Root = Json.parseToJsonElement(locateSchema(3).readText(Charsets.UTF_8)).jsonObject
        val v4Root = Json.parseToJsonElement(locateSchema(4).readText(Charsets.UTF_8)).jsonObject
        val v5Root = Json.parseToJsonElement(locateSchema(5).readText(Charsets.UTF_8)).jsonObject
        v1Root["formatVersion"]!!.jsonPrimitive.int shouldBe 1
        v2Root["formatVersion"]!!.jsonPrimitive.int shouldBe 1
        v3Root["formatVersion"]!!.jsonPrimitive.int shouldBe 1
        v4Root["formatVersion"]!!.jsonPrimitive.int shouldBe 1
        v5Root["formatVersion"]!!.jsonPrimitive.int shouldBe 1

        val v1Db = v1Root["database"]!!.jsonObject
        val v2Db = v2Root["database"]!!.jsonObject
        val v3Db = v3Root["database"]!!.jsonObject
        val v4Db = v4Root["database"]!!.jsonObject
        val v5Db = v5Root["database"]!!.jsonObject
        v1Db["version"]!!.jsonPrimitive.int shouldBe 1
        v2Db["version"]!!.jsonPrimitive.int shouldBe 2
        v3Db["version"]!!.jsonPrimitive.int shouldBe 3
        v4Db["version"]!!.jsonPrimitive.int shouldBe 4
        v5Db["version"]!!.jsonPrimitive.int shouldBe QingJianDatabase.SCHEMA_VERSION

        val v1Entities = v1Db["entities"]!!.jsonArray.associateBy {
            it.jsonObject["tableName"]!!.jsonPrimitive.content
        }
        val v2Entities = v2Db["entities"]!!.jsonArray.associateBy {
            it.jsonObject["tableName"]!!.jsonPrimitive.content
        }
        val v3Entities = v3Db["entities"]!!.jsonArray.associateBy {
            it.jsonObject["tableName"]!!.jsonPrimitive.content
        }
        val v4Entities = v4Db["entities"]!!.jsonArray.associateBy {
            it.jsonObject["tableName"]!!.jsonPrimitive.content
        }
        val v5Entities = v5Db["entities"]!!.jsonArray.associateBy {
            it.jsonObject["tableName"]!!.jsonPrimitive.content
        }

        val expectedV2Tables = listOf(
            "ledgers",
            "accounts",
            "categories",
            "transactions",
            "budgets",
            "recurring_rules",
            "import_batches",
            "recognition_tasks",
            "account_channel_defaults",
            "transaction_identities",
            "capture_events",
            "diagnostic_events",
        )
        val expectedV3Tables = expectedV2Tables + "merchant_rules"
        val expectedV5Tables = expectedV3Tables + "trashed_transactions"
        v1Entities.keys shouldContainExactlyInAnyOrder (expectedV2Tables + "templates")
        v2Entities.keys shouldContainExactlyInAnyOrder expectedV2Tables
        v3Entities.keys shouldContainExactlyInAnyOrder expectedV3Tables
        v4Entities.keys shouldContainExactlyInAnyOrder expectedV3Tables
        v5Entities.keys shouldContainExactlyInAnyOrder expectedV5Tables

        // Every surviving table definition must remain byte-for-byte identical across v1 -> v2 -> v3,
        // every table except `transactions` must remain identical across v3 -> v4,
        // and all 13 v4 tables must remain byte-for-byte identical across v4 -> v5.
        for (table in expectedV2Tables) {
            v2Entities.getValue(table) shouldBe v1Entities.getValue(table)
            v3Entities.getValue(table) shouldBe v2Entities.getValue(table)
        }
        for (table in expectedV3Tables) {
            if (table != "transactions") {
                v4Entities.getValue(table) shouldBe v3Entities.getValue(table)
            }
            v5Entities.getValue(table) shouldBe v4Entities.getValue(table)
        }
        val v3TxFields = v3Entities.getValue("transactions").jsonObject["fields"]!!.jsonArray
        val v4TxFields = v4Entities.getValue("transactions").jsonObject["fields"]!!.jsonArray
        v4TxFields.size shouldBe (v3TxFields.size + 1)
        val discountField = v4TxFields.first {
            it.jsonObject["columnName"]!!.jsonPrimitive.content == "discount_cents"
        }.jsonObject
        discountField["affinity"]!!.jsonPrimitive.content shouldBe "INTEGER"
        discountField["notNull"]!!.jsonPrimitive.content shouldBe "true"
        discountField["defaultValue"]!!.jsonPrimitive.content shouldBe "0"

        // Replay MIGRATION_1_2, MIGRATION_2_3, and MIGRATION_3_4 against a recording SupportSQLiteDatabase proxy.
        fun recordMigrationSql(migration: androidx.room.migration.Migration): List<String> {
            val sql = mutableListOf<String>()
            val proxyDb = Proxy.newProxyInstance(
                SupportSQLiteDatabase::class.java.classLoader,
                arrayOf(SupportSQLiteDatabase::class.java),
            ) { _, method, args ->
                if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                    sql += args[0].toString().trim()
                    return@newProxyInstance null
                }
                error("Unexpected SupportSQLiteDatabase call during migration: ${method.name}")
            } as SupportSQLiteDatabase
            migration.migrate(proxyDb)
            return sql
        }

        recordMigrationSql(RoomMigrations.MIGRATION_1_2) shouldBe listOf("DROP TABLE IF EXISTS `templates`")

        val v3MerchantEntity = v3Entities.getValue("merchant_rules").jsonObject
        val expectedCreateSql = v3MerchantEntity["createSql"]!!.jsonPrimitive.content
            .replace("\${TABLE_NAME}", "merchant_rules")
        val expectedIndexSqls = v3MerchantEntity["indices"]!!.jsonArray.map { idxObj ->
            idxObj.jsonObject["createSql"]!!.jsonPrimitive.content
                .replace("\${TABLE_NAME}", "merchant_rules")
        }
        val m23Sql = recordMigrationSql(RoomMigrations.MIGRATION_2_3)
        m23Sql.first() shouldBe expectedCreateSql
        m23Sql.drop(1) shouldContainExactlyInAnyOrder expectedIndexSqls

        recordMigrationSql(RoomMigrations.MIGRATION_3_4) shouldBe listOf(
            "ALTER TABLE `transactions` ADD COLUMN `discount_cents` INTEGER NOT NULL DEFAULT 0",
        )

        val v5TrashEntity = v5Entities.getValue("trashed_transactions").jsonObject
        val expectedTrashCreateSql = v5TrashEntity["createSql"]!!.jsonPrimitive.content
            .replace("\${TABLE_NAME}", "trashed_transactions")
        val expectedTrashIndexSqls = v5TrashEntity["indices"]!!.jsonArray.map { idxObj ->
            idxObj.jsonObject["createSql"]!!.jsonPrimitive.content
                .replace("\${TABLE_NAME}", "trashed_transactions")
        }
        val m45Sql = recordMigrationSql(RoomMigrations.MIGRATION_4_5)
        m45Sql.first() shouldBe expectedTrashCreateSql
        m45Sql.drop(1) shouldContainExactlyInAnyOrder expectedTrashIndexSqls

        // Verify DatabaseSeeder stable system UIDs remain non-blank and distinct
        val seederUids = listOf(
            DatabaseSeeder.DEFAULT_LEDGER_UID,
            DatabaseSeeder.OTHER_EXPENSE_UID,
            DatabaseSeeder.OTHER_INCOME_UID,
        )
        seederUids.distinct().size shouldBe 3
    }
}
