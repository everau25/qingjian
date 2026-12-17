/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.platforms.ActivityRole
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import org.junit.Test

class PaymentActivityRegistryPropertyTest {

    private val curatedActivities: List<String> = listOf(
        // WeChat
        PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
        PaymentActivityRegistry.WECHAT_LITE_RESULT,
        PaymentActivityRegistry.WECHAT_LITE_OPAQUE_RESULT,
        PaymentActivityRegistry.WECHAT_REMITTANCE_DETAIL,
        "com.tencent.mm.plugin.remittance.ui.RemittanceResultNewUI",
        "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI",
        "com.tencent.mm.plugin.collect.ui.CollectMainUI",
        "com.tencent.mm.plugin.collect.ui.CollectBillUI",
        "com.tencent.mm.plugin.collect.ui.CollectBillDetailUI",
        "com.tencent.mm.ui.LauncherUI",
        "com.tencent.mm.ui.chatting.ChattingUI",
        "com.tencent.mm.plugin.wallet.pwd.ui.WalletCheckPwdUI",
        // Alipay
        "com.alipay.android.msp.ui.views.MspContainerActivity",
        "com.alipay.android.phone.businesscommon.ucdp.nfc.activity.NResPageActivity",
        "com.alipay.mobile.payee.ui.PayeeQRActivity",
        "com.alipay.mobile.payee.ui.PayeeQRPayerPayResultActivity",
        "com.alipay.mobile.payee.ui.PayeeQRPayFormActivity",
        "com.alipay.mobile.payee.ui.PayeeRecordDetailActivity",
        "com.alipay.mobile.quinox.LauncherActivity",
        "com.alipay.mobile.bill.list.ui.BillListActivity",
        "com.alipay.mobile.verifyidentity.ui.VerifyIdentityActivity",
        // Taobao
        "com.taobao.themis.container.app.TMSActivity",
        "com.alibaba.triver.container.TriverMainActivity",
        "com.taobao.tao.TBMainActivity",
        "com.taobao.android.cash.activity.TMGAppCashierActivity",
        "com.taobao.tao.order.detail.TBOrderDetailActivity",
        "com.taobao.tao.order.TBWaitPayActivity",
        // Meituan / Waimai / Dianping
        "com.sankuai.meituan.MainActivity",
        "com.sankuai.meituan.takeoutnew.ui.page.boot.TakeoutMainActivity",
        "com.sankuai.waimai.store.goods.list.FoodPoiActivity",
        "com.dianping.v1.DianpingMainActivity",
        "com.dianping.v1.ShopDetailActivity",
        "com.dianping.v1.ReviewActivity",
        "com.meituan.android.pay.cashier.MTCashierActivity",
        "com.meituan.android.pay.PayResultActivity",
        "com.meituan.android.mrn.container.MRNBaseActivity",
        "com.sankuai.titans.TitansWebViewActivity",
        "com.sankuai.meituan.OrderListActivity",
        "com.sankuai.meituan.mtguard.MtGuardActivity",
        // PDD / JD / Douyin / Douyin Mall / ABC
        "com.xunmeng.pinduoduo.app_pay.core.PayActivity",
        "com.xunmeng.pinduoduo.wxapi.WXPayEntryActivity",
        "com.xunmeng.pinduoduo.app_pay.sign.SignActivity",
        "com.jd.lib.cashier.complete.CashierActivity",
        "com.jingdong.app.mall.wxapi.WXPayEntryActivity",
        "com.jingdong.app.mall.order.MyOrderDetailActivity",
        "com.android.ttcjpaysdk.CashierActivity",
        "com.ss.android.ugc.aweme.wxapi.WXPayEntryActivity",
        "com.ss.android.ugc.livelite.wxapi.WXPayEntryActivity",
        "com.bytedance.ttcjpaysdk.CJSKMPayeeActivity",
        "com.android.bankabc.WebViewActivity",
        "com.unionpay.UPPayWapActivity",
        "com.unionpay.UPActivityPaymentQrCodeIn",
        "com.unionpay.UPActivityScanOrderDetail",
        "com.alipay.sdk.app.H5PayActivity",
        "",
    )

