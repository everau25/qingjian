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
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
}
