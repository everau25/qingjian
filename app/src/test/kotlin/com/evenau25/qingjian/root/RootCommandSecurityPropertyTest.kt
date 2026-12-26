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
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.stringPattern
import io.kotest.property.arbitrary.subsequence
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

/**
 * Property-based security & command-scoping tests covering `BUG-ROOT-01` and `BUG-ROOT-03`.
 */
class RootCommandSecurityPropertyTest {

    private val shellMetachars = listOf(
        ";", "|", "&", "&&", "||", "\$(id)", "`id`", "'", "\"", "\n", "\r", "\t",
        " ", ">", "<", "*", "?", "\\", "(", ")", "{", "}", "[", "]", "!", "~", "#", "$",
    )

    private val validPackageArb: Arb<String> = Arb.bind(
        Arb.element(listOf("com", "org", "net", "io", "cn")),
        Arb.stringPattern("[a-z][a-z0-9_]{1,10}"),
        Arb.stringPattern("[a-z][a-z0-9_]{1,10}"),
    ) { tld, seg1, seg2 -> "$tld.$seg1.$seg2" }
        .withEdgecases(
            "com.evenau25.qingjian",
            "com.evenau25.qingjian.debug",
            "a.b",
            "com.example_1.app_2",
        )

    private val malformedPackageArb: Arb<String> = Arb.choice(
        // Metacharacter injected into a valid package name
        Arb.bind(validPackageArb, Arb.element(shellMetachars)) { pkg, meta -> "$pkg$meta" },
        Arb.bind(validPackageArb, Arb.element(shellMetachars)) { pkg, meta -> "${pkg.substringBefore('.')}$meta.app" },
        // Leading/trailing whitespace
        validPackageArb.map { " $it" },
        validPackageArb.map { "$it " },
        validPackageArb.map { "$it\n" },
        // Dotless names
        Arb.stringPattern("[a-z][a-z0-9_]{1,14}"),
        // Leading/trailing/consecutive dots and empty/blank
        Arb.of("", "   ", ".", "..", ".com.app", "com.app.", "com..app", "com.app/Service", "com.app-beta"),
    ).withEdgecases(
        "",
        "qingjian",
        "com.evenau25.qingjian;id",
        "com.evenau25.qingjian|cat",
        "com.evenau25.qingjian\$(reboot)",
        "com.evenau25.qingjian`id`",
        "com.evenau25.qingjian rm -rf /",
        "com.evenau25.qingjian\nid",
        "com..qingjian",
        ".com.qingjian",
        "com.qingjian.",
    )

    private val forbiddenStreamTokens = listOf(
        "*:S",
        "grep",
        "TMS",
        "themis",
        "TBMain",
        "Chatting",
        "LauncherUI",
        // Meituan / Waimai / Dianping browsing, menu, home, review activities
        "WaimaiHome",
        "RestaurantActivity",
        "PoiDetail",
        "ShopMenu",
        "GoodsDetail",
        "FoodMenu",
        "CommentList",
        "ReviewList",
        "DianpingHome",
        "MainActivity",
        "HomeActivity",
        "FeedActivity",
    )

    private val forbiddenSetupTokens = listOf(
        "enabled_accessibility_services",
        "accessibility_enabled",
        "accessibility",
        "/system",
        "/vendor",
        "/data/adb",
        "shizuku",
        "notification_listener",
    )

    @Test
    fun malformedPackagesAreRejectedByAllCommandBuilders() = runBugProperty(
        bugId = "BUG-ROOT-01",
        testName = "malformedPackagesAreRejectedByAllCommandBuilders",
    ) { config ->
        checkAll(config, malformedPackageArb) { badPkg ->
            shouldThrow<IllegalArgumentException> { RootPrivilegeCommands.validatePackageName(badPkg) }
            shouldThrow<IllegalArgumentException> { RootPrivilegeCommands.buildPureRootSetupCommands(badPkg, sdkInt = 36) }
            shouldThrow<IllegalArgumentException> { RootPrivilegeCommands.buildSyncServiceCommand(badPkg) }
            shouldThrow<IllegalArgumentException> { RootEventCommandBuilder.wakeAction(badPkg) }
            shouldThrow<IllegalArgumentException> { RootEventCommandBuilder.buildSyncWakeCommand(badPkg) }
            shouldThrow<IllegalArgumentException> { RootEventCommandBuilder.buildWakeCommand(badPkg) }
            shouldThrow<IllegalArgumentException> { RootEventCommandBuilder.buildSyncServiceCommand(badPkg) }
            shouldThrow<IllegalArgumentException> {
                RootEventCommandBuilder.buildEventStreamCommand(badPkg, listOf(PaymentApps.WECHAT))
            }
            shouldThrow<IllegalArgumentException> {
                RootEventCommandBuilder.buildEventStreamCommand("com.evenau25.qingjian", listOf(badPkg))
            }
            shouldThrow<IllegalArgumentException> {
                RootEventCommandBuilder.buildEventStreamCommand(
                    "com.evenau25.qingjian",
                    listOf(PaymentApps.ALIPAY, badPkg),
                )
            }
            if (badPkg.trim() != badPkg) {
                // normalizeComponent intentionally trims outer whitespace from logcat/dumpsys fields,
                // so validate rejection when bad whitespace sits inside the component token.
                RootPrivilegeCommands.normalizeComponent("${badPkg.trim()} /.MainService").shouldBeNull()
            } else {
                RootPrivilegeCommands.normalizeComponent("$badPkg/.MainService").shouldBeNull()
            }
        }
    }

