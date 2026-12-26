/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.assets.AccountTypePresets
import com.evenau25.qingjian.ui.assets.accountIconCategoryTabLabel
import com.evenau25.qingjian.ui.assets.resolveSelectedIconResult
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.collection
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Exhaustive asset integrity & property-based tests for the unified account brand/bank icon system:
 * - All 30 offline VectorDrawable XMLs (`ic_brand_*`, `ic_bank_*`) and 17 illustrated WebP assets
 *   (6 generic accounts, 5 ledger covers, 4 empty states, 2 hero corner accents) exist on disk,
 *   parse cleanly as valid Android `<vector>` XML or RIFF/WEBP binaries, and match `AllAccountBrandSpecs`
 *   and `resolveLedgerArtworkRes`.
 * - `resolveAccountBrandSpec` cleanly resolves legacy keys, sub-brands (花呗/余额宝 ahead of 支付宝),
 *   bank/payment aliases, domain `Account` instances, and arbitrary random strings without throwing.
 * - `shouldUseLightBrandTray` protects dark-mode legibility for vector brands while returning `false`
 *   in light mode or for illustrated WebPs.
 */
@OptIn(ExperimentalKotest::class)
class AccountBrandIconsPropertyTest {

    private companion object {
        val EXPECTED_PAYMENT_VECTORS: List<Pair<String, Int>> = listOf(
            "ic_brand_wechat" to R.drawable.ic_brand_wechat,
            "ic_brand_alipay" to R.drawable.ic_brand_alipay,
            "ic_brand_huabei" to R.drawable.ic_brand_huabei,
            "ic_brand_yuebao" to R.drawable.ic_brand_yuebao,
            "ic_brand_unionpay" to R.drawable.ic_brand_unionpay,
            "ic_brand_jd" to R.drawable.ic_brand_jd,
            "ic_brand_meituan" to R.drawable.ic_brand_meituan,
            "ic_brand_douyin" to R.drawable.ic_brand_douyin,
        )

        val EXPECTED_BANK_VECTORS: List<Pair<String, Int>> = listOf(
            "ic_bank_abc" to R.drawable.ic_bank_abc,
            "ic_bank_icbc" to R.drawable.ic_bank_icbc,
            "ic_bank_ccb" to R.drawable.ic_bank_ccb,
            "ic_bank_boc" to R.drawable.ic_bank_boc,
            "ic_bank_bocom" to R.drawable.ic_bank_bocom,
            "ic_bank_psbc" to R.drawable.ic_bank_psbc,
            "ic_bank_cmb" to R.drawable.ic_bank_cmb,
            "ic_bank_citic" to R.drawable.ic_bank_citic,
            "ic_bank_spdb" to R.drawable.ic_bank_spdb,
            "ic_bank_cib" to R.drawable.ic_bank_cib,
            "ic_bank_ceb" to R.drawable.ic_bank_ceb,
            "ic_bank_cmbc" to R.drawable.ic_bank_cmbc,
            "ic_bank_pingan" to R.drawable.ic_bank_pingan,
            "ic_bank_cgb" to R.drawable.ic_bank_cgb,
            "ic_bank_hxb" to R.drawable.ic_bank_hxb,
            "ic_bank_czb" to R.drawable.ic_bank_czb,
            "ic_bank_bob" to R.drawable.ic_bank_bob,
            "ic_bank_bos" to R.drawable.ic_bank_bos,
            "ic_bank_nbcb" to R.drawable.ic_bank_nbcb,
            "ic_bank_jsb" to R.drawable.ic_bank_jsb,
            "ic_bank_webank" to R.drawable.ic_bank_webank,
            "ic_bank_mybank" to R.drawable.ic_bank_mybank,
        )

        val EXPECTED_GENERAL_ACCOUNT_WEBPS: List<Pair<String, Int>> = listOf(
            "ic_art_acc_cash" to R.drawable.ic_art_acc_cash,
            "ic_art_acc_bank" to R.drawable.ic_art_acc_bank,
            "ic_art_acc_credit" to R.drawable.ic_art_acc_credit,
            "ic_art_acc_savings" to R.drawable.ic_art_acc_savings,
            "ic_art_acc_invest" to R.drawable.ic_art_acc_invest,
            "ic_art_acc_wallet" to R.drawable.ic_art_acc_wallet,
        )

        val EXPECTED_LEDGER_WEBPS: List<Triple<String, String, Int>> = listOf(
            Triple("ledger_default", "ic_art_ledger_default", R.drawable.ic_art_ledger_default),
            Triple("ledger_family", "ic_art_ledger_family", R.drawable.ic_art_ledger_family),
            Triple("ledger_travel", "ic_art_ledger_travel", R.drawable.ic_art_ledger_travel),
            Triple("ledger_business", "ic_art_ledger_business", R.drawable.ic_art_ledger_business),
            Triple("ledger_saving", "ic_art_ledger_saving", R.drawable.ic_art_ledger_saving),
        )

        val EXPECTED_EMPTY_STATE_WEBPS: List<Pair<String, Int>> = listOf(
            "art_empty_assets" to R.drawable.art_empty_assets,
            "art_empty_stats" to R.drawable.art_empty_stats,
            "art_empty_calendar" to R.drawable.art_empty_calendar,
            "art_empty_search" to R.drawable.art_empty_search,
        )

        val EXPECTED_HERO_ACCENT_WEBPS: List<Pair<String, Int>> = listOf(
            "art_hero_assets_vault" to R.drawable.art_hero_assets_vault,
            "art_hero_stats_wave" to R.drawable.art_hero_stats_wave,
        )

        val EXPECTED_BOTTOM_NAV_WEBPS: List<Pair<String, Int>> = listOf(
            "ic_nav_bills" to R.drawable.ic_nav_bills,
            "ic_nav_assets" to R.drawable.ic_nav_assets,
            "ic_nav_calendar" to R.drawable.ic_nav_calendar,
            "ic_nav_stats" to R.drawable.ic_nav_stats,
        )

        val EXPECTED_MINE_HUB_WEBPS: List<Pair<String, Int>> = listOf(
            "ic_art_mine_recurring" to R.drawable.ic_art_mine_recurring,
            "ic_art_mine_rules" to R.drawable.ic_art_mine_rules,
            "ic_art_mine_appearance" to R.drawable.ic_art_mine_appearance,
        )

        val COLOR_HEX_REGEX = Regex("^#[0-9A-Fa-f]{6}$")
    }

