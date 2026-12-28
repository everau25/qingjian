/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Properties

/** Decision returned before Room opens `qingjian.db`. */
sealed class DbOpenDecision {
    data class AllowOpen(val snapshotFile: File? = null) : DbOpenDecision()

    data class DowngradeBlocked(
        val installedDbVersion: Int,
        val existingDbVersion: Int,
    ) : DbOpenDecision()

    data class BackupFailed(
        val reason: String,
    ) : DbOpenDecision()
}

/** Last successfully opened database schema version and app `versionCode`. */
data class DbMeta(
    val lastOpenedDbVersion: Int = 0,
    val lastOpenedVersionCode: Int = 0,
)

/** Lightweight persistence abstraction for `db_meta.prefs`. */
interface DbMetaStore {
    fun read(): DbMeta
    fun write(meta: DbMeta)
}

/** Pure-JVM properties-backed `db_meta.prefs` store using atomic temp-file replacement. */
class PropertiesDbMetaStore(private val metaFile: File) : DbMetaStore {
    override fun read(): DbMeta {
        if (!metaFile.isFile) return DbMeta()
        return runCatching {
            val props = Properties()
            metaFile.inputStream().use(props::load)
            DbMeta(
                lastOpenedDbVersion = props.getProperty(KEY_DB_VERSION)?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                lastOpenedVersionCode = props.getProperty(KEY_VERSION_CODE)?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            )
        }.getOrDefault(DbMeta())
    }

    override fun write(meta: DbMeta) {
        metaFile.parentFile?.mkdirs()
        val props = Properties().apply {
            setProperty(KEY_DB_VERSION, meta.lastOpenedDbVersion.toString())
            setProperty(KEY_VERSION_CODE, meta.lastOpenedVersionCode.toString())
        }
        val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                props.store(out, "QingJian database open metadata")
                out.flush()
                out.fd.sync()
            }
            atomicReplace(tmp, metaFile)
        } catch (error: Throwable) {
            runCatching { tmp.delete() }
            throw error
        }
    }

    companion object {
        const val KEY_DB_VERSION: String = "lastOpenedDbVersion"
        const val KEY_VERSION_CODE: String = "lastOpenedVersionCode"
    }
}

/**
 * Pure-JVM cold-backup manager that snapshots `qingjian.db` (plus `-wal` / `-shm` sidecars if
 * present) into [snapshotDir] and maintains a strict rolling cap of at most [maxSnapshots] files.
 */
