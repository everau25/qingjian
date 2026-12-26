/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.stringPattern
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

/**
 * SSOT regression and property-based tests for Stage 2 (P1-4):
 * verifies all payment platform metadata is owned by `PaymentPlatformRule` and derived cleanly
 * by `PaymentPlatformRegistry` with 100% parity against legacy hardcoded consumer tables.
 */
class PlatformMetadataSsotPropertyTest {

    private val expectedClassPrefixToPackage: List<Pair<String, String>> = listOf(
        "com.tencent.mm." to PaymentApps.WECHAT,
        "com.alipay." to PaymentApps.ALIPAY,
        "${PaymentApps.ALIPAY}." to PaymentApps.ALIPAY,
        "com.flybird." to PaymentApps.ALIPAY,
        "com.taobao." to PaymentApps.TAOBAO,
        "com.alibaba.android.ultron." to PaymentApps.TAOBAO,
        "com.alibaba.triver." to PaymentApps.TAOBAO,
        "com.sankuai.meituan.takeoutnew." to PaymentApps.MEITUAN_WAIMAI,
        "com.sankuai.meituan." to PaymentApps.MEITUAN,
        "com.meituan." to PaymentApps.MEITUAN,
        "com.dianping." to PaymentApps.DIANPING,
        "com.xunmeng.pinduoduo." to PaymentApps.PINDUODUO,
        "com.jingdong." to PaymentApps.JD,
        "com.jd." to PaymentApps.JD,
        "com.jdt.dcep." to PaymentApps.JD,
        "com.wangyin.payment.jdpaysdk." to PaymentApps.JD,
        "com.ss.android.ugc.livelite." to PaymentApps.DOUYIN_MALL,
        "com.ss.android.commerce.chatbuy." to PaymentApps.DOUYIN_MALL,
        "com.ss.android.ugc.aweme." to PaymentApps.DOUYIN,
        "com.android.ttcjpaysdk." to PaymentApps.DOUYIN,
        "com.bytedance.ttcjpaysdk." to PaymentApps.DOUYIN,
        "com.bytedance.android.shopping." to PaymentApps.DOUYIN,
        "com.bytedance.android.anniex." to PaymentApps.DOUYIN,
        "com.bytedance.ies.bullet." to PaymentApps.DOUYIN,
        "com.android.bankabc." to PaymentApps.ABC_BANK,
        "com.abchina." to PaymentApps.ABC_BANK,
        "com.umap.allinone." to PaymentApps.ABC_BANK,
        "abc.feinno." to PaymentApps.ABC_BANK,
        "com.unionpay." to PaymentApps.ABC_BANK,
    )

    private val expectedWakeActivityTokens: Set<String> = setOf(
        "*Remittance*", "*UIPageFragment*", "*Wallet*", "*WxaLite*", "*Collect*", "*Offline*",
        "*CoinPurse*", "*OrderInfo*", "*Busi*", "*Msp*", "*.msp.*", "*FlyBird*", "*FBAppWindow*",
        "*Cash*", "*Cashier*", "*H5Activity*", "*H5Trans*", "*Pay*", "*wxpay*", "*Osp*",
        "*OnsitePay*", "*OfflinePay*", "*OPSuccess*", "*NResPage*", "*Nfc*", "*NFC*", "*nfc*",
        "*XRiver*", "*nebulax*", "*SchemeLauncher*", "*Transfer*", "*Payee*", "*WebView*",
        "*WebOffLine*", "*WebActivity*", "*Nebula*", "*Qr*", "*QR*", "*Buy*", "*Ultron*", "*Weex*",
        "*NewPage*", "*Lego*", "*Counter*", "*Dcep*", "*MixPay*", "*CJPay*", "*DyPay*", "*Fkm*",
        "*Skm*", "*BuyNow*", "*ChatBuy*", "*AnnieX*", "*Bullet*", "*UPPay*", "*UPActivity*",
        "*UnionPay*", "*LiteProcess*", "*OrderConfirm*", "*WMMP*", "*WMOrderDetail*",
    )

    private val forbiddenWakeSubstrings: List<String> = listOf(
        "*:S",
        "grep",
        "LauncherUI",
        "Chatting",
        "TBMain",
        "TMS",
        "themis",
        "MainActivity",
        "HomeActivity",
        "FeedActivity",
        "WaimaiHome",
        "RestaurantActivity",
        "PoiDetail",
        "ShopMenu",
        "GoodsDetail",
        "FoodMenu",
        "CommentList",
        "ReviewList",
        "DianpingHome",
    )