    @Test
    fun `BUG-CORE-06 registry covers all 11 apps with pairwise disjoint packages`() {
        PaymentApp.entries shouldHaveSize 11
        PaymentPlatformRegistry.allRules shouldHaveSize 11
        PaymentPlatformRegistry.allPackageNames() shouldBe PaymentApps.allPackageNames
        PaymentPlatformRegistry.allRules.map { it.app.packageName }.distinct() shouldHaveSize 11
        PaymentPlatformRegistry.allRules.map { it.app }.distinct() shouldHaveSize 11
        PaymentPlatformRegistry.allRules.forEach { rule ->
            PaymentPlatformRegistry.ruleFor(rule.app.packageName) shouldBe rule
            PaymentPlatformRegistry.ruleFor(rule.app) shouldBe rule
            PaymentApps.supported(rule.app.packageName).shouldBeTrue()
        }
    }

    @Test
    fun `BUG-CORE-06 subset and disjointness invariants hold for all 11 apps and unsupported packages`() = runBugProperty(
        bugId = "BUG-CORE-06",
        testName = "activity_classification_subset_and_disjointness",
    ) { config ->
        val packagesArb = Arb.element(
            PaymentApps.allPackageNames.toList() + listOf("com.example.unknown", "com.evenau25.qingjian", ""),
        )
        val activityArb = Arb.element(curatedActivities)

        checkAll(config, packagesArb, activityArb) { pkg, act ->
            val supported = PaymentApps.supported(pkg)
            val sensitive = CapturePrivacy.isSensitiveActivity(act)
            val history = PaymentActivityRegistry.isHistoryActivity(act)
            val eligible = PaymentActivityRegistry.isEligibleActivity(pkg, act)
            val autoProbe = PaymentActivityRegistry.isAutoProbeActivity(pkg, act)
            val postCashier = PaymentActivityRegistry.isPostCashierResultActivity(pkg, act)

            if (autoProbe) {
                eligible.shouldBeTrue()
                sensitive.shouldBeFalse()
                supported.shouldBeTrue()
            }
            if (postCashier) {
                eligible.shouldBeTrue()
                autoProbe.shouldBeFalse()
                sensitive.shouldBeFalse()
                history.shouldBeFalse()
                supported.shouldBeTrue()
            }
            if (!supported) {
                eligible.shouldBeFalse()
                autoProbe.shouldBeFalse()
                postCashier.shouldBeFalse()
                PaymentActivityRegistry.classifyActivity(pkg, act) shouldBe ActivityRole.IGNORE
            }
        }
    }

    @Test
    fun `BUG-CORE-06 Taobao Meituan Waimai and Dianping obey zero-idle-probe redline`() = runBugProperty(
        bugId = "BUG-CORE-06",
        testName = "taobao_and_meituan_family_zero_idle_probe",
    ) { config ->
        val taobaoPostCashier = Arb.of(
            "com.taobao.themis.container.app.TMSActivity",
            "com.taobao.themis.open.TMSOpenActivity",
            "com.alibaba.triver.container.TriverMainActivity",
            "com.taobao.tao.TBMainActivity",
            "com.taobao.tao.tbmainfragment.TBMainActivity",
        )
        checkAll(config, taobaoPostCashier) { act ->
            PaymentActivityRegistry.supportsPostCashierWindow(PaymentApps.TAOBAO).shouldBeTrue()
            PaymentActivityRegistry.isPostCashierResultActivity(PaymentApps.TAOBAO, act).shouldBeTrue()
            PaymentActivityRegistry.isAutoProbeActivity(PaymentApps.TAOBAO, act).shouldBeFalse()
            PaymentActivityRegistry.classifyActivity(PaymentApps.TAOBAO, act) shouldBe ActivityRole.POST_CASHIER_RESULT
        }

        val meituanFamilyPkgs = Arb.of(PaymentApps.MEITUAN, PaymentApps.MEITUAN_WAIMAI, PaymentApps.DIANPING)
        val browsingActs = Arb.of(
            "com.sankuai.meituan.MainActivity",
            "com.sankuai.meituan.HomeActivity",
            "com.sankuai.meituan.takeoutnew.TakeoutMainActivity",
            "com.sankuai.waimai.WaimaiMainActivity",
            "com.sankuai.waimai.FoodPoiActivity",
            "com.sankuai.waimai.RestaurantActivity",
            "com.dianping.v1.DianpingMainActivity",
            "com.dianping.v1.ShopDetailActivity",
            "com.dianping.v1.ReviewActivity",
            "com.dianping.v1.CommentActivity",
            "com.dianping.v1.SearchActivity",
            "com.sankuai.meituan.MenuActivity",
        )
        checkAll(config, meituanFamilyPkgs, browsingActs) { pkg, act ->
            PaymentActivityRegistry.supportsPostCashierWindow(pkg).shouldBeTrue()
            PaymentActivityRegistry.classifyActivity(pkg, act) shouldBe ActivityRole.IGNORE
            PaymentActivityRegistry.isEligibleActivity(pkg, act).shouldBeFalse()
            PaymentActivityRegistry.isAutoProbeActivity(pkg, act).shouldBeFalse()
            PaymentActivityRegistry.isPostCashierResultActivity(pkg, act).shouldBeFalse()
        }
    }