    @Test
    fun all30VectorDrawablesAnd17WebpAssetsExistAreValidAndMappedCleanly() = runBugProperty(
        bugId = "UI-BRAND-ASSETS",
        testName = "all_30_vectors_and_17_webps_exist_and_map_cleanly",
    ) { config ->
        val repoRoot = locateRepoRoot()
        val drawableDir = File(repoRoot, "app/src/main/res/drawable")
        val nodpiDir = File(repoRoot, "app/src/main/res/drawable-nodpi")

        val allVectorNames = (EXPECTED_PAYMENT_VECTORS + EXPECTED_BANK_VECTORS).map { it.first }
        allVectorNames.size shouldBe 30

        checkAll(config.copy(iterations = allVectorNames.size), Exhaustive.collection(allVectorNames)) { resName ->
            val xmlFile = File(drawableDir, "$resName.xml")
            require(xmlFile.isFile) { "Missing vector drawable XML: ${xmlFile.absolutePath}" }
            validateAndroidVectorXml(xmlFile)
        }

        val allWebpNames = buildList {
            EXPECTED_GENERAL_ACCOUNT_WEBPS.forEach { add(it.first) }
            EXPECTED_LEDGER_WEBPS.forEach { add(it.second) }
            EXPECTED_EMPTY_STATE_WEBPS.forEach { add(it.first) }
            EXPECTED_HERO_ACCENT_WEBPS.forEach { add(it.first) }
            EXPECTED_BOTTOM_NAV_WEBPS.forEach { add(it.first) }
            EXPECTED_MINE_HUB_WEBPS.forEach { add(it.first) }
        }
        allWebpNames.size shouldBe 24

        checkAll(config.copy(iterations = allWebpNames.size), Exhaustive.collection(allWebpNames)) { resName ->
            val webpFile = File(nodpiDir, "$resName.webp")
            require(webpFile.isFile) { "Missing WebP artwork: ${webpFile.absolutePath}" }
            validateWebpHeader(webpFile)
        }

        // Verify AllAccountBrandSpecs & GroupedAccountIconSpecs completeness (8 + 22 + 6 = 36).
        AllAccountBrandSpecs.size shouldBe 36
        AllAccountBrandSpecs.map { it.iconKey }.distinct().size shouldBe 36

        val expectedAccountDrawableIds = (
            EXPECTED_PAYMENT_VECTORS + EXPECTED_BANK_VECTORS + EXPECTED_GENERAL_ACCOUNT_WEBPS
            ).map { it.second }
        AllAccountBrandSpecs.map { it.drawableRes } shouldContainExactlyInAnyOrder expectedAccountDrawableIds

        GroupedAccountIconSpecs.map { it.first } shouldContainExactly AccountIconCategory.entries
        GroupedAccountIconSpecs.first { it.first == AccountIconCategory.PAYMENT_PLATFORM }.second.size shouldBe 8
        GroupedAccountIconSpecs.first { it.first == AccountIconCategory.BANK }.second.size shouldBe 22
        GroupedAccountIconSpecs.first { it.first == AccountIconCategory.GENERAL }.second.size shouldBe 6

        for (spec in AllAccountBrandSpecs) {
            spec.iconKey.shouldNotBeBlank()
            spec.displayName.shouldNotBeBlank()
            COLOR_HEX_REGEX.matches(spec.defaultColorHex).shouldBeTrue()
            if (spec.category == AccountIconCategory.GENERAL) {
                spec.isIllustratedWebp.shouldBeTrue()
                spec.needsLightTrayInDark.shouldBeFalse()
            } else {
                spec.isIllustratedWebp.shouldBeFalse()
                spec.needsLightTrayInDark.shouldBeTrue()
            }
            // Exact key round-trip always lands back on the same spec.
            resolveAccountBrandSpec(iconKey = spec.iconKey) shouldBe spec
        }

        // Verify all 5 ledger covers map cleanly by iconKey and keyword fallback.
        SelectableLedgerCoverChoices.map { it.first } shouldContainExactly EXPECTED_LEDGER_WEBPS.map { it.first }
        for ((ledgerKey, _, expectedRes) in EXPECTED_LEDGER_WEBPS) {
            resolveLedgerArtworkRes(iconKey = ledgerKey) shouldBe expectedRes
        }
        resolveLedgerArtworkRes(iconKey = null, name = "家庭公共账本") shouldBe R.drawable.ic_art_ledger_family
        resolveLedgerArtworkRes(iconKey = null, name = "川西旅行") shouldBe R.drawable.ic_art_ledger_travel
        resolveLedgerArtworkRes(iconKey = null, name = "工作室生意") shouldBe R.drawable.ic_art_ledger_business
        resolveLedgerArtworkRes(iconKey = null, name = "年度存钱目标") shouldBe R.drawable.ic_art_ledger_saving
        resolveLedgerArtworkRes(iconKey = null, name = "默认账本") shouldBe R.drawable.ic_art_ledger_default
    }

