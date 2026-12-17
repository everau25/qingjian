/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui

import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.data.prefs.ThemeMode
import com.evenau25.qingjian.data.prefs.WeekStartDay
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.nav.BackAction
import com.evenau25.qingjian.ui.nav.resolveBackAction
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.resolveIsAppDark
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.collection
import io.kotest.property.exhaustive.enum
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory

/**
 * UI theme routing, back-press priority stack, cold-launch state invariant,
 * manifest permission redlines, and GPL-3.0 / NOTICE compliance gates (`BUG-UI-01`).
 */
@OptIn(ExperimentalKotest::class)
class ThemeAndRedlineComplianceTest {

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val EXPECTED_GPL3_SHA256 =
            "c7a7e34f4d1989d6ece859e33c2b484d6f09805f15997f8c799c6619437ec0d4"

        val FORBIDDEN_PERMISSIONS = listOf(
            "INTERNET",
            "ACCESS_NETWORK_STATE",
            "ACCESS_WIFI_STATE",
            "BIND_ACCESSIBILITY_SERVICE",
            "BIND_NOTIFICATION_LISTENER_SERVICE",
            "READ_SMS",
            "RECEIVE_SMS",
            "QUERY_ALL_PACKAGES",
            "USE_EXACT_ALARM",
        )

        val FORBIDDEN_DECLARATIONS = listOf(
            "android.accessibilityservice.AccessibilityService",
            "android.service.notification.NotificationListenerService",
            "shizuku",
        )

