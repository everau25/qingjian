/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.property.Exhaustive
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.collection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Long-term maintainability and dual-track release isolation guards (`BUG-UI-02`):
 * - Dual-track `release` / `debug` identity, labels, and distinct Dev foreground icon.
 * - Zero destructive migrations, zero `window.attributes.y`, zero unlicensed sibling/third-party refs.
 * - Strict `:app` production Kotlin LOC cap (<= 650 hard gate, <= 500 soft target).
 * - Valid Room v1 schema export with all 13 expected tables.
 */
@OptIn(ExperimentalKotest::class)
class MaintainabilityGuardTest {

    private companion object {
        const val APP_LOC_SOFT_CAP = 500
        const val APP_LOC_HARD_CAP = 650

        val DESTRUCTIVE_MIGRATION_REGEX = Regex("""\bfallbackToDestructiveMigration\w*""")
        val WINDOW_ATTR_Y_REGEX = Regex("""\bwindow\.attributes\.y\b""")
        val FORBIDDEN_SOURCE_PATTERNS: List<Pair<String, Regex>> = listOf(
            "iJi" to Regex("""(?:\b|[/\\])iJi(?:\b|[/\\])"""),
            "com.iji.app" to Regex("""com\.iji\.app""", RegexOption.IGNORE_CASE),
            "com.haloyu.iji" to Regex("""com\.haloyu\.iji""", RegexOption.IGNORE_CASE),
            "miuix" to Regex("""\bmiuix\b""", RegexOption.IGNORE_CASE),
            "SelectToSpeakService" to Regex("""SelectToSpeakService"""),
        )

        val EXPECTED_ROOM_V1_TABLES: Set<String> = setOf(
            "ledgers",
            "accounts",
            "categories",
            "transactions",
            "templates",
            "budgets",
            "recurring_rules",
            "import_batches",
            "recognition_tasks",
            "account_channel_defaults",
            "transaction_identities",
            "capture_events",
            "diagnostic_events",
        )

        val APP_ID_DIRECT_REGEX = Regex("""applicationId\s*=\s*"com\.evenau25\.qingjian"""")
        val APP_ID_FALLBACK_REGEX = Regex("""getOrElse\(\s*"com\.evenau25\.qingjian"\s*\)""")
        val APP_ID_ASSIGN_REGEX = Regex("""applicationId\s*=\s*\w+""")
        val DEBUG_SUFFIX_REGEX = Regex("""debug\s*\{[^}]*applicationIdSuffix\s*=\s*"\.debug"""", RegexOption.DOT_MATCHES_ALL)
    }

    @Test
    fun dualTrackIsolationSeparatesReleaseAndDebugIdentityLabelsAndIcons() = runBugProperty(
        bugId = "BUG-UI-02",
        testName = "dualTrackIsolationSeparatesReleaseAndDebugIdentityLabelsAndIcons",
    ) { config ->
        val repoRoot = locateRepoRoot()
        val buildGradle = File(repoRoot, "app/build.gradle.kts")
        require(buildGradle.isFile) { "Missing app/build.gradle.kts at ${buildGradle.absolutePath}" }
        val gradleText = buildGradle.readText(Charsets.UTF_8)

        val hasBaseAppId = APP_ID_DIRECT_REGEX.containsMatchIn(gradleText) ||
            (APP_ID_FALLBACK_REGEX.containsMatchIn(gradleText) && APP_ID_ASSIGN_REGEX.containsMatchIn(gradleText))
        hasBaseAppId.shouldBeTrue()
        DEBUG_SUFFIX_REGEX.containsMatchIn(gradleText).shouldBeTrue()

        val labelChecks = listOf(
            File(repoRoot, "app/src/main/res/values/strings.xml") to "青笺记",
            File(repoRoot, "app/src/debug/res/values/strings.xml") to "青笺记 Dev",
        )
        checkAll(config.copy(iterations = labelChecks.size), Exhaustive.collection(labelChecks)) { (file, expectedLabel) ->
            require(file.isFile) { "Missing strings.xml at ${file.absolutePath}" }
            readStringResource(file, "app_name") shouldBe expectedLabel
        }

        val mainForegroundIcon = File(repoRoot, "app/src/main/res/drawable/ic_launcher_foreground.xml")
        val debugForegroundIcon = File(repoRoot, "app/src/debug/res/drawable/ic_launcher_foreground.xml")
        require(mainForegroundIcon.isFile) { "Missing main foreground icon at ${mainForegroundIcon.absolutePath}" }
        require(debugForegroundIcon.isFile) { "Missing debug foreground icon at ${debugForegroundIcon.absolutePath}" }

        val debugDoc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(debugForegroundIcon)
        debugDoc.documentElement.tagName shouldBe "vector"
        debugForegroundIcon.readText(Charsets.UTF_8) shouldNotBe mainForegroundIcon.readText(Charsets.UTF_8)
    }

    @Test
    fun allProductionKotlinFilesObeyRedlineScansAndLocCaps() = runBugProperty(
        bugId = "BUG-UI-02",
        testName = "allProductionKotlinFilesObeyRedlineScansAndLocCaps",
    ) { config ->
        val repoRoot = locateRepoRoot()
        val coreFiles = collectKotlinFiles(File(repoRoot, "core/src/main"))
        val domainFiles = collectKotlinFiles(File(repoRoot, "domain/src/main"))
        val appMainFiles = collectKotlinFiles(File(repoRoot, "app/src/main"))
        val appDebugFiles = collectKotlinFiles(File(repoRoot, "app/src/debug"))

        coreFiles.shouldNotBeEmpty()
        domainFiles.shouldNotBeEmpty()
        appMainFiles.shouldNotBeEmpty()

        val allProdFiles = (coreFiles + domainFiles + appMainFiles + appDebugFiles).sortedBy(File::getAbsolutePath)
        val appProdPaths = (appMainFiles + appDebugFiles).mapTo(HashSet()) { it.canonicalPath }
        val softCapWarnings = mutableListOf<String>()

        checkAll(config.copy(iterations = allProdFiles.size), Exhaustive.collection(allProdFiles)) { file ->
            val relPath = file.relativeTo(repoRoot).invariantSeparatorsPath
            val text = file.readText(Charsets.UTF_8)
            val violations = mutableListOf<String>()

            if (DESTRUCTIVE_MIGRATION_REGEX.containsMatchIn(text)) {
                violations += "$relPath: forbidden fallbackToDestructiveMigration"
            }
            if (WINDOW_ATTR_Y_REGEX.containsMatchIn(text)) {
                violations += "$relPath: forbidden window.attributes.y"
            }
            for ((label, pattern) in FORBIDDEN_SOURCE_PATTERNS) {
                if (pattern.containsMatchIn(text)) {
                    violations += "$relPath: forbidden reference '$label'"
                }
            }
            violations.shouldBeEmpty()

            if (file.canonicalPath in appProdPaths) {
                val loc = text.lines().size
                if (loc > APP_LOC_SOFT_CAP) {
                    softCapWarnings += "$relPath ($loc LOC > $APP_LOC_SOFT_CAP soft cap)"
                }
                loc shouldBeLessThanOrEqual APP_LOC_HARD_CAP
            }
        }

        if (softCapWarnings.isNotEmpty()) {
            System.err.println(
                "WARN [BUG-UI-02] :app Kotlin files exceeding $APP_LOC_SOFT_CAP LOC soft target:\n" +
                    softCapWarnings.joinToString("\n") { "  - $it" },
            )
        }
        // Maintain clean <= 500 LOC soft target across all :app production files.
        softCapWarnings.shouldBeEmpty()
    }

    @Test
    fun roomV1SchemaExistsAndDefinesAllThirteenTablesCleanly() = runBugProperty(
        bugId = "BUG-UI-02",
        testName = "roomV1SchemaExistsAndDefinesAllThirteenTablesCleanly",
    ) { config ->
        val repoRoot = locateRepoRoot()
        val schemaFile = File(repoRoot, "app/schemas/com.evenau25.qingjian.data.db.QingJianDatabase/1.json")
        require(schemaFile.isFile) { "Missing Room v1 schema at ${schemaFile.absolutePath}" }

        val root = Json.parseToJsonElement(schemaFile.readText(Charsets.UTF_8)).jsonObject
        root["formatVersion"]?.jsonPrimitive?.int shouldBe 1

        val database = root["database"]?.jsonObject ?: error("Missing 'database' object in Room schema")
        database["version"]?.jsonPrimitive?.int shouldBe 1
        database["identityHash"]?.jsonPrimitive?.content.orEmpty().shouldNotBeBlank()

        val entities = database["entities"]?.jsonArray ?: error("Missing 'entities' array in Room schema")
        entities.size shouldBe 13

        val tableNames = entities.map { entity ->
            entity.jsonObject["tableName"]?.jsonPrimitive?.content ?: error("Missing tableName in entity")
        }
        tableNames shouldContainExactlyInAnyOrder EXPECTED_ROOM_V1_TABLES

        checkAll(config.copy(iterations = entities.size), Exhaustive.collection(entities)) { entityEl ->
            val obj = entityEl.jsonObject
            val createSql = obj["createSql"]?.jsonPrimitive?.content.orEmpty()
            createSql.startsWith("CREATE TABLE").shouldBeTrue()
            obj["fields"]?.jsonArray?.shouldNotBeEmpty() ?: error("Missing fields in entity")
            val pkColumns = obj["primaryKey"]?.jsonObject?.get("columnNames")?.jsonArray
                ?: error("Missing primaryKey.columnNames in entity")
            pkColumns.shouldNotBeEmpty()
        }
    }

    private fun readStringResource(stringsXml: File, name: String): String {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stringsXml)
        val nodes = doc.getElementsByTagName("string")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            if (el.getAttribute("name") == name) {
                return el.textContent.trim()
            }
        }
        error("String resource '$name' not found in ${stringsXml.absolutePath}")
    }

    private fun collectKotlinFiles(dir: File): List<File> {
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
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
}