    @Test
    fun `BUG-CORE-06 Alipay payer exclusion WeChat CollectBill exclusion and shared third-party SDKs`() = runBugProperty(
        bugId = "BUG-CORE-06",
        testName = "alipay_payer_exclusion_and_shared_sdks",
    ) { config ->
        val alipayPayerActs = Arb.of(
            "com.alipay.mobile.payee.ui.PayeeQRPayerPayResultActivity",
            "com.alipay.mobile.payee.ui.PayeeQRPayFormActivity",
            "com.alipay.mobile.payee.ui.PayerConfirmActivity",
            "com.alipay.mobile.payee.ui.PAYER_RESULT_UI",
            "com.alipay.mobile.payee.ui.PayeeRecordDetailActivity",
            "com.alipay.mobile.payee.ui.PayeeBillListActivity",
        )
        checkAll(config, alipayPayerActs) { act ->
            PaymentActivityRegistry.isQrReceiveActivity(PaymentApps.ALIPAY, act).shouldBeFalse()
        }
        PaymentActivityRegistry.isQrReceiveActivity(PaymentApps.ALIPAY, "com.alipay.mobile.payee.ui.PayeeQRActivity")
            .shouldBeTrue()

        // WeChat CollectBill / RecordDetail never classified as live QR receive.
        PaymentActivityRegistry.isQrReceiveActivity(PaymentApps.WECHAT, "com.tencent.mm.plugin.collect.ui.CollectBillUI")
            .shouldBeFalse()
        PaymentActivityRegistry.isEligibleActivity(PaymentApps.WECHAT, "com.tencent.mm.plugin.collect.ui.CollectBillUI")
            .shouldBeFalse()
        PaymentActivityRegistry.isQrReceiveActivity(PaymentApps.WECHAT, "com.tencent.mm.plugin.collect.ui.CollectMainUI")
            .shouldBeTrue()

        // Shared MSP / UnionPay SDKs across PDD, JD, Douyin, Douyin Mall
        val ecommercePkgs = Arb.of(PaymentApps.PINDUODUO, PaymentApps.JD, PaymentApps.DOUYIN, PaymentApps.DOUYIN_MALL)
        val sharedSdks = Arb.of(
            "com.alipay.android.msp.ui.views.MspContainerActivity",
            "com.alipay.sdk.app.H5PayActivity",
            "com.unionpay.UPPayWapActivity",
        )
        checkAll(config, ecommercePkgs, sharedSdks) { pkg, sdk ->
            PaymentActivityRegistry.isEligibleActivity(pkg, sdk).shouldBeTrue()
            PaymentActivityRegistry.isAutoProbeActivity(pkg, sdk).shouldBeTrue()
        }

        // Douyin Mall livelite WXPayEntryActivity
        PaymentActivityRegistry.isEligibleActivity(
            PaymentApps.DOUYIN_MALL,
            "com.ss.android.ugc.livelite.wxapi.WXPayEntryActivity",
        ).shouldBeTrue()
        PaymentActivityRegistry.isAutoProbeActivity(
            PaymentApps.DOUYIN_MALL,
            "com.ss.android.ugc.livelite.wxapi.WXPayEntryActivity",
        ).shouldBeTrue()
    }
}