    @Test
    fun resolveAccountBrandSpecMatchesLegacyKeysAliasesSubBrandsAndAllRandomStringsSafely() = runBugProperty(
        bugId = "UI-BRAND-RESOLVE",
        testName = "resolve_account_brand_spec_aliases_legacy_and_fuzz",
    ) { config ->
        // Exact alias / legacy regression table (including sub-brand precedence over parent platform).
        val aliasCases: List<Triple<String?, String?, String>> = listOf(
            Triple("account_credit", "农业银行信用卡(0615)", "account_bank_abc"),
            Triple("account_bank", "招商银行", "account_bank_cmb"),
            Triple("bank", "招行掌上生活", "account_bank_cmb"),
            Triple("wallet", "花呗", "account_huabei"),
            Triple("account_ewallet", "支付宝花呗", "account_huabei"),
            Triple("wallet", "余额宝", "account_yuebao"),
            Triple("account_ewallet", "支付宝余额宝", "account_yuebao"),
            Triple("wallet", "微信零钱", "account_wechat"),
            Triple("account_ewallet", "微信零钱通", "account_wechat"),
            Triple("account_bank", "网商银行", "account_bank_mybank"),
            Triple("account_ewallet", "云闪付", "account_unionpay"),
            Triple("account_credit", "白条", "account_jd"),
            Triple("credit", "京东白条", "account_jd"),
            Triple("account_ewallet", "美团月付", "account_meituan"),
            Triple("account_ewallet", "抖音支付", "account_douyin"),
            Triple("wechat", "日常钱包", "account_wechat"),
            Triple("alipay", "日常钱包", "account_alipay"),
            Triple("bank_abc", "我的卡", "account_bank_abc"),
            Triple("bank_icbc", "我的卡", "account_bank_icbc"),
            Triple("account_bank", "中国工商银行储蓄卡", "account_bank_icbc"),
            Triple("account_bank", "建设银行(8899)", "account_bank_ccb"),
            Triple("account_bank", "微众银行微粒贷", "account_bank_webank"),
            Triple("account_cash", "微信红包现金", "account_cash"),
            Triple("cash", "现金口袋", "account_cash"),
            Triple("account_credit", "未知联名信用卡", "account_credit"),
            Triple("account_bank", "未知储蓄卡", "account_bank"),
            Triple("account_savings", "应急存款", "account_savings"),
            Triple("account_invest", "指数基金", "account_invest"),
            Triple(null, "零花现金", "account_cash"),
            Triple(null, "未知自定义账户", "account_ewallet"),
        )

        checkAll(config.copy(iterations = aliasCases.size), Exhaustive.collection(aliasCases)) { (iconKey, name, expectedKey) ->
            resolveAccountBrandSpec(iconKey = iconKey, kind = null, accountName = name).iconKey shouldBe expectedKey

            // Domain Account overload matches raw resolveAccountBrandSpec with the same kind/iconKey/name.
            val account = Account(
                id = 1L,
                uid = "acc-1",
                name = name.orEmpty(),
                nameNormalized = name.orEmpty().lowercase(),
                accountType = AccountType.ASSET,
                kind = if (iconKey == null) "" else "ewallet",
                iconKey = iconKey.orEmpty(),
            )
            resolveAccountBrandSpec(account).iconKey shouldBe expectedKey
        }

        // Null Account safely resolves to default wallet spec.
        resolveAccountBrandSpec(account = null).iconKey shouldBe "account_ewallet"

        // Arbitrary random strings across iconKey / kind / accountName NEVER throw and ALWAYS return a valid spec.
        val validKeys = AllAccountBrandSpecs.map { it.iconKey }.toSet()
        val validDrawables = AllAccountBrandSpecs.map { it.drawableRes }.toSet()
        val nullableStrArb = Arb.string(0..40).orNull(nullProbability = 0.2)

        checkAll(config, nullableStrArb, nullableStrArb, nullableStrArb) { iconKey, kind, accountName ->
            val resolved = resolveAccountBrandSpec(iconKey = iconKey, kind = kind, accountName = accountName)
            (resolved.iconKey in validKeys).shouldBeTrue()
            (resolved.drawableRes in validDrawables).shouldBeTrue()
            resolved.displayName.shouldNotBeBlank()
        }
    }

