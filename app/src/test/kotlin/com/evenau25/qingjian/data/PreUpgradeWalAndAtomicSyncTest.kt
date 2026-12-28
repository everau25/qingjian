/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.data.db.DbMeta
import com.evenau25.qingjian.data.db.DbOpenDecision
import com.evenau25.qingjian.data.db.DbSnapshotManager
import com.evenau25.qingjian.data.db.PreUpgradeDbGuard
import com.evenau25.qingjian.data.db.PropertiesDbMetaStore
import com.evenau25.qingjian.root.RootNotificationDumpParser
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PreUpgradeWalAndAtomicSyncTest {

    private companion object {
        val seq = AtomicInteger(0)
    }

    @Test
    fun `P2-5 readSqliteUserVersionReadOnly detects uncheckpointed WAL user_version without mutating files`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val dir = File(context.cacheDir, "p2_5_wal_${System.nanoTime()}_${seq.incrementAndGet()}").apply { mkdirs() }
        val dbFile = File(dir, "qingjian.db")
        val walFile = File("${dbFile.path}-wal")
        val snapshotDir = File(dir, "snapshots")
        val metaFile = File(dir, "db_meta.prefs")
        try {
            // 1. Create a real SQLite DB in WAL mode at user_version = 4 and checkpoint to main DB file.
            val db1 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            db1.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
            db1.execSQL("CREATE TABLE demo (id INTEGER PRIMARY KEY, note TEXT)")
            db1.execSQL("PRAGMA user_version = 4")
            db1.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }

            // 2. Disable autocheckpoint and commit PRAGMA user_version = 6 ONLY into the WAL file.
            //    Hold db1 open during the read-only guard check so SQLite does not checkpoint on close.
            db1.rawQuery("PRAGMA wal_autocheckpoint = 0", null).use { it.moveToFirst() }
            db1.execSQL("PRAGMA user_version = 6")

            // Sanity check: main db header still reports 4 on disk while -wal holds committed Page 1 = 6.
            val rawMainVersion = readRawMainHeaderVersion(dbFile)
            rawMainVersion shouldBe 4
            walFile.isFile.shouldBeTrue()
            (walFile.length() > 32L).shouldBeTrue()

            val dbBytesBefore = dbFile.readBytes()
            val walBytesBefore = walFile.readBytes()

            // Must detect committed WAL user_version = 6 strictly read-only.
            PreUpgradeDbGuard.readSqliteUserVersionReadOnly(dbFile) shouldBe 6

            // Must NOT mutate a single byte of db or wal files.
            dbFile.readBytes().contentEquals(dbBytesBefore).shouldBeTrue()
            walFile.readBytes().contentEquals(walBytesBefore).shouldBeTrue()

            // Guard must block downgrade when installedDbVersion = 5 < WAL committed version 6.
            val guard = PreUpgradeDbGuard(
                snapshotManager = DbSnapshotManager(dbFile = dbFile, snapshotDir = snapshotDir),
                metaStore = PropertiesDbMetaStore(metaFile),
            )
            val decision = guard.evaluate(currentDbVersion = 5, currentVersionCode = 8)
            val blocked = decision.shouldBeInstanceOf<DbOpenDecision.DowngradeBlocked>()
            blocked.installedDbVersion shouldBe 5
            blocked.existingDbVersion shouldBe 6

            db1.close()

            // 3. Corrupt WAL checksum / uncommitted frame must safely fall back to main header version.
            val db2 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            db2.execSQL("PRAGMA user_version = 4")
            db2.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            db2.close()
            // Write bogus WAL with valid magic but mismatched checksum; must NOT return bogus version.
            walFile.writeBytes(ByteArray(32 + 24 + 4096) { idx ->
                when (idx) {
                    0 -> 0x37
                    1 -> 0x7F
                    2 -> 0x06
                    3 -> 0x82.toByte()
                    10 -> 0x10 // pageSize = 4096
                    else -> 0
                }
            })
            PreUpgradeDbGuard.readSqliteUserVersionReadOnly(dbFile) shouldBe 4
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `P2-5 RootNotificationDumpParser picks latest timestamp across postTime mUpdateTimeMs and when on folded notifications`() {
        val dump = """
            Notification List:
              NotificationRecord(0x1234 pkg=com.android.bankabc user=UserHandle{0} id=1 tag=null key=0|com.android.bankabc|1|null|10123):
                postTime=1770000000000
                mUpdateTimeMs=1770000300000
                when=1770000600000
                extras={
                  android.title=String (中国农业银行)
                  android.text=String (您尾号1375的农行信用卡消费16.99元)
                }
              NotificationRecord(0x5678 pkg=com.android.bankabc user=UserHandle{0} id=2 tag=null key=0|com.android.bankabc|2|null|10123):
                mUpdateTimeMs=1770000900000
                postTime=1770000100000
                when=1770000400000
                extras={
                  android.title=String (中国农业银行)
                  android.text=String (您尾号1375的农行信用卡消费28.00元)
                }
        """.trimIndent()

        val records = RootNotificationDumpParser.parseActiveNotifications(dump, "com.android.bankabc")
        records shouldHaveSize 2
        records[0].postTimeMs shouldBe 1_770_000_600_000L
        records[1].postTimeMs shouldBe 1_770_000_900_000L
    }

    @Test
    fun `P2-5 AtomicFileWriter and PropertiesDbMetaStore clean up temp files on failed replace and preserve round trip`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val dir = File(context.cacheDir, "p2_5_atomic_${System.nanoTime()}_${seq.incrementAndGet()}").apply { mkdirs() }
        try {
            // Normal round-trip writes cleanly with zero .tmp residue.
            val target = File(dir, "sample.txt")
            AtomicFileWriter.writeText(target, "qingjian-durable")
            target.readText(Charsets.UTF_8) shouldBe "qingjian-durable"
            File(dir, "sample.txt.tmp").exists().shouldBeFalse()

            val metaFile = File(dir, "db_meta.prefs")
            val store = PropertiesDbMetaStore(metaFile)
            store.write(DbMeta(lastOpenedDbVersion = 5, lastOpenedVersionCode = 8))
            store.read() shouldBe DbMeta(lastOpenedDbVersion = 5, lastOpenedVersionCode = 8)
            File(dir, "db_meta.prefs.tmp").exists().shouldBeFalse()

            // Failed replace (target is a non-empty directory) MUST delete .tmp instead of leaking it.
            val blockingDir = File(dir, "blocked_target").apply {
                mkdirs()
                File(this, "occupant").writeText("busy")
            }
            val failedWrite = runCatching { AtomicFileWriter.writeText(blockingDir, "should-fail") }
            failedWrite.isFailure.shouldBeTrue()
            File(dir, "blocked_target.tmp").exists().shouldBeFalse()

            val blockingMetaDir = File(dir, "blocked_meta").apply {
                mkdirs()
                File(this, "occupant").writeText("busy")
            }
            val failedMeta = runCatching {
                PropertiesDbMetaStore(blockingMetaDir).write(DbMeta(5, 8))
            }
            failedMeta.isFailure.shouldBeTrue()
            File(dir, "blocked_meta.tmp").exists().shouldBeFalse()
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun readRawMainHeaderVersion(dbFile: File): Int {
        val header = ByteArray(64)
        RandomAccessFile(dbFile, "r").use { it.readFully(header) }
        return ((header[60].toInt() and 0xFF) shl 24) or
            ((header[61].toInt() and 0xFF) shl 16) or
            ((header[62].toInt() and 0xFF) shl 8) or
            (header[63].toInt() and 0xFF)
    }
}
