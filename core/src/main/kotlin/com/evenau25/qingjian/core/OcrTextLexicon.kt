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

import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Shared offline OCR lexicon and timestamp parser consumed across
 * platform rules, [PaymentPageDetector], [LocalOcrBillParser], and `RootOcrLineSanitizer`.
 */
object OcrTextLexicon {
    const val MIN_VALID_EPOCH_MS = 946_656_000_000L

    val DATE_PATTERN = Regex(
        "(20[0-9]{2})[年/.-]([0-9]{1,2})[月/.-]([0-9]{1,2})日?\\s*([0-9]{1,2})[:：]([0-9]{2})(?:[:：]([0-9]{2}))?",
    )
    val DIGIT_WHITESPACE = Regex("(?<=[0-9])\\s+(?=[0-9])")

    val WECHAT_INCOME_STATUSES = setOf(
        "已收钱", "已收款", "你已收钱", "你已收款",
        "己收钱", "己收款", "你己收钱", "你己收款", "收钱成功",
    )
    val WECHAT_INCOME_WITH_MESSAGE = Regex("^(?:你?[已己]收[钱款]|收[钱款]成功)(?:[，,。.:：!！].{0,80})?$")

    val WECHAT_DEPOSIT_MARKERS = listOf(
        "已存入零钱", "存入零钱", "存入你的零钱", "进入零钱",
        "已存入零钱通", "存入零钱通", "进入零钱通", "已转入零钱通",
        "查看零钱", "零钱明细", "零钱余额", "可直接消费",
    )

    val WECHAT_PENDING_RECEIPT_MARKERS = listOf(
        "待你收款", "待你确认收款", "待确认收款", "确认收款", "待收款",
        "24小时内未确认", "1天内未确认", "立即收款", "确认收钱",
    )

    val OUTGOING_AWAITING_RECIPIENT_STATUS = Regex(
        "^(?:待(?!你)(?!收款)(?!确认收款)[^|]{1,40}确认收款|等待(?:对方|朋友|好友)收[款钱]|待(?:对方|朋友|好友)收[款钱])$",
    )
    val OUTGOING_AWAITING_RECIPIENT_INLINE = Regex(
        "待(?!你)(?!收款)(?!确认收款)[^|]{1,40}确认收款",
    )
    val OUTGOING_AWAITING_RECIPIENT_ANY = Regex(
        "待(?!你)(?!收款)(?!确认收款)[^|]{1,40}确认收款|等待(?:对方|朋友|好友)收[款钱]|待(?:对方|朋友|好友)收[款钱]",
    )
    val OUTGOING_AWAITING_RECIPIENT_CAPTURE = Regex("^待(?!你)(?!收款)(?!确认收款)([^|]{1,40})确认收款$")
    val OUTGOING_TRANSFER_COMPLETION_CUES = listOf("完成", "将退还给你", "退还给你")

    val STATUS_LEADING_DECORATIONS = Regex("^[✓√✔✅☑●○•·◉◎◆◇■□★☆⏱⏰⌛🕒vV>〉›》＞»→⟩\\s]+")
    val STATUS_TRAILING_DECORATIONS = Regex("[!！。.,，>〉›》＞»→⟩\\s]+$")

    val ECOMMERCE_SUCCESS_STATUSES: List<String> = listOf(
        "订单已付款成功", "订单支付成功", "订单已支付", "付款已成功",
        "支付成功", "付款成功", "支付完成", "付款完成", "交易成功", "下单成功", "购买成功",
        "已下单",
    ).distinct().sortedByDescending { it.length }

    val TAOBAO_FLASH_LIVE_STATUSES: List<String> = listOf(
        // Submitted / awaiting merchant
        "正在等待商家接单", "等待商家接单", "等待商家确认", "等待门店接单", "待商家接单", "待商家确认",
        "待门店接单", "商家接单中", "门店接单中", "订单已提交", "已提交订单", "订单已确认", "已通知商家",
        "商家已确认", "商家已接单", "门店已接单", "已接单",
        // Takeout / supermarket / warehouse prep & packing
        "商家正在备餐", "商家正在备货", "商家正在拣货", "商家正在打包", "等待商家备货",
        "商家备餐中", "商家制作中", "商家出餐中", "商家打包中", "商家备货中", "门店备货中", "门店拣货中",
        "商品准备中", "餐品准备中", "商品备货中", "商品拣货中", "商品打包中", "商品已打包", "商品制作中", "餐品制作中",
        "正在准备商品", "正在备餐", "正在制作", "正在出餐", "正在打包", "正在备货", "正在拣货", "正在配货",
        "等待配货", "商家已出餐", "出餐完成", "拣货完成", "已出餐",
        "备餐中", "制作中", "出餐中", "打包中", "备货中", "拣货中", "配货中",
        // Rider + 2025-12-05 「骑士」 rebrand
        "正在为您呼叫骑手", "正在为您寻找骑手", "正在为您分配骑手",
        "正在为您呼叫骑士", "正在为您寻找骑士", "正在为您分配骑士",
        "骑手正在赶往商家", "骑手正在赶往门店", "骑士正在赶往商家", "骑士正在赶往门店",
        "等待骑手接单", "等待骑手抢单", "正在呼叫骑手", "寻找骑手中", "正在安排骑手",
        "等待骑士接单", "等待骑士抢单", "正在呼叫骑士", "寻找骑士中", "正在安排骑士",
        "骑手赶往商家", "骑手正赶往商家", "骑手赶往门店", "骑手正在取餐", "骑手正在配送",
        "骑士赶往商家", "骑士正赶往商家", "骑士赶往门店", "骑士正在取餐", "骑士正在配送",
        "待骑手接单", "骑手已接单", "骑手已到店", "骑手取餐中", "骑手已取餐", "骑手已取货", "骑手配送中", "骑手送货中",
        "待骑士接单", "骑士已接单", "骑士已到店", "骑士取餐中", "骑士已取餐", "骑士已取货", "骑士配送中", "骑士送货中",
        "正在配送中", "商品配送中", "正在配送", "配送中",
        // Self-pickup (到店自取) / 爆品团 / voucher redemption
        "请凭取餐码取餐", "请凭核销码核销", "请前往门店取餐", "请到店取餐",
        "已出餐请取餐", "已备好待取餐", "已备好待自取",
        "待到店自取", "到店自取中", "等待取餐", "等待自取", "等待自提", "等待取货",
        "待取餐", "待自取", "待自提", "待取货", "待使用", "待核销",
        "拼团成功", "成团成功",
    ).distinct().sortedByDescending { it.length }

