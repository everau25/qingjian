/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvImportParsers
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import java.io.InputStream
import java.security.MessageDigest

/**
 * Bounded streaming reader, format sniffer, and SHA-256 digest helpers shared by [ImportPreviewSupport].
 * Never closes the caller's [InputStream].
 */
internal object ImportStreamReader {
    sealed interface StreamPayload {
        class Json(val snapshot: QingJianBackupSnapshot, val sha256: String) : StreamPayload
        class Csv(val bytes: ByteArray, val sha256: String) : StreamPayload
    }

    private const val JSON_PEEK_BYTES: Int = 64
    private const val CSV_CHUNK_BYTES: Int = 64 * 1024

    fun readStreamPayload(input: InputStream, fileName: String): StreamPayload {
        val digest = MessageDigest.getInstance("SHA-256")
        val digestStream = DigestBoundedInputStream(input, digest, PlainBackupCodec.MAX_BYTES)
        val head = ByteArray(JSON_PEEK_BYTES)
        val headLen = readUpTo(digestStream, head)
        val prefixed = PrefixedInputStream(head, headLen, digestStream)
        return if (looksLikeJson(head, headLen, fileName)) {
            val decoded = PlainBackupCodec.decodeStream(prefixed)
            while (prefixed.read() >= 0) {
                // Ensure digest covers any remaining bytes through EOF while preserving MAX_BYTES cap.
            }
            val sha256 = digestToHex(digest.digest())
            StreamPayload.Json(snapshot = decoded.snapshot, sha256 = sha256)
        } else {
            val csvBytes = readChunkedBounded(
                input = prefixed,
                maxBytes = CsvImportParsers.MAX_BYTES,
                exceededMessage = "CSV 超过 16 MB，请分批导入",
            )
            val sha256 = digestToHex(digest.digest())
            StreamPayload.Csv(bytes = csvBytes, sha256 = sha256)
        }
    }

    fun looksLikeJson(bytes: ByteArray, length: Int, fileName: String): Boolean {
        if (fileName.endsWith(".json", ignoreCase = true)) return true
        val prefixLen = minOf(length, JSON_PEEK_BYTES)
        val prefix = String(bytes, 0, prefixLen, Charsets.UTF_8)
            .removePrefix(CsvCodecSupport.UTF8_BOM)
            .trimStart()
        return prefix.startsWith("{")
    }

    fun sha256Hex(bytes: ByteArray): String =
        digestToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun readUpTo(input: InputStream, dest: ByteArray): Int {
        var total = 0
        while (total < dest.size) {
            val n = input.read(dest, total, dest.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun readChunkedBounded(
        input: InputStream,
        maxBytes: Int,
        exceededMessage: String,
    ): ByteArray {
        val chunks = ArrayList<ByteArray>()
        var total = 0
        while (true) {
            val buf = ByteArray(CSV_CHUNK_BYTES)
            var filled = 0
            while (filled < buf.size) {
                val remainingAllowed = maxBytes - total
                val toRead = minOf(buf.size - filled, remainingAllowed + 1)
                val n = input.read(buf, filled, toRead)
                if (n < 0) break
                total += n
                require(total <= maxBytes) { exceededMessage }
                filled += n
            }
            if (filled > 0) {
                chunks += if (filled == buf.size) buf else buf.copyOf(filled)
            }
            if (filled < buf.size) break
        }
        if (chunks.isEmpty()) return ByteArray(0)
        if (chunks.size == 1) return chunks[0]
        val combined = ByteArray(total)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(combined, destinationOffset = offset)
            offset += chunk.size
        }
        return combined
    }

    private class DigestBoundedInputStream(
        private val delegate: InputStream,
        private val digest: MessageDigest,
        private val maxBytes: Int,
    ) : InputStream() {
        private var totalRead: Long = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) {
                totalRead += 1L
                require(totalRead <= maxBytes.toLong()) { "文件超过 32 MB 限制" }
                digest.update(b.toByte())
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            val maxAllowed = (maxBytes.toLong() - totalRead).coerceAtLeast(0L)
            val toRead = minOf(len.toLong(), maxAllowed + 1L).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) {
                totalRead += n.toLong()
                require(totalRead <= maxBytes.toLong()) { "文件超过 32 MB 限制" }
                digest.update(b, off, n)
            }
            return n
        }

        override fun close() {
            // Never close caller's InputStream.
        }
    }

    private class PrefixedInputStream(
        private val prefix: ByteArray,
        private val prefixLen: Int,
        private val tail: InputStream,
    ) : InputStream() {
        private var pos: Int = 0

        override fun read(): Int {
            if (pos < prefixLen) return prefix[pos++].toInt() and 0xFF
            return tail.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            if (pos < prefixLen) {
                val n = minOf(len, prefixLen - pos)
                prefix.copyInto(b, destinationOffset = off, startIndex = pos, endIndex = pos + n)
                pos += n
                return n
            }
            return tail.read(b, off, len)
        }

        override fun close() {
            // Never close caller's InputStream.
        }
    }

    private fun digestToHex(digestBytes: ByteArray): String =
        digestBytes.joinToString("") { "%02x".format(it) }
}
