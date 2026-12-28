/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.app.Application
import android.content.Context
import android.view.View
import android.view.View.MeasureSpec
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Robolectric behavior tests for [OverlayCardLayout] & [FloatingConfirmOverlay] quick-edit UI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class OverlayCardBehaviorTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun buildStubViews(ctx: Context): OverlayCardViews {
        val typeRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val categoryRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val accountRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        HorizontalScrollView(ctx).addView(categoryRow)
        HorizontalScrollView(ctx).addView(accountRow)
        return OverlayCardViews(
            card = LinearLayout(ctx),
            progressFill = View(ctx),
            statusPill = TextView(ctx),
            badgeContainer = FrameLayout(ctx),
            badgeImageView = ImageView(ctx),
            badgeTextView = TextView(ctx),
            titleView = TextView(ctx),
            accountIconTray = FrameLayout(ctx),
            accountIconView = ImageView(ctx),
            accountChipView = TextView(ctx),
            amountView = TextView(ctx),
            discountBadgeView = TextView(ctx),
            compactActions = LinearLayout(ctx),
            editorContainer = LinearLayout(ctx),
            editorScrollView = OverlayEditorScrollView(ctx),
            typeRow = typeRow,
            categoryRow = categoryRow,
            accountRow = accountRow,
            noteInput = EditText(ctx),
        )
    }

    @Test
    fun `P1-19 populateOverlayEditorChips renders all active categories beyond 10 for both expense and income`() {
        val expenseNames = listOf(
            "餐饮美食", "交通出行", "购物消费", "居住物业", "休闲娱乐",
            "医疗健康", "教育学习", "人情往来", "通讯网络", "数码电子",
            "服饰美容", "运动健身", "其他", "宠物", "咖啡",
        )
        val incomeNames = (1..12).map { "收入分类$it" }
        val categories = buildList {
            expenseNames.forEachIndexed { idx, name ->
                add(Category(id = idx + 1L, uid = "exp-$idx", name = name, direction = Direction.EXPENSE))
            }
            add(Category(id = 99L, uid = "exp-arch", name = "已归档支出", direction = Direction.EXPENSE, isArchived = true))
            incomeNames.forEachIndexed { idx, name ->
                add(Category(id = 100L + idx, uid = "inc-$idx", name = name, direction = Direction.INCOME))
            }
            add(Category(id = 199L, uid = "inc-arch", name = "已归档收入", direction = Direction.INCOME, isArchived = true))
        }

        val views = buildStubViews(context)
        val palette = OverlayPalette.of(dark = false)
        var clickedCategoryId: Long? = null

        // 1. EXPENSE mode must expose all 15 unarchived expense categories (including #11-#15), excluding archived/income.
        populateOverlayEditorChips(
            context = context,
            palette = palette,
            views = views,
            allowRefund = false,
            selectedType = TransactionKind.EXPENSE,
            selectedCategoryId = 13L, // "其他" (index 12, beyond old .take(10) cap)
            selectedAccountId = null,
            categories = categories,
            accounts = emptyList(),
            onTypeSelected = {},
            onCategorySelected = { clickedCategoryId = it },
            onAccountSelected = {},
        )

        val renderedExpenseLabels = (0 until views.categoryRow.childCount).map { idx ->
            (views.categoryRow.getChildAt(idx) as TextView).text.toString()
        }
        renderedExpenseLabels shouldContainExactly expenseNames

        // Clicking the 15th category ("咖啡", id=15L) must invoke onCategorySelected(15L).
        views.categoryRow.getChildAt(14).performClick()
        clickedCategoryId shouldBe 15L

        // 2. INCOME mode must expose all 12 unarchived income categories beyond 10.
        clickedCategoryId = null
        populateOverlayEditorChips(
            context = context,
            palette = palette,
            views = views,
            allowRefund = false,
            selectedType = TransactionKind.INCOME,
            selectedCategoryId = 111L,
            selectedAccountId = null,
            categories = categories,
            accounts = emptyList(),
            onTypeSelected = {},
            onCategorySelected = { clickedCategoryId = it },
            onAccountSelected = {},
        )

        val renderedIncomeLabels = (0 until views.categoryRow.childCount).map { idx ->
            (views.categoryRow.getChildAt(idx) as TextView).text.toString()
        }
        renderedIncomeLabels shouldContainExactly incomeNames
        views.categoryRow.getChildAt(11).performClick()
        clickedCategoryId shouldBe 111L
    }

    @Test
    fun `P1-20 overlay editor uses height-capped ScrollView with IME resize and cancel reverts edits`() {
        val palette = OverlayPalette.of(dark = false)
        val typeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val categoryRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val accountRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val noteInput = EditText(context).apply { setText("星巴克") }
        var collapseCount = 0
        var commitCount = 0

        // 1. Real Android View tree: form fields live inside height-capped ScrollView, action row stays pinned outside it.
        val editor = buildOverlayEditorContainer(
            context = context,
            palette = palette,
            typeRow = typeRow,
            categoryRow = categoryRow,
            accountRow = accountRow,
            noteInput = noteInput,
            isDryRun = false,
            initialMaxHeightPx = 140,
            onCollapse = { collapseCount += 1 },
            onFullEdit = {},
            onCommit = { commitCount += 1 },
        )
        editor.scrollView.shouldBeInstanceOf<ScrollView>()
        editor.container.childCount shouldBe 2
        editor.container.getChildAt(0) shouldBe editor.scrollView
        editor.container.getChildAt(1) shouldBe editor.actionRow
        editor.scrollView.childCount shouldBe 1

        // 2. Under tight IME / landscape height cap (140px), ScrollView clamps strictly to <= 140px while action row stays intact.
        val wSpec = MeasureSpec.makeMeasureSpec(900, MeasureSpec.EXACTLY)
        val hSpec = MeasureSpec.makeMeasureSpec(2000, MeasureSpec.AT_MOST)
        editor.container.measure(wSpec, hSpec)
        editor.scrollView.measuredHeight shouldBeLessThanOrEqual 140
        editor.actionRow.measuredHeight shouldBeGreaterThan 0

        // Clicking pinned「取消」and「保存账单」buttons works cleanly.
        editor.actionRow.getChildAt(0).performClick()
        editor.actionRow.getChildAt(2).performClick()
        collapseCount shouldBe 1
        commitCount shouldBe 1

        // 3. OverlayEditorScrollView wraps tightly without stretching on tall screens, and caps when constrained.
        val scroll = OverlayEditorScrollView(context, maxHeightPx = 120)
        scroll.addView(View(context).apply { minimumHeight = 500 })
        scroll.measure(wSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        scroll.measuredHeight shouldBe 120

        scroll.maxHeightPx = 1000
        scroll.measure(wSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        scroll.measuredHeight shouldBe 500

        // 4. Height budget computation keeps editor scrollable above IME / landscape without negative heights.
        computeOverlayEditorMaxHeightPx(
            windowHeightPx = 2400, topInsetPx = 108, bottomInsetPx = 900, chromeReservePx = 648, minHeightPx = 288,
        ) shouldBe 744
        computeOverlayEditorMaxHeightPx(
            windowHeightPx = 1080, topInsetPx = 0, bottomInsetPx = 0, chromeReservePx = 648, minHeightPx = 288,
        ) shouldBe 432
        computeOverlayEditorMaxHeightPx(
            windowHeightPx = 800, topInsetPx = 60, bottomInsetPx = 500, chromeReservePx = 648, minHeightPx = 288,
        ) shouldBe 288

        // 5. OverlayQuickEditState snapshots before expand, ignores redundant re-expand tap, and reverts ALL 4 fields on cancel.
        val editState = OverlayQuickEditState(
            selectedType = TransactionKind.EXPENSE,
            selectedCategoryId = 2L,
            selectedAccountId = 1L,
            noteText = "星巴克",
        )
        editState.expanded.shouldBeFalse()
        editState.cancelEdit().shouldBeFalse()
        editState.beginEdit().shouldBeTrue()
        editState.expanded.shouldBeTrue()

        // User edits type, category, account, and note while expanded.
        editState.selectedType = TransactionKind.INCOME
        editState.selectedCategoryId = 11L
        editState.selectedAccountId = 9L
        editState.noteText = "误改备注"
        // Re-tapping card header while already expanded MUST NOT overwrite the pre-expand snapshot!
        editState.beginEdit().shouldBeFalse()

        // Tapping「取消」reverts every field back to exact pre-expand values.
        editState.cancelEdit().shouldBeTrue()
        editState.expanded.shouldBeFalse()
        editState.selectedType shouldBe TransactionKind.EXPENSE
        editState.selectedCategoryId shouldBe 2L
        editState.selectedAccountId shouldBe 1L
        editState.noteText shouldBe "星巴克"

        // 6. Wiring check: FloatingConfirmOverlay sets IME resize, listens to IME insets, and reverts noteInput on cancel.
        val repoRoot = locateRepoRoot()
        val overlaySrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/overlay/FloatingConfirmOverlay.kt",
        ).readText(Charsets.UTF_8)
        overlaySrc shouldContain "SOFT_INPUT_ADJUST_RESIZE"
        overlaySrc shouldContain "updateOverlayEditorMaxHeightFromInsets"
        overlaySrc shouldContain "editState.cancelEdit()"
        overlaySrc shouldContain "views.noteInput.setText(editState.noteText)"
        overlaySrc shouldNotContain "noteText = views.noteInput.text?.toString().orEmpty().trim()"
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
