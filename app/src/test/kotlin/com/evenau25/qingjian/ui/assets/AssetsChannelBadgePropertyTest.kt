/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.assets

import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.usecase.AccountChannelResolver
import com.evenau25.qingjian.domain.usecase.LedgerManagementUseCase
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.rootcenter.formatChannelDefaultUpdatedMessage
import com.evenau25.qingjian.ui.rootcenter.resolveChannelDefaultAccount
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * Unit & property-based tests for T2 plain-language channel auto-default badges on Assets screen
 * and Root Center channel-default helper logic:
 * - Single-channel badges format as `"微信自动默认"` / `"支付宝自动默认"` / `"农行自动默认"`.
 * - Multi-channel bindings on one account always join in deterministic order `微信 -> 支付宝 -> 农行`
 *   regardless of input order, casing, whitespace, or duplicates.
 * - Internal `"default"` key, blank keys, archived accounts, and dangling account IDs are always ignored.
 * - Root Center helpers resolve only active accounts, emit plain-language snackbar copy, and gate modals on `LocalAppLocked`.
 */
class AssetsChannelBadgePropertyTest {

    private fun sampleAccount(
        id: Long,
        name: String,
        isArchived: Boolean = false,
    ): Account = Account(
        id = id,
        uid = "acc-$id",
        name = name,
        nameNormalized = normalizeAccountName(name),
        accountType = AccountType.ASSET,
        isArchived = isArchived,
    )

    @Test
    fun `T2 formatAccountAutoDefaultBadge formats single multi-channel and ignores default in stable order`() =
        runBugProperty(
            bugId = "T2",
            testName = "plainLanguageChannelAutoDefaultBadgeOrderAndDefaultIgnore",
            iterations = 100,
        ) { config ->
            // Explicit deterministic examples first.
            formatAccountAutoDefaultBadge(emptyList()).shouldBeNull()
            formatAccountAutoDefaultBadge(listOf("default")).shouldBeNull()
            formatAccountAutoDefaultBadge(listOf("", "   ", "DEFAULT")).shouldBeNull()
            formatAccountAutoDefaultBadge(listOf("wechat")) shouldBe "微信自动默认"
            formatAccountAutoDefaultBadge(listOf("alipay")) shouldBe "支付宝自动默认"
            formatAccountAutoDefaultBadge(listOf("abc")) shouldBe "农行自动默认"
            formatAccountAutoDefaultBadge(listOf("abc_bank")) shouldBe "农行自动默认"
            formatAccountAutoDefaultBadge(listOf("alipay", "wechat")) shouldBe "微信/支付宝自动默认"
            formatAccountAutoDefaultBadge(listOf("abc", "alipay", "wechat", "default")) shouldBe "微信/支付宝/农行自动默认"

            val rawTokenArb = Arb.element(
                "wechat",
                "WECHAT",
                " wechat ",
                "alipay",
                "Alipay",
                "abc",
                "abc_bank",
                "default",
                "DEFAULT",
                "",
                "   ",
            )
            checkAll(config, Arb.list(rawTokenArb, 0..10)) { rawTokens ->
                val actual = formatAccountAutoDefaultBadge(rawTokens)
                val normalized = rawTokens.map { it.trim().lowercase(Locale.ROOT) }
                val expectedParts = buildList {
                    if ("wechat" in normalized) add("微信")
                    if ("alipay" in normalized) add("支付宝")
                    if ("abc" in normalized || "abc_bank" in normalized) add("农行")
                }
                if (expectedParts.isEmpty()) {
                    actual.shouldBeNull()
                } else {
                    val badge = actual.shouldNotBeNull()
                    badge shouldBe "${expectedParts.joinToString("/")}自动默认"
                    badge shouldNotContain "默认自动默认"
                }
            }
        }

