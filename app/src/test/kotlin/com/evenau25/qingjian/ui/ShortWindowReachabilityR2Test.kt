/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui

import android.app.Application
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ui.add.AddSheetDismissReason
import com.evenau25.qingjian.ui.add.AddSheetRequest
import com.evenau25.qingjian.ui.add.AddSheetStateController
import com.evenau25.qingjian.ui.add.AddTransactionSheet
import com.evenau25.qingjian.ui.add.InMemoryAddSheetDraftStorage
import com.evenau25.qingjian.ui.lock.AppLockOverlay
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.QingJianTheme
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Robolectric host [ComponentActivity] providing safe fallback [Resources] under
 * `manifest = Config.NONE` so Compose Material3 (`ModalBottomSheet`) and `painterResource`
 * badges measure and lay out cleanly at arbitrary viewport dimensions and font scales.
 */
internal class ShortWindowHostActivity : ComponentActivity() {
    companion object {
        @Volatile
        var configuredFontScale: Float = 1.0f
    }

    private var wrappedResources: Resources? = null

    override fun getResources(): Resources {
        if (baseContext == null) return super.getResources()
        val existing = wrappedResources
        if (existing != null) return existing
        return StubFallbackResources(super.getResources(), configuredFontScale).also {
            wrappedResources = it
        }
    }
}