        val XML_COMMENT_REGEX = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    }

    @Test
    fun resolveIsAppDarkExhaustivelyCoversAllThemeModesAndSystemDarkFlags() = runBugProperty(
        bugId = "BUG-UI-01",
        testName = "resolveIsAppDarkExhaustivelyCoversAllThemeModesAndSystemDarkFlags",
    ) { config ->
        val seen = mutableSetOf<Pair<ThemeMode, Boolean>>()
        val totalCombinations = ThemeMode.entries.size * 2

        checkAll(
            config.copy(iterations = totalCombinations),
            Exhaustive.enum<ThemeMode>(),
            Exhaustive.boolean(),
        ) { mode, systemDark ->
            seen += mode to systemDark
            val expected = when (mode) {
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
                ThemeMode.SYSTEM -> systemDark
            }
            resolveIsAppDark(mode, systemDark) shouldBe expected
        }

        seen.size shouldBe totalCombinations
    }

    @Test
    fun resolveBackActionExhaustivelyEnforcesStrictPriorityStackOverAll64States() = runBugProperty(
        bugId = "BUG-UI-01",
        testName = "resolveBackActionExhaustivelyEnforcesStrictPriorityStackOverAll64States",
    ) { config ->
        val visited = mutableSetOf<List<Boolean>>()
        val reachedActions = mutableSetOf<BackAction>()

        checkAll(
            config.copy(iterations = 64),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
        ) { hasDialog, hasOverlayEditor, hasAddSheet, hasInPageMode, canPopBackStack, isOnHomeTab ->
            visited += listOf(
                hasDialog,
                hasOverlayEditor,
                hasAddSheet,
                hasInPageMode,
                canPopBackStack,
                isOnHomeTab,
            )

            val actual = resolveBackAction(
                hasDialog = hasDialog,
                hasOverlayEditor = hasOverlayEditor,
                hasAddSheet = hasAddSheet,
                hasInPageMode = hasInPageMode,
                canPopBackStack = canPopBackStack,
                isOnHomeTab = isOnHomeTab,
            )
            reachedActions += actual

            val expected = when {
                hasDialog -> BackAction.DISMISS_DIALOG
                hasOverlayEditor -> BackAction.CLOSE_OVERLAY_EDITOR
                hasAddSheet -> BackAction.CLOSE_ADD_SHEET
                hasInPageMode -> BackAction.EXIT_IN_PAGE_MODE
                canPopBackStack -> BackAction.POP_BACK_STACK
                !isOnHomeTab -> BackAction.SWITCH_TO_HOME
                else -> BackAction.EXIT_APP
            }
            actual shouldBe expected
        }

        visited.size shouldBe 64
        reachedActions shouldContainExactlyInAnyOrder BackAction.entries
    }

    @Test
    fun mainUiStateDefaultsToUnloadedBeforeFirstRoomEmission() = runBugProperty(
        bugId = "BUG-UI-01",
        testName = "mainUiStateDefaultsToUnloadedBeforeFirstRoomEmission",
    ) { config ->
        val defaultState = MainUiState()
        defaultState.isLoaded.shouldBeFalse()
        defaultState.viewKey shouldBe ""
        defaultState.errorMessage.shouldBeNull()
        defaultState.activeFilter.isActive.shouldBeFalse()
        defaultState.hasAnyLedgerTransactions.shouldBeFalse()

        checkAll(
            config,
            Arb.enum<ThemeMode>(),
            Arb.boolean(),
            Arb.enum<WeekStartDay>(),
            Arb.long(0L..10_000L),
        ) { themeMode, privacyMask, weekStart, activeLedgerId ->
            val state = MainUiState(
                prefs = AppPreferences(
                    themeMode = themeMode,
                    privacyMaskEnabled = privacyMask,
                    weekStartDay = weekStart,
                    activeLedgerId = activeLedgerId,
                ),
            )
            state.isLoaded.shouldBeFalse()
        }
    }

    @Test
    fun sourceAndMergedManifestsSatisfyOfflinePureRootRedlinesAndElevenPaymentQueries() = runBugProperty(
        bugId = "BUG-UI-01",
        testName = "sourceAndMergedManifestsSatisfyOfflinePureRootRedlinesAndElevenPaymentQueries",
    ) { config ->
        val repoRoot = locateRepoRoot()
        val mainManifest = File(repoRoot, "app/src/main/AndroidManifest.xml")
        val debugManifest = File(repoRoot, "app/src/debug/AndroidManifest.xml")
        require(mainManifest.isFile) { "Missing main AndroidManifest.xml at ${mainManifest.absolutePath}" }
        require(debugManifest.isFile) { "Missing debug AndroidManifest.xml at ${debugManifest.absolutePath}" }

        val mergedManifests = collectBuiltMergedManifests(repoRoot)
        val allManifests = listOf(mainManifest, debugManifest) + mergedManifests

        checkAll(config.copy(iterations = allManifests.size), Exhaustive.collection(allManifests)) { manifestFile ->
            val violations = auditManifestViolations(manifestFile)
            violations.shouldBeEmpty()
        }

        // Main source manifest and every built merged manifest must declare all 11 payment packages.
        val queryManifests = listOf(mainManifest) + mergedManifests
        queryManifests.shouldNotBeEmpty()
        checkAll(config.copy(iterations = queryManifests.size), Exhaustive.collection(queryManifests)) { manifestFile ->
            val queriedPackages = parseQueriedPackages(manifestFile)
            queriedPackages.size shouldBe 11
            queriedPackages shouldContainExactlyInAnyOrder PaymentApps.allPackageNames
            queriedPackages shouldContain PaymentApps.MEITUAN
            queriedPackages shouldContain PaymentApps.MEITUAN_WAIMAI
            queriedPackages shouldContain PaymentApps.DIANPING
        }
    }

    @Test
    fun rootGpl3LicenseMatchesExactSha256AndNoticeAttributesUpstream() = runBugProperty(
        bugId = "BUG-UI-01",
        testName = "rootGpl3LicenseMatchesExactSha256AndNoticeAttributesUpstream",
    ) { config ->
        val repoRoot = locateRepoRoot()
        val licenseFile = File(repoRoot, "LICENSE")
        val noticeFile = File(repoRoot, "NOTICE.md")

        require(licenseFile.isFile) { "Missing LICENSE at ${licenseFile.absolutePath}" }
        require(noticeFile.isFile) { "Missing NOTICE.md at ${noticeFile.absolutePath}" }

        sha256Hex(licenseFile.readBytes()) shouldBe EXPECTED_GPL3_SHA256

        val noticeText = noticeFile.readText(Charsets.UTF_8)
        val requiredTerms = listOf(
            "AldenHe/huayoupu-ledger",
            "GPL-3.0",
            "PaddleOCR",
            "ONNX Runtime",
            "OpenCV",
            "Eigen",
            "AndroidX",
        )
        checkAll(config.copy(iterations = requiredTerms.size), Exhaustive.collection(requiredTerms)) { term ->
            noticeText shouldContain term
        }
    }

    private fun auditManifestViolations(manifestFile: File): List<String> {
        val rawText = manifestFile.readText(Charsets.UTF_8)
        val uncommented = rawText.replace(XML_COMMENT_REGEX, "")
        val lowerRaw = uncommented.lowercase()
        val violations = mutableListOf<String>()

        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(manifestFile)

        val nodes = doc.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val tag = el.tagName
            if (tag == "uses-permission" || tag == "uses-permission-sdk-23" || tag == "permission") {
                val permName = el.getAttributeNS(ANDROID_NS, "name").ifBlank { el.getAttribute("android:name") }
                for (forbidden in FORBIDDEN_PERMISSIONS) {
                    if (permName.equals(forbidden, ignoreCase = true) ||
                        permName.endsWith(".$forbidden", ignoreCase = true)
                    ) {
                        violations += "${manifestFile.name}: forbidden <$tag> $permName"
                    }
                }
            }
            val attrPerm = el.getAttributeNS(ANDROID_NS, "permission").ifBlank { el.getAttribute("android:permission") }
            if (attrPerm.isNotBlank()) {
                for (forbidden in FORBIDDEN_PERMISSIONS) {
                    if (attrPerm.equals(forbidden, ignoreCase = true) ||
                        attrPerm.endsWith(".$forbidden", ignoreCase = true)
                    ) {
                        violations += "${manifestFile.name}: forbidden android:permission $attrPerm on <$tag>"
                    }
                }
            }
        }

        for (forbidden in FORBIDDEN_PERMISSIONS) {
            val token = "android.permission.${forbidden.lowercase()}"
            if (token in lowerRaw) {
                violations += "${manifestFile.name}: forbidden permission token $token"
            }
        }
        for (decl in FORBIDDEN_DECLARATIONS) {
            if (decl.lowercase() in lowerRaw) {
                violations += "${manifestFile.name}: forbidden declaration $decl"
            }
        }
        return violations.distinct()
    }

    private fun parseQueriedPackages(manifestFile: File): Set<String> {
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(manifestFile)

        val queriesNodes = doc.getElementsByTagName("queries")
        val packages = LinkedHashSet<String>()
        for (i in 0 until queriesNodes.length) {
            val queriesEl = queriesNodes.item(i) as? Element ?: continue
            val pkgNodes = queriesEl.getElementsByTagName("package")
            for (j in 0 until pkgNodes.length) {
                val pkgEl = pkgNodes.item(j) as? Element ?: continue
                val name = pkgEl.getAttributeNS(ANDROID_NS, "name").ifBlank { pkgEl.getAttribute("android:name") }
                if (name.isNotBlank()) {
                    packages += name
                }
            }
        }
        return packages
    }

    private fun collectBuiltMergedManifests(repoRoot: File): List<File> {
        val intermediates = File(repoRoot, "app/build/intermediates")
        if (!intermediates.isDirectory) return emptyList()
        return listOf("merged_manifest", "merged_manifests")
            .map { File(intermediates, it) }
            .filter(File::isDirectory)
            .flatMap { dir ->
                dir.walkTopDown()
                    .filter { it.isFile && it.name == "AndroidManifest.xml" }
                    .toList()
            }
            .sortedBy(File::getAbsolutePath)
    }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (isRepoRoot(current)) return current
            val child = File(current, "qingjian")
            if (isRepoRoot(child)) return child
            current = current.parentFile
        }
        error("Unable to locate QingJian repository root from user.dir=${System.getProperty("user.dir")}")
    }

    private fun isRepoRoot(dir: File): Boolean =
        File(dir, "settings.gradle.kts").isFile &&
            File(dir, "LICENSE").isFile &&
            File(dir, "app/build.gradle.kts").isFile

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xFF) }
}
