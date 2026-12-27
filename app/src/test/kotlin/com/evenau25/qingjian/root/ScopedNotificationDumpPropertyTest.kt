/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import org.junit.Test

/**
 * Property-based tests for M3 shell-pruned notification dumps, multiline `bigText`,
 * InboxStyle `textLines`, and comma-tag `uid / 100000` userId derivation (`BUG-ROOT-21`).
 */
class ScopedNotificationDumpPropertyTest {

    @Test
    fun `BUG-ROOT-21 scoped dump command stops at mArchive avoids grep and applies WeChat keyword allowlist`() = runBugProperty(
        bugId = "BUG-ROOT-21",
        testName = "scoped_notification_dump_command_safety",
    ) { config ->
        val pkgArb = Arb.element(
            "com.android.bankabc",
            "com.eg.android.AlipayGphone",
            "com.oplus.mms",
            PaymentApps.WECHAT,
        )
        checkAll(config, pkgArb) { pkg ->
            val normal = RootEventCommandBuilder.buildScopedNotificationDumpCommand(pkg, wechatPaymentKeywordFilter = false)
            normal shouldContain "dumpsys notification --noredact"
            normal shouldContain "mArchive:"
            normal shouldContain "break"
            normal shouldContain "pkg=$pkg"
            normal shouldNotContain "grep"

            val filtered = RootEventCommandBuilder.buildScopedNotificationDumpCommand(pkg, wechatPaymentKeywordFilter = true)
            filtered shouldContain "mArchive:"
            filtered shouldContain "微信支付"
            filtered shouldContain "收款到账"
            filtered shouldNotContain "grep"
        }

        shouldThrow<IllegalArgumentException> {
            RootEventCommandBuilder.buildScopedNotificationDumpCommand("com.bad;rm -rf /", wechatPaymentKeywordFilter = true)
        }
    }

    @Test
    fun `BUG-ROOT-21 parser handles multiline bigText InboxStyle textLines and comma-tag uid userId`() = runBugProperty(
        bugId = "BUG-ROOT-21",
        testName = "multiline_bigtext_textlines_and_uid_userid_derivation",
    ) { config ->
        checkAll(config, Arb.int(1000..9999)) { tail ->
            // 1. Comma inside tag shifts column 5 -> must derive userId from uid / 100000 cleanly!
            val dualUserLine =
                "1797487320.456  1000  2000 I notification_enqueue: [99910299,8812,com.android.bankabc,42,tag,with,comma,999,Notification(),0]"
            val parsedDual = RootNotificationDumpParser.parseNotificationEventLine(dualUserLine).shouldNotBeNull()
            parsedDual.userId shouldBe 999
            parsedDual.packageName shouldBe "com.android.bankabc"

            // 2. Multi-line bigText across newline boundaries
            val multiDump = """
                NotificationRecord(0x111: pkg=com.android.bankabc user=UserHandle{0} id=10 key=0|com.android.bankabc|10|null|10299)
                  mPostTimeMs=1797487320000
                  extras={
                    android.title=String (中国农业银行)
                    android.bigText=SpannableString (您尾号为${tail}的农行信用卡
                    于12月24日14:01消费28.50元
                    当前可用额度18000.00元)
                  }
            """.trimIndent()
            val multiRecords = RootNotificationDumpParser.parseActiveNotifications(multiDump, "com.android.bankabc")
            multiRecords shouldHaveSize 1
            multiRecords.single().bestBody shouldContain "消费28.50元"
            multiRecords.single().bestBody shouldContain "尾号为$tail"

            // 3. Folded InboxStyle android.textLines
            val inboxDump = """
                NotificationRecord(0x222: pkg=com.eg.android.AlipayGphone user=UserHandle{0} id=20 key=0|com.eg.android.AlipayGphone|20|null|10200)
                  mPostTimeMs=1797487325000
                  extras={
                    android.title=String (支付宝)
                    android.text=String (2条新交易提醒)
                    android.textLines=CharSequence[] ([String (你有一笔12.50元的支出), String (你有一笔8.00元的支出)])
                  }
            """.trimIndent()
            val inboxRecords = RootNotificationDumpParser.parseActiveNotifications(inboxDump, "com.eg.android.AlipayGphone")
            inboxRecords shouldHaveSize 1
            val bodies = inboxRecords.single().expandedBodies()
            bodies shouldHaveSize 2
            bodies[0] shouldContain "12.50"
            bodies[1] shouldContain "8.00"
        }
    }

