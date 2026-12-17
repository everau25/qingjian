/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bank

/** Typed allowlist of bank apps and system SMS providers supported by Pure-Root UID-0 notification watching. */
enum class BankNotificationApp(
    val id: String,
    val label: String,
    val bankName: String,
    val channelKey: String,
    val packageNames: Set<String>,
    val aliases: List<String>,
    val displayOrder: Int,
    val isSmsCarrier: Boolean = false,
) {
    ABC(
        id = "bank_abc",
        label = "农业银行",
        bankName = "中国农业银行",
        channelKey = "abc",
        packageNames = setOf("com.android.bankabc"),
        aliases = listOf("中国农业银行", "农业银行", "农行掌银", "农行"),
        displayOrder = 1,
    ),
    ICBC(
        id = "bank_icbc",
        label = "工商银行",
        bankName = "中国工商银行",
        channelKey = "icbc",
        packageNames = setOf("com.icbc"),
        aliases = listOf("中国工商银行", "工商银行", "工行"),
        displayOrder = 2,
    ),
    CCB(
        id = "bank_ccb",
        label = "建设银行",
        bankName = "中国建设银行",
        channelKey = "ccb",
        packageNames = setOf("com.chinamworld.main"),
        aliases = listOf("中国建设银行", "建设银行", "建行"),
        displayOrder = 3,
    ),
    BOC(
        id = "bank_boc",
        label = "中国银行",
        bankName = "中国银行",
        channelKey = "boc",
        packageNames = setOf("com.chinamworld.bocmbci"),
        aliases = listOf("中国银行", "中行"),
        displayOrder = 4,
    ),
    BOCOM(
        id = "bank_bocom",
        label = "交通银行",
        bankName = "交通银行",
        channelKey = "bocom",
        packageNames = setOf("com.bankcomm.Bankcomm"),
        aliases = listOf("交通银行", "交行", "买单吧"),
        displayOrder = 5,
    ),
    CMB(
        id = "bank_cmb",
        label = "招商银行",
        bankName = "招商银行",
        channelKey = "cmb",
        packageNames = setOf("cmb.pb", "com.cmbchina.ccd.pluto.cmbActivity"),
        aliases = listOf("招商银行", "招行", "掌上生活"),
        displayOrder = 6,
    ),
    PSBC(
        id = "bank_psbc",
        label = "邮储银行",
        bankName = "中国邮政储蓄银行",
        channelKey = "psbc",
        packageNames = setOf("com.yitong.mbank.psbc"),
        aliases = listOf("中国邮政储蓄银行", "邮政储蓄银行", "邮储银行", "邮储"),
        displayOrder = 7,
    ),
    CITIC(
        id = "bank_citic",
        label = "中信银行",
        bankName = "中信银行",
        channelKey = "citic",
        packageNames = setOf("com.ecitic.bank.mobile"),
        aliases = listOf("中信银行", "中信"),
        displayOrder = 8,
    ),
    SPDB(
        id = "bank_spdb",
        label = "浦发银行",
        bankName = "浦发银行",
        channelKey = "spdb",
        packageNames = setOf("cn.com.spdb.mobilebank.per"),
        aliases = listOf("上海浦东发展银行", "浦发银行", "浦发"),
        displayOrder = 9,
    ),
    CIB(
        id = "bank_cib",
        label = "兴业银行",
        bankName = "兴业银行",
        channelKey = "cib",
        packageNames = setOf("com.cib.cibmb"),
        aliases = listOf("兴业银行", "兴业"),
        displayOrder = 10,
    ),
    CEB(
        id = "bank_ceb",
        label = "光大银行",
        bankName = "中国光大银行",
        channelKey = "ceb",
        packageNames = setOf("com.cebbank.mobile.cemb"),
        aliases = listOf("中国光大银行", "光大银行", "光大"),
        displayOrder = 11,
    ),
    CMBC(
        id = "bank_cmbc",
        label = "民生银行",
        bankName = "中国民生银行",
        channelKey = "cmbc",
        packageNames = setOf("cn.com.cmbc.newmbank"),
        aliases = listOf("中国民生银行", "民生银行", "民生"),
        displayOrder = 12,
    ),
    PINGAN(
        id = "bank_pingan",
        label = "平安银行",
        bankName = "平安银行",
        channelKey = "pingan",
        packageNames = setOf("com.pingan.paces.ccms"),
        aliases = listOf("平安银行", "平安口袋银行"),
        displayOrder = 13,
    ),
    UNIONPAY(
        id = "bank_unionpay",
        label = "云闪付",
        bankName = "云闪付",
        channelKey = "unionpay",
        packageNames = setOf("com.unionpay"),
        aliases = listOf("云闪付", "中国银联", "银联"),
        displayOrder = 14,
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
        displayOrder = 15,
        isSmsCarrier = true,
    ),
    ;

    companion object {
        val orderedEntries: List<BankNotificationApp> = entries.sortedBy { it.displayOrder }
        val defaultEnabledIds: Set<String> = entries.mapTo(LinkedHashSet()) { it.id }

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
                if (app.isSmsCarrier) continue
                if (app.aliases.any(text::contains)) return app
            }
            return null
        }
    }
}
