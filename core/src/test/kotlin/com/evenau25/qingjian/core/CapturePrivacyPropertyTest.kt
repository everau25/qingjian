/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.platforms.ActivityRole
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import org.junit.Test

class CapturePrivacyPropertyTest {

    private val allSensitiveActivities: List<String> = listOf(
        "com.tencent.mm.plugin.wallet.pwd.ui.WalletCheckPwdUI",
        "com.tencent.mm.plugin.wallet.ui.WalletVerifyCodeUI",
        "com.tencent.mm.plugin.wallet.ui.WalletOpenFingerprintPayUI",
        "com.tencent.mm.plugin.wallet.ui.WalletPasswordSettingUI",
        "com.alipay.mobile.verifyidentity.ui.VerifyIdentityActivity",
        "com.alipay.zoloz.toyger.face.ToygerActivity",
        "com.alipay.android.phone.realidentity.RealIdentityActivity",
        "com.alipay.facex.FaceXActivity",
        "com.alipay.fusion.verify.FusionVerifyActivity",
        "com.taobao.wireless.security.SecurityActivity",
        "com.ali.user.mobile.login.ui.UserLoginActivity",
        "com.taobao.login4android.activity.LoginActivity",
        "com.taobao.forgetpwd.ForgetPwdActivity",
        "com.sankuai.meituan.mtguard.MtGuardActivity",
        "com.sankuai.meituan.passport.PassportActivity",
        "com.sankuai.meituan.paypwd.PayPwdActivity",
        "com.sankuai.meituan.security.gesture.GestureLockActivity",
        "com.xunmeng.pinduoduo.app_pay.sign.SignActivity",
        "com.xunmeng.pinduoduo.wallet.common.auth.AuthUIActivity",
        "com.xunmeng.pinduoduo.wallet.common.fingerprint.FingerprintActivity",
        "com.jd.lib.jdjr.risk.RiskVerifyActivity",
        "com.jd.lib.jdcn.sdk.VerifyActivity",
        "com.jd.lib.jdrhsdk.AuthActivity",
        "com.jd.lib.fido.FidoAuthActivity",
        "com.jd.lib.faceid.FaceIdActivity",
        "com.ss.android.ugc.aweme.ttcjpaysdk.ocr.BankCardOcrActivity",
        "com.ss.android.ugc.aweme.bdturing.VerifyActivity",
        "com.ss.android.ugc.aweme.sdk.auth.AuthActivity",
        "com.ss.android.ugc.aweme.sdk.account.AccountActivity",
        "com.ss.android.ugc.aweme.account.business.LoginActivity",
        "com.ss.android.ugc.aweme.im.security.SecurityActivity",
        "com.android.bankabc.safecenter.SafeCenterActivity",
        "com.android.bankabc.bankcard.BindCardActivity",
        "com.android.bankabc.aips.verify.AipsVerifyActivity",
        "com.android.bankabc.aips.risk.AipsRiskActivity",
        "com.android.bankabc.antispoofing.FaceLiveActivity",
        "com.android.bankabc.yuncong.CloudWalkFaceActivity",
        "com.android.bankabc.esscface.EsscFaceActivity",
        "com.android.bankabc.voiceprint.VoicePrintActivity",
        "com.android.bankabc.twoelementauth.TwoElementAuthActivity",
        "com.android.bankabc.supplementarysign.SupplementarySignActivity",
        "com.android.bankabc.realnameauth.RealNameAuthActivity",
        "com.nt.bank.SecureKeyboardActivity",
        "com.example.pay.PasswordActivity",
        "com.example.pay.PasswdInputActivity",
        "com.example.pay.PayPasswordActivity",
        "com.example.pay.SetPwdActivity",
        "com.example.pay.VerificationCodeActivity",
        "com.example.pay.AuthenticationActivity",
        "com.example.pay.BiometricPromptActivity",
        "com.example.pay.GrantPermissionsActivity",
        "com.example.pay.QuickPassLockActivity",
        "com.example.pay.IdCardScanActivity",
        "com.example.pay.FaceRecognitionActivity",
        "com.example.pay.FaceAuthActivity",
        "com.example.pay.SmsCodeActivity",
        "com.example.pay.SmsFullPageActivity",
        "com.example.pay.CertificationActivity",
        "com.example.pay.CardManagerActivity",
        "com.example.pay.FpActivity",
        "com.example.pay.OpenAuthActivity",
        "com.example.pay.AuthEntranceActivity",
        "com.example.pay.SecurityLockActivity",
        "com.example.pay.AuthLoginActivity",
        "com.example.pay.AuthorizationActivity",
        "com.example.pay.CertifyActivity",
        "com.example.pay.ChildLockActivity",
        "com.example.pay.widget.security.SecurityWidgetActivity",
        "com.example.pay.IotAuthActivity",
    )