    @Test
    fun `BUG-016 multiline bigText survives merchant trailing parenthesis and inline textLines keeps internal commas intact`() {
        // 1. Merchant with balanced parens ending in ')' on middle line AND on line 1 must not truncate amount line
        val parenBigTextDump = """
            NotificationRecord(0x333: pkg=cmb.pb user=UserHandle{0} id=30 key=0|cmb.pb|30|null|10300)
              mPostTimeMs=1797487330000
              extras={
                android.title=String (招商银行)
                android.bigText=SpannableString (您尾号8899的信用卡
                商户：瑞幸咖啡(中关村店)
                于12月25日10:15消费28.50元，余额12000.00元)
              }
            NotificationRecord(0x334: pkg=cmb.pb user=UserHandle{0} id=31 key=0|cmb.pb|31|null|10300)
              mPostTimeMs=1797487335000
              extras={
                android.title=String (招商银行)
                android.bigText=String (商户：星巴克(国贸店)
                于12月25日10:16消费35.00元) (length=28)
              }
        """.trimIndent()
        val parsed = RootNotificationDumpParser.parseActiveNotifications(parenBigTextDump, "cmb.pb")
        parsed shouldHaveSize 2
        parsed[0].bestBody shouldContain "瑞幸咖啡(中关村店)"
        parsed[0].bestBody shouldContain "消费28.50元"
        parsed[1].bestBody shouldContain "星巴克(国贸店)"
        parsed[1].bestBody shouldContain "消费35.00元"

        // 2. Inline textLines containing ", " inside message bodies must NOT split mid-sentence
        val commaTextLinesDump = """
            NotificationRecord(0x444: pkg=com.eg.android.AlipayGphone user=UserHandle{0} id=40 key=0|com.eg.android.AlipayGphone|40|null|10200)
              mPostTimeMs=1797487340000
              extras={
                android.title=String (支付宝)
                android.textLines=CharSequence[] ([String (商户: 瑞幸咖啡(中关村店), 消费28.50元, 余额100.00元), SpannableString (You paid 8.00, thank you)])
              }
        """.trimIndent()
        val inlineRecords = RootNotificationDumpParser.parseActiveNotifications(commaTextLinesDump, "com.eg.android.AlipayGphone")
        inlineRecords shouldHaveSize 1
        val lines = inlineRecords.single().expandedBodies()
        lines shouldHaveSize 2
        lines[0] shouldBe "商户: 瑞幸咖啡(中关村店), 消费28.50元, 余额100.00元"
        lines[1] shouldBe "You paid 8.00, thank you"
    }

    @Test
    fun `U-3 ecommerce scoped dump enforces Shell refund keyword pruning and passive stream zero-wake`() {
        for (ecomPkg in listOf(PaymentApps.JD, PaymentApps.PINDUODUO)) {
            val cmd = RootEventCommandBuilder.buildScopedNotificationDumpCommand(ecomPkg)
            cmd shouldContain "dumpsys notification --noredact"
            cmd shouldContain "mArchive:"
            cmd shouldContain "break"
            cmd shouldContain "pkg=$ecomPkg"
            cmd shouldContain "退款成功"
            cmd shouldContain "已退款"
            cmd shouldContain "退款到账"
            cmd shouldNotContain "grep"

            val streamCmd = RootEventCommandBuilder.buildEventStreamCommand(
                ownPackage = "com.evenau25.qingjian",
                targetPackages = emptyList(),
                bankNotificationPackages = listOf(ecomPkg),
            )
            streamCmd shouldContain "notification_enqueue"
            streamCmd shouldContain "*$ecomPkg*"
            // Passive zero-wake: ecommerce promo pushes must NOT fire ROOT_WAKE FGS wakeups.
            streamCmd shouldNotContain "ROOT_WAKE"
            streamCmd shouldNotContain "start-foreground-service"
        }
    }
}