    @Test
    fun `P1-4 every PaymentApp has a registered rule with valid scope and exact derived sets`() {
        PaymentPlatformRegistry.allRules shouldHaveSize PaymentApp.entries.size
        PaymentApp.entries.forEach { app ->
            val rule = PaymentPlatformRegistry.ruleFor(app)
            rule.app shouldBe app
            PaymentPlatformRegistry.ruleFor(app.packageName) shouldBe rule
            rule.identityScope shouldBe app.providerKey
            TransactionIdentities.validScope(rule.identityScope).shouldBeTrue()
            rule.inferredClassPrefixes.isNotEmpty().shouldBeTrue()
            rule.inferredClassPrefixes.forEach { prefix ->
                prefix.endsWith(".").shouldBeTrue()
            }
        }

        PaymentPlatformRegistry.externalWalletProviders shouldBe setOf("wechat", "alipay")
        CrossAppDedupCoordinator.EXTERNAL_WALLET_PROVIDERS shouldBe PaymentPlatformRegistry.externalWalletProviders

        PaymentPlatformRegistry.postCashierDedupProviders shouldBe setOf(
            "meituan",
            "meituan_waimai",
            "dianping",
            "taobao",
            "pinduoduo",
            "jd",
            "douyin",
        )
        CrossAppDedupCoordinator.POST_CASHIER_MERCHANT_PROVIDERS shouldBe
            PaymentPlatformRegistry.postCashierDedupProviders

        PaymentPlatformRegistry.ecommercePackages shouldBe setOf(
            PaymentApps.TAOBAO,
            PaymentApps.MEITUAN,
            PaymentApps.MEITUAN_WAIMAI,
            PaymentApps.DIANPING,
            PaymentApps.PINDUODUO,
            PaymentApps.JD,
            PaymentApps.DOUYIN,
            PaymentApps.DOUYIN_MALL,
        )

        PaymentPlatformRegistry.meituanFamilyPackages shouldBe setOf(
            PaymentApps.MEITUAN,
            PaymentApps.MEITUAN_WAIMAI,
            PaymentApps.DIANPING,
        )

        PaymentPlatformRegistry.knownProviderScopes shouldBe setOf(
            "alipay",
            "wechat",
            "taobao",
            "meituan",
            "meituan_waimai",
            "dianping",
            "pinduoduo",
            "jd",
            "douyin",
            "abc_bank",
        )
        PaymentPlatformRegistry.knownProviderScopes.forEach { scope ->
            TransactionIdentities.validScope(scope).shouldBeTrue()
        }
        TransactionIdentities.validScope("unknown_wallet").shouldBeFalse()
    }

    @Test
    fun `P1-4 inferPackageForClass preserves every SDK prefix and longest-prefix specificity`() = runBugProperty(
        bugId = "P1-4",
        testName = "infer_package_for_class_specificity_and_completeness",
    ) { config ->
        val suffixArb = Arb.stringPattern("[a-z]{1,8}\\.[A-Z][a-zA-Z0-9]{1,12}Activity")
            .withEdgecases("Foo", "ui.PayActivity", "cashier.MTCashierActivity", "OrderResultActivity")
        val prefixEntryArb = Arb.element(expectedClassPrefixToPackage)

        // Exhaustively verify every single registered prefix maps identically.
        expectedClassPrefixToPackage.forEach { (prefix, expectedPkg) ->
            withClue("Prefix $prefix must map to $expectedPkg") {
                PaymentPlatformRegistry.inferPackageForClass("${prefix}SampleActivity") shouldBe expectedPkg
            }
        }

        // Exact specificity regressions: longer prefix MUST win over shorter prefix.
        PaymentPlatformRegistry.inferPackageForClass("com.sankuai.meituan.takeoutnew.Foo") shouldBe
            PaymentApps.MEITUAN_WAIMAI
        PaymentPlatformRegistry.inferPackageForClass("com.sankuai.meituan.Foo") shouldBe
            PaymentApps.MEITUAN
        PaymentPlatformRegistry.inferPackageForClass("com.ss.android.commerce.chatbuy.Foo") shouldBe
            PaymentApps.DOUYIN_MALL
        PaymentPlatformRegistry.inferPackageForClass("com.ss.android.ugc.livelite.Foo") shouldBe
            PaymentApps.DOUYIN_MALL
        PaymentPlatformRegistry.inferPackageForClass("com.ss.android.ugc.aweme.Foo") shouldBe
            PaymentApps.DOUYIN

        checkAll(config, prefixEntryArb, suffixArb) { (prefix, expectedPkg), suffix ->
            val safeSuffix = if (prefix == "com.sankuai.meituan." && suffix.startsWith("takeoutnew.")) {
                "pay.$suffix"
            } else {
                suffix
            }
            PaymentPlatformRegistry.inferPackageForClass("$prefix$safeSuffix") shouldBe expectedPkg

            // Specifically verify takeoutnew under random suffixes always beats base meituan prefix.
            PaymentPlatformRegistry.inferPackageForClass("com.sankuai.meituan.takeoutnew.$suffix") shouldBe
                PaymentApps.MEITUAN_WAIMAI
        }

        // Blank and unsupported class names return null.
        PaymentPlatformRegistry.inferPackageForClass("").shouldBeNull()
        PaymentPlatformRegistry.inferPackageForClass("   ").shouldBeNull()
        PaymentPlatformRegistry.inferPackageForClass("com.example.unknown.MainActivity").shouldBeNull()
        PaymentPlatformRegistry.inferPackageForClass("com.sankuai.meituan").shouldBeNull()
    }