    private val allSensitiveLabels: List<String> = listOf(
        "密码", "交易密码", "支付密码", "取款密码", "登录密码", "手势密码",
        "验证码", "短信验证码", "动态口令", "K宝", "k宝", "K令", "k令", "安全码", "CVV", "cvv",
        "安全验证", "身份验证", "指纹验证", "人脸验证", "面容验证", "刷脸验证",
        "刷脸认证", "人脸识别", "实名认证", "绑定银行卡",
        "指纹支付", "刷脸支付", "验证指纹", "验证身份", "确认支付", "确认付款", "立即付款",
    )

    @Test
    fun `BUG-CORE-05 sensitive activity always blocks detection diagnostics manual capture and auto-probe`() = runBugProperty(
        bugId = "BUG-CORE-05",
        testName = "sensitive_activity_blocks_all_pipelines",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.paymentApp(),
            Arb.element(allSensitiveActivities),
            SyntheticArbs.realisticBillCents(),
        ) { app, act, cents ->
            CapturePrivacy.isSensitiveActivity(act).shouldBeTrue()
            PaymentActivityRegistry.isAutoProbeActivity(app.packageName, act).shouldBeFalse()
            PaymentActivityRegistry.isPostCashierResultActivity(app.packageName, act).shouldBeFalse()
            PaymentActivityRegistry.classifyActivity(app.packageName, act) shouldBe ActivityRole.SENSITIVE

            val page = PaymentPage(
                packageName = app.packageName,
                windowId = 1,
                activity = act,
                texts = listOf("支付成功", "¥${Money.format(cents)}", "完成"),
                editable = false,
            )
            CapturePrivacy.sensitive(page).shouldBeTrue()
            CapturePrivacy.manualAllowed(page).shouldBeFalse()
            PaymentPageDetector.detect(page, recentCashierTransition = true).shouldBeNull()

            val diag = PaymentPageDetector.diagnose(page, recentCashierTransition = true)
            diag.match.shouldBeNull()
            diag.reason shouldBe "sensitive"
            diag.signals.shouldBeNull()
        }
    }

    @Test
    fun `BUG-CORE-05 sensitive label or editable surface blocks valid payment pages with null signals`() = runBugProperty(
        bugId = "BUG-CORE-05",
        testName = "sensitive_label_or_editable_blocks_valid_page",
    ) { config ->
        checkAll(
            config,
            Arb.element(allSensitiveLabels),
            SyntheticArbs.realisticBillCents(),
            Arb.int(0..3),
        ) { label, cents, insertIdx ->
            val base = mutableListOf("支付成功", "¥${Money.format(cents)}", "完成")
            base.add(insertIdx.coerceIn(0, base.size), "请完成$label")

            val labelPage = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 2,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = base,
                editable = false,
            )
            CapturePrivacy.sensitive(labelPage).shouldBeTrue()
            CapturePrivacy.manualAllowed(labelPage).shouldBeFalse()
            val labelDiag = PaymentPageDetector.diagnose(labelPage)
            labelDiag.match.shouldBeNull()
            labelDiag.reason shouldBe "sensitive"
            labelDiag.signals.shouldBeNull()

            val editablePage = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 3,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = listOf("支付成功", "¥${Money.format(cents)}", "完成"),
                editable = true,
            )
            CapturePrivacy.sensitive(editablePage).shouldBeTrue()
            CapturePrivacy.manualAllowed(editablePage).shouldBeFalse()
            val editDiag = PaymentPageDetector.diagnose(editablePage)
            editDiag.match.shouldBeNull()
            editDiag.reason shouldBe "sensitive"
            editDiag.signals.shouldBeNull()
        }
    }

    @Test
    fun `BUG-CORE-05 self packages system packages and dotless packages are always disallowed for manual capture`() = runBugProperty(
        bugId = "BUG-CORE-05",
        testName = "blocked_packages_never_allowed",
    ) { config ->
        val blocked = Arb.of(
            "",
            "   ",
            "nodotpackage",
            "android",
            "com.evenau25.qingjian",
            "com.evenau25.qingjian.debug",
            "com.evenau25.ledger",
            "net.ankio.ledger",
            "com.android.systemui",
            "com.android.settings",
            "com.google.android.inputmethod.latin",
            "com.sohu.inputmethod.sogou",
            "com.example.keyboard.app",
            "com.oplus.launcher",
            "com.google.android.permissioncontroller",
        )
        checkAll(config, blocked) { pkg ->
            CapturePrivacy.manualPackageAllowed(pkg).shouldBeFalse()
            val page = PaymentPage(
                packageName = pkg,
                windowId = 1,
                activity = "com.example.AnyActivity",
                texts = listOf("支付成功", "¥12.34"),
            )
            CapturePrivacy.manualAllowed(page).shouldBeFalse()
        }
        CapturePrivacy.manualPackageAllowed(null).shouldBeFalse()

        // Empty texts rejected on arbitrary activities, allowed only on read-only WeChat bill hosts.
        val emptyOther = PaymentPage(PaymentApps.ALIPAY, 1, "com.alipay.android.msp.ui.views.MspContainerActivity", emptyList())
        CapturePrivacy.manualAllowed(emptyOther).shouldBeFalse()
        val emptyWechatBill = PaymentPage(PaymentApps.WECHAT, 1, PaymentActivityRegistry.WECHAT_REMITTANCE_DETAIL, emptyList())
        CapturePrivacy.manualAllowed(emptyWechatBill).shouldBeTrue()
    }

    @Test
    fun `BUG-003 sensitive normalizes NFKC and folds inline spaces without merging unrelated lines`() = runBugProperty(
        bugId = "BUG-003",
        testName = "nfkc_and_inline_space_folding_no_cross_line_false_positive",
    ) { config ->
        val obfuscatedSensitiveLines = Arb.element(
            "请 输 入 支 付 密 码",
            "密\u3000码",
            "验\t证\u00A0码：123456",
            "请输入 ＣＶＶ",
            "请输入 Ｃ Ｖ Ｖ ２",
            "Enter C V V 2 here",
            "Ｋ\u3000宝校验",
            "ｋ 令动态口令",
            "确 认 付 款 ¥99.00",
            "身\u200B份 验 证",
        )
        checkAll(config, obfuscatedSensitiveLines) { line ->
            val sensitivePage = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 10,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = listOf("支付成功", "¥12.34", line),
                editable = false,
            )
            CapturePrivacy.sensitive(sensitivePage).shouldBeTrue()
            CapturePrivacy.manualAllowed(sensitivePage).shouldBeFalse()
        }
        val safeCrossLineCases = Arb.element(
            listOf("收款确认\n付款方：张三", "¥28.00", "完成"),
            listOf("确认", "付款成功", "¥28.00"),
            listOf("安全\n码头咖啡", "支付成功", "¥19.90"),
            listOf("密\r\n码头咖啡", "交易成功", "¥35.00"),
            listOf("Pacific VV Cafe", "支付成功", "¥38.00"),
            listOf("Enter C\nV V here", "支付成功", "¥15.00"),
        )
        checkAll(config, safeCrossLineCases) { texts ->
            val benignPage = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 11,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = texts,
                editable = false,
            )
            CapturePrivacy.sensitive(benignPage).shouldBeFalse()
        }
    }

    @Test
    fun `REG-13 CapturePrivacy detects CN and EN OTP lines and bank or SMS debug pages without breaking ABC Bank capture`() = runBugProperty(
        bugId = "REG-13",
        testName = "otp_lines_and_bank_sms_debug_sensitivity",
        iterations = 40,
    ) { config ->
        val otpLines = Arb.element(
            "您的动态验证码为 483920",
            "短信校验码：654321",
            "校 验 码 8821",
            "动 态 码：123456",
            "确认码 9182",
            "一次性口令 445566",
            "切勿告知他人",
            "请勿泄露给他人",
            "Your verification code is 483920",
            "OTP: 654321",
            "Enter O T P 123456",
            "One-Time Password: 998877",
            "Security Code: 8821",
            "SMS Code 4455",
            "Passcode is 123456",
        )
        val bankOrSmsPkgs = Arb.element(
            BankNotificationApp.orderedEntries
                .filterNot { it.isWalletNotify || it.isEcommerceNotify }
                .flatMap { it.packageNames } +
                listOf("com.samsung.android.messaging", "com.miui.mms", "com.njcb.mbank", "com.example.bank"),
        )
        val nonBankPaymentPkgs = Arb.element(
            PaymentApps.allPackageNames.filterNot { it == PaymentApps.ABC_BANK },
        )
        checkAll(config, otpLines, bankOrSmsPkgs, nonBankPaymentPkgs) { otpLine, bankOrSmsPkg, paymentPkg ->
            // 1. OTP lines are sensitive on any package (both capture & debug).
            val otpPage = PaymentPage(paymentPkg, 20, "com.example.ResultActivity", listOf("支付中", otpLine), editable = false)
            CapturePrivacy.sensitive(otpPage).shouldBeTrue()
            CapturePrivacy.isSensitiveForDebug(paymentPkg, "com.example.ResultActivity", otpPage.texts).shouldBeTrue()

            // 2. Bank & SMS packages are always sensitive for debug text.
            CapturePrivacy.isBankOrSmsPackage(bankOrSmsPkg).shouldBeTrue()
            CapturePrivacy.isSensitiveForDebug(bankOrSmsPkg, "", listOf("消费16.99元")).shouldBeTrue()

            // 3. Non-bank payment packages are NOT bank/SMS packages and keep benign debug info intact.
            CapturePrivacy.isBankOrSmsPackage(paymentPkg).shouldBeFalse()
            val benignTexts = listOf(
                "支付成功 ¥16.99",
                "支付方式 中国农业银行信用卡(1375)",
                "hotspot photo prototype",
                "Enter O\nT P here",
            )
            CapturePrivacy.sensitive(PaymentPage(paymentPkg, 21, "com.example.ResultActivity", benignTexts, editable = false)).shouldBeFalse()
            CapturePrivacy.isSensitiveForDebug(paymentPkg, "com.example.ResultActivity", benignTexts).shouldBeFalse()
        }

        // 4. Bank SMS bracket signatures trigger debug sensitivity even with an unknown package.
        for (headerLine in listOf("【招商银行】消费16.99元", "【南京银行】入账88.00元", "【农行】消费10元", "【云闪付】消费5元")) {
            CapturePrivacy.isSensitiveForDebug("com.unknown.oemapp", "", listOf(headerLine)).shouldBeTrue()
        }

        // 5. CRITICAL non-regression: ABC Bank non-sensitive receipt MUST remain capturable by AbcBankPlatformRule
        //    (CapturePrivacy.sensitive == false) while still suppressed for debug text (isSensitiveForDebug == true)!
        val abcReceipt = PaymentPage(
            packageName = PaymentApps.ABC_BANK,
            windowId = 22,
            activity = "com.android.bankabc.WebViewActivity",
            texts = listOf("转账成功", "¥88.00", "收款方：星河咖啡"),
            editable = false,
        )
        CapturePrivacy.sensitive(abcReceipt).shouldBeFalse()
        CapturePrivacy.isSensitiveForDebug(abcReceipt.packageName, abcReceipt.activity, abcReceipt.texts).shouldBeTrue()
    }
}