    val TAOBAO_FLASH_ORDER_CONTROLS: Set<String> = setOf(
        "取消订单", "催单", "催商家", "修改地址", "改地址", "改信息", "改备注", "修改订单",
        "联系骑手", "联系骑士", "加购商品", "再来一单", "再买一单", "查看订单", "查看订单详情",
        "订单进度", "申请退款", "出示取餐码",
    )

    // Explicitly excludes bare "自取时间" because it appears on pre-payment checkout screens.
    val TAOBAO_FLASH_PROGRESS_CUE = Regex(
        "预计.{0,14}(?:送达|出餐|可取|取餐)|约\\d{1,3}分钟(?:内)?送达|\\d{1,2}:\\d{2}前送达|送达时间|" +
            "取餐码|自取码|自提码|核销码|提货码|凭码取餐|出示.{0,6}核销|出餐时间|" +
            "等待.{0,6}接单|已接单|正在备餐|已出餐|正在配货|正在拣货|" +
            "(?:骑手|骑士).{0,6}(?:接单|抢单|到店|取餐|取货|配送|赶往)",
    )

    /** Post-cashier live payment/order statuses across Meituan, Meituan Waimai, and Dianping. */
    val MEITUAN_POST_CASHIER_STATUSES: List<String> = listOf(
        "订单支付成功", "订单已支付", "支付成功", "付款成功", "支付完成", "付款完成", "交易成功",
        "正在等待商家接单", "等待商家接单", "待商家接单", "商家已接单", "门店已接单", "商家正在备餐", "商家备餐中",
        "等待骑手接单", "等待骑士接单", "骑手已接单", "骑士已接单", "骑手正在赶往商家", "骑士正在赶往商家",
        "骑手已到店", "骑士已到店", "骑手已取餐", "骑士已取餐", "骑手配送中", "骑士配送中",
        "团购券可用", "代金券可用", "代金券购买成功", "团购购买成功", "买单成功", "购买成功", "下单成功",
        "充电宝扣款成功", "单车扣款成功", "骑行扣款成功", "扣款成功", "租借成功", "归还成功", "还车成功",
    ).distinct().sortedByDescending { it.length }

    val MEITUAN_ORDER_CONTROLS: Set<String> = setOf(
        "取消订单", "催单", "催商家", "修改地址", "改地址", "改备注", "修改订单",
        "联系商家", "联系骑手", "联系骑士", "申请退款", "再来一单", "查看订单", "查看券码", "出示券码", "去使用",
    )

    val MEITUAN_PROGRESS_CUE = Regex(
        "等待.{0,6}接单|商家已接单|门店已接单|商家.{0,2}备餐|" +
            "(?:骑手|骑士).{0,6}(?:接单|抢单|到店|取餐|配送|赶往)|" +
            "团购券可用|代金券(?:可用|购买成功)|核销码|券码|待使用|待核销|" +
            "充电宝.{0,6}扣款|单车.{0,6}扣款|骑行.{0,6}扣款|归还成功|还车成功",
    )

    /**
     * Parses an OCR timestamp (`YYYY-MM-DD HH:mm[:ss]` / `YYYY年MM月DD日 HH:mm[:ss]`), tolerating
     * OCR-split digits (`"1 0"`). When [maxAllowedAtMs] is supplied, timestamps outside
     * `2000-01-01..maxAllowedAtMs` are rejected.
     */
    fun parseTimestamp(value: String, maxAllowedAtMs: Long? = null, zoneId: ZoneId = ZoneId.systemDefault()): Long? {
        if (value.isBlank()) return null
        val match = DATE_PATTERN.find(value) ?: DATE_PATTERN.find(value.replace(DIGIT_WHITESPACE, "")) ?: return null
        return runCatching {
            val g = match.groupValues
            val epochMs = LocalDateTime.of(
                g[1].toInt(),
                g[2].toInt(),
                g[3].toInt(),
                g[4].toInt(),
                g[5].toInt(),
                g[6].toIntOrNull() ?: 0,
            ).atZone(zoneId).toInstant().toEpochMilli()
            if (maxAllowedAtMs != null && epochMs !in MIN_VALID_EPOCH_MS..maxAllowedAtMs) null else epochMs
        }.getOrNull()
    }
}
