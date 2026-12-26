/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.TransactionIdentity
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.InputStream

/**
 * Pure-Kotlin `kotlinx.serialization` codec for QingJian manual plaintext full JSON snapshots
 * (`format == "qingjian-ledger"`, `schemaVersion == 1`).
 */
object PlainBackupCodec {
    const val QINGJIAN_FORMAT: String = "qingjian-ledger"
    const val CURRENT_SCHEMA_VERSION: Int = 1
    const val MAX_BYTES: Int = 32 * 1024 * 1024
    const val MAX_TRANSACTIONS: Int = 100_000
    const val MAX_EPOCH_MS: Long = 4_102_444_800_000L
    const val MAX_RECURRING_INTERVAL: Int = 365

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    // ignoreUnknownKeys = true keeps forward/backward compatibility with earlier QingJian backups
    // that carried removed fields (e.g. templates, tags, requiresReimbursement, platformSwitches).
    private val decodeJson = Json {
        ignoreUnknownKeys = true
    }

    fun encode(snapshot: QingJianBackupSnapshot): String {
        validateSnapshot(snapshot)
        val encoded = prettyJson.encodeToString(snapshot)
        require(utf8ByteLengthWithin(encoded, MAX_BYTES)) { "备份文件超过 32 MB" }
        return encoded
    }

    /**
     * Streams and decodes QingJian plaintext JSON directly from [input] without closing it,
     * enforcing [MAX_BYTES] on the fly and avoiding intermediate full-file byte/String/DOM copies.
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun decodeStream(input: InputStream): DecodedBackup {
        val bounded = BoundedBomStrippingInputStream(input, MAX_BYTES)
        val envelope = try {
            decodeJson.decodeFromStream(RawBackupEnvelope.serializer(), bounded)
        } catch (e: SizeLimitExceededException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: SerializationException) {
            throw IllegalArgumentException("备份 JSON 格式无效：${e.message}", e)
        } catch (e: IndexOutOfBoundsException) {
            // Workaround for kotlinx.serialization ReaderJsonLexer.consumeBooleanLenient EOF OOB on truncated JSON.
            throw IllegalArgumentException("备份 JSON 格式无效：${e.message}", e)
        }
        return finishDecode(envelope)
    }

    fun decode(rawJson: String): DecodedBackup {
        val text = rawJson.removePrefix(CsvCodecSupport.UTF8_BOM).trim()
        require(text.isNotEmpty()) { "备份文件为空" }
        require(utf8ByteLengthWithin(text, MAX_BYTES)) { "备份文件超过 32 MB" }
        require(text.startsWith("{")) { "备份根节点必须是 JSON 对象" }

        val envelope = try {
            decodeJson.decodeFromString(RawBackupEnvelope.serializer(), text)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("备份 JSON 格式无效：${e.message}", e)
        } catch (e: IndexOutOfBoundsException) {
            throw IllegalArgumentException("备份 JSON 格式无效：${e.message}", e)
        }
        return finishDecode(envelope)
    }

    private fun finishDecode(envelope: RawBackupEnvelope): DecodedBackup {
        val format = envelope.format
        if (format != QINGJIAN_FORMAT) {
            throw IllegalArgumentException("不支持的备份格式：$format")
        }
        val exportedAtMs = envelope.exportedAtMs
            ?: throw IllegalArgumentException("青笺记备份解析失败：缺少 exportedAtMs")
        val snapshot = QingJianBackupSnapshot(
            format = format,
            schemaVersion = envelope.schemaVersion,
            exportedAtMs = exportedAtMs,
            appVersion = envelope.appVersion,
            ledgers = envelope.ledgers,
            accounts = envelope.accounts,
            categories = envelope.categories,
            defaultAccountId = envelope.defaultAccountId,
            channelDefaults = envelope.channelDefaults,
            budgets = envelope.budgets,
            recurringRules = envelope.recurringRules,
            merchantRules = envelope.merchantRules,
            transactions = envelope.transactions,
            transactionIdentities = envelope.transactionIdentities,
        )
        validateSnapshot(snapshot)
        return DecodedBackup.QingJian(snapshot)
    }

    /** Zero-allocation UTF-8 byte-length bound check matching `toByteArray(Charsets.UTF_8).size <= maxBytes`. */
    internal fun utf8ByteLengthWithin(text: CharSequence, maxBytes: Int): Boolean {
        var bytes = 0L
        val limit = maxBytes.toLong()
        var i = 0
        val len = text.length
        while (i < len) {
            val c = text[i]
            val code = c.code
            bytes += when {
                code <= 0x7F -> 1L
                code <= 0x7FF -> 2L
                c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate() -> {
                    i += 1
                    4L
                }
                else -> 3L
            }
            if (bytes > limit) return false
            i += 1
        }
        return true
    }

