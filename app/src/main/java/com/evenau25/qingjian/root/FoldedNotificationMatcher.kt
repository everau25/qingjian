/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

/**
 * Pure line-matching kernel for [FoldedNotificationLineTracker]:
 * uses LCS when `prev.size * curr.size <= 4096` plus a post-LCS frequency guard (R02) so
 * in-place reorders/rotations without a count increase are accounted as already-seen while
 * duplicate appends, sliding-window arrivals, prepends, and shrinks remain exact.
 */
internal object FoldedNotificationMatcher {
    private const val MAX_LCS_CELLS = 4_096

    fun computeMatchedMask(prev: List<String>, curr: List<String>): BooleanArray {
        val matched = BooleanArray(curr.size)
        if (prev.isEmpty() || curr.isEmpty()) return matched
        if (prev.size.toLong() * curr.size.toLong() > MAX_LCS_CELLS) {
            return computeMultisetMatchedMask(prev, curr)
        }
        val n = prev.size
        val m = curr.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            val p = prev[i]
            val row = dp[i]
            val nextRow = dp[i + 1]
            for (j in m - 1 downTo 0) {
                row[j] = if (p == curr[j]) {
                    nextRow[j + 1] + 1
                } else {
                    maxOf(nextRow[j], row[j + 1])
                }
            }
        }
        var i = 0
        var j = 0
        while (i < n && j < m) {
            if (prev[i] == curr[j]) {
                matched[j] = true
                i++
                j++
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                i++
            } else {
                j++
            }
        }
        val prevCounts = HashMap<String, Int>(n * 2)
        for (line in prev) prevCounts[line] = (prevCounts[line] ?: 0) + 1
        val matchedCounts = HashMap<String, Int>(m * 2)
        for (k in curr.indices) {
            if (matched[k]) matchedCounts[curr[k]] = (matchedCounts[curr[k]] ?: 0) + 1
        }
        for (k in curr.indices) {
            if (!matched[k]) {
                val body = curr[k]
                val already = matchedCounts[body] ?: 0
                if (already < (prevCounts[body] ?: 0)) {
                    matched[k] = true
                    matchedCounts[body] = already + 1
                }
            }
        }
        return matched
    }

    private fun computeMultisetMatchedMask(prev: List<String>, curr: List<String>): BooleanArray {
        val remaining = HashMap<String, Int>(prev.size * 2)
        for (line in prev) {
            remaining[line] = (remaining[line] ?: 0) + 1
        }
        val matched = BooleanArray(curr.size)
        for (j in curr.indices) {
            val body = curr[j]
            val count = remaining[body] ?: 0
            if (count > 0) {
                matched[j] = true
                remaining[body] = count - 1
            }
        }
        return matched
    }
}
