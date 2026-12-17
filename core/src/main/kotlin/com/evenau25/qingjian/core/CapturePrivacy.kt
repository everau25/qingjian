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

/** Applies before pixels are requested, for both automatic capture and accidental shakes. */
object CapturePrivacy {
    private val sensitiveActivity = Regex(
        "password|passwd|pwd|verification|verify|authentication|biometric|fingerprint|faceid|securekeyboard|" +
            "walletcheckpwd|walletverify|walletopenfingerprintpay|safecenter|grantpermissions|" +
            "verifyidentity|zoloz|realidentity|wireless\\.security|ali\\.user\\.mobile|login|forgetpwd|" +
            "bankcard|antispoofing|aips\\.verify|aips\\.risk|jdjr\\.risk|jdcn\\.sdk|jdrhsdk|fido|finger|" +
            "quickpasslock|idcard|facerecognition|faceauth|bindcard|smscode|smsfullpage|facelive|" +
            "ttcjpaysdk\\.ocr|voiceprint|bdturing|paypassword|setpwd|certification|cardmanager|" +
            "fpactivity|yuncong|cloudwalk|esscface|authui|openauth|authentrance|securitylock|" +
            "twoelementauth|supplementarysign|realnameauth|app_pay\\.sign|sdk\\.auth\\.authactivity|" +
            "sdk\\.account|account\\.business|im\\.security|com\\.nt\\.bank|" +
            "passwordactivity|facex|fusion\\.verify|authlogin|authorization|certify|security\\.gesture|" +
            "childlock|widget\\.security|iotauth|passport|paypwd|mtguard",
        RegexOption.IGNORE_CASE,
    )

    private val sensitiveLabels = listOf(
        "密码", "交易密码", "支付密码", "取款密码", "登录密码", "手势密码",
        "验证码", "短信验证码", "动态口令", "K宝", "k宝", "K令", "k令", "安全码",
        "安全验证", "身份验证", "指纹验证", "人脸验证", "面容验证", "刷脸验证",
        "刷脸认证", "人脸识别", "实名认证", "绑定银行卡",
        "指纹支付", "刷脸支付", "验证指纹", "验证身份", "确认支付", "确认付款", "立即付款",
    )

    private val sensitiveCvvToken = Regex("(?<![A-Za-z])cvv2?(?![A-Za-z])", RegexOption.IGNORE_CASE)

    private val systemPackage = Regex(
        "(?:^|[.])(?:inputmethod|keyboard|launcher|permissioncontroller)(?:[.]|$)",
        RegexOption.IGNORE_CASE,
    )

    private val blockedPackages = setOf(
        "com.evenau25.qingjian",
        "com.evenau25.qingjian.debug",
        "com.evenau25.ledger",
        "net.ankio.ledger",
        "com.android.systemui",
        "com.android.settings",
        "android",
    )

    private val readableWithoutTextWechatActivities = setOf(
        "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
        "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI",
    )

    fun isSensitiveActivity(activity: String): Boolean =
        activity.isNotBlank() && sensitiveActivity.containsMatchIn(activity)

    fun sensitive(page: PaymentPage): Boolean = page.editable || isSensitiveActivity(page.activity) ||
        page.texts.any { text ->
            sensitiveLabels.any(text::contains) || sensitiveCvvToken.containsMatchIn(text)
        }

    fun manualAllowed(page: PaymentPage): Boolean {
        if (!manualPackageAllowed(page.packageName) || sensitive(page)) return false
        // A genuinely unreadable shared container can also be an authentication screen.
        // Only established read-only bill activities can be explicitly shaken with no text.
        return page.texts.any(String::isNotBlank) ||
            (page.packageName == PaymentApps.WECHAT && page.activity in readableWithoutTextWechatActivities)
    }

    /** Explicit user capture is application-independent; self, system and input surfaces stay excluded. */
    fun manualPackageAllowed(pkg: String?): Boolean = !pkg.isNullOrBlank() && pkg.contains('.') &&
        pkg !in blockedPackages &&
        !systemPackage.containsMatchIn(pkg)
}