    @Test
    fun `T2 buildAccountChannelBadges ignores default archived accounts and dangling mappings`() =
        runBugProperty(
            bugId = "T2",
            testName = "buildAccountChannelBadgesFiltersArchivedAndDangling",
            iterations = 80,
        ) { config ->
            val channelArb = Arb.element(
                LedgerManagementUseCase.CHANNEL_WECHAT,
                LedgerManagementUseCase.CHANNEL_ALIPAY,
                LedgerManagementUseCase.CHANNEL_ABC,
                AccountChannelResolver.CHANNEL_DEFAULT,
                "",
            )
            val targetIdArb = Arb.element(1L, 2L, 3L, 4L, 999L, 0L, -1L)

            checkAll(
                config,
                Arb.boolean(),
                Arb.boolean(),
                Arb.list(channelArb, 0..8),
                Arb.list(targetIdArb, 8..8),
            ) { acc2Archived, acc3Archived, channels, targets ->
                val accounts = listOf(
                    sampleAccount(id = 1L, name = "微信零钱", isArchived = false),
                    sampleAccount(id = 2L, name = "支付宝", isArchived = acc2Archived),
                    sampleAccount(id = 3L, name = "招商银行", isArchived = acc3Archived),
                    sampleAccount(id = 4L, name = "旧卡", isArchived = true),
                )
                val defaults = channels.mapIndexed { idx, ch ->
                    ChannelDefaultAccount(channel = ch, accountId = targets[idx])
                }

                val badges = buildAccountChannelBadges(defaults, accounts)
                val activeIds = accounts.filterNot { it.isArchived }.map { it.id }.toSet()

                // Every emitted key MUST belong to an active account (never archived or dangling).
                badges.keys.all { it in activeIds }.shouldBeTrue()
                (4L in badges).shouldBeFalse()
                (999L in badges).shouldBeFalse()
                (0L in badges).shouldBeFalse()
                (-1L in badges).shouldBeFalse()
                if (acc2Archived) (2L in badges).shouldBeFalse()
                if (acc3Archived) (3L in badges).shouldBeFalse()

                for (activeId in activeIds) {
                    val expected = formatAccountAutoDefaultBadge(
                        defaults.filter { it.accountId == activeId }.map { it.channel },
                    )
                    badges[activeId] shouldBe expected
                }
            }
        }

    @Test
    fun `T2 RootCenter channel default helpers filter archived accounts format messages and gate dialog on LocalAppLocked`() {
        val activeWechat = sampleAccount(id = 1L, name = "微信零钱", isArchived = false)
        val archivedAlipay = sampleAccount(id = 2L, name = "旧支付宝", isArchived = true)
        val accounts = listOf(activeWechat, archivedAlipay)
        val defaults = listOf(
            ChannelDefaultAccount(LedgerManagementUseCase.CHANNEL_WECHAT, activeWechat.id),
            ChannelDefaultAccount(LedgerManagementUseCase.CHANNEL_ALIPAY, archivedAlipay.id),
            ChannelDefaultAccount(LedgerManagementUseCase.CHANNEL_ABC, 999L),
        )

        resolveChannelDefaultAccount(LedgerManagementUseCase.CHANNEL_WECHAT, accounts, defaults) shouldBe activeWechat
        resolveChannelDefaultAccount(LedgerManagementUseCase.CHANNEL_ALIPAY, accounts, defaults).shouldBeNull()
        resolveChannelDefaultAccount(LedgerManagementUseCase.CHANNEL_ABC, accounts, defaults).shouldBeNull()

        val setMsg = formatChannelDefaultUpdatedMessage(LedgerManagementUseCase.CHANNEL_WECHAT, "招商银行")
        setMsg.shouldNotBeBlank()
        setMsg shouldContain "微信支付"
        setMsg shouldContain "招商银行"

        val clearMsg = formatChannelDefaultUpdatedMessage(LedgerManagementUseCase.CHANNEL_ALIPAY, null)
        clearMsg.shouldNotBeBlank()
        clearMsg shouldContain "支付宝"
        clearMsg shouldContain "取消"

        // Static security check: new modal dialog file must respect LocalAppLocked.
        val repoRoot = locateRepoRoot()
        val cardFile = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/rootcenter/RootCenterChannelDefaultCard.kt",
        )
        cardFile.isFile.shouldBeTrue()
        val cardText = cardFile.readText(Charsets.UTF_8)
        cardText shouldContain "AlertDialog("
        cardText shouldContain "LocalAppLocked.current"
    }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").isFile && File(current, "app/build.gradle.kts").isFile) {
                return current
            }
            val child = File(current, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                return child
            }
            current = current.parentFile
        }
        error("Unable to locate QingJian repository root")
    }
}
