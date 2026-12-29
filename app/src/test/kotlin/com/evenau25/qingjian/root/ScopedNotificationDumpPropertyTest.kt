/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureSettingsSnapshot
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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

    private data class ShellExecResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    private fun findPosixShell(): File? {
        File("/bin/sh").takeIf { it.isFile && it.canExecute() }?.let { return it }
        val pathEnv = System.getenv("PATH").orEmpty()
        for (dir in pathEnv.split(File.pathSeparatorChar)) {
            if (dir.isBlank()) continue
            for (name in listOf("sh", "sh.exe")) {
                val candidate = File(dir, name)
                if (candidate.isFile && candidate.canExecute()) return candidate
            }
        }
        val gitExecPath = runCatching {
            val p = ProcessBuilder("git", "--exec-path").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0) out else null
        }.getOrNull()
        if (!gitExecPath.isNullOrBlank()) {
            var cur: File? = File(gitExecPath)
            repeat(5) {
                if (cur != null) {
                    for (rel in listOf("usr/bin/sh.exe", "bin/sh.exe", "usr/bin/sh", "bin/sh")) {
                        val candidate = File(cur, rel)
                        if (candidate.isFile && candidate.canExecute()) return candidate
                    }
                    cur = cur?.parentFile
                }
            }
        }
        return null
    }

    private fun runInPosixSh(shBin: File, fakeDumpsysBody: String, dumpCommand: String): ShellExecResult {
        val script = buildString {
            append("dumpsys() {\n")
            append(fakeDumpsysBody)
            append("\n}\n")
            append("( ")
            append(dumpCommand)
            append("\n)\n")
        }.replace("\r\n", "\n")
        val proc = ProcessBuilder(shBin.absolutePath, "-s").start()
        val stdoutBuilder = StringBuilder()
        val stderrBuilder = StringBuilder()
        val tOut = Thread {
            proc.inputStream.bufferedReader(Charsets.UTF_8).use { stdoutBuilder.append(it.readText()) }
        }
        val tErr = Thread {
            proc.errorStream.bufferedReader(Charsets.UTF_8).use { stderrBuilder.append(it.readText()) }
        }
        tOut.start()
        tErr.start()
        proc.outputStream.use { out ->
            out.write(script.toByteArray(Charsets.UTF_8))
            out.flush()
        }
        val finished = proc.waitFor(10, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            error("POSIX sh execution timed out")
        }
        tOut.join(2_000)
        tErr.join(2_000)
        return ShellExecResult(proc.exitValue(), stdoutBuilder.toString(), stderrBuilder.toString())
    }

    @Test
    fun `R18 scoped dump command propagates producer failures across normal and keyword modes without SIGPIPE false failures`() {
        val shBin = findPosixShell().shouldNotBeNull()
        data class ModeCase(
            val label: String,
            val pkg: String,
            val wechatFilter: Boolean,
            val ecomFilter: Boolean,
            val matchingBody: String,
            val ignoredBody: String,
        )
        val modes = listOf(
            ModeCase(
                label = "normal",
                pkg = "com.android.bankabc",
                wechatFilter = false,
                ecomFilter = false,
                matchingBody = "您尾号1375的农行信用卡消费16.99元",
                ignoredBody = "",
            ),
            ModeCase(
                label = "wechat_keyword",
                pkg = PaymentApps.WECHAT,
                wechatFilter = true,
                ecomFilter = false,
                matchingBody = "微信支付凭证：已支付16.99元，商户：瑞幸咖啡",
                ignoredBody = "普通好友聊天：明天一起吃饭",
            ),
            ModeCase(
                label = "ecommerce_keyword",
                pkg = PaymentApps.JD,
                wechatFilter = false,
                ecomFilter = true,
                matchingBody = "您的订单【测试耳机】已退款16.99元至银行卡",
                ignoredBody = "大促优惠券限时领取，点击查看",
            ),
        )

        for (mode in modes) {
            val cmd = RootEventCommandBuilder.buildScopedNotificationDumpCommand(
                targetPackage = mode.pkg,
                wechatPaymentKeywordFilter = mode.wechatFilter,
                ecommerceRefundKeywordFilter = mode.ecomFilter,
            )

            // 1. Failure without header -> non-zero exit
            val s1 = runInPosixSh(shBin, "return 7", cmd)
            s1.exitCode.shouldNotBeZero()
            val s1NoHdrZero = runInPosixSh(shBin, "printf '%s\\n' \"Can't find service: notification\"; return 0", cmd)
            s1NoHdrZero.exitCode.shouldNotBeZero()

            // 2. Failure (exit 7) AFTER printing Notification List: header -> MUST fail non-zero!
            val s2 = runInPosixSh(shBin, "printf 'Notification List:\\n'; return 7", cmd)
            s2.exitCode.shouldNotBeZero()
            val s2NoNewline = runInPosixSh(shBin, "printf 'Notification List:'; return 7", cmd)
            s2NoNewline.exitCode.shouldNotBeZero()

            // 3. Failure (exit 7) AFTER printing header + matching record -> MUST fail non-zero!
            val s3 = runInPosixSh(
                shBin,
                """
                printf '%s\n' 'Notification List:'
                printf '%s\n' '  NotificationRecord(0x1: pkg=${mode.pkg} user=UserHandle{0} id=1 key=0|${mode.pkg}|1|null|100):'
                printf '%s\n' '    android.text=String (${mode.matchingBody})'
                return 7
                """.trimIndent(),
                cmd,
            )
            s3.exitCode.shouldNotBeZero()

            // 4. Genuinely empty active list with exit 0 -> MUST succeed with empty stdout!
            val s4 = runInPosixSh(shBin, "printf 'Notification List:\\n'; return 0", cmd)
            s4.exitCode shouldBe 0
            s4.stdout.trim().shouldBeEmpty()
            val s4NoNewline = runInPosixSh(shBin, "printf 'Notification List:'; return 0", cmd)
            s4NoNewline.exitCode shouldBe 0
            s4NoNewline.stdout.trim().shouldBeEmpty()

            // 5a. Early Historical/Archive section with >256KB payload and normal exit 0 -> exit 0, ZERO SIGPIPE, ZERO archive bleed!
            val s5a = runInPosixSh(
                shBin,
                """
                printf '%s\n' 'Notification List:'
                printf '%s\n' '  NotificationRecord(0x1: pkg=${mode.pkg} user=UserHandle{0} id=1 key=0|${mode.pkg}|1|null|100):'
                printf '%s\n' '    android.text=String (${mode.matchingBody})'
                ${if (mode.ignoredBody.isNotEmpty()) {
                    """
                    printf '%s\n' '  NotificationRecord(0x2: pkg=${mode.pkg} user=UserHandle{0} id=2 key=0|${mode.pkg}|2|null|100):'
                    printf '%s\n' '    android.text=String (${mode.ignoredBody})'
                    """.trimIndent()
                } else {
                    ""
                }}
                printf '%s\n' '  mArchive:'
                i=0
                while [ "${'$'}i" -lt 2500 ]; do
                  printf '%s\n' "    NotificationRecord(0x99: pkg=${mode.pkg} user=UserHandle{0} id=99): ARCHIVE_MARKER_${'$'}i ${mode.matchingBody} padding_0123456789abcdef0123456789abcdef0123456789abcdef"
                  i=${'$'}((i + 1))
                done
                return 0
                """.trimIndent(),
                cmd,
            )
            s5a.exitCode shouldBe 0
            s5a.stdout shouldContain mode.matchingBody
            s5a.stdout shouldNotContain "ARCHIVE_MARKER_"
            if (mode.ignoredBody.isNotEmpty()) {
                s5a.stdout shouldNotContain mode.ignoredBody
            }

            // 5b. Empty active list + large Notification History section with exit 0 -> exit 0, empty stdout!
            val s5b = runInPosixSh(
                shBin,
                """
                printf '%s\n' 'Notification List:'
                printf '%s\n' 'Notification History:'
                i=0
                while [ "${'$'}i" -lt 2000 ]; do
                  printf '%s\n' "  NotificationRecord(0x88: pkg=${mode.pkg} user=UserHandle{0} id=88): HIST_MARKER_${'$'}i ${mode.matchingBody} padding_0123456789abcdef0123456789abcdef"
                  i=${'$'}((i + 1))
                done
                return 0
                """.trimIndent(),
                cmd,
            )
            s5b.exitCode shouldBe 0
            s5b.stdout.trim().shouldBeEmpty()

            // 5c. Crash (exit 7) inside archive section -> MUST still fail non-zero!
            val s5c = runInPosixSh(
                shBin,
                """
                printf '%s\n' 'Notification List:'
                printf '%s\n' '  NotificationRecord(0x1: pkg=${mode.pkg} user=UserHandle{0} id=1 key=0|${mode.pkg}|1|null|100):'
                printf '%s\n' '    android.text=String (${mode.matchingBody})'
                printf '%s\n' 'Historical Notifications:'
                printf '%s\n' '  partial history line'
                return 7
                """.trimIndent(),
                cmd,
            )
            s5c.exitCode.shouldNotBeZero()

            // 6. Adversarial fake sentinel lines inside notification body + producer exit 7 -> MUST still fail non-zero!
            val s6 = runInPosixSh(
                shBin,
                """
                printf '%s\n' 'Notification List:'
                printf '%s\n' '  NotificationRecord(0x1: pkg=${mode.pkg} user=UserHandle{0} id=1 key=0|${mode.pkg}|1|null|100):'
                printf '%s\n' '    android.text=String (${mode.matchingBody})'
                printf '%s\n' 'QINGJIAN_DUMP_EOF:0'
                printf '%s\n' '__QJ_DUMP_EOF__:0'
                printf '%s\n' '0'
                return 7
                """.trimIndent(),
                cmd,
            )
            s6.exitCode.shouldNotBeZero()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `R18 watcher preserves baseline when real sh dumpsys fails after header and reconciles only on genuine exit-0 empty`() =
        runTest(StandardTestDispatcher()) {
            val shBin = findPosixShell().shouldNotBeNull()
            val pkg = "com.android.bankabc"
            val lineA = "您尾号1375的农行信用卡消费16.99元"
            val lineB = "您尾号1375的农行信用卡消费28.00元"
            val baseWallMs = 1_797_487_320_000L
            val nowRef = AtomicLong(baseWallMs)
            var fakeDumpsysScript = """
                printf '%s\n' 'Notification List:'
                printf '%s\n' '  NotificationRecord(0x1: pkg=$pkg user=UserHandle{0} id=1 tag=null key=0|$pkg|1|null|10299):'
                printf '%s\n' '    mCreationTimeMs=$baseWallMs'
                printf '%s\n' '    postTime=$baseWallMs'
                printf '%s\n' '    extras={'
                printf '%s\n' '      android.title=String (中国农业银行)'
                printf '%s\n' '      android.bigText=SpannableString ($lineA)'
                printf '%s\n' '    }'
                return 0
            """.trimIndent()

            val ingested = mutableListOf<Long>()
            val watcher = RootBankNotificationWatcher(
                settingsProvider = {
                    CaptureSettingsSnapshot(
                        bankNotifyEnabled = true,
                        enabledBankNotifyIds = setOf(BankNotificationApp.ABC.id),
                    )
                },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = this,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> ingested += parsed.amountCents },
                shell = object : ShellRunner {
                    override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                        val res = runInPosixSh(shBin, fakeDumpsysScript, command)
                        return RootCommandResult(res.exitCode, res.stdout.trim(), res.stderr.trim())
                    }
                },
                nowWallMs = { nowRef.get() },
                debounceMs = 0L,
            )

            // Poll 1: healthy [A]
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1699L)
            watcher.trackedNotificationCount() shouldBe 1

            // Poll 2 (+3 min): dumpsys prints Notification List: header and crashes with exit 7 -> baseline MUST NOT clear!
            val t2 = baseWallMs + 180_000L
            nowRef.set(t2)
            fakeDumpsysScript = "printf '%s\\n' 'Notification List:'; return 7"
            watcher.inspectPackageNotifications(pkg)
            watcher.trackedNotificationCount() shouldBe 1

            // Poll 3 (+6 min): healthy refresh to [A, B] + large mArchive -> ingests ONLY B (A is NOT re-ingested!)
            val t3 = t2 + 180_000L
            nowRef.set(t3)
            fakeDumpsysScript = """
                printf '%s\n' 'Notification List:'
                printf '%s\n' '  NotificationRecord(0x1: pkg=$pkg user=UserHandle{0} id=1 tag=null key=0|$pkg|1|null|10299):'
                printf '%s\n' '    mCreationTimeMs=$baseWallMs'
                printf '%s\n' '    postTime=$baseWallMs'
                printf '%s\n' '    mUpdateTimeMs=$t3'
                printf '%s\n' '    extras={'
                printf '%s\n' '      android.title=String (中国农业银行)'
                printf '%s\n' '      android.textLines=CharSequence[] ([String ($lineA), String ($lineB)])'
                printf '%s\n' '    }'
                printf '%s\n' '  mArchive:'
                i=0
                while [ "${'$'}i" -lt 1500 ]; do
                  printf '%s\n' "    archived_line_${'$'}i 0123456789abcdef0123456789abcdef0123456789abcdef"
                  i=${'$'}((i + 1))
                done
                return 0
            """.trimIndent()
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1699L, 2800L)
            watcher.trackedNotificationCount() shouldBe 1

            // Poll 4 (+9 min): genuine empty active list with exit 0 -> clears baseline!
            val t4 = t3 + 180_000L
            nowRef.set(t4)
            fakeDumpsysScript = "printf '%s\\n' 'Notification List:'; return 0"
            watcher.inspectPackageNotifications(pkg)
            watcher.trackedNotificationCount() shouldBe 0

            // Poll 5 (+12 min): fresh [A] after genuine clear -> ingests fresh A!
            val t5 = t4 + 180_000L
            nowRef.set(t5)
            fakeDumpsysScript = """
                printf '%s\n' 'Notification List:'
                printf '%s\n' '  NotificationRecord(0x1: pkg=$pkg user=UserHandle{0} id=1 tag=null key=0|$pkg|1|null|10299):'
                printf '%s\n' '    mCreationTimeMs=$t5'
                printf '%s\n' '    postTime=$t5'
                printf '%s\n' '    extras={'
                printf '%s\n' '      android.title=String (中国农业银行)'
                printf '%s\n' '      android.bigText=SpannableString ($lineA)'
                printf '%s\n' '    }'
                return 0
            """.trimIndent()
            watcher.inspectPackageNotifications(pkg)
            ingested shouldBe listOf(1699L, 2800L, 1699L)
        }
}
