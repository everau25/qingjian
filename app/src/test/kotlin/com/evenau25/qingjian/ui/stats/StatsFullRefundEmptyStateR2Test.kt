/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.stats

import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.PeriodStatsSummary
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.QingJianTheme
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowLooper
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

internal class StatsR2HostActivity : ComponentActivity() {
    private var wrappedResources: Resources? = null

    override fun getResources(): Resources {
        if (baseContext == null) return super.getResources()
        return wrappedResources ?: StatsStubFallbackResources(super.getResources()).also {
            wrappedResources = it
        }
    }
}

@Suppress("DEPRECATION")
private class StatsStubFallbackResources(
    base: Resources,
) : Resources(
    base.assets,
    DisplayMetrics().apply { setTo(base.displayMetrics) },
    Configuration(base.configuration),
) {
    private val stubBitmapDrawable: BitmapDrawable by lazy {
        BitmapDrawable(this, Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
    }

    override fun getString(id: Int): String =
        runCatching { super.getString(id) }.getOrDefault("")

    override fun getString(id: Int, vararg formatArgs: Any?): String =
        runCatching { super.getString(id, *formatArgs) }.getOrDefault("")

    override fun getText(id: Int): CharSequence =
        runCatching { super.getText(id) }.getOrDefault("")

    override fun getValue(id: Int, outValue: TypedValue, resolveRefs: Boolean) {
        try {
            super.getValue(id, outValue, resolveRefs)
        } catch (_: NotFoundException) {
            outValue.type = TypedValue.TYPE_STRING
            outValue.string = "res/drawable/stub_$id.png"
            outValue.assetCookie = 1
        }
    }

    override fun getDrawable(id: Int, theme: Theme?): Drawable =
        runCatching { super.getDrawable(id, theme) }.getOrNull() ?: stubBitmapDrawable

    @Deprecated("Deprecated in Java")
    override fun getDrawable(id: Int): Drawable = getDrawable(id, null)

    override fun getDrawableForDensity(id: Int, density: Int, theme: Theme?): Drawable =
        runCatching { super.getDrawableForDensity(id, density, theme) }.getOrNull() ?: stubBitmapDrawable
}

/**
 * Real Compose + Robolectric regression suite for R14:
 * - Truly empty periods still show "本期暂无支出记录" / "本期暂无收入记录".
 * - Same-category 100% refunded periods (`grossExpenseCents > 0`, `netExpenseCents == 0`,
 *   both category lists empty) must show "本期支出已全部退回" (NOT "本期暂无支出记录") and must
 *   not draw zero-denominator donut charts / ratios.
 * - Cross-category net-zero and pure net-refund periods keep their real breakdown / net-refund UI.
 * - Privacy mask preserves the exact same empty-state classification without leaking amounts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = QingJianApp::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class StatsFullRefundEmptyStateR2Test {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val anchorDate: LocalDate = LocalDate.of(2026, 6, 15)
    private val ledger = Ledger(id = 1L, uid = "l-1", name = "日常账本", isDefault = true)
    private val catFood = Category(id = 1L, uid = "c-food", name = "餐饮", direction = Direction.EXPENSE, sortOrder = 1)
    private val catTransit = Category(id = 2L, uid = "c-transit", name = "交通", direction = Direction.EXPENSE, sortOrder = 2)
    private val catSalary = Category(id = 3L, uid = "c-sal", name = "工资", direction = Direction.INCOME, sortOrder = 3)
    private val allCats = listOf(catFood, catTransit, catSalary)

    private fun epochMs(date: LocalDate, hour: Int = 12): Long =
        date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    private fun sampleTx(
        id: Long,
        type: TransactionKind,
        amountCents: Long,
        categoryId: Long,
        date: LocalDate = anchorDate,
        refundOfId: Long? = null,
    ): Transaction = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = ledger.id,
        type = type,
        amountCents = amountCents,
        categoryId = categoryId,
        accountId = 1L,
        toAccountId = null,
        refundOfId = refundOfId,
        occurredAtMs = epochMs(date),
        reviewState = TransactionReviewState.POSTED,
    )

    private fun withStatsEnv(
        block: (QingJianApp, LedgerViewModel) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<QingJianApp>()
        try {
            runBlocking {
                app.awaitDatabaseReady().shouldBeTrue()
                app.taskRecovery.await()
                app.awaitPreferencesLoaded()
            }
            val data = app.dataLayer.shouldNotBeNull()
            val viewModel = LedgerViewModel(data, app.preferencesRepository, app.rootHealthy)
            block(app, viewModel)
        } finally {
            runCatching { app.screenOffRelockMonitor.unregister(app) }
            runCatching { app.applicationScope.cancel() }
            runCatching { app.dataLayer?.database?.close() }
        }
    }

    private fun renderStatsTexts(
        viewModel: LedgerViewModel,
        summary: PeriodStatsSummary,
        isIncome: Boolean = false,
        privacyMask: Boolean = false,
    ): List<String> {
        val widthDp = 411
        val heightDp = 1600
        Settings.Global.putFloat(
            RuntimeEnvironment.getApplication().contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            0f,
        )
        RuntimeEnvironment.setQualifiers("w${widthDp}dp-h${heightDp}dp-port-mdpi")
        val controller = Robolectric.buildActivity(StatsR2HostActivity::class.java).setup()
        try {
            val activity = controller.get()
            val uiState = MainUiState(
                isLoaded = true,
                ledgers = listOf(ledger),
                activeLedger = ledger,
                categories = allCats,
                allCategories = allCats,
                categoriesById = allCats.associateBy { it.id },
                statsSummary = summary,
                statsPeriodType = StatsPeriodType.MONTH,
                statsIsIncome = isIncome,
                statsAnchorDate = anchorDate,
                prefs = AppPreferences(privacyMaskEnabled = privacyMask),
                today = anchorDate,
            )
            activity.setContent {
                QingJianTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = 1f)) {
                        Box(modifier = Modifier.size(width = widthDp.dp, height = heightDp.dp)) {
                            StatsScreen(
                                state = uiState,
                                viewModel = viewModel,
                                rootHealthy = true,
                                bottomContentPadding = 0.dp,
                                onOpenMine = {},
                                onOpenCategoryDetail = {},
                                onOpenBudgets = {},
                            )
                        }
                    }
                }
            }
            val decor = activity.window.decorView
            repeat(25) {
                if (decor.width != widthDp || decor.height != heightDp || decor.isLayoutRequested) {
                    decor.measure(
                        View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(heightDp, View.MeasureSpec.EXACTLY),
                    )
                    decor.layout(0, 0, widthDp, heightDp)
                }
                val roots = mutableListOf<RootForTest>()
                collectRoots(decor, roots)
                roots.forEach { it.measureAndLayoutForTest() }
                ShadowLooper.idleMainLooper(16L, TimeUnit.MILLISECONDS)
            }
            ShadowLooper.idleMainLooper()
            val roots = mutableListOf<RootForTest>()
            collectRoots(decor, roots)
            val root = roots.firstOrNull().shouldNotBeNull()
            root.measureAndLayoutForTest()
            val texts = mutableListOf<String>()
            collectTexts(root.semanticsOwner.rootSemanticsNode, texts)
            return texts
        } finally {
            runCatching { controller.pause().stop().destroy() }
            ShadowLooper.idleMainLooper()
        }
    }

    private fun collectRoots(view: View, out: MutableList<RootForTest>) {
        if (view is RootForTest && out.none { it === view }) out += view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectRoots(view.getChildAt(i), out)
        }
    }

    private fun collectTexts(node: SemanticsNode, out: MutableList<String>) {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
        node.children.forEach { collectTexts(it, out) }
    }

    @Test
    fun `R14-1 truly empty expense and income periods display standard no-records empty state`() =
        withStatsEnv { app, viewModel ->
            val summary = app.dataLayer.shouldNotBeNull().computeStatsUseCase.compute(
                periodType = StatsPeriodType.MONTH,
                anchorDate = anchorDate,
                currentTransactions = emptyList(),
                categories = allCats,
                zoneId = zone,
                today = anchorDate,
            )
            summary.grossExpenseCents shouldBe 0L
            summary.refundedCents shouldBe 0L
            summary.netExpenseCents shouldBe 0L

            val expenseTexts = renderStatsTexts(viewModel, summary, isIncome = false, privacyMask = false)
            expenseTexts shouldContain "本期暂无支出记录"
            expenseTexts shouldNotContain "本期支出已全部退回"
            expenseTexts shouldNotContain "分类构成"

            val incomeTexts = renderStatsTexts(viewModel, summary, isIncome = true, privacyMask = false)
            incomeTexts shouldContain "本期暂无收入记录"
            incomeTexts shouldNotContain "本期支出已全部退回"
            incomeTexts shouldNotContain "分类构成"
        }

    @Test
    fun `R14-2 same-category 100 percent refunded expense shows fully refunded state without zero-denominator ring`() =
        withStatsEnv { app, viewModel ->
            val txs = listOf(
                sampleTx(id = 1L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = catFood.id),
                sampleTx(id = 2L, type = TransactionKind.REFUND, amountCents = 10_000L, categoryId = catFood.id, refundOfId = 1L),
            )
            val summary = app.dataLayer.shouldNotBeNull().computeStatsUseCase.compute(
                periodType = StatsPeriodType.MONTH,
                anchorDate = anchorDate,
                currentTransactions = txs,
                categories = allCats,
                zoneId = zone,
                today = anchorDate,
            )
            summary.grossExpenseCents shouldBe 10_000L
            summary.refundedCents shouldBe 10_000L
            summary.netExpenseCents shouldBe 0L
            summary.categoryBreakdown.shouldBeEmpty()
            summary.netRefundCategoryBreakdown.shouldBeEmpty()

            val texts = renderStatsTexts(viewModel, summary, isIncome = false, privacyMask = false)
            texts shouldContain "已扣退款 ¥100.00"
            texts shouldContain "本期支出已全部退回"
            texts shouldNotContain "本期暂无支出记录"
            texts shouldNotContain "分类构成"
            texts shouldNotContain "暂无分类"

            // Multi-category all individually refunded to zero behaves identically.
            val multiTxs = txs + listOf(
                sampleTx(id = 3L, type = TransactionKind.EXPENSE, amountCents = 5_000L, categoryId = catTransit.id),
                sampleTx(id = 4L, type = TransactionKind.REFUND, amountCents = 5_000L, categoryId = catTransit.id, refundOfId = 3L),
            )
            val multiSummary = app.dataLayer.shouldNotBeNull().computeStatsUseCase.compute(
                periodType = StatsPeriodType.MONTH,
                anchorDate = anchorDate,
                currentTransactions = multiTxs,
                categories = allCats,
                zoneId = zone,
                today = anchorDate,
            )
            val multiTexts = renderStatsTexts(viewModel, multiSummary, isIncome = false, privacyMask = false)
            multiTexts shouldContain "已扣退款 ¥150.00"
            multiTexts shouldContain "本期支出已全部退回"
            multiTexts shouldNotContain "本期暂无支出记录"
            multiTexts shouldNotContain "分类构成"
        }

    @Test
    fun `R14-3 cross-category net-zero renders positive category donut and net-refund section without empty state`() =
        withStatsEnv { app, viewModel ->
            val prevExpense = sampleTx(
                id = 10L,
                type = TransactionKind.EXPENSE,
                amountCents = 10_000L,
                categoryId = catTransit.id,
                date = anchorDate.minusMonths(1),
            )
            val txs = listOf(
                prevExpense,
                sampleTx(id = 11L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = catFood.id),
                sampleTx(id = 12L, type = TransactionKind.REFUND, amountCents = 10_000L, categoryId = catTransit.id, refundOfId = 10L),
            )
            val summary = app.dataLayer.shouldNotBeNull().computeStatsUseCase.compute(
                periodType = StatsPeriodType.MONTH,
                anchorDate = anchorDate,
                currentTransactions = txs,
                categories = allCats,
                zoneId = zone,
                today = anchorDate,
            )
            summary.netExpenseCents shouldBe 0L
            summary.categoryBreakdown.map { it.categoryName } shouldBe listOf("餐饮")
            summary.netRefundCategoryBreakdown.map { it.categoryName } shouldBe listOf("交通")

            val texts = renderStatsTexts(viewModel, summary, isIncome = false, privacyMask = false)
            texts shouldContain "分类构成"
            texts shouldContain "分类支出"
            texts shouldContain "餐饮"
            texts shouldContain "跨期净退款"
            texts shouldContain "交通"
            texts shouldContain "不计入占比"
            texts shouldNotContain "本期暂无支出记录"
            texts shouldNotContain "本期支出已全部退回"
        }

    @Test
    fun `R14-4 pure net-refund period shows net-refund section and skips zero-denominator donut`() =
        withStatsEnv { app, viewModel ->
            val prevExpense = sampleTx(
                id = 20L,
                type = TransactionKind.EXPENSE,
                amountCents = 10_000L,
                categoryId = catFood.id,
                date = anchorDate.minusMonths(1),
            )
            val txs = listOf(
                prevExpense,
                sampleTx(id = 21L, type = TransactionKind.REFUND, amountCents = 10_000L, categoryId = catFood.id, refundOfId = 20L),
            )
            val summary = app.dataLayer.shouldNotBeNull().computeStatsUseCase.compute(
                periodType = StatsPeriodType.MONTH,
                anchorDate = anchorDate,
                currentTransactions = txs,
                categories = allCats,
                zoneId = zone,
                today = anchorDate,
            )
            summary.grossExpenseCents shouldBe 0L
            summary.refundedCents shouldBe 10_000L
            summary.netRefundExcessCents shouldBe 10_000L
            summary.categoryBreakdown.shouldBeEmpty()
            summary.netRefundCategoryBreakdown.map { it.categoryName } shouldBe listOf("餐饮")

            val texts = renderStatsTexts(viewModel, summary, isIncome = false, privacyMask = false)
            texts shouldContain "本期净退 ¥100.00"
            texts shouldContain "跨期净退款"
            texts shouldContain "餐饮"
            texts shouldContain "不计入占比"
            texts shouldNotContain "本期暂无支出记录"
            texts shouldNotContain "本期支出已全部退回"
            texts shouldNotContain "暂无分类"
            texts shouldNotContain "分类支出"
        }

    @Test
    fun `R14-5 privacy mask preserves full-refund empty classification and redacts all amounts`() =
        withStatsEnv { app, viewModel ->
            val txs = listOf(
                sampleTx(id = 31L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = catFood.id),
                sampleTx(id = 32L, type = TransactionKind.REFUND, amountCents = 10_000L, categoryId = catFood.id, refundOfId = 31L),
            )
            val summary = app.dataLayer.shouldNotBeNull().computeStatsUseCase.compute(
                periodType = StatsPeriodType.MONTH,
                anchorDate = anchorDate,
                currentTransactions = txs,
                categories = allCats,
                zoneId = zone,
                today = anchorDate,
            )

            val texts = renderStatsTexts(viewModel, summary, isIncome = false, privacyMask = true)
            texts shouldContain "已扣退款"
            texts shouldContain "本期支出已全部退回"
            texts shouldNotContain "本期暂无支出记录"
            texts shouldNotContain "分类构成"
            texts.forEach { text ->
                text shouldNotContain "100.00"
                text shouldNotContain "¥100"
                text shouldNotContain "¥0.00"
            }
        }
}
