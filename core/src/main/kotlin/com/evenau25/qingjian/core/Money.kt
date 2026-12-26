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

internal fun provider(origin: String): String? {
    val value = normalize(origin).trim().lowercase(Locale.ROOT)
    val pkg = value.substringAfter(':')
    return when {
        value == "com.tencent.mm" || pkg == "com.tencent.mm" || value == "微信" || value == "微信支付" || value == "wechat" -> "wechat"
        value == "com.eg.android.alipaygphone" || pkg == "com.eg.android.alipaygphone" || value == "支付宝" || value == "alipay" -> "alipay"
        value == "com.taobao.taobao" || pkg == "com.taobao.taobao" || value == "淘宝" || value == "淘宝闪购" || value == "taobao" -> "taobao"
        value == "com.sankuai.meituan" || pkg == "com.sankuai.meituan" || value == "美团" || value == "meituan" -> "meituan"
        value == "com.sankuai.meituan.takeoutnew" || pkg == "com.sankuai.meituan.takeoutnew" || value == "美团外卖" || value == "meituan_waimai" -> "meituan_waimai"
        value == "com.dianping.v1" || pkg == "com.dianping.v1" || value == "大众点评" || value == "dianping" -> "dianping"
        value == "com.xunmeng.pinduoduo" || pkg == "com.xunmeng.pinduoduo" || value == "拼多多" || value == "pinduoduo" -> "pinduoduo"
        value == "com.jingdong.app.mall" || pkg == "com.jingdong.app.mall" || value == "京东" || value == "jd" -> "jd"
        value == "com.ss.android.ugc.aweme" || pkg == "com.ss.android.ugc.aweme" ||
            value == "com.ss.android.ugc.livelite" || pkg == "com.ss.android.ugc.livelite" ||
            value == "抖音" || value == "抖音商城" || value == "douyin" || value == "douyin_mall" -> "douyin"
        value == "com.android.bankabc" || pkg == "com.android.bankabc" ||
            value == "农业银行" || value == "中国农业银行" || value == "abc_bank" || value == "abc" -> "abc_bank"
        value in bankSenders -> "bank:$value"
        else -> null
    }
}

internal val bankSenders = setOf(
    "95588", "95533", "95599", "95566", "95555", "95559", "95561",
    "95595", "95508", "95528", "95501", "95568", "95511", "95580",
)
