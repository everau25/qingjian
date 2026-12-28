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
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bank.BankNotificationPatterns
import java.math.BigDecimal
import java.text.Normalizer
import java.util.Locale

/** Decimal input stays in pure integer cents, including at every parsing and storage boundary. */
object Money {
    const val MAX_CENTS: Long = 99_999_999_999L

    private val decimalInput = Regex("(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\\.[0-9]{1,2})?")

    fun parseCents(input: String): Long? {
        val value = normalize(input).trim()
            .removePrefix("人民币").removePrefix("RMB").removePrefix("CNY")
            .trim().removePrefix("¥").trim().removeSuffix("元").trim()
        // Reject malformed comma grouping, exponent notation, negatives and fractional cents.
        if (!decimalInput.matches(value)) return null
        val parts = value.replace(",", "").split('.')
        val yuan = parts[0].toLongOrNull() ?: return null
        if (yuan > MAX_CENTS / 100) return null
        val fraction = parts.getOrNull(1)?.padEnd(2, '0')?.toLong() ?: 0L
        return (yuan * 100 + fraction).takeIf { it <= MAX_CENTS }
    }

    /** Locale-independent fixed 2-decimal formatting using pure integer/BigDecimal arithmetic. */
    fun format(cents: Long): String = BigDecimal.valueOf(cents, 2)
        .setScale(2).toPlainString()

    /** Compact reading format; fixed-scale exchange/export values keep using [format]. */
    fun display(cents: Long): String {
        if (cents == 0L) return "0"
        return BigDecimal.valueOf(cents, 2).stripTrailingZeros().toPlainString()
    }

    /** Resolves an app package name, origin string, Chinese app label, or bank SMS sender to a canonical provider key. */
    fun resolveProvider(origin: String): String? = provider(origin)
}

internal fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .replace('￥', '¥').replace('\u00a0', ' ')

private val providerLookup: Map<String, String> = buildMap {
    for (app in PaymentApp.entries) {
        put(app.packageName.lowercase(Locale.ROOT), app.providerKey)
        put(app.label.lowercase(Locale.ROOT), app.providerKey)
        put(app.id.lowercase(Locale.ROOT), app.providerKey)
        put(app.providerKey.lowercase(Locale.ROOT), app.providerKey)
    }
    put("微信支付", "wechat")
    put("淘宝闪购", "taobao")
    put("中国农业银行", "abc_bank")
    put("abc", "abc_bank")
}

internal val bankSenders: Set<String> = BankNotificationPatterns.smsBankShortcodeMap.keys + "95501"

internal fun provider(origin: String): String? {
    val value = normalize(origin).trim().lowercase(Locale.ROOT)
    val pkg = value.substringAfter(':')
    return providerLookup[value]
        ?: providerLookup[pkg]
        ?: if (value in bankSenders) "bank:$value" else null
}