class DbSnapshotManager(
    val dbFile: File,
    val snapshotDir: File,
    val maxSnapshots: Int = DEFAULT_MAX_SNAPSHOTS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val checkpoint: (File) -> Unit = {},
    private val copyFile: (source: File, target: File) -> Unit = ::copyAtomically,
) {
    init {
        require(maxSnapshots >= 1) { "maxSnapshots must be >= 1, got $maxSnapshots" }
    }

    /**
     * Captures a cold snapshot of [dbFile] (returning `null` if [dbFile] does not exist)
     * and deletes the oldest snapshots beyond [maxSnapshots].
     */
    fun createSnapshot(dbVersion: Int, versionCode: Int): File? {
        if (!dbFile.isFile) return null
        if (!snapshotDir.exists() && !snapshotDir.mkdirs() && !snapshotDir.isDirectory) {
            throw IOException("Failed to create snapshot directory: ${snapshotDir.name}")
        }
        runCatching { checkpoint(dbFile) }

        val target = allocateSnapshotFile(dbVersion, versionCode, clockMs())
        copyFile(dbFile, target)
        for (suffix in SIDECAR_SUFFIXES) {
            val sidecar = File("${dbFile.path}$suffix")
            if (sidecar.isFile && sidecar.length() > 0L) {
                try {
                    copyFile(sidecar, File("${target.path}$suffix"))
                } catch (error: Throwable) {
                    runCatching { deleteWithSidecars(target) }
                    throw error
                }
            }
        }
        pruneExcessSnapshots()
        return target
    }

    /** Returns existing snapshot `.db` files ordered newest first. */
    fun listSnapshots(): List<File> {
        val files = snapshotDir.listFiles { file ->
            file.isFile && SNAPSHOT_NAME_REGEX.matches(file.name)
        } ?: return emptyList()
        return files.sortedWith(SNAPSHOT_NEWEST_FIRST)
    }

    /** Enforces `listSnapshots().size <= maxSnapshots`, deleting the oldest snapshots and sidecars. */
    fun pruneExcessSnapshots(): Int {
        val sorted = listSnapshots()
        if (sorted.size <= maxSnapshots) return 0
        var removed = 0
        for (file in sorted.drop(maxSnapshots)) {
            if (deleteWithSidecars(file)) removed += 1
        }
        return removed
    }

    private fun allocateSnapshotFile(dbVersion: Int, versionCode: Int, timestampMs: Long): File {
        val safeDbVer = dbVersion.coerceAtLeast(0)
        val safeCode = versionCode.coerceAtLeast(0)
        val safeTs = timestampMs.coerceAtLeast(0L)
        val maxExistingSeq = listSnapshots()
            .asSequence()
            .map(::parseOrderKey)
            .filter { it.timestamp == safeTs }
            .maxOfOrNull { it.sequence }
        if (maxExistingSeq == null) {
            val base = File(snapshotDir, "qingjian-v$safeDbVer-code$safeCode-$safeTs.db")
            if (!base.exists()) return base
        }
        var seq = (maxExistingSeq ?: 0) + 1
        while (true) {
            val candidate = File(snapshotDir, "qingjian-v$safeDbVer-code$safeCode-$safeTs-$seq.db")
            if (!candidate.exists()) return candidate
            seq += 1
        }
    }

    private fun deleteWithSidecars(snapshotFile: File): Boolean {
        val deletedMain = snapshotFile.delete() || !snapshotFile.exists()
        for (suffix in SIDECAR_SUFFIXES) {
            File("${snapshotFile.path}$suffix").delete()
        }
        return deletedMain
    }

    companion object {
        const val DEFAULT_MAX_SNAPSHOTS: Int = 5
        private val SIDECAR_SUFFIXES: List<String> = listOf("-wal", "-shm")
        private val SNAPSHOT_NAME_REGEX: Regex =
            Regex("""^qingjian-v(\d+)-code(\d+)-(\d+)(?:-(\d+))?\.db$""")

        private val SNAPSHOT_NEWEST_FIRST: Comparator<File> = Comparator { a, b ->
            val ka = parseOrderKey(a)
            val kb = parseOrderKey(b)
            when {
                ka.timestamp != kb.timestamp -> kb.timestamp.compareTo(ka.timestamp)
                ka.sequence != kb.sequence -> kb.sequence.compareTo(ka.sequence)
                a.lastModified() != b.lastModified() -> b.lastModified().compareTo(a.lastModified())
                else -> b.name.compareTo(a.name)
            }
        }

        private data class OrderKey(val timestamp: Long, val sequence: Int)

        private fun parseOrderKey(file: File): OrderKey {
            val match = SNAPSHOT_NAME_REGEX.matchEntire(file.name) ?: return OrderKey(0L, 0)
            val ts = match.groupValues[3].toLongOrNull() ?: 0L
            val seq = match.groupValues[4].toIntOrNull() ?: 0
            return OrderKey(ts, seq)
        }
    }
}

/**
 * Mandatory pre-open safety gate for `qingjian.db`:
 * 1. Blocks database downgrades without opening Room or modifying a single byte of `qingjian.db`.
 * 2. Snapshots the existing database (capped at 5 rolling copies) whenever either
 *    `currentVersionCode` or `currentDbVersion` advances above the last opened metadata.
 * 3. Persists updated metadata only when [recordOpened] is called after Room opens cleanly.
 */
