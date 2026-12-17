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

/** All 11 supported payment apps as a typed allow-list with stable metadata and display order. */
enum class PaymentApp(
    val id: String,
    val packageName: String,
    val label: String,
    val providerKey: String,
    val displayOrder: Int,
) {
    WECHAT(
        id = "wechat",
        packageName = PaymentApps.WECHAT,
        label = "微信",
        providerKey = "wechat",
        displayOrder = 1,
    ),
    ALIPAY(
        id = "alipay",
        packageName = PaymentApps.ALIPAY,
        label = "支付宝",
        providerKey = "alipay",
        displayOrder = 2,
    ),
    TAOBAO(
        id = "taobao",
        packageName = PaymentApps.TAOBAO,
        label = "淘宝",
        providerKey = "taobao",
        displayOrder = 3,
    ),
    MEITUAN(
        id = "meituan",
        packageName = PaymentApps.MEITUAN,
        label = "美团",
        providerKey = "meituan",
        displayOrder = 4,
    ),
    MEITUAN_WAIMAI(
        id = "meituan_waimai",
        packageName = PaymentApps.MEITUAN_WAIMAI,
        label = "美团外卖",
        providerKey = "meituan_waimai",
        displayOrder = 5,
    ),
    DIANPING(
        id = "dianping",
        packageName = PaymentApps.DIANPING,
        label = "大众点评",
        providerKey = "dianping",
        displayOrder = 6,
    ),
    PINDUODUO(
        id = "pinduoduo",
        packageName = PaymentApps.PINDUODUO,
        label = "拼多多",
        providerKey = "pinduoduo",
        displayOrder = 7,
    ),
    JD(
        id = "jd",
        packageName = PaymentApps.JD,
        label = "京东",
        providerKey = "jd",
        displayOrder = 8,
    ),
    DOUYIN(
        id = "douyin",
        packageName = PaymentApps.DOUYIN,
        label = "抖音",
        providerKey = "douyin",
        displayOrder = 9,
    ),
    DOUYIN_MALL(
        id = "douyin_mall",
        packageName = PaymentApps.DOUYIN_MALL,
        label = "抖音商城",
        providerKey = "douyin",
        displayOrder = 10,
    ),
    ABC_BANK(
        id = "abc_bank",
        packageName = PaymentApps.ABC_BANK,
        label = "农业银行",
        providerKey = "abc_bank",
        displayOrder = 11,
    ),
}

/** Supported adapters are an explicit allow-list, not permission to inspect every installed app. */
object PaymentApps {
    const val WECHAT = "com.tencent.mm"
    const val ALIPAY = "com.eg.android.AlipayGphone"
    const val TAOBAO = "com.taobao.taobao"
    const val MEITUAN = "com.sankuai.meituan"
    const val MEITUAN_WAIMAI = "com.sankuai.meituan.takeoutnew"
    const val DIANPING = "com.dianping.v1"
    const val PINDUODUO = "com.xunmeng.pinduoduo"
    const val JD = "com.jingdong.app.mall"
    const val DOUYIN = "com.ss.android.ugc.aweme"
    const val DOUYIN_MALL = "com.ss.android.ugc.livelite"
    const val ABC_BANK = "com.android.bankabc"

    val entries: List<PaymentApp> = PaymentApp.entries.sortedBy { it.displayOrder }

    val allPackageNames: Set<String> = entries.mapTo(LinkedHashSet(entries.size)) { it.packageName }

    private val byPackageMap: Map<String, PaymentApp> = entries.associateBy { it.packageName }
    private val byIdMap: Map<String, PaymentApp> = entries.associateBy { it.id }

    fun supported(packageName: String): Boolean = packageName in byPackageMap

    fun byPackage(packageName: String): PaymentApp? = byPackageMap[packageName]

    fun byId(id: String): PaymentApp? = byIdMap[id]
}
