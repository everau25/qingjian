/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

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
}