class PreUpgradeDbGuard(
    val snapshotManager: DbSnapshotManager,
    private val metaStore: DbMetaStore,
) {
    fun evaluate(currentDbVersion: Int, currentVersionCode: Int): DbOpenDecision {
        require(currentDbVersion >= 1) { "currentDbVersion must be >= 1, got $currentDbVersion" }
        require(currentVersionCode >= 0) { "currentVersionCode must be >= 0, got $currentVersionCode" }

        val meta = metaStore.read()
        val headerDbVersion = readSqliteUserVersionReadOnly(snapshotManager.dbFile)
        val existingDbVersion = maxOf(meta.lastOpenedDbVersion, headerDbVersion)

        if (existingDbVersion > 0 && currentDbVersion < existingDbVersion) {
            return DbOpenDecision.DowngradeBlocked(
                installedDbVersion = currentDbVersion,
                existingDbVersion = existingDbVersion,
            )
        }

        val isUpgrade = (meta.lastOpenedVersionCode > 0 && currentVersionCode > meta.lastOpenedVersionCode) ||
            (existingDbVersion > 0 && currentDbVersion > existingDbVersion)
        val snapshot = if (isUpgrade && snapshotManager.dbFile.isFile) {
            try {
                snapshotManager.createSnapshot(
                    dbVersion = existingDbVersion.coerceAtLeast(meta.lastOpenedDbVersion),
                    versionCode = meta.lastOpenedVersionCode,
                )
            } catch (error: IOException) {
                return DbOpenDecision.BackupFailed(formatBackupFailureReason(error))
            } catch (error: SecurityException) {
                return DbOpenDecision.BackupFailed(formatBackupFailureReason(error))
            }
        } else {
            null
        }
        return DbOpenDecision.AllowOpen(snapshotFile = snapshot)
    }

    /** Records metadata strictly after Room opens without error. */
    fun recordOpened(currentDbVersion: Int, currentVersionCode: Int) {
        metaStore.write(
            DbMeta(
                lastOpenedDbVersion = currentDbVersion,
                lastOpenedVersionCode = currentVersionCode,
            ),
        )
    }

    fun currentMeta(): DbMeta = metaStore.read()

    companion object {
        const val META_FILE_NAME: String = "db_meta.prefs"
        const val SNAPSHOT_DIR_NAME: String = "db_snapshots"
        private const val SQLITE_HEADER_MIN_BYTES = 100
        private const val SQLITE_USER_VERSION_OFFSET = 60
        private const val WAL_HEADER_BYTES = 32
        private const val WAL_FRAME_HEADER_BYTES = 24
        private const val WAL_MAGIC_LITTLE_ENDIAN = 0x377F0682
        private const val WAL_MAGIC_BIG_ENDIAN = 0x377F0683
        private const val WAL_MIN_PAGE_SIZE = 512
        private const val WAL_MAX_PAGE_SIZE = 65_536
        private val SQLITE_MAGIC: ByteArray =
            "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

        fun forContext(
            context: Context,
            dbName: String = QingJianDatabase.DB_NAME,
            maxSnapshots: Int = DbSnapshotManager.DEFAULT_MAX_SNAPSHOTS,
        ): PreUpgradeDbGuard {
            val appContext = context.applicationContext
            val dbFile = appContext.getDatabasePath(dbName)
            val snapshotDir = File(appContext.filesDir, SNAPSHOT_DIR_NAME)
            val metaFile = File(appContext.filesDir, META_FILE_NAME)
            val manager = DbSnapshotManager(
                dbFile = dbFile,
                snapshotDir = snapshotDir,
                maxSnapshots = maxSnapshots,
                checkpoint = ::checkpointWalReadWrite,
            )
            return PreUpgradeDbGuard(manager, PropertiesDbMetaStore(metaFile))
        }

        /**
         * Reads SQLite's 4-byte big-endian `user_version` (offset 60) strictly read-only without
         * opening SQLite or mutating any byte of [dbFile] or its `-wal` sidecar. Also scans
         * committed WAL Page-1 frames so an uncheckpointed schema upgrade is never missed.
         */
        internal fun readSqliteUserVersionReadOnly(dbFile: File): Int {
            if (!dbFile.isFile || dbFile.length() < SQLITE_HEADER_MIN_BYTES) return 0
            val mainVersion = runCatching {
                val header = ByteArray(SQLITE_USER_VERSION_OFFSET + 4)
                RandomAccessFile(dbFile, "r").use { raf ->
                    if (raf.read(header) < header.size) return@runCatching 0
                }
                parseSqliteHeaderUserVersion(header) ?: 0
            }.getOrDefault(0)
            val walVersion = readWalCommittedUserVersionReadOnly(File("${dbFile.path}-wal")) ?: 0
            return maxOf(mainVersion, walVersion)
        }

        private fun parseSqliteHeaderUserVersion(header: ByteArray): Int? {
            if (header.size < SQLITE_USER_VERSION_OFFSET + 4) return null
            for (i in SQLITE_MAGIC.indices) {
                if (header[i] != SQLITE_MAGIC[i]) return null
            }
            return readBeInt(header, SQLITE_USER_VERSION_OFFSET).coerceAtLeast(0)
        }

        private fun readWalCommittedUserVersionReadOnly(walFile: File): Int? {
            if (!walFile.isFile || walFile.length() < WAL_HEADER_BYTES + WAL_FRAME_HEADER_BYTES) return null
            return runCatching {
                RandomAccessFile(walFile, "r").use { raf ->
                    val walHeader = ByteArray(WAL_HEADER_BYTES)
                    if (readFullyOrFalse(raf, walHeader).not()) return@runCatching null
                    val magic = readBeInt(walHeader, 0)
                    val bigEndianChecksum = when (magic) {
                        WAL_MAGIC_BIG_ENDIAN -> true
                        WAL_MAGIC_LITTLE_ENDIAN -> false
                        else -> return@runCatching null
                    }
                    val pageSize = readBeInt(walHeader, 8)
                    if (pageSize !in WAL_MIN_PAGE_SIZE..WAL_MAX_PAGE_SIZE || (pageSize and (pageSize - 1)) != 0) {
                        return@runCatching null
                    }
                    val expectedHeaderS0 = readBeInt(walHeader, 24)
                    val expectedHeaderS1 = readBeInt(walHeader, 28)
                    val (hdrS0, hdrS1) = walChecksum(walHeader, 0, 24, 0, 0, bigEndianChecksum)
                    if (hdrS0 != expectedHeaderS0 || hdrS1 != expectedHeaderS1) return@runCatching null

                    val salt1 = readBeInt(walHeader, 16)
                    val salt2 = readBeInt(walHeader, 20)
                    var s0 = hdrS0
                    var s1 = hdrS1
                    val frameHeader = ByteArray(WAL_FRAME_HEADER_BYTES)
                    val pageBytes = ByteArray(pageSize)
                    var pendingPage1Version: Int? = null
                    var committedVersion: Int? = null

                    while (readFullyOrFalse(raf, frameHeader) && readFullyOrFalse(raf, pageBytes)) {
                        if (readBeInt(frameHeader, 8) != salt1 || readBeInt(frameHeader, 12) != salt2) break
                        val (midS0, midS1) = walChecksum(frameHeader, 0, 8, s0, s1, bigEndianChecksum)
                        val (nextS0, nextS1) = walChecksum(pageBytes, 0, pageSize, midS0, midS1, bigEndianChecksum)
                        if (nextS0 != readBeInt(frameHeader, 16) || nextS1 != readBeInt(frameHeader, 20)) break
                        s0 = nextS0
                        s1 = nextS1

                        val pageNumber = readBeInt(frameHeader, 0)
                        if (pageNumber == 1) {
                            parseSqliteHeaderUserVersion(pageBytes)?.let { pendingPage1Version = it }
                        }
                        val dbSizeAfterCommit = readBeInt(frameHeader, 4)
                        if (dbSizeAfterCommit > 0) {
                            pendingPage1Version?.let { committedVersion = it }
                            pendingPage1Version = null
                        }
                    }
                    committedVersion
                }
            }.getOrNull()
        }

        private fun readFullyOrFalse(raf: RandomAccessFile, buf: ByteArray): Boolean {
            var offset = 0
            while (offset < buf.size) {
                val n = raf.read(buf, offset, buf.size - offset)
                if (n < 0) return false
                offset += n
            }
            return true
        }

        private fun walChecksum(
            bytes: ByteArray,
            offset: Int,
            length: Int,
            initS0: Int,
            initS1: Int,
            bigEndian: Boolean,
        ): Pair<Int, Int> {
            var s0 = initS0
            var s1 = initS1
            var i = offset
            val end = offset + length
            while (i + 8 <= end) {
                val x0 = if (bigEndian) readBeInt(bytes, i) else readLeInt(bytes, i)
                val x1 = if (bigEndian) readBeInt(bytes, i + 4) else readLeInt(bytes, i + 4)
                s0 += x0 + s1
                s1 += x1 + s0
                i += 8
            }
            return s0 to s1
        }

        private fun readBeInt(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 24) or
                ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or
                (b[o + 3].toInt() and 0xFF)

        private fun readLeInt(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or
                ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or
                ((b[o + 3].toInt() and 0xFF) shl 24)

        private fun checkpointWalReadWrite(dbFile: File) {
            val walFile = File("${dbFile.path}-wal")
            if (!walFile.isFile || walFile.length() == 0L) return
            val sqlite = SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
            sqlite.use { db ->
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
        }
    }
}

private fun formatBackupFailureReason(error: Exception): String {
    val raw = error.message?.trim().orEmpty()
    val lower = raw.lowercase()
    return when {
        "no space" in lower || "enospc" in lower || "disk full" in lower || "not enough space" in lower ->
            "设备存储空间不足，无法在升级前创建账本冷备快照。"
        error is SecurityException || "permission denied" in lower || "read-only" in lower ->
            "应用存储目录暂时不可写入，无法创建升级前冷备快照。"
        else -> "升级前自动冷备快照写入失败（${error.javaClass.simpleName}），请检查剩余存储空间后重试。"
    }
}

internal fun copyAtomically(source: File, target: File) {
    val parent = target.parentFile
    if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
        throw IOException("Failed to create snapshot directory: ${parent.name}")
    }
    val tmp = File(parent, "${target.name}.tmp")
    try {
        Files.copy(source.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
        FileChannel.open(tmp.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
        atomicReplace(tmp, target)
    } catch (error: Throwable) {
        runCatching { tmp.delete() }
        throw error
    }
}

private fun atomicReplace(source: File, target: File) {
    runCatching {
        Files.move(
            source.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }.getOrElse {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}