    @Test
    fun eventStreamCommandMeetsHeartbeatTrapAndZeroBrowsingInvariants() = runBugProperty(
        bugId = "BUG-ROOT-01",
        testName = "eventStreamCommandMeetsHeartbeatTrapAndZeroBrowsingInvariants",
    ) { config ->
        val allTargets = PaymentApps.entries.map { it.packageName }
        val targetsArb = Arb.subsequence(allTargets).withEdgecases(
            emptyList(),
            listOf(PaymentApps.WECHAT),
            listOf(PaymentApps.MEITUAN, PaymentApps.MEITUAN_WAIMAI, PaymentApps.DIANPING),
            allTargets,
        )
        checkAll(config, validPackageArb, targetsArb) { ownPkg, targets ->
            val cmd = RootEventCommandBuilder.buildEventStreamCommand(ownPkg, targets)
            val hbIdx = cmd.indexOf("HB ready")
            hbIdx shouldBeGreaterThanOrEqual 0
            cmd shouldContain "exec logcat -b events -T 1 -v epoch"

            if (targets.isEmpty()) {
                val logcatIdx = cmd.indexOf("exec logcat -b events -T 1 -v epoch")
                hbIdx shouldBeLessThan logcatIdx
            } else {
                val whileIdx = cmd.indexOf("while")
                whileIdx shouldBeGreaterThanOrEqual 0
                hbIdx shouldBeLessThan whileIdx
                cmd shouldContain "trap "
                cmd shouldContain "LPID"
                cmd shouldContain "kill"
                cmd shouldContain "\$LPID"
            }

            for (token in forbiddenStreamTokens) {
                cmd.shouldNotContain(token)
            }
            for (target in targets) {
                cmd shouldContain target
            }
        }
    }

    @Test
    fun syncAndWakeCommandsAreStrictlySelfScopedAndPassSyncAction() = runBugProperty(
        bugId = "BUG-ROOT-01",
        testName = "syncAndWakeCommandsAreStrictlySelfScopedAndPassSyncAction",
    ) { config ->
        val serviceClass = RootCaptureService::class.java.name
        checkAll(config, validPackageArb) { ownPkg ->
            val syncWake = RootEventCommandBuilder.buildSyncWakeCommand(ownPkg)
            syncWake shouldBe "dumpsys activity service $ownPkg/$serviceClass"

            val syncServiceFromEvent = RootEventCommandBuilder.buildSyncServiceCommand(ownPkg)
            val syncServiceFromPriv = RootPrivilegeCommands.buildSyncServiceCommand(ownPkg)
            syncServiceFromEvent shouldBe syncServiceFromPriv
            syncServiceFromEvent shouldContain "-a sync"
            syncServiceFromEvent shouldContain "$ownPkg/$serviceClass"
            syncServiceFromEvent shouldNotContain "-a ${ownPkg}.ROOT_WAKE"
            syncServiceFromEvent shouldNotContain "ROOT_WAKE"

            val wakeCmd = RootEventCommandBuilder.buildWakeCommand(ownPkg)
            wakeCmd shouldContain syncWake
            wakeCmd shouldContain "-n $ownPkg/$serviceClass"
            wakeCmd shouldContain "-a ${ownPkg}.ROOT_WAKE"

            for (thirdParty in PaymentApps.allPackageNames) {
                syncWake shouldNotContain thirdParty
                syncServiceFromEvent shouldNotContain thirdParty
                wakeCmd shouldNotContain thirdParty
            }
        }
    }