    @Test
    fun `P1-4 streamPackagePatternsFor and allWakeActivityTokens match exact contracts with zero forbidden tokens`() {
        PaymentPlatformRegistry.streamPackagePatternsFor("").shouldBeEmpty()
        PaymentPlatformRegistry.streamPackagePatternsFor("   ").shouldBeEmpty()

        PaymentPlatformRegistry.streamPackagePatternsFor(PaymentApps.WECHAT) shouldBe listOf(
            "*${PaymentApps.WECHAT}*",
        )
        PaymentPlatformRegistry.streamPackagePatternsFor(PaymentApps.ALIPAY) shouldBe listOf(
            "*${PaymentApps.ALIPAY}*",
            "*com.alipay.*",
            "*com.flybird.*",
        )
        PaymentPlatformRegistry.streamPackagePatternsFor(PaymentApps.TAOBAO) shouldBe listOf(
            "*${PaymentApps.TAOBAO}*",
            "*com.alibaba.android.ultron.*",
            "*com.alipay.android.msp.*",
        )
        for (pkg in listOf(PaymentApps.MEITUAN, PaymentApps.MEITUAN_WAIMAI, PaymentApps.DIANPING)) {
            PaymentPlatformRegistry.streamPackagePatternsFor(pkg) shouldBe listOf(
                "*$pkg*",
                "*com.meituan.android.pay.*",
                "*com.meituan.android.cashier.*",
                "*com.meituan.android.hybridcashier.*",
                "*com.meituan.android.wallet.*",
                "*com.alipay.android.msp.*",
            )
        }
        PaymentPlatformRegistry.streamPackagePatternsFor(PaymentApps.PINDUODUO) shouldBe listOf(
            "*${PaymentApps.PINDUODUO}*",
        )
        PaymentPlatformRegistry.streamPackagePatternsFor(PaymentApps.JD) shouldBe listOf(
            "*${PaymentApps.JD}*",
            "*com.jd.*",
            "*com.wangyin.payment.jdpaysdk.*",
        )
        for (pkg in listOf(PaymentApps.DOUYIN, PaymentApps.DOUYIN_MALL)) {
            PaymentPlatformRegistry.streamPackagePatternsFor(pkg) shouldBe listOf(
                "*$pkg*",
                "*com.android.ttcjpaysdk.*",
                "*com.bytedance.ttcjpaysdk.*",
                "*com.bytedance.android.shopping.*",
                "*com.ss.android.commerce.chatbuy.*",
            )
        }
        PaymentPlatformRegistry.streamPackagePatternsFor(PaymentApps.ABC_BANK) shouldBe listOf(
            "*${PaymentApps.ABC_BANK}*",
            "*com.abchina.*",
            "*com.umap.allinone.*",
            "*com.unionpay.*",
            "*com.alipay.mobile.nebulacore.*",
        )

        val tokens = PaymentPlatformRegistry.allWakeActivityTokens()
        tokens.distinct() shouldHaveSize tokens.size
        tokens shouldContainExactlyInAnyOrder expectedWakeActivityTokens

        val joined = tokens.joinToString("|")
        for (token in tokens) {
            token.startsWith("*").shouldBeTrue()
            token.endsWith("*").shouldBeTrue()
            token.any(Char::isWhitespace).shouldBeFalse()
            (token.contains('|') || token.contains(';') || token.contains('&')).shouldBeFalse()
        }
        for (forbidden in forbiddenWakeSubstrings) {
            withClue("Wake activity tokens must never contain forbidden token '$forbidden'") {
                joined.contains(forbidden, ignoreCase = false).shouldBeFalse()
            }
        }
    }

