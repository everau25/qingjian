/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Atomic write helper (`.tmp` + `ATOMIC_MOVE` fallback) shared by queue cache and diagnostics. */
object AtomicFileWriter {
    fun writeBytes(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        runCatching {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.getOrElse {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun writeText(target: File, text: String) {
        writeBytes(target, text.toByteArray(Charsets.UTF_8))
    }
}
