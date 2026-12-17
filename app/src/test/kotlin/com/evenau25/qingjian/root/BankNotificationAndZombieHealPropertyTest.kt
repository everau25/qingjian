/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.sync.Mutex
import org.junit.Test
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/**
 * Property-based regression tests for v1.0.1 field fixes:
 * - `BUG-ROOT-13`: 55-minute zombie service (`serviceRunning=true, streamConnected=false`) MUST heal on resume.
 * - `BUG-ROOT-14`: UID-0 bank notification stream command validates packages & avoids forbidden tokens.
 * - `BUG-ROOT-15`: `RootNotificationDumpParser` safely parses AOSP/ColorOS `dumpsys notification --noredact`
 *   & `logcat -b events` notification lines, respects user filtering (`{0, 999}`), ignores `mArchive:`,
 *   and prefers `bigText` over truncated `text`.
 */
class BankNotificationAndZombieHealPropertyTest {

    private class ZombieTestRootHost(
        var serviceRunning: Boolean,
        var streamConnected: Boolean,
    ) : RootHost {
        override val packageName: String = "com.evenau25.qingjian"
        override val sdkInt: Int = 36
        override var rootEverAuthorized: Boolean = true
        override var autoRestoreOnResume: Boolean = true
        override var autoRestoreOnBoot: Boolean = true
        override var lastActionSummary: String = ""
        override var lastActionAt: Long = 0L
        var syncCalls: Int = 0

        override fun nowMs(): Long = 1_797_488_000_000L
        override fun elapsedRealtimeMs(): Long = 500_000L
        override fun isOverlayAllowed(): Boolean = true
        override fun isRootServiceRunning(): Boolean = serviceRunning
        override fun isStreamConnected(): Boolean = streamConnected
        override fun isBatteryExempt(): Boolean = true
        override fun areNotificationsEnabled(): Boolean = true
        override fun isPromotedNotificationsAllowed(): Boolean = true
        override fun isCaptureEnabled(): Boolean = true
        override fun syncRootCaptureService(): Boolean {
            syncCalls += 1
            return true
        }
        override fun stopRootCaptureService() = Unit
        override fun onPermissionsChanged() = Unit
        override fun logEvent(stage: String, outcome: String, ok: Boolean, summary: String) = Unit
    }