    private class SizeLimitExceededException(message: String) : IllegalArgumentException(message)

    /**
     * Streaming non-closing [InputStream] wrapper that strips an optional UTF-8 BOM (`0xEF 0xBB 0xBF`)
     * and leading JSON whitespace, validates the root `'{'` token, and aborts immediately once total
     * bytes read exceed [maxBytes].
     */
    private class BoundedBomStrippingInputStream(
        private val delegate: InputStream,
        private val maxBytes: Int,
    ) : InputStream() {
        private var totalRead: Long = 0L
        private var headerChecked: Boolean = false
        private var pushback: Int = -1

        private fun readRawByte(): Int {
            val b = delegate.read()
            if (b >= 0) {
                totalRead += 1L
                if (totalRead > maxBytes.toLong()) {
                    throw SizeLimitExceededException("备份文件超过 32 MB")
                }
            }
            return b
        }

        private fun ensureHeader() {
            if (headerChecked) return
            headerChecked = true
            var b0 = readRawByte()
            if (b0 < 0) throw IllegalArgumentException("备份文件为空")
            if (b0 == 0xEF) {
                val b1 = readRawByte()
                val b2 = if (b1 == 0xBB) readRawByte() else -1
                if (b1 == 0xBB && b2 == 0xBF) {
                    b0 = readRawByte()
                } else {
                    throw IllegalArgumentException("备份根节点必须是 JSON 对象")
                }
            }
            while (b0 == 0x20 || b0 == 0x09 || b0 == 0x0A || b0 == 0x0D) {
                b0 = readRawByte()
            }
            if (b0 < 0) throw IllegalArgumentException("备份文件为空")
            if (b0 != '{'.code) throw IllegalArgumentException("备份根节点必须是 JSON 对象")
            pushback = b0
        }

        override fun read(): Int {
            ensureHeader()
            if (pushback >= 0) {
                val v = pushback
                pushback = -1
                return v
            }
            return readRawByte()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            ensureHeader()
            var outOff = off
            var remaining = len
            var copied = 0
            if (pushback >= 0) {
                b[outOff] = pushback.toByte()
                pushback = -1
                outOff += 1
                remaining -= 1
                copied += 1
                if (remaining == 0) return copied
            }
            val maxAllowed = (maxBytes.toLong() - totalRead).coerceAtLeast(0L)
            val toRead = minOf(remaining.toLong(), maxAllowed + 1L).toInt()
            val n = delegate.read(b, outOff, toRead)
            if (n < 0) return if (copied > 0) copied else -1
            totalRead += n.toLong()
            if (totalRead > maxBytes.toLong()) {
                throw SizeLimitExceededException("备份文件超过 32 MB")
            }
            return copied + n
        }

        override fun close() {
            // Never close caller's InputStream.
        }
    }

    @Serializable
    private data class RawBackupEnvelope(
        val format: String? = null,
        val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
        val exportedAtMs: Long? = null,
        val appVersion: String = "",
        val ledgers: List<BackupLedger> = emptyList(),
        val accounts: List<BackupAccount> = emptyList(),
        val categories: List<BackupCategory> = emptyList(),
        val defaultAccountId: String? = null,
        val channelDefaults: Map<String, String> = emptyMap(),
        val budgets: List<BackupBudget> = emptyList(),
        val recurringRules: List<BackupRecurringRule> = emptyList(),
        val merchantRules: List<BackupMerchantRule> = emptyList(),
        val transactions: List<BackupTransaction> = emptyList(),
        val transactionIdentities: Map<String, List<TransactionIdentity>> = emptyMap(),
    )

    fun validateSnapshot(snapshot: QingJianBackupSnapshot) =
        PlainBackupValidator.validateSnapshot(snapshot)
}
