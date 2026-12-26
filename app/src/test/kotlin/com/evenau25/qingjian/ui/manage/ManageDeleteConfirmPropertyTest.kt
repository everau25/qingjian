/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import org.junit.Test
import java.io.File

/**
 * Unit & property-based tests covering `BUG-034b`:
 * - One reusable `ConfirmDeleteDialog` in `ui/components/` shared across all 5 management screens
 *   (`BudgetManageScreen`, `RecurringManageScreen`, `CategoryManageScreen`, `MerchantRuleManageScreen`,
 *   `LedgerManageScreen`), with zero copy-pasted delete `AlertDialog`s and zero one-tap direct
 *   `viewModel.delete*` calls inside row `IconButton` handlers.
 * - Confirmation copy specs accurately identify each target item and clarify archive vs delete semantics.
 * - `BUG-024` delete-vs-archive Snackbar messaging in `CategoryManageScreen` stays strictly intact.
 */
class ManageDeleteConfirmPropertyTest {

    @Test
    fun `BUG-034b all 5 management delete confirmation specs include target name and clear destructive copy`() =
        runBugProperty(
            bugId = "BUG-034b",
            testName = "deleteConfirmSpecsIncludeTargetAndClearCopy",
            iterations = 60,
        ) { config ->
            val namesArb = Arb.element(
                "餐饮美食",
                "月度总预算",
                "房租月付",
                "瑞幸咖啡",
                "差旅账本",
                "Test-Name_01",
            )
            checkAll(config, namesArb, Arb.string(1..20)) { sampleName, randomSuffix ->
                val target = "$sampleName$randomSuffix".trim().ifEmpty { "测试项" }

                val budgetSpec = budgetDeleteConfirmSpec(target)
                budgetSpec.title.shouldNotBeBlank()
                budgetSpec.message shouldContain target
                budgetSpec.confirmLabel shouldBe "删除"
                budgetSpec.dismissLabel shouldBe "取消"

                val recurringSpec = recurringDeleteConfirmSpec(target)
                recurringSpec.title.shouldNotBeBlank()
                recurringSpec.message shouldContain target
                recurringSpec.message shouldContain "历史账单保留"
                recurringSpec.confirmLabel shouldBe "删除"

                val categorySpec = categoryDeleteConfirmSpec(target)
                categorySpec.title shouldContain target
                categorySpec.title shouldContain "归档"
                categorySpec.message shouldContain "归档"
                categorySpec.message shouldContain "恢复"
                categorySpec.confirmLabel shouldBe "确定"

                val ruleSpec = merchantRuleDeleteConfirmSpec(target)
                ruleSpec.title.shouldNotBeBlank()
                ruleSpec.message shouldContain target
                ruleSpec.confirmLabel shouldBe "删除"

                val ledgerSpec = ledgerDeleteConfirmSpec(target)
                ledgerSpec.title.shouldNotBeBlank()
                ledgerSpec.message shouldContain target
                ledgerSpec.confirmLabel shouldBe "删除"
            }
        }

    @Test
    fun `BUG-034b preserves BUG-024 accurate category delete vs archive Snackbar wording`() =
        runBugProperty(
            bugId = "BUG-034b",
            testName = "preservesCategoryDeleteVsArchiveSnackbar",
            iterations = 30,
        ) { config ->
            val catNames = Arb.element("餐饮美食", "交通出行", "咖啡茶饮", "自由职业")
            checkAll(config, catNames) { name ->
                val deletedMsg = formatCategoryDeleteSnackbar(name, deleted = true)
                deletedMsg shouldContain "已删除分类"
                deletedMsg shouldContain name
                deletedMsg.contains("归档").shouldBeFalse()

                val archivedMsg = formatCategoryDeleteSnackbar(name, deleted = false)
                archivedMsg shouldContain "已归档分类"
                archivedMsg shouldContain name
                archivedMsg shouldContain "恢复"
            }
        }

    @Test
    fun `BUG-034b all 5 management screens reuse ConfirmDeleteDialog and never delete directly on single icon tap`() {
        val repoRoot = locateRepoRoot()
        val dialogFile = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/components/ConfirmDeleteDialog.kt",
        )
        dialogFile.isFile.shouldBeTrue()
        val dialogText = dialogFile.readText(Charsets.UTF_8)
        dialogText.contains("fun ConfirmDeleteDialog(").shouldBeTrue()
        dialogText.contains("AlertDialog(").shouldBeTrue()

        val screenSpecs = listOf(
            "BudgetManageScreen.kt" to "viewModel.deleteBudget(",
            "RecurringManageScreen.kt" to "viewModel.deleteRecurringRule(",
            "CategoryManageScreen.kt" to "viewModel.deleteCategory(",
            "MerchantRuleManageScreen.kt" to "viewModel.deleteMerchantRule(",
            "LedgerManageScreen.kt" to "viewModel.deleteLedger(",
        )

        // Ensure direct `IconButton(onClick = { ... viewModel.delete* ... })` does not exist in any screen,
        // and each screen invokes `ConfirmDeleteDialog(` exactly once while calling `viewModel.delete*` only
        // inside the confirmation dialog's `onConfirm` callback.
        val directDeleteIconPattern = Regex(
            """IconButton\s*\(\s*onClick\s*=\s*\{[^}]*viewModel\.delete\w+\s*\(""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )

        for ((fileName, deleteCall) in screenSpecs) {
            val file = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/manage/$fileName")
            file.isFile.shouldBeTrue()
            val text = file.readText(Charsets.UTF_8)

            // Reuses shared ConfirmDeleteDialog (not a copy-pasted delete AlertDialog).
            Regex("""ConfirmDeleteDialog\s*\(""").findAll(text).count() shouldBe 1
            // Only 1 AlertDialog remains in each screen (the create/edit dialog).
            Regex("""AlertDialog\s*\(""").findAll(text).count() shouldBe 1
            // No one-tap direct delete inside an IconButton handler.
            directDeleteIconPattern.containsMatchIn(text).shouldBeFalse()
            // The actual delete mutation happens inside ConfirmDeleteDialog's onConfirm block.
            val confirmIdx = text.indexOf("ConfirmDeleteDialog(")
            val deleteIdx = text.indexOf(deleteCall)
            (confirmIdx >= 0 && deleteIdx > confirmIdx).shouldBeTrue()
        }

        // CategoryManageScreen must continue using BUG-024's formatCategoryDeleteSnackbar inside onConfirm.
        val catText = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/manage/CategoryManageScreen.kt",
        ).readText(Charsets.UTF_8)
        (catText.indexOf("formatCategoryDeleteSnackbar(") > catText.indexOf("ConfirmDeleteDialog(")).shouldBeTrue()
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
        error("Unable to locate repository root")
    }
}