    @Test
    fun shouldUseLightBrandTrayProtectsDarkModeVectorsAndSkipsLightModeAndWebps() = runBugProperty(
        bugId = "UI-BRAND-TRAY",
        testName = "should_use_light_brand_tray_exhaustive_matrix",
    ) { config ->
        val totalCombinations = AllAccountBrandSpecs.size * 2
        val visited = mutableSetOf<Pair<String, Boolean>>()

        checkAll(
            config.copy(iterations = totalCombinations),
            Exhaustive.collection(AllAccountBrandSpecs),
            Exhaustive.boolean(),
        ) { spec, isDark ->
            visited += spec.iconKey to isDark
            val actual = shouldUseLightBrandTray(spec = spec, isDark = isDark)
            val expected = when {
                !isDark -> false
                spec.isIllustratedWebp -> false
                else -> spec.needsLightTrayInDark
            }
            actual shouldBe expected

            // Specifically: all 30 payment/bank vectors require light tray in dark mode; all 6 WebPs never do.
            if (isDark && spec.category != AccountIconCategory.GENERAL) {
                actual.shouldBeTrue()
            }
            if (!isDark || spec.category == AccountIconCategory.GENERAL) {
                actual.shouldBeFalse()
            }
        }

        visited.size shouldBe totalCombinations
    }