    @Test
    fun pureRootSetupCommandsNeverTouchAccessibilitySystemOrThirdPartyPackages() = runBugProperty(
        bugId = "BUG-ROOT-03",
        testName = "pureRootSetupCommandsNeverTouchAccessibilitySystemOrThirdPartyPackages",
    ) { config ->
        val sdkArb = Arb.int(30..36).withEdgecases(30, 32, 33, 35, 36)
        checkAll(config, validPackageArb, sdkArb) { ownPkg, sdkInt ->
            val steps = RootPrivilegeCommands.buildPureRootSetupCommands(ownPkg, sdkInt)
            steps.shouldNotBeEmpty()
            val joined = steps.joinToString("\n") { it.command }
            val lower = joined.lowercase()

            for (forbidden in forbiddenSetupTokens) {
                lower.contains(forbidden.lowercase()).shouldBeFalse()
            }
            for (thirdParty in PaymentApps.allPackageNames) {
                if (thirdParty != ownPkg) {
                    joined shouldNotContain thirdParty
                }
            }
            for (step in steps) {
                step.command shouldContain ownPkg
            }

            val hasPostNotif = steps.any { it.key == "post_notifications" }
            val hasPromoted = steps.any { it.key == "promoted_notifications" }
            hasPostNotif shouldBe (sdkInt >= 33)
            hasPromoted shouldBe (sdkInt >= 36)
            if (hasPromoted) {
                steps.first { it.key == "promoted_notifications" }.optional shouldBe true
            }
        }
    }

    @Test
    fun normalizeComponentCanonicalizesShortAndFullFormsWithoutPrefixCollision() = runBugProperty(
        bugId = "BUG-ROOT-03",
        testName = "normalizeComponentCanonicalizesShortAndFullFormsWithoutPrefixCollision",
    ) { config ->
        val clsArb = Arb.list(Arb.stringPattern("[A-Z][a-zA-Z0-9]{1,8}"), 1..3)
            .map { it.joinToString(".") }
            .withEdgecases("MainService", "root.RootCaptureService", "Inner\$Sub")
        checkAll(config, validPackageArb, clsArb) { pkg, shortCls ->
            val fromShort = RootPrivilegeCommands.normalizeComponent("$pkg/.$shortCls")
            val fromFull = RootPrivilegeCommands.normalizeComponent("$pkg/$pkg.$shortCls")
            fromShort shouldBe "$pkg/$pkg.$shortCls"
            fromFull shouldBe fromShort

            val prefixed = RootPrivilegeCommands.normalizeComponent("$pkg.other/.$shortCls")
            (prefixed != fromShort) shouldBe true
        }
    }

    @Test
    fun `BUG-004c bounded UID-0 payment keep-alive honors self-scoping, leave-stop, and zero-idle-wakeup invariants`() = runBugProperty(
        bugId = "BUG-004c",
        testName = "bounded_uid0_payment_keepalive_and_zero_idle_wakeup",
    ) { config ->
        checkAll(config, validPackageArb, malformedPackageArb) { ownPkg, badPkg ->
            shouldThrow<IllegalArgumentException> { RootEventCommandBuilder.buildPaymentKeepAliveSubshell(badPkg) }

            val snippet = RootEventCommandBuilder.buildPaymentKeepAliveSubshell(ownPkg)
            snippet shouldContain RootEventCommandBuilder.buildSyncWakeCommand(ownPkg)
            snippet shouldContain "sleep ${RootEventCommandBuilder.PAYMENT_KEEPALIVE_INTERVAL_SEC}"
            snippet shouldContain "-lt ${RootEventCommandBuilder.PAYMENT_KEEPALIVE_MAX_BEATS}"
            snippet shouldContain "SPID"
            snippet shouldContain "trap "
            snippet shouldNotContain "start-foreground-service"
            snippet shouldNotContain "ROOT_WAKE"
            for (thirdParty in PaymentApps.allPackageNames) {
                snippet shouldNotContain thirdParty
            }

            // When targetPackages is empty (auto-bookkeeping off), ZERO keep-alive subshell or sleep is emitted.
            val idleCmd = RootEventCommandBuilder.buildEventStreamCommand(ownPkg, emptyList(), emptyList())
            idleCmd shouldNotContain "KPID"
            idleCmd shouldNotContain "sleep "

            // With payment targets enabled, keep-alive is bounded, strictly gated under payment case,
            // and killed on resume-leave, pause (screen-off/exit), and stream exit trap.
            val activeCmd = RootEventCommandBuilder.buildEventStreamCommand(
                ownPkg,
                listOf(PaymentApps.WECHAT, PaymentApps.ALIPAY),
            )
            activeCmd shouldContain "KPID=\"\""
            activeCmd shouldContain "kill \"\$KPID\""
            activeCmd shouldContain "$snippet & KPID=\$!"
            val pauseIdx = activeCmd.indexOf("*wm_pause_activity*)")
            val pauseKillIdx = activeCmd.indexOf("kill \"\$KPID\"", startIndex = pauseIdx)
            (pauseIdx >= 0 && pauseKillIdx > pauseIdx) shouldBe true
            for (token in forbiddenStreamTokens) {
                activeCmd shouldNotContain token
            }
        }
    }
}
