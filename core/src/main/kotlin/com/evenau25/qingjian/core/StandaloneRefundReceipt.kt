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

import java.text.Normalizer

/** A refund arrival receipt is not a second cashflow. Original payment adjustments remain supported. */
object StandaloneRefundReceipt {
    const val MESSAGE = "退款记录，不予记账"

    private val fullRefundPattern = Regex("已全[额颌]退款|已全部退款|全额退款成功")
    private val arrivalPattern = Regex("退款成功|退款已到账|退款到账成功")
    private val detailMarkers = Regex("查看原账单|退款方式|退回方式|退款到账时间")
    private val originalPaymentMarkers = Regex("原(?:付款|支付|交易|订单)金[额額]{1,2}|原付[：:¥0-9]|累计(?:成功)?退款|已部分退款")

    fun message(raw: String): String =
        if (fullRefundPattern.containsMatchIn(raw.filterNot(Char::isWhitespace))) "已全额退款，不予记账" else MESSAGE

    fun matches(raw: String): Boolean {
        val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)
        if (fullRefundPattern.containsMatchIn(text)) return true
        return arrivalPattern.containsMatchIn(text) &&
            detailMarkers.containsMatchIn(text) &&
            !originalPaymentMarkers.containsMatchIn(text)
    }
}