@Suppress("DEPRECATION")
private class StubFallbackResources(
    base: Resources,
    fontScale: Float,
) : Resources(
    base.assets,
    DisplayMetrics().apply {
        setTo(base.displayMetrics)
        scaledDensity = density * fontScale
    },
    Configuration(base.configuration).apply {
        this.fontScale = fontScale
    },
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
 * Real Compose + Robolectric layout, scroll-reachability, and click-callback regression suite for R12:
 * - [AppLockOverlay] in 320dp short landscape / split-screen windows (1.0x & 1.5x font + system bars)
 *   must keep PIN `0`, `删除` (backspace), biometric, recovery, and exit controls reachable and clickable.
 * - [AddTransactionSheet] + [com.evenau25.qingjian.ui.add.CalculatorKeypad] in 240dp split-screen
 *   windows (1.0x & 1.5x font + system bars + IME toggle) must keep `关闭`, `0`, `退格`, `再记`, and
 *   `完成` reachable and clickable in both edit and create modes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ShortWindowReachabilityR2Test {

    private companion object {
        const val MIN_CLICKABLE_DP = 24f
    }

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val nowMs: Long = 1_760_000_000_000L

    private val ledger = Ledger(id = 1L, uid = "l-1", name = "日常账本", isDefault = true)
    private val catFood = Category(id = 1L, uid = "c-food", name = "餐饮", direction = Direction.EXPENSE)
    private val catTransit = Category(id = 2L, uid = "c-transit", name = "交通", direction = Direction.EXPENSE)
    private val catSalary = Category(id = 3L, uid = "c-sal", name = "工资", direction = Direction.INCOME)
    private val allCats = listOf(catFood, catTransit, catSalary)

    private val accWechat = Account(
        id = 1L,
        uid = "a-1",
        name = "微信零钱",
        nameNormalized = normalizeAccountName("微信零钱"),
        accountType = AccountType.ASSET,
        balanceCents = 100_000L,
        sortOrder = 1,
    )
    private val accCard = Account(
        id = 2L,
        uid = "a-2",
        name = "招商银行",
        nameNormalized = normalizeAccountName("招商银行"),
        accountType = AccountType.ASSET,
        balanceCents = 200_000L,
        sortOrder = 2,
    )
    private val allAccounts = listOf(accWechat, accCard)

    private fun sampleTx(
        id: Long = 42L,
        amountCents: Long = 12_300L,
        reviewState: TransactionReviewState = TransactionReviewState.POSTED,
    ): Transaction = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = ledger.id,
        type = TransactionKind.EXPENSE,
        amountCents = amountCents,
        categoryId = catFood.id,
        accountId = accWechat.id,
        toAccountId = null,
        accountEffectCents = if (reviewState == TransactionReviewState.POSTED) -amountCents else 0L,
        toAccountEffectCents = 0L,
        refundOfId = null,
        merchant = "瑞幸咖啡",
        note = "生椰拿铁",
        occurredAtMs = nowMs - 60_000L,
        timeExplicit = true,
        source = TransactionSource.MANUAL,
        origin = "",
        externalTxId = null,
        externalRefundId = null,
        reviewState = reviewState,
        duplicateOfId = null,
        recurringRuleId = null,
        recurringDueDay = null,
        importBatchId = null,
        createdAtMs = nowMs - 60_000L,
        updatedAtMs = nowMs - 60_000L,
    )

    private fun sampleState(txs: List<Transaction> = emptyList()): MainUiState = MainUiState(
        ledgers = listOf(ledger),
        activeLedger = ledger,
        accounts = allAccounts,
        allAccounts = allAccounts,
        categories = allCats,
        allCategories = allCats,
        allLedgerTransactions = txs,
        accountsById = allAccounts.associateBy { it.id },
        categoriesById = allCats.associateBy { it.id },
    )

    private fun lockedState(): AppLockState = AppLockState(
        isEnabled = true,
        isLocked = true,
        failedAttempts = 0,
        lockoutUntilMs = 0L,
        remainingLockoutMs = 0L,
    )

    @After
    fun resetHostState() {
        ShortWindowHostActivity.configuredFontScale = 1.0f
        ShadowDialog.getShownDialogs().forEach { dialog ->
            runCatching { if (dialog.isShowing) dialog.dismiss() }
        }
        ShadowDialog.reset()
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun `R12 AppLockOverlay PIN-only and PIN+biometric keep 0, backspace, and biometric reachable at 320dp landscape and narrow split-screen`() {
        val viewports = listOf(
            Triple(640, 320, 1.0f),
            Triple(640, 320, 1.5f),
            Triple(360, 320, 1.0f),
            Triple(360, 320, 1.5f),
        )
        for ((widthDp, heightDp, fontScale) in viewports) {
            for (canUseBiometric in listOf(false, true)) {
                val submittedPins = mutableListOf<String>()
                var biometricRequests = 0
                val label = "AppLockOverlay(${widthDp}x${heightDp}dp, font=${fontScale}x, bio=$canUseBiometric)"
                withComposeHost(widthDp = widthDp, heightDp = heightDp, fontScale = fontScale) { host ->
                    host.setContent {
                        AppLockOverlay(
                            lockState = lockedState(),
                            hasPin = true,
                            canUseBiometric = canUseBiometric,
                            errorText = null,
                            onRequestBiometric = { biometricRequests += 1 },
                            onSubmitPin = { submittedPins += it },
                            onRefreshLockState = {},
                            onExitApp = {},
                        )
                    }
                    // Simulate realistic status + navigation bar safeDrawing insets on a 320dp short window.
                    host.applySystemInsets(statusBarDp = 24, navBarDp = 16, imeDp = 0)

                    val root = host.activityRoot()
                    val initialBioRequests = biometricRequests

                    // Verify bottom-row `0` & `删除` directly first so short-window clipping fails on R12's exact controls.
                    host.assertReachable(root, "0", context = label)
                    host.assertReachable(root, "删除", context = label)

                    // Enter 1 -> 2 -> 3 -> backspace -> 0 -> 4 to prove both `删除` and `0` are reachable and wired.
                    host.reachAndClick(root, "1", context = label)
                    host.reachAndClick(root, "2", context = label)
                    host.reachAndClick(root, "3", context = label)
                    host.reachAndClick(root, "删除", context = label)
                    host.reachAndClick(root, "0", context = label)
                    host.reachAndClick(root, "4", context = label)

                    submittedPins shouldBe listOf("1204")

                    if (canUseBiometric) {
                        host.reachAndClick(root, "生物识别解锁", context = label)
                        (biometricRequests > initialBioRequests).shouldBeTrue()
                    }
                }
            }
        }
    }

    @Test
    fun `R12 AppLockOverlay biometric-only and no-credential recovery keep primary actions and exit reachable at 320dp`() {
        val viewports = listOf(
            Triple(640, 320, 1.0f),
            Triple(640, 320, 1.5f),
            Triple(360, 320, 1.5f),
        )
        for ((widthDp, heightDp, fontScale) in viewports) {
            // 1. BIOMETRIC_ONLY mode
            var bioClicks = 0
            var bioExitClicks = 0
            val bioLabel = "AppLockOverlay-BIOMETRIC_ONLY(${widthDp}x${heightDp}dp, font=${fontScale}x)"
            withComposeHost(widthDp = widthDp, heightDp = heightDp, fontScale = fontScale) { host ->
                host.setContent {
                    AppLockOverlay(
                        lockState = lockedState(),
                        hasPin = false,
                        canUseBiometric = true,
                        errorText = null,
                        onRequestBiometric = { bioClicks += 1 },
                        onSubmitPin = {},
                        onRefreshLockState = {},
                        onExitApp = { bioExitClicks += 1 },
                    )
                }
                host.applySystemInsets(statusBarDp = 24, navBarDp = 16, imeDp = 0)

                val root = host.activityRoot()
                val initialBio = bioClicks
                host.reachAndClick(root, "生物识别解锁", context = bioLabel)
                (bioClicks > initialBio).shouldBeTrue()
                host.reachAndClick(root, "退出应用", context = bioLabel)
                bioExitClicks shouldBe 1
            }

            // 2. NO_CREDENTIAL_RECOVERY mode
            var recoverClicks = 0
            var recoveryExitClicks = 0
            val recoveryLabel = "AppLockOverlay-RECOVERY(${widthDp}x${heightDp}dp, font=${fontScale}x)"
            withComposeHost(widthDp = widthDp, heightDp = heightDp, fontScale = fontScale) { host ->
                host.setContent {
                    AppLockOverlay(
                        lockState = lockedState(),
                        hasPin = false,
                        canUseBiometric = false,
                        errorText = null,
                        onRequestBiometric = {},
                        onSubmitPin = {},
                        onRefreshLockState = {},
                        onExitApp = { recoveryExitClicks += 1 },
                        onRecoverNoCredential = { recoverClicks += 1 },
                    )
                }
                host.applySystemInsets(statusBarDp = 24, navBarDp = 16, imeDp = 0)

                val root = host.activityRoot()
                host.reachAndClick(root, "安全关闭应用锁并进入", context = recoveryLabel)
                recoverClicks shouldBe 1
                host.reachAndClick(root, "退出应用", context = recoveryLabel)
                recoveryExitClicks shouldBe 1
            }
        }
    }

    @Test
    fun `R12 AddTransactionSheet edit mode keeps close, 0, backspace, and done reachable at 240dp split-screen with IME toggle`() {
        val cases = listOf(
            Triple(1.0f, TransactionReviewState.POSTED, "edit-POSTED-1.0x"),
            Triple(1.5f, TransactionReviewState.POSTED, "edit-POSTED-1.5x"),
            Triple(1.5f, TransactionReviewState.REVIEW, "edit-REVIEW-1.5x"),
        )
        for ((fontScale, reviewState, caseTag) in cases) {
            val existingTx = sampleTx(id = 42L, amountCents = 12_300L, reviewState = reviewState)
            val state = sampleState(listOf(existingTx))

            // Part A: Edit amount using 退格 -> 0, toggle IME on -> off, and save via 完成.
            var savedDraft: TransactionDraft? = null
            var savedEditId: Long? = null
            val dismissReasons = mutableListOf<AddSheetDismissReason>()
            withComposeHost(widthDp = 360, heightDp = 240, fontScale = fontScale) { host ->
                val open = mutableStateOf(true)
                host.setContent {
                    if (open.value) {
                        CompositionLocalProvider(LocalAppLocked provides false) {
                            AddTransactionSheet(
                                request = AddSheetRequest(key = 1L, editTxId = existingTx.id),
                                state = state,
                                zoneId = zone,
                                onSave = { draft, editTxId, _, _, onDone ->
                                    savedDraft = draft
                                    savedEditId = editTxId
                                    onDone(Result.success(existingTx.copy(amountCents = draft.amountCents)))
                                },
                                onManageCategories = {},
                                onDismiss = { _, reason ->
                                    dismissReasons += reason
                                    open.value = false
                                },
                                acquireController = { req, mainState, tz ->
                                    AddSheetStateController.create(
                                        request = req,
                                        mainState = mainState,
                                        zoneId = tz,
                                        nowMs = nowMs,
                                        draftStorage = InMemoryAddSheetDraftStorage(),
                                    )
                                },
                                isRequestActive = { open.value },
                            )
                        }
                    }
                }
                val sheetRoot = host.modalSheetRoot(context = caseTag)
                host.applySystemInsets(statusBarDp = 0, navBarDp = 16, imeDp = 0)

                // Verify edit-mode keypad bottom-row controls (`完成`, `0`, `退格`) and `关闭` before IME toggle.
                host.assertReachable(sheetRoot, "关闭", context = "$caseTag-initial")
                host.assertReachable(sheetRoot, "完成", context = "$caseTag-initial")
                host.assertReachable(sheetRoot, "0", context = "$caseTag-initial")
                host.assertReachable(sheetRoot, "退格", context = "$caseTag-initial")

                // Toggle IME ON (simulating tapping note/merchant field in split-screen), verify `关闭` and top-bar `完成` stay reachable,
                // then toggle IME OFF so keypad must return with `退格`, `0`, and `完成` reachable & clickable.
                host.applySystemInsets(statusBarDp = 0, navBarDp = 16, imeDp = 80)
                host.assertReachable(sheetRoot, "关闭", context = "$caseTag-imeOn")
                host.assertReachable(sheetRoot, "完成", context = "$caseTag-imeOn")
                host.applySystemInsets(statusBarDp = 0, navBarDp = 16, imeDp = 0)

                host.reachAndClick(sheetRoot, "退格", context = "$caseTag-imeOff")
                host.reachAndClick(sheetRoot, "0", context = "$caseTag-imeOff")
                host.reachAndClick(sheetRoot, "完成", context = "$caseTag-imeOff")

                savedEditId shouldBe existingTx.id
                savedDraft?.amountCents shouldBe 12_000L
                dismissReasons shouldBe listOf(AddSheetDismissReason.SAVE_COMPLETED)
            }

            // Part B: Verify `关闭` cancels edit mode cleanly at 240dp.
            val cancelReasons = mutableListOf<AddSheetDismissReason>()
            withComposeHost(widthDp = 360, heightDp = 240, fontScale = fontScale) { host ->
                val open = mutableStateOf(true)
                host.setContent {
                    if (open.value) {
                        CompositionLocalProvider(LocalAppLocked provides false) {
                            AddTransactionSheet(
                                request = AddSheetRequest(key = 2L, editTxId = existingTx.id),
                                state = state,
                                zoneId = zone,
                                onSave = { _, _, _, _, _ -> throw AssertionError("Save should not fire on cancel") },
                                onManageCategories = {},
                                onDismiss = { _, reason ->
                                    cancelReasons += reason
                                    open.value = false
                                },
                                acquireController = { req, mainState, tz ->
                                    AddSheetStateController.create(
                                        request = req,
                                        mainState = mainState,
                                        zoneId = tz,
                                        nowMs = nowMs,
                                        draftStorage = InMemoryAddSheetDraftStorage(),
                                    )
                                },
                                isRequestActive = { open.value },
                            )
                        }
                    }
                }
                val sheetRoot = host.modalSheetRoot(context = "$caseTag-cancel")
                host.applySystemInsets(statusBarDp = 0, navBarDp = 16, imeDp = 0)
                host.reachAndClick(sheetRoot, "关闭", context = "$caseTag-cancel")
                cancelReasons shouldBe listOf(AddSheetDismissReason.USER_CANCEL)
            }
        }
    }

    @Test
    fun `R12 AddTransactionSheet create mode keeps close, save-and-continue, 0, backspace, and done reachable at 240dp split-screen`() {
        for (fontScale in listOf(1.0f, 1.5f)) {
            val tag = "create-240dp-${fontScale}x"
            val savedAmounts = mutableListOf<Long>()
            val dismissReasons = mutableListOf<AddSheetDismissReason>()
            val state = sampleState()

            withComposeHost(widthDp = 360, heightDp = 240, fontScale = fontScale) { host ->
                val open = mutableStateOf(true)
                host.setContent {
                    if (open.value) {
                        CompositionLocalProvider(LocalAppLocked provides false) {
                            AddTransactionSheet(
                                request = AddSheetRequest(key = 10L),
                                state = state,
                                zoneId = zone,
                                onSave = { draft, editTxId, _, _, onDone ->
                                    editTxId shouldBe null
                                    savedAmounts += draft.amountCents
                                    onDone(Result.success(sampleTx(id = 100L + savedAmounts.size, amountCents = draft.amountCents)))
                                },
                                onManageCategories = {},
                                onDismiss = { _, reason ->
                                    dismissReasons += reason
                                    open.value = false
                                },
                                acquireController = { req, mainState, tz ->
                                    AddSheetStateController.create(
                                        request = req,
                                        mainState = mainState,
                                        zoneId = tz,
                                        nowMs = nowMs,
                                        draftStorage = InMemoryAddSheetDraftStorage(),
                                    )
                                },
                                isRequestActive = { open.value },
                            )
                        }
                    }
                }
                val sheetRoot = host.modalSheetRoot(context = tag)
                host.applySystemInsets(statusBarDp = 0, navBarDp = 16, imeDp = 0)

                host.assertReachable(sheetRoot, "关闭", context = tag)
                // First entry: 1 -> 5 -> 退格 -> 0 = ¥10 via `再记` (keepOpen)
                host.reachAndClick(sheetRoot, "1", context = tag)
                host.reachAndClick(sheetRoot, "5", context = tag)
                host.reachAndClick(sheetRoot, "退格", context = tag)
                host.reachAndClick(sheetRoot, "0", context = tag)
                host.reachAndClick(sheetRoot, "再记", context = tag)

                // Second entry: 2 -> 0 = ¥20 via `完成`
                host.reachAndClick(sheetRoot, "2", context = tag)
                host.reachAndClick(sheetRoot, "0", context = tag)
                host.reachAndClick(sheetRoot, "完成", context = tag)

                savedAmounts shouldBe listOf(1_000L, 2_000L)
                dismissReasons shouldBe listOf(AddSheetDismissReason.SAVE_COMPLETED)
            }
        }
    }

    @Test
    fun `R12 normal portrait 411x800dp keeps AppLockOverlay and AddTransactionSheet primary controls immediately clickable without scroll`() {
        // 1. AppLockOverlay in standard portrait
        val pins = mutableListOf<String>()
        withComposeHost(widthDp = 411, heightDp = 800, fontScale = 1.0f) { host ->
            host.setContent {
                AppLockOverlay(
                    lockState = lockedState(),
                    hasPin = true,
                    canUseBiometric = false,
                    errorText = null,
                    onRequestBiometric = {},
                    onSubmitPin = { pins += it },
                    onRefreshLockState = {},
                    onExitApp = {},
                )
            }
            val root = host.activityRoot()
            host.assertImmediatelyClickable(root, "0", context = "portrait-AppLockOverlay")
            host.assertImmediatelyClickable(root, "删除", context = "portrait-AppLockOverlay")
            host.reachAndClick(root, "1", context = "portrait-AppLockOverlay")
            host.reachAndClick(root, "0", context = "portrait-AppLockOverlay")
            host.reachAndClick(root, "2", context = "portrait-AppLockOverlay")
            host.reachAndClick(root, "3", context = "portrait-AppLockOverlay")
            pins shouldBe listOf("1023")
        }

        // 2. AddTransactionSheet edit mode in standard portrait
        val existingTx = sampleTx(id = 99L, amountCents = 4_500L)
        var savedId: Long? = null
        withComposeHost(widthDp = 411, heightDp = 800, fontScale = 1.0f) { host ->
            val open = mutableStateOf(true)
            host.setContent {
                if (open.value) {
                    CompositionLocalProvider(LocalAppLocked provides false) {
                        AddTransactionSheet(
                            request = AddSheetRequest(key = 20L, editTxId = existingTx.id),
                            state = sampleState(listOf(existingTx)),
                            zoneId = zone,
                            onSave = { draft, editTxId, _, _, onDone ->
                                savedId = editTxId
                                onDone(Result.success(existingTx.copy(amountCents = draft.amountCents)))
                            },
                            onManageCategories = {},
                            onDismiss = { _, _ -> open.value = false },
                            acquireController = { req, mainState, tz ->
                                AddSheetStateController.create(
                                    request = req,
                                    mainState = mainState,
                                    zoneId = tz,
                                    nowMs = nowMs,
                                    draftStorage = InMemoryAddSheetDraftStorage(),
                                )
                            },
                            isRequestActive = { open.value },
                        )
                    }
                }
            }
            val sheetRoot = host.modalSheetRoot(context = "portrait-AddTransactionSheet")
            host.assertImmediatelyClickable(sheetRoot, "关闭", context = "portrait-AddTransactionSheet")
            host.assertImmediatelyClickable(sheetRoot, "0", context = "portrait-AddTransactionSheet")
            host.assertImmediatelyClickable(sheetRoot, "退格", context = "portrait-AddTransactionSheet")
            host.assertImmediatelyClickable(sheetRoot, "完成", context = "portrait-AddTransactionSheet")
            host.reachAndClick(sheetRoot, "完成", context = "portrait-AddTransactionSheet")
            savedId shouldBe existingTx.id
        }
    }

    private fun withComposeHost(
        widthDp: Int,
        heightDp: Int,
        fontScale: Float,
        block: (ComposeViewportHost) -> Unit,
    ) {
        ShadowDialog.reset()
        Settings.Global.putFloat(
            RuntimeEnvironment.getApplication().contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            0f,
        )
        val orientation = if (widthDp > heightDp) "land" else "port"
        RuntimeEnvironment.setQualifiers("w${widthDp}dp-h${heightDp}dp-$orientation-mdpi")
        RuntimeEnvironment.setFontScale(fontScale)
        ShortWindowHostActivity.configuredFontScale = fontScale

        val controller = Robolectric.buildActivity(ShortWindowHostActivity::class.java).setup()
        val host = ComposeViewportHost(
            controller = controller,
            widthDp = widthDp,
            heightDp = heightDp,
            fontScale = fontScale,
        )
        try {
            block(host)
        } finally {
            host.dispose()
        }
    }

    private inner class ComposeViewportHost(
        private val controller: ActivityController<ShortWindowHostActivity>,
        val widthDp: Int,
        val heightDp: Int,
        val fontScale: Float,
    ) {
        val activity: ShortWindowHostActivity get() = controller.get()
        val widthPx: Float get() = widthDp.toFloat()
        val heightPx: Float get() = heightDp.toFloat()
        private val minTapPx: Float = MIN_CLICKABLE_DP

        fun setContent(content: @Composable () -> Unit) {
            activity.setContent {
                QingJianTheme(darkTheme = false) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(density = 1f, fontScale = fontScale),
                    ) {
                        Box(modifier = Modifier.size(width = widthDp.dp, height = heightDp.dp)) {
                            content()
                        }
                    }
                }
            }
            pumpFrames(30)
        }

        fun activityRoot(): RootForTest {
            pumpFrames(5)
            val roots = mutableListOf<RootForTest>()
            collectRoots(activity.window.decorView, roots)
            return roots.firstOrNull()
                ?: error("No Compose RootForTest found in activity decorView (${widthDp}x${heightDp}dp)")
        }

        fun modalSheetRoot(context: String): RootForTest {
            // Pump frames with per-frame dialog measure/layout so Material3 ModalBottomSheet
            // computes draggable anchors and settles its `sheetState.show()` animation to Expanded.
            pumpFrames(40)
            val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing }
                ?: error("[$context] Expected ModalBottomSheet dialog to be showing")
            val decor = dialog.window?.decorView
                ?: error("[$context] ModalBottomSheet dialog has no decorView")
            val roots = mutableListOf<RootForTest>()
            collectRoots(decor, roots)
            val root = roots.lastOrNull()
                ?: error("[$context] No Compose RootForTest found inside ModalBottomSheet dialog")
            root.measureAndLayoutForTest()
            val closeNode = findClickableNode(root, "关闭")
                ?: error("[$context] ModalBottomSheet did not render '关闭' button after settling")
            if (closeNode.boundsInRoot.top >= heightPx) {
                throw AssertionError(
                    "[$context] ModalBottomSheet remained off-screen below viewport: " +
                        "decor=${decor.width}x${decor.height}, closeBounds=${closeNode.boundsInRoot}",
                )
            }
            return root
        }

        fun applySystemInsets(statusBarDp: Int, navBarDp: Int, imeDp: Int) {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusBarDp, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navBarDp))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeDp))
                .build()
            ViewCompat.dispatchApplyWindowInsets(activity.window.decorView, insets)
            ShadowDialog.getShownDialogs()
                .filter { it.isShowing }
                .mapNotNull { it.window?.decorView }
                .forEach { decor -> ViewCompat.dispatchApplyWindowInsets(decor, insets) }
            pumpFrames(15)
        }

        fun assertImmediatelyClickable(root: RootForTest, label: String, context: String) {
            root.measureAndLayoutForTest()
            val node = findClickableNode(root, label)
                ?: error("[$context] Missing clickable control '$label'")
            val visible = visibleClickableRect(node)
            if (!isVisiblyClickable(node)) {
                throw AssertionError(
                    "[$context] Control '$label' is not immediately clickable without scroll: " +
                        "size=${node.size}, boundsInRoot=${node.boundsInRoot}, visible=$visible, viewport=${widthDp}x${heightDp}dp",
                )
            }
        }

        fun assertReachable(root: RootForTest, label: String, context: String): SemanticsNode =
            scrollUntilClickable(root, label, context)

        fun reachAndClick(root: RootForTest, label: String, context: String) {
            val node = scrollUntilClickable(root, label, context)
            val clickAction = node.config.getOrNull(SemanticsActions.OnClick)?.action
                ?: error("[$context] Control '$label' lost OnClick action")
            val handled = clickAction.invoke()
            if (!handled) {
                throw AssertionError("[$context] OnClick action returned false for control '$label'")
            }
            pumpFrames(20)
        }

        private fun scrollUntilClickable(
            root: RootForTest,
            label: String,
            context: String,
        ): SemanticsNode {
            root.measureAndLayoutForTest()
            val initial = findClickableNode(root, label)
                ?: error("[$context] Missing clickable control '$label' in semantics tree")
            if (isVisiblyClickable(initial)) return initial

            val initialScrollable = findVerticalScrollableAncestor(initial)
            if (initialScrollable == null) {
                val visible = visibleClickableRect(initial)
                throw AssertionError(
                    "[$context] Control '$label' is clipped/unreachable (no vertical scroll container): " +
                        "size=${initial.size}, boundsInRoot=${initial.boundsInRoot}, visible=$visible, viewport=${widthDp}x${heightDp}dp",
                )
            }
            val scrollableId = initialScrollable.id
            val initialRange = initialScrollable.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
            if (initialRange == null || initialRange.maxValue() <= 0f) {
                val visible = visibleClickableRect(initial)
                throw AssertionError(
                    "[$context] Control '$label' is clipped/unreachable (vertical scroll maxValue=${initialRange?.maxValue()}): " +
                        "size=${initial.size}, boundsInRoot=${initial.boundsInRoot}, visible=$visible, viewport=${widthDp}x${heightDp}dp",
                )
            }

            val stepPx = maxOf(initialScrollable.boundsInRoot.height * 0.45f, 40f)

            // Sweep downward from current scroll position toward bottom.
            repeat(30) {
                val target = findClickableNode(root, label)
                if (target != null && isVisiblyClickable(target)) return target
                val scrollable = findNodeById(root, scrollableId) ?: return@repeat
                val range = scrollable.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) ?: return@repeat
                val scrollBy = scrollable.config.getOrNull(SemanticsActions.ScrollBy)?.action ?: return@repeat
                val current = range.value()
                val max = range.maxValue()
                if (current >= max - 1f) return@repeat
                scrollBy.invoke(0f, minOf(stepPx, max - current + 1f))
                pumpFrames(35)
                root.measureAndLayoutForTest()
            }

            findClickableNode(root, label)?.let { if (isVisiblyClickable(it)) return it }

            // Sweep upward back toward top in case the target was above the current scroll offset.
            repeat(30) {
                val target = findClickableNode(root, label)
                if (target != null && isVisiblyClickable(target)) return target
                val scrollable = findNodeById(root, scrollableId) ?: return@repeat
                val range = scrollable.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) ?: return@repeat
                val scrollBy = scrollable.config.getOrNull(SemanticsActions.ScrollBy)?.action ?: return@repeat
                val current = range.value()
                if (current <= 1f) return@repeat
                scrollBy.invoke(0f, -minOf(stepPx, current + 1f))
                pumpFrames(35)
                root.measureAndLayoutForTest()
            }

            val finalTarget = findClickableNode(root, label)
            if (finalTarget != null && isVisiblyClickable(finalTarget)) return finalTarget

            val finalScrollable = findNodeById(root, scrollableId)
            val finalRange = finalScrollable?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
            val finalVisible = finalTarget?.let(::visibleClickableRect) ?: Rect.Zero
            throw AssertionError(
                "[$context] Control '$label' remained unreachable even after full vertical scroll sweep: " +
                    "size=${finalTarget?.size}, boundsInRoot=${finalTarget?.boundsInRoot}, " +
                    "visible=$finalVisible, scroll=${finalRange?.value()}/${finalRange?.maxValue()}, " +
                    "viewport=${widthDp}x${heightDp}dp",
            )
        }

        private fun isVisiblyClickable(node: SemanticsNode): Boolean {
            if (node.config.getOrNull(SemanticsActions.OnClick)?.action == null) return false
            if (node.config.getOrNull(SemanticsProperties.Disabled) != null) return false
            if (node.size.width <= 0 || node.size.height <= 0) return false
            val visible = visibleClickableRect(node)
            return visible.width >= minTapPx && visible.height >= minTapPx
        }

        private fun visibleClickableRect(node: SemanticsNode): Rect {
            val bounds = node.boundsInRoot
            var left = maxOf(bounds.left, 0f)
            var top = maxOf(bounds.top, 0f)
            var right = minOf(bounds.right, widthPx)
            var bottom = minOf(bounds.bottom, heightPx)
            var ancestor = node.parent
            while (ancestor != null) {
                val clips = ancestor.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null ||
                    ancestor.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) != null
                if (clips) {
                    val ab = ancestor.boundsInRoot
                    left = maxOf(left, ab.left)
                    top = maxOf(top, ab.top)
                    right = minOf(right, ab.right)
                    bottom = minOf(bottom, ab.bottom)
                }
                ancestor = ancestor.parent
            }
            return if (right <= left || bottom <= top) Rect.Zero else Rect(left, top, right, bottom)
        }

        private fun findClickableNode(root: RootForTest, label: String): SemanticsNode? {
            val matches = mutableListOf<SemanticsNode>()
            walkSemantics(root.semanticsOwner.rootSemanticsNode) { node ->
                val hasClick = node.config.getOrNull(SemanticsActions.OnClick)?.action != null
                if (!hasClick) return@walkSemantics
                val textMatch = node.config.getOrNull(SemanticsProperties.Text)
                    ?.any { it.text == label } == true
                val descMatch = node.config.getOrNull(SemanticsProperties.ContentDescription)
                    ?.any { it == label } == true
                if (textMatch || descMatch) {
                    matches += node
                }
            }
            return matches.firstOrNull { isVisiblyClickable(it) } ?: matches.firstOrNull()
        }

        private fun findNodeById(root: RootForTest, id: Int): SemanticsNode? {
            var found: SemanticsNode? = null
            walkSemantics(root.semanticsOwner.rootSemanticsNode) { node ->
                if (node.id == id) found = node
            }
            return found
        }

        private fun findVerticalScrollableAncestor(node: SemanticsNode): SemanticsNode? {
            var cur = node.parent
            while (cur != null) {
                val hasRange = cur.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
                val hasAction = cur.config.getOrNull(SemanticsActions.ScrollBy)?.action != null
                if (hasRange && hasAction) return cur
                cur = cur.parent
            }
            return null
        }

        private fun walkSemantics(node: SemanticsNode, visit: (SemanticsNode) -> Unit) {
            visit(node)
            node.children.forEach { child -> walkSemantics(child, visit) }
        }

        private fun collectRoots(view: View, out: MutableList<RootForTest>) {
            if (view is RootForTest && out.none { it === view }) {
                out += view
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    collectRoots(view.getChildAt(i), out)
                }
            }
        }

        private fun syncAllWindowLayouts() {
            ensureViewSized(activity.window.decorView)
            val allRoots = mutableListOf<RootForTest>()
            collectRoots(activity.window.decorView, allRoots)
            ShadowDialog.getShownDialogs()
                .filter { it.isShowing }
                .forEach { dialog ->
                    dialog.window?.let { win ->
                        win.setLayout(widthDp, heightDp)
                        val decor = win.decorView
                        ensureViewSized(decor)
                        collectRoots(decor, allRoots)
                    }
                }
            allRoots.forEach { it.measureAndLayoutForTest() }
        }

        private fun ensureViewSized(view: View) {
            if (view.width != widthDp || view.height != heightDp || view.isLayoutRequested) {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(heightDp, View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, widthDp, heightDp)
            }
        }

        private fun pumpFrames(frames: Int, stepMs: Long = 16L) {
            syncAllWindowLayouts()
            repeat(frames) {
                ShadowLooper.idleMainLooper(stepMs, TimeUnit.MILLISECONDS)
                syncAllWindowLayouts()
            }
            ShadowLooper.idleMainLooper()
            syncAllWindowLayouts()
        }

        fun dispose() {
            ShadowDialog.getShownDialogs().forEach { dialog ->
                runCatching { if (dialog.isShowing) dialog.dismiss() }
            }
            pumpFrames(5)
            runCatching { controller.pause().stop().destroy() }
            ShadowLooper.idleMainLooper()
        }
    }
}