    @Test
    fun iconPickerSelectionAutoSyncsBrandDefaultColorAndMatchesAllTypePresets() = runBugProperty(
        bugId = "T3-ICON-BRAND-SYNC",
        testName = "icon_picker_auto_syncs_brand_color_and_matches_presets",
    ) { config ->
        checkAll(
            config.copy(iterations = AllAccountBrandSpecs.size),
            Exhaustive.collection(AllAccountBrandSpecs),
        ) { spec ->
            val (selectedKey, selectedColorHex) = resolveSelectedIconResult(spec)
            selectedKey shouldBe spec.iconKey
            selectedColorHex shouldBe spec.defaultColorHex
            COLOR_HEX_REGEX.matches(selectedColorHex).shouldBeTrue()
            resolveAccountBrandSpec(iconKey = selectedKey).defaultColorHex shouldBe selectedColorHex
        }

        for (category in AccountIconCategory.entries) {
            accountIconCategoryTabLabel(category).shouldNotBeBlank()
        }

        AccountTypePresets.size shouldBe 5
        for (preset in AccountTypePresets) {
            val resolved = resolveAccountBrandSpec(iconKey = preset.iconKey)
            resolved.iconKey shouldBe preset.iconKey
            preset.defaultColorHex shouldBe resolved.defaultColorHex
            COLOR_HEX_REGEX.matches(preset.defaultColorHex).shouldBeTrue()
        }
    }

    private fun validateAndroidVectorXml(xmlFile: File) {
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(xmlFile)
        val root = doc.documentElement
        root.tagName shouldBe "vector"

        val pathNodes = root.getElementsByTagName("path")
        pathNodes.length shouldBeGreaterThan 0
        for (i in 0 until pathNodes.length) {
            val pathEl = pathNodes.item(i) as? Element ?: continue
            val pathData = pathEl.getAttribute("android:pathData")
            pathData.shouldNotBeBlank()
        }
    }

    private fun validateWebpHeader(webpFile: File) {
        val bytes = webpFile.readBytes()
        require(bytes.size >= 16) { "WebP file too small (${bytes.size} bytes): ${webpFile.name}" }
        val riff = String(bytes, 0, 4, Charsets.US_ASCII)
        val webp = String(bytes, 8, 4, Charsets.US_ASCII)
        riff shouldBe "RIFF"
        webp shouldBe "WEBP"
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
        error("Unable to locate QingJian repository root from user.dir=${System.getProperty("user.dir")}")
    }
}
