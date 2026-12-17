/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-or-later).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.evenau25.qingjian.root

import android.annotation.SuppressLint
import android.content.SharedPreferences

/** Minimal synchronous integer key-value store allowing pure-JVM PBT of [MonotonicWindowIdSequence]. */
interface IntKeyValueStore {
    fun getInt(key: String, defaultValue: Int): Int
    fun putIntCommit(key: String, value: Int): Boolean
}

/** [SharedPreferences] adapter for [IntKeyValueStore] using synchronous `commit()`. */
class SharedPreferencesIntStore(
    private val preferences: SharedPreferences,
) : IntKeyValueStore {
    override fun getInt(key: String, defaultValue: Int): Int = preferences.getInt(key, defaultValue)

    @SuppressLint("ApplySharedPref", "UseKtx")
    override fun putIntCommit(key: String, value: Int): Boolean =
        preferences.edit().putInt(key, value).commit()
}

/**
 * Persisted monotonic window-ID allocator for Pure Root mode.
 * Reserves blocks of [blockSize] IDs ahead of allocation so overnight service or process
 * restarts never reset `syntheticWindowId` back to `1` and collide with `PaymentVisits`.
 */
class MonotonicWindowIdSequence(
    private val store: IntKeyValueStore,
    private val key: String = KEY_WINDOW_ID_BASE,
    private val blockSize: Int = DEFAULT_BLOCK_SIZE,
) {
    constructor(
        preferences: SharedPreferences,
        key: String = KEY_WINDOW_ID_BASE,
        blockSize: Int = DEFAULT_BLOCK_SIZE,
    ) : this(SharedPreferencesIntStore(preferences), key, blockSize)

    init {
        require(blockSize in 1..(Int.MAX_VALUE / 2)) { "blockSize out of range: $blockSize" }
    }

    private val lock = Any()
    private var nextId: Int = 0
    private var reservedUntil: Int = 0

    fun next(): Int = synchronized(lock) {
        if (nextId >= reservedUntil) {
            val storedBase = store.getInt(key, 0)
            val maxSafeStart = Int.MAX_VALUE - blockSize
            val start = if (storedBase in 1..maxSafeStart) storedBase else 1
            val newBase = if (start + blockSize <= maxSafeStart) start + blockSize else 1
            check(store.putIntCommit(key, newBase)) { "Failed to persist window ID block" }
            nextId = start
            reservedUntil = start + blockSize
        }
        val allocated = nextId
        nextId += 1
        allocated
    }

    companion object {
        const val KEY_WINDOW_ID_BASE = "synthetic_window_id_base"
        const val DEFAULT_BLOCK_SIZE = 1_000
    }
}
