/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bank

import com.evenau25.qingjian.core.PaymentApps

/**
 * Typed allowlist of bank apps, wallet notification channels, and system SMS providers
 * supported by Pure-Root UID-0 notification watching (`dumpsys notification --noredact`).
 */
enum class BankNotificationApp(
    val id: String,
    val label: String,
    val bankName: String,
    val channelKey: String,
    val packageNames: Set<String>,
    val aliases: List<String>,
    val displayOrder: Int,
    val isSmsCarrier: Boolean = false,
    val isWalletNotify: Boolean = false,
    val isEcommerceNotify: Boolean = false,
    val defaultEnabled: Boolean = true,
) {
    ALIPAY_NOTIFY(
        id = "notify_alipay",
        label = "支付宝动账",
        bankName = "支付宝",
        channelKey = "alipay",
        packageNames = setOf(PaymentApps.ALIPAY),
        aliases = listOf("支付宝"),
        displayOrder = 1,
        isWalletNotify = true,
        defaultEnabled = true,
    ),
    ABC(
        id = "bank_abc",
        label = "农业银行",
        bankName = "中国农业银行",
        channelKey = "abc",
        packageNames = setOf("com.android.bankabc"),
        aliases = listOf("中国农业银行", "农业银行", "农行掌银", "农行"),
        displayOrder = 2,
    ),
    ICBC(
        id = "bank_icbc",
        label = "工商银行",
        bankName = "中国工商银行",
        channelKey = "icbc",
        packageNames = setOf("com.icbc"),
        aliases = listOf("中国工商银行", "工商银行", "工行"),
        displayOrder = 3,
    ),
    CCB(
        id = "bank_ccb",
        label = "建设银行",
        bankName = "中国建设银行",
        channelKey = "ccb",
        packageNames = setOf("com.chinamworld.main"),
        aliases = listOf("中国建设银行", "建设银行", "建行"),
        displayOrder = 4,
    ),
    BOC(
        id = "bank_boc",
        label = "中国银行",
        bankName = "中国银行",
        channelKey = "boc",
        packageNames = setOf("com.chinamworld.bocmbci"),
        aliases = listOf("中国银行", "中行"),
        displayOrder = 5,
    ),
    BOCOM(
        id = "bank_bocom",
        label = "交通银行",
        bankName = "交通银行",
        channelKey = "bocom",
        packageNames = setOf("com.bankcomm.Bankcomm"),
        aliases = listOf("交通银行", "交行", "买单吧"),
        displayOrder = 6,
    ),
    CMB(
        id = "bank_cmb",
        label = "招商银行",
        bankName = "招商银行",
        channelKey = "cmb",
        packageNames = setOf("cmb.pb", "com.cmbchina.ccd.pluto.cmbActivity"),
        aliases = listOf("招商银行", "招行", "掌上生活"),
        displayOrder = 7,
    ),
    PSBC(
        id = "bank_psbc",
        label = "邮储银行",
        bankName = "中国邮政储蓄银行",
        channelKey = "psbc",
        packageNames = setOf("com.yitong.mbank.psbc"),
        aliases = listOf("中国邮政储蓄银行", "邮政储蓄银行", "邮储银行", "邮储"),
        displayOrder = 8,
    ),
    CITIC(
        id = "bank_citic",
        label = "中信银行",
        bankName = "中信银行",
        channelKey = "citic",
        packageNames = setOf("com.ecitic.bank.mobile"),
        aliases = listOf("中信银行", "中信"),
        displayOrder = 9,
    ),
    SPDB(
        id = "bank_spdb",
        label = "浦发银行",
        bankName = "浦发银行",
        channelKey = "spdb",
        packageNames = setOf("cn.com.spdb.mobilebank.per"),
        aliases = listOf("上海浦东发展银行", "浦发银行", "浦发"),
        displayOrder = 10,
    ),
    CIB(
        id = "bank_cib",
        label = "兴业银行",
        bankName = "兴业银行",
        channelKey = "cib",
        packageNames = setOf("com.cib.cibmb"),
        aliases = listOf("兴业银行", "兴业"),
        displayOrder = 11,
    ),
    CEB(
        id = "bank_ceb",
        label = "光大银行",
        bankName = "中国光大银行",
        channelKey = "ceb",
        packageNames = setOf("com.cebbank.mobile.cemb"),
        aliases = listOf("中国光大银行", "光大银行", "光大"),
        displayOrder = 12,
    ),
    CMBC(
        id = "bank_cmbc",
        label = "民生银行",
        bankName = "中国民生银行",
        channelKey = "cmbc",
        packageNames = setOf("cn.com.cmbc.newmbank"),
        aliases = listOf("中国民生银行", "民生银行", "民生"),
        displayOrder = 13,
    ),
    PINGAN(
        id = "bank_pingan",
        label = "平安银行",
        bankName = "平安银行",
        channelKey = "pingan",
        packageNames = setOf("com.pingan.paces.ccms"),
        aliases = listOf("平安银行", "平安口袋银行"),
        displayOrder = 14,
    ),
    CGB(
        id = "bank_cgb",
        label = "广发银行",
        bankName = "广发银行",
        channelKey = "cgb",
        packageNames = setOf("com.cgbchina.xpt", "com.cgbchina.discover"),
        aliases = listOf("广发银行", "广发", "发现精彩"),
        displayOrder = 15,
    ),
    HXB(
        id = "bank_hxb",
        label = "华夏银行",
        bankName = "华夏银行",
        channelKey = "hxb",
        packageNames = setOf("com.hxb.mobilebank"),
        aliases = listOf("华夏银行", "华夏"),
        displayOrder = 16,
    ),
    BOB(
        id = "bank_bob",
        label = "北京银行",
        bankName = "北京银行",
        channelKey = "bob",
        packageNames = setOf("com.bankofbeijing.mobilebanking"),
        aliases = listOf("北京银行"),
        displayOrder = 17,
    ),
    BOS(
        id = "bank_bos",
        label = "上海银行",
        bankName = "上海银行",
        channelKey = "bos",
        packageNames = setOf("cn.com.shbank.mper"),
        aliases = listOf("上海银行"),
        displayOrder = 18,
    ),
    NBCB(
        id = "bank_nbcb",
        label = "宁波银行",
        bankName = "宁波银行",
        channelKey = "nbcb",
        packageNames = setOf("com.nbcb.mobilebank"),
        aliases = listOf("宁波银行"),
        displayOrder = 19,
    ),
    JSB(
        id = "bank_jsb",
        label = "江苏银行",
        bankName = "江苏银行",
        channelKey = "jsb",
        packageNames = setOf("cn.jsb.china"),
        aliases = listOf("江苏银行"),
        displayOrder = 20,
    ),
    CZB(
        id = "bank_czb",
        label = "浙商银行",
        bankName = "浙商银行",
        channelKey = "czb",
        packageNames = setOf("com.czbank.mbank"),
        aliases = listOf("浙商银行"),
        displayOrder = 21,
    ),
    WEBANK(
        id = "bank_webank",
        label = "微众银行",
        bankName = "微众银行",
        channelKey = "webank",
        packageNames = setOf("com.webank.wemoney"),
        aliases = listOf("微众银行", "微众"),
        displayOrder = 22,
    ),
    UNIONPAY(
        id = "bank_unionpay",
        label = "云闪付",
        bankName = "云闪付",
        channelKey = "unionpay",
        packageNames = setOf("com.unionpay"),
        aliases = listOf("云闪付", "中国银联", "银联"),
        displayOrder = 23,
    ),
    SMS(
        id = "bank_sms",
        label = "银行短信",
        bankName = "银行短信",
        channelKey = "bank_sms",
        packageNames = setOf(
            "com.android.mms",
            "com.google.android.apps.messaging",
            "com.oplus.mms",
            "com.coloros.mms",
            "com.oneplus.mms",
        ),
        aliases = emptyList(),
        displayOrder = 24,
        isSmsCarrier = true,
    ),
    JD_NOTIFY(
        id = "notify_jd",
        label = "京东退款",
        bankName = "京东",
        channelKey = "jd",
        packageNames = setOf(PaymentApps.JD),
        aliases = listOf("京东", "京东商城"),
        displayOrder = 25,
        isEcommerceNotify = true,
        defaultEnabled = true,
    ),
    PDD_NOTIFY(
        id = "notify_pdd",
        label = "拼多多退款",
        bankName = "拼多多",
        channelKey = "pinduoduo",
        packageNames = setOf(PaymentApps.PINDUODUO),
        aliases = listOf("拼多多"),
        displayOrder = 26,
        isEcommerceNotify = true,
        defaultEnabled = true,
    ),
    WECHAT_NOTIFY(
        id = "notify_wechat",
        label = "微信支付通知",
        bankName = "微信支付",
        channelKey = "wechat",
        packageNames = setOf(PaymentApps.WECHAT),
        aliases = listOf("微信支付", "微信收款"),
        displayOrder = 27,
        isWalletNotify = true,
        defaultEnabled = false,
    ),
    ;

    companion object {
        const val CATALOG_VERSION: Int = 3

        val orderedEntries: List<BankNotificationApp> = entries.sortedBy { it.displayOrder }
        val standardEntries: List<BankNotificationApp> = orderedEntries.filterNot { it == WECHAT_NOTIFY }
        val defaultEnabledIds: Set<String> = orderedEntries
            .filter { it.defaultEnabled }
            .mapTo(LinkedHashSet()) { it.id }

        /** Newly added default-ON sources in v1.1.0 (used to migrate v1.0.3 preferences cleanly). */
        val v2AddedDefaultIds: Set<String> = setOf(
            ALIPAY_NOTIFY.id,
            CGB.id,
            HXB.id,
            BOB.id,
            BOS.id,
            NBCB.id,
            JSB.id,
            CZB.id,
            WEBANK.id,
        )

        /** Newly added default-ON refund-only e-commerce sources in v3 (keeps WeChat opt-in OFF). */
        val v3AddedDefaultIds: Set<String> = setOf(
            JD_NOTIFY.id,
            PDD_NOTIFY.id,
        )

        val allChannelKeys: Set<String> = orderedEntries
            .filterNot { it.isSmsCarrier }
            .mapTo(LinkedHashSet()) { it.channelKey }

        private val GENERIC_SMS_BANK_SIGNATURE = Regex(
            "【([^】]{2,14}(?:银行|农商行|农商银行|农村商业银行|农信|信用社|村镇银行))】",
        )

        private val byIdMap: Map<String, BankNotificationApp> = orderedEntries.associateBy { it.id }
        private val byPackageMap: Map<String, BankNotificationApp> = buildMap {
            for (app in orderedEntries) {
                for (pkg in app.packageNames) {
                    put(pkg, app)
                }
            }
        }

        fun byId(id: String): BankNotificationApp? = byIdMap[id]

        fun byPackage(packageName: String): BankNotificationApp? = byPackageMap[packageName]

        fun packagesForEnabledIds(enabledIds: Set<String>): Set<String> = buildSet {
            for (id in enabledIds) {
                byIdMap[id]?.packageNames?.let(::addAll)
            }
        }

        /** Finds the specific bank mentioned inside a notification or OCR payment-method line. */
        fun matchBankInText(text: String): BankNotificationApp? {
            if (text.isBlank()) return null
            for (app in orderedEntries) {
                if (app.isSmsCarrier || app.isWalletNotify || app.isEcommerceNotify) continue
                if (app.aliases.any(text::contains)) return app
            }
            return null
        }

        /** Fallback SMS bank signature extraction for regional/local banks (e.g. `【南京银行】`). */
        fun extractGenericSmsBankName(text: String): String? =
            GENERIC_SMS_BANK_SIGNATURE.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.length in 3..18 }
    }
}
