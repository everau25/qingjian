/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.stringPattern
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

/**
 * Property-based tests for [RootEventParser] covering `BUG-ROOT-02`.
 */
class RootEventParserPropertyTest {

    private val epochSecArb = Arb.long(1_000_000_000L..2_000_000_000L)
        .withEdgecases(1_000_000_000L, 1_760_000_000L, 2_000_000_000L)

    private val fracDigitsArb = Arb.choice(
        Arb.stringPattern("[0-9]"),
        Arb.stringPattern("[0-9]{2}"),
        Arb.stringPattern("[0-9]{3}"),
        Arb.stringPattern("[0-9]{4}"),
        Arb.stringPattern("[0-9]{5}"),
        Arb.stringPattern("[0-9]{6}"),
    ).withEdgecases("0", "5", "05", "123", "1234", "12345", "999999", "000001")

    private val allowedUidArb = Arb.element(0, 999)
    private val disallowedUidArb = Arb.element(10, 11, 12, 95, 100, -1, 1000)
        .withEdgecases(10)

    private val pkgArb = Arb.element(PaymentApps.allPackageNames.toList())
        .withEdgecases(PaymentApps.WECHAT, PaymentApps.ALIPAY, PaymentApps.MEITUAN, PaymentApps.MEITUAN_WAIMAI)

    private val shortClassArb = Arb.element(
        "ui.PayResultActivity",
        "plugin.wallet.ui.WalletUI",
        "cashier.MTCashierActivity",
        "Main\$Inner",
    )

    private fun expectedEpochMs(sec: Long, frac: String): Long =
        sec * 1_000L + frac.padEnd(3, '0').take(3).toLong()

    @Test
    fun fourFieldOnResumeCalledMapsAnyTokenHashToUserZeroAndParsesEpoch() = runBugProperty(
        bugId = "BUG-ROOT-02",
        testName = "fourFieldOnResumeCalledMapsAnyTokenHashToUserZeroAndParsesEpoch",
    ) { config ->
        val tokenHashArb = Arb.long().withEdgecases(0L, 1L, -1L, 10L, 999L, Long.MIN_VALUE, Long.MAX_VALUE)
        checkAll(config, epochSecArb, fracDigitsArb, tokenHashArb, pkgArb, shortClassArb, Arb.boolean()) {
            sec, frac, tokenHash, pkg, cls, useShort ->
            val rawComponent = if (useShort) "$pkg/.$cls" else "$pkg/$pkg.$cls"
            val line = "$sec.$frac  1234  1234 I wm_on_resume_called: [$tokenHash,$rawComponent,RESUME_ACTIVITY,12]"
            val event = RootEventParser.parseLine(line).shouldNotBeNull()
            event.kind shouldBe RootActivityEventKind.RESUMED
            event.userId shouldBe 0
            event.packageName shouldBe pkg
            event.activity shouldBe "$pkg.$cls"
            event.fromOnResumeCalled shouldBe true
            event.packageInferred shouldBe false
            event.reason shouldBe "RESUME_ACTIVITY"
            event.eventEpochMs shouldBe expectedEpochMs(sec, frac)
        }
    }

    @Test
    fun fourFieldOnResumeCalledWithoutSlashInfersSupportedPackage() = runBugProperty(
        bugId = "BUG-ROOT-02",
        testName = "fourFieldOnResumeCalledWithoutSlashInfersSupportedPackage",
    ) { config ->
        val classToPkgArb = Arb.element(
            "com.tencent.mm.framework.app.UIPageFragmentActivity" to PaymentApps.WECHAT,
            "com.alipay.android.msp.ui.views.MspContainerActivity" to PaymentApps.ALIPAY,
            "com.flybird.app.FBAppWindowActivity" to PaymentApps.ALIPAY,
            "com.taobao.tao.alipay.cashdesk.CashDeskActivity" to PaymentApps.TAOBAO,
            "com.sankuai.meituan.takeoutnew.ui.PayActivity" to PaymentApps.MEITUAN_WAIMAI,
            "com.sankuai.meituan.pay.MTCashierActivity" to PaymentApps.MEITUAN,
            "com.meituan.android.pay.PayActivity" to PaymentApps.MEITUAN,
            "com.dianping.v1.PayResultActivity" to PaymentApps.DIANPING,
            "com.xunmeng.pinduoduo.activity.NewPageActivity" to PaymentApps.PINDUODUO,
            "com.jd.lib.cashier.CashierActivity" to PaymentApps.JD,
            "com.ss.android.ugc.aweme.pay.PayActivity" to PaymentApps.DOUYIN,
            "com.ss.android.ugc.livelite.pay.PayActivity" to PaymentApps.DOUYIN_MALL,
            "com.android.bankabc.PayActivity" to PaymentApps.ABC_BANK,
        )
        checkAll(config, Arb.long(), classToPkgArb) { tokenHash, (className, expectedPkg) ->
            val line = "1760000000.45 100 100 I wm_on_resume_called: [$tokenHash,$className,topWhenSleeping,4]"
            val event = RootEventParser.parseLine(line).shouldNotBeNull()
            event.userId shouldBe 0
            event.packageName shouldBe expectedPkg
            event.activity shouldBe className
            event.fromOnResumeCalled shouldBe true
            event.packageInferred shouldBe true
            event.eventEpochMs shouldBe 1_760_000_000_450L
        }
    }

