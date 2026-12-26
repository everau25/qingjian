/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.stringPattern
import io.kotest.property.arbitrary.subsequence
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

/**
 * `:app` bridge tests verifying [RootEventCommandBuilder], [RootEventParser], and [RootActivityPolicy]
 * derive 100% of their platform metadata from [PaymentPlatformRegistry].
 */
class PlatformMetadataBridgePropertyTest {

    @Test
    fun `P1-4 RootEventCommandBuilder mirrors PaymentPlatformRegistry stream patterns and wake tokens`() =
        runBugProperty(
            bugId = "P1-4",
            testName = "root_event_command_builder_registry_bridge",
        ) { config ->
            val allPkgs = PaymentApps.allPackageNames.toList()
            val subsetArb = Arb.subsequence(allPkgs)
                .withEdgecases(
                    listOf(PaymentApps.ALIPAY),
                    listOf(PaymentApps.TAOBAO),
                    listOf(PaymentApps.MEITUAN_WAIMAI),
                    listOf(PaymentApps.DOUYIN_MALL),
                    listOf(PaymentApps.ABC_BANK),
                    allPkgs,
                )

            checkAll(config, subsetArb) { targets ->
                if (targets.isEmpty()) return@checkAll
                val cmd = RootEventCommandBuilder.buildEventStreamCommand("com.evenau25.qingjian", targets)
                for (target in targets) {
                    for (pattern in PaymentPlatformRegistry.streamPackagePatternsFor(target)) {
                        cmd shouldContain pattern
                    }
                }
                for (token in PaymentPlatformRegistry.allWakeActivityTokens()) {
                    cmd shouldContain token
                }
            }
        }

    @Test
    fun `P1-4 RootEventParser slashless class inference delegates identically to PaymentPlatformRegistry`() =
        runBugProperty(
            bugId = "P1-4",
            testName = "root_event_parser_class_inference_registry_bridge",
        ) { config ->
            val allPrefixes = PaymentPlatformRegistry.allRules.flatMap { it.inferredClassPrefixes }
            val prefixArb = Arb.element(allPrefixes)
            val suffixArb = Arb.stringPattern("[a-z]{1,6}\\.[A-Z][a-zA-Z0-9]{1,10}Activity")
                .withEdgecases("Foo", "PayActivity", "CashierActivity")

            checkAll(config, prefixArb, suffixArb) { prefix, suffix ->
                val className = "$prefix$suffix"
                val expectedPkg = PaymentPlatformRegistry.inferPackageForClass(className).shouldNotBeNull()
                val line = "1760000000.123 100 100 I wm_on_resume_called: [42,$className,RESUME_ACTIVITY,5]"
                val parsed = RootEventParser.parseLine(line).shouldNotBeNull()
                parsed.packageName shouldBe expectedPkg
                parsed.activity shouldBe className
                parsed.packageInferred shouldBe true
            }
        }

    @Test
    fun `P1-4 RootActivityPolicy isRecentPostCaptureBounce delegates to PaymentPlatformRegistry within 3s window`() =
        runBugProperty(
            bugId = "P1-4",
            testName = "root_activity_policy_bounce_registry_bridge",
        ) { config ->
            val pkgArb = Arb.element(PaymentApps.allPackageNames.toList() + "com.example.unknown")
            val activityArb = Arb.element(
                "com.alipay.android.app.pay.MiniLaucherActivity",
                "com.taobao.tao.alipay.cashdesk.CashDeskActivity",
                "com.sankuai.meituan.wxapi.WXPayEntryActivity",
                "com.meituan.android.pay.cashier.MTCashierActivity",
                "com.meituan.android.hybridcashier.HybridCashierActivity",
                "com.meituan.android.pay.PayDeskActivity",
                "com.dianping.v1.pay.DianpingCashierActivity",
                "com.taobao.themis.container.app.TMSActivity",
                "com.sankuai.meituan.MainActivity",
                "com.tencent.mm.framework.app.UIPageFragmentActivity",
            )
            val deltaArb = Arb.long(-500L..5_000L)
                .withEdgecases(-1L, 0L, 1_500L, 2_999L, 3_000L, 3_001L)

            checkAll(config, pkgArb, activityArb, deltaArb) { pkg, activity, deltaMs ->
                val lastCapturedAt = 100_000L
                val expected = PaymentPlatformRegistry.isPostCaptureBounceActivity(pkg, activity) &&
                    deltaMs in 0L until RootActivityPolicy.POST_CAPTURE_BOUNCE_SUPPRESS_MS
                RootActivityPolicy.isRecentPostCaptureBounce(
                    packageName = pkg,
                    activity = activity,
                    lastCapturedAtElapsedMs = lastCapturedAt,
                    nowElapsedMs = lastCapturedAt + deltaMs,
                ) shouldBe expected
                RootActivityPolicy.isRecentPostCaptureBounce(
                    packageName = pkg,
                    activity = activity,
                    lastCapturedAtElapsedMs = null,
                    nowElapsedMs = lastCapturedAt + deltaMs,
                ) shouldBe false
            }
        }
}
