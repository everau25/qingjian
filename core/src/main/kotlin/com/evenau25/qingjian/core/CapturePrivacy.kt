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

import com.evenau25.qingjian.core.bank.BankNotificationApp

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
        "验证码", "短信验证码", "动态口令", "校验码", "动态码", "确认码", "随机码", "一次性口令",
        "切勿告知", "请勿泄露", "切勿泄露",
        "K宝", "k宝", "K令", "k令", "安全码",
        "安全验证", "身份验证", "指纹验证", "人脸验证", "面容验证", "刷脸验证",
        "刷脸认证", "人脸识别", "实名认证", "绑定银行卡",
        "验证指纹", "验证身份", "确认支付", "确认付款", "立即付款",
    )

    private val biometricPayLabels = listOf("指纹支付", "刷脸支付")
    private val biometricPayPromoRegex = Regex(
        "(?:开通|开启|启用|设置|升级|体验|了解|管理|支持)(?:快捷|免密|微信|支付宝)?(?:指纹支付|刷脸支付)",
    )

    private val sensitiveCvvToken = Regex("(?<![A-Za-z])cvv2?(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val spacedCvvToken = Regex("(?<![A-Za-z])c\\s+v\\s+v(?:\\s*2)?(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val sensitiveOtpEnglish = Regex(
        "(?<![A-Za-z])(?:otp|passcode|verification\\s+code|verify\\s+code|security\\s+code|" +
            "auth(?:entication)?\\s+code|sms\\s+code|login\\s+code|one[-\\s]?time\\s+(?:password|passcode|code))(?![A-Za-z])",
        RegexOption.IGNORE_CASE,
    )
    private val spacedOtpToken = Regex("(?<![A-Za-z])o\\s+t\\s+p(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val debugBankOrSmsPackage = Regex(
        "(?:^|[.])[a-z0-9_]*(?:mms|sms|messaging|messages|bank|unionpay)[a-z0-9_]*(?:[.]|$)",
        RegexOption.IGNORE_CASE,
    )
    private val smsBankHeaderShort = Regex(
        "【(?:(?:农|工|建|中|交|招)行(?:掌银)?|邮储|中信|浦发|兴业|光大|民生|平安口袋银行|广发|华夏|掌上生活|买单吧|发现精彩|云闪付)】",
    )
    private val lineBreaks = Regex("[\\r\\n\\u0085\\u2028\\u2029]+")
    private val inlineWhitespace = Regex("[\\s\\u200B-\\u200D\\uFEFF]+")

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
        page.texts.any(::containsSensitiveLine)

    /**
     * Identifies bank apps and SMS apps for debug-text suppression without blocking
     * `AbcBankPlatformRule` screen OCR recognition inside [sensitive].
     */
    fun isBankOrSmsPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val known = BankNotificationApp.byPackage(pkg)
        if (known != null) return !known.isWalletNotify && !known.isEcommerceNotify
        return debugBankOrSmsPackage.containsMatchIn(pkg)
    }

    /**
     * Defense-in-depth sensitivity check for manual debug recording (`includeSanitizedText`).
     * Suppresses raw debug text for bank/SMS apps, bank SMS headers, sensitive activities,
     * and any sensitive/OTP/auth text lines.
     */
    fun isSensitiveForDebug(
        pkg: String,
        activity: String = "",
        texts: List<String> = emptyList(),
    ): Boolean = isBankOrSmsPackage(pkg) ||
        sensitive(PaymentPage(pkg, 0, activity, texts, editable = false)) ||
        texts.any(::containsBankSmsHeader)

    private fun containsBankSmsHeader(raw: String): Boolean {
        if (raw.isBlank()) return false
        val normalized = normalize(raw)
        return BankNotificationApp.extractGenericSmsBankName(normalized) != null ||
            smsBankHeaderShort.containsMatchIn(normalized)
    }

    private fun containsSensitiveLine(raw: String): Boolean {
        if (raw.isBlank()) return false
        return raw.split(lineBreaks).any { rawLine ->
            if (rawLine.isBlank()) return@any false
            val normalized = normalize(rawLine)
            val folded = inlineWhitespace.replace(normalized, "")
            val withoutBiometricPromo = biometricPayPromoRegex.replace(folded, "")
            sensitiveLabels.any { label ->
                normalized.contains(label) || folded.contains(label)
            } || biometricPayLabels.any { label ->
                withoutBiometricPromo.contains(label)
            } || sensitiveCvvToken.containsMatchIn(normalized) ||
                sensitiveCvvToken.containsMatchIn(folded) ||
                spacedCvvToken.containsMatchIn(normalized) ||
                sensitiveOtpEnglish.containsMatchIn(normalized) ||
                spacedOtpToken.containsMatchIn(normalized)
        }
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