    @Test
    fun threeFieldEventsAcceptU0AndU999AndDropDisallowedUsers() = runBugProperty(
        bugId = "BUG-ROOT-02",
        testName = "threeFieldEventsAcceptU0AndU999AndDropDisallowedUsers",
    ) { config ->
        checkAll(config, epochSecArb, fracDigitsArb, allowedUidArb, pkgArb, shortClassArb, Arb.boolean()) {
            sec, frac, uid, pkg, cls, useShort ->
            val raw = if (useShort) "$pkg/.$cls" else "$pkg/$pkg.$cls"
            val setResumed = "$sec.$frac 900 900 I wm_set_resumed_activity: [$uid,$raw,resumeTopActivity]"
            val parsedSet = RootEventParser.parseLine(setResumed).shouldNotBeNull()
            parsedSet.kind shouldBe RootActivityEventKind.RESUMED
            parsedSet.userId shouldBe uid
            parsedSet.packageName shouldBe pkg
            parsedSet.activity shouldBe "$pkg.$cls"
            parsedSet.fromOnResumeCalled shouldBe false
            parsedSet.eventEpochMs shouldBe expectedEpochMs(sec, frac)

            val onResume3 = "$sec.$frac 900 900 I wm_on_resume_called(900): [$uid,$raw,RESUME]"
            val parsedOn3 = RootEventParser.parseLine(onResume3).shouldNotBeNull()
            parsedOn3.kind shouldBe RootActivityEventKind.RESUMED
            parsedOn3.userId shouldBe uid
            parsedOn3.packageName shouldBe pkg
            parsedOn3.activity shouldBe "$pkg.$cls"
            parsedOn3.fromOnResumeCalled shouldBe true

            val paused = "$sec.$frac 900 900 I wm_pause_activity: [$uid,123456,$raw,userLeaving=true,pauseBackTasks]"
            val parsedPaused = RootEventParser.parseLine(paused).shouldNotBeNull()
            parsedPaused.kind shouldBe RootActivityEventKind.PAUSED
            parsedPaused.userId shouldBe uid
            parsedPaused.packageName shouldBe pkg
            parsedPaused.activity shouldBe "$pkg.$cls"
            parsedPaused.userLeaving shouldBe true
        }

        checkAll(config, disallowedUidArb, pkgArb, shortClassArb) { badUid, pkg, cls ->
            val raw = "$pkg/.$cls"
            RootEventParser.parseLine("1760000000.123 1 1 I wm_set_resumed_activity: [$badUid,$raw,r]").shouldBeNull()
            RootEventParser.parseLine("1760000000.123 1 1 I wm_on_resume_called: [$badUid,$raw,r]").shouldBeNull()
            RootEventParser.parseLine("1760000000.123 1 1 I wm_pause_activity: [$badUid,42,$raw,userLeaving=false]").shouldBeNull()
        }
    }

    @Test
    fun heartbeatsReturnNullAndArbitraryStringsNeverThrow() = runBugProperty(
        bugId = "BUG-ROOT-02",
        testName = "heartbeatsReturnNullAndArbitraryStringsNeverThrow",
    ) { config ->
        val hbArb = Arb.string(0..40).map { "HB $it" }
            .withEdgecases("HB", "HB ready", "HB wm_set_resumed_activity: [0,com.tencent.mm/.UI,r]")
        checkAll(config, hbArb) { hb ->
            RootEventParser.parseLine(hb).shouldBeNull()
        }

        val fuzzArb = Arb.choice(
            Arb.string(0..200),
            Arb.of(
                "",
                "   ",
                "wm_set_resumed_activity: []",
                "wm_set_resumed_activity: [,,,]",
                "wm_on_resume_called: [notalong,com.tencent.mm/.UI,r,1]",
                "wm_on_resume_called: [1,com.unknown.app.Foo,r,1]",
                "wm_pause_activity: [0,1]",
                "99999999999999999999.999999 wm_set_resumed_activity: [0,com.tencent.mm/.UI,r]",
            ),
        )
        checkAll(config, fuzzArb) { line ->
            // Must never throw for arbitrary input
            RootEventParser.parseLine(line)
            RootEventParser.parseTopResumedFromDumpsys(line)
        }
    }

    @Test
    fun dumpsysParserHandlesU0AndU999AndDropsOtherUsers() = runBugProperty(
        bugId = "BUG-ROOT-02",
        testName = "dumpsysParserHandlesU0AndU999AndDropsOtherUsers",
    ) { config ->
        val labelArb = Arb.element("topResumedActivity", "mResumedActivity")
        val sepArb = Arb.element("=", ": ")
        checkAll(config, labelArb, sepArb, allowedUidArb, pkgArb, shortClassArb, Arb.boolean()) {
            label, sep, uid, pkg, cls, useShort ->
            val raw = if (useShort) "$pkg/.$cls" else "$pkg/$pkg.$cls"
            val dump = "  $label${sep}ActivityRecord{ab12cd u$uid $raw t42}\n"
            val parsed = RootEventParser.parseTopResumedFromDumpsys(dump).shouldNotBeNull()
            parsed shouldBe (pkg to "$pkg.$cls")
        }

        val badUidArb = Arb.int(1..998).withEdgecases(10, 11, 100)
        checkAll(config, badUidArb, pkgArb, shortClassArb) { badUid, pkg, cls ->
            val dump = "  topResumedActivity=ActivityRecord{ab12cd u$badUid $pkg/.$cls t42}\n"
            RootEventParser.parseTopResumedFromDumpsys(dump).shouldBeNull()
        }
    }
}