    @Test
    fun `BUG-ROOT-13 zombie foreground service with disconnected stream triggers auto-heal on resume`() = runBugProperty(
        bugId = "BUG-ROOT-13",
        testName = "zombie_service_dead_stream_heals_on_resume",
    ) { config ->
        checkAll(config, Arb.boolean(), Arb.boolean()) { running, streamConnected ->
            val host = ZombieTestRootHost(serviceRunning = running, streamConnected = streamConnected)
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(0, "uid=0(root)", "")
            }
            val manager = RootPrivilegeManager(
                host = host,
                shell = shell,
                lastAutoHealElapsedMs = AtomicLong(Long.MIN_VALUE),
                mutex = Mutex(),
            )
            val report = manager.tryAutoHealOnResume()
            if (running && streamConnected) {
                report.shouldBeNull()
                host.syncCalls shouldBe 0
            } else {
                // Both dead service AND zombie service (running=true, streamConnected=false) MUST heal!
                report.shouldNotBeNull().ok.shouldBeTrue()
                host.syncCalls shouldBe 1
            }
        }
    }

    @Test
    fun `BUG-ROOT-14 bank notification event stream builder validates packages and preserves zero-browsing invariants`() = runBugProperty(
        bugId = "BUG-ROOT-14",
        testName = "bank_notification_stream_command_safety",
    ) { config ->
        val bankPkgArb = Arb.element(BankNotificationApp.packagesForEnabledIds(BankNotificationApp.defaultEnabledIds).toList())
        val badPkgArb = Arb.of("com.bank;id", "com.bank|cat", "bankonly", "", "com.bank\$(id)")

        checkAll(config, bankPkgArb, badPkgArb) { bankPkg, badPkg ->
            val cmd = RootEventCommandBuilder.buildEventStreamCommand(
                ownPackage = "com.evenau25.qingjian",
                targetPackages = listOf(PaymentApps.MEITUAN_WAIMAI, PaymentApps.WECHAT),
                bankNotificationPackages = listOf(bankPkg),
            )
            cmd shouldContain "HB ready"
            cmd shouldContain "notification_enqueue"
            cmd shouldContain bankPkg
            cmd shouldContain "WMMP"
            cmd shouldContain "WMOrderDetail"
            cmd shouldNotContain "notification_listener"
            cmd shouldNotContain "grep"
            cmd shouldNotContain "LauncherUI"
            cmd shouldNotContain "MainActivity"

            shouldThrow<IllegalArgumentException> {
                RootEventCommandBuilder.buildEventStreamCommand(
                    ownPackage = "com.evenau25.qingjian",
                    targetPackages = listOf(PaymentApps.WECHAT),
                    bankNotificationPackages = listOf(badPkg),
                )
            }
        }
    }

    @Test
    fun `BUG-ROOT-15 dumpsys notification noredact and logcat notification_enqueue parse cleanly and ignore archive`() = runBugProperty(
        bugId = "BUG-ROOT-15",
        testName = "dumpsys_notification_noredact_and_event_parsing",
    ) { config ->
        val tailArb = Arb.int(1000..9999)
        val userIdArb = Arb.of(0, 999, 10, 11)
        val fuzzArb = Arb.string(0..60)

        checkAll(config, tailArb, userIdArb, fuzzArb) { tailNum, userId, fuzz ->
            val tail = tailNum.toString()
            val enqueueLine =
                "1797487320.123  1234  5678 I notification_enqueue: [10299,8812,com.android.bankabc,42,NULL,$userId,Notification(channel=push),0]"
            val parsedEv = RootNotificationDumpParser.parseNotificationEventLine(enqueueLine)
            if (userId in RootEventParser.DEFAULT_ALLOWED_USER_IDS) {
                parsedEv.shouldNotBeNull()
                parsedEv.packageName shouldBe "com.android.bankabc"
                parsedEv.userId shouldBe userId
            } else {
                parsedEv.shouldBeNull()
            }

            // Real OnePlus 15T Android 16 dumpsys notification --noredact structure with bigText + archive tail.
            val dump = """
                Notification List:
                  NotificationRecord(0x123456: pkg=com.android.bankabc user=UserHandle{0} id=42 tag=null key=0|com.android.bankabc|42|null|10299)
                    mPostTimeMs=1797487320000
                    extras={
                      android.title=String (中国农业银行)
                      android.text=String (您尾号为${tail}的农行信用卡于12月17日14:01发生一笔消费16.99元，详情请...)
                      android.bigText=SpannableString (您尾号为${tail}的农行信用卡于12月17日14:01发生一笔消费16.99元，详情请登录掌银查看。)
                    }
                  NotificationRecord(0x789abc: pkg=com.tencent.mm user=UserHandle{0} id=1 key=0|com.tencent.mm|1|null|10100)
                    extras={
                      android.title=String (微信)
                      android.text=String (你好)
                    }
                mArchive:
                  NotificationRecord(0xdeadbeef: pkg=com.android.bankabc user=UserHandle{0} id=99 key=0|com.android.bankabc|99|null|10299)
                    mPostTimeMs=1797400000000
                    extras={
                      android.title=String (中国农业银行)
                      android.text=String (您尾号为9999的农行信用卡于12月16日10:00发生一笔消费888.00元)
                    }
            """.trimIndent()

            val records = RootNotificationDumpParser.parseActiveNotifications(dump, "com.android.bankabc")
            records shouldHaveSize 1
            val rec = records.single()
            rec.title shouldBe "中国农业银行"
            rec.bestBody shouldContain "详情请登录掌银查看"

            val bankRes = BankNotificationParser.parse(
                packageName = rec.packageName,
                title = rec.title,
                body = rec.bestBody,
                postedAtMs = rec.postTimeMs,
                zoneId = ZoneId.of("Asia/Shanghai"),
            )
            bankRes.reason shouldBe "matched_expense"
            bankRes.parsed.shouldNotBeNull().amountCents shouldBe 1699L
            bankRes.parsed!!.cardTail shouldBe tail

            // Random fuzz input NEVER crashes parser.
            RootNotificationDumpParser.parseNotificationEventLine(fuzz)
            RootNotificationDumpParser.parseActiveNotifications(fuzz, "com.android.bankabc")
        }
    }
}