    @Test
    fun `P1-4 isPostCaptureBounceActivity matches exact Taobao and Meituan family rules and rejects others`() =
        runBugProperty(
            bugId = "P1-4",
            testName = "post_capture_bounce_activity_ssot",
        ) { config ->
            val taobaoBounces = listOf(
                "com.alipay.android.app.pay.MiniLaucherActivity",
                "com.taobao.tao.alipay.cashdesk.CashDeskActivity",
                "com.taobao.tao.alipay.cashdesk.AlipayCashDeskBridgeActivity",
            )
            val meituanBounces = listOf(
                "com.alipay.android.app.pay.MiniLaucherActivity",
                "com.sankuai.meituan.wxapi.WXPayEntryActivity",
                "com.sankuai.meituan.takeoutnew.wxapi.WXPayEntryActivity",
                "com.dianping.v1.wxapi.WXPayEntryActivity",
                "com.meituan.android.pay.cashier.MTCashierActivity",
                "com.meituan.android.hybridcashier.HybridCashierActivity",
                "com.meituan.android.pay.PayDeskActivity",
                "com.dianping.v1.pay.DianpingCashierActivity",
            )
            val nonBounceActivities = listOf(
                "",
                "com.taobao.themis.container.app.TMSActivity",
                "com.taobao.tao.TBMainActivity",
                "com.sankuai.meituan.MainActivity",
                "com.sankuai.waimai.platform.machpro.container.WMMPActivity",
                "com.sankuai.waimai.bussiness.order.detail.WMOrderDetailActivity",
                "com.meituan.android.mrn.container.MRNBaseActivity",
                "com.meituan.android.pay.PayResultActivity",
                "com.tencent.mm.framework.app.UIPageFragmentActivity",
                "com.alipay.android.msp.ui.views.MspContainerActivity",
            )

            val nonBouncePackages = (PaymentApps.allPackageNames - PaymentApps.TAOBAO - PaymentPlatformRegistry.meituanFamilyPackages) +
                listOf("com.example.unknown", "")

            val meituanPkgArb = Arb.element(PaymentPlatformRegistry.meituanFamilyPackages.toList())
            val nonBouncePkgArb = Arb.element(nonBouncePackages.toList())
            val nonBounceActArb = Arb.element(nonBounceActivities)
            val suffixArb = Arb.stringPattern("[A-Z][a-zA-Z0-9]{1,12}Activity")

            checkAll(config, meituanPkgArb, nonBouncePkgArb, nonBounceActArb, suffixArb) { mtPkg, otherPkg, safeAct, suffix ->
                // Taobao exact bounce rules
                taobaoBounces.forEach { act ->
                    PaymentPlatformRegistry.isPostCaptureBounceActivity(PaymentApps.TAOBAO, act).shouldBeTrue()
                }
                PaymentPlatformRegistry.isPostCaptureBounceActivity(
                    PaymentApps.TAOBAO,
                    "com.taobao.tao.alipay.cashdesk.$suffix",
                ).shouldBeTrue()
                PaymentPlatformRegistry.isPostCaptureBounceActivity(
                    PaymentApps.TAOBAO,
                    "com.taobao.taobao.wxapi.WXPayEntryActivity",
                ).shouldBeFalse()
                PaymentPlatformRegistry.isPostCaptureBounceActivity(PaymentApps.TAOBAO, safeAct).shouldBeFalse()

                // Meituan family exact bounce rules
                meituanBounces.forEach { act ->
                    PaymentPlatformRegistry.isPostCaptureBounceActivity(mtPkg, act).shouldBeTrue()
                }
                PaymentPlatformRegistry.isPostCaptureBounceActivity(mtPkg, safeAct).shouldBeFalse()

                // All other packages never bounce
                (taobaoBounces + meituanBounces + safeAct).forEach { act ->
                    PaymentPlatformRegistry.isPostCaptureBounceActivity(otherPkg, act).shouldBeFalse()
                }
            }
        }
}
