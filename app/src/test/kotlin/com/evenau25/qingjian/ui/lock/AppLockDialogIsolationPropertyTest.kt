/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.lock

import android.view.WindowManager
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.nav.AppLockUiGate
import com.evenau25.qingjian.ui.nav.resolveAppLockUiGate
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.enum
import org.junit.Test
import java.io.File

/**
 * Property and source-guard unit tests for `REG-03`:
 * - Both `LOADING_MASK` and `LOCKED` run inside a fullscreen non-cancelable standalone Compose
 *   `Dialog` window (`usePlatformDefaultWidth = false`, `dismissOnBackPress = false`,
 *   `dismissOnClickOutside = false`, `decorFitsSystemWindows = false`).
 * - `LocalAppLocked` maps `lockGate != UNLOCKED` and suppresses all in-app `AlertDialog`,
 *   `DatePickerDialog`, and `ModalBottomSheet` windows while locked or loading.
 * - Platform `BiometricPrompt` remains bound directly to host `MainActivity` (`this`) rather than
 *   the dialog's `ContextThemeWrapper`.
 */
@OptIn(ExperimentalKotest::class)
class AppLockDialogIsolationPropertyTest {

    private companion object {
        val MODAL_CALL_REGEX = Regex("""\b(AlertDialog|DatePickerDialog|ModalBottomSheet)\s*\(""")
    }

    @Test
    fun `REG-03 lock gate maps LOADING_MASK and LOCKED to locked dialog state and suppresses modals`() = runBugProperty(
        bugId = "REG-03",
        testName = "lock_gate_dialog_and_modal_suppression_policy",
    ) { config ->
        checkAll(
            config.copy(iterations = AppLockUiGate.entries.size * 2),
            Exhaustive.enum<AppLockUiGate>(),
            Exhaustive.boolean(),
        ) { gate, requested ->
            val locked = isAppLockedForGate(gate)
            val showLockDialog = shouldShowLockDialog(gate)
            val showInAppModal = shouldShowInAppModal(appLocked = locked, requested = requested)
            val clearSensitive = shouldClearSensitiveSecurityDialogs(locked)

            when (gate) {
                AppLockUiGate.LOADING_MASK,
                AppLockUiGate.LOCKED,
                AppLockUiGate.CONFIG_ERROR,
                -> {
                    locked.shouldBeTrue()
                    showLockDialog.shouldBeTrue()
                    showInAppModal.shouldBeFalse()
                    clearSensitive.shouldBeTrue()
                }
                AppLockUiGate.UNLOCKED -> {
                    locked.shouldBeFalse()
                    showLockDialog.shouldBeFalse()
                    showInAppModal shouldBe requested
                    clearSensitive.shouldBeFalse()
                }
            }
        }
    }

    @Test
    fun `REG-03 resolved lock states never allow in-app modals while loading or locked`() = runBugProperty(
        bugId = "REG-03",
        testName = "resolved_lock_state_modal_gating_invariant",
    ) { config ->
        checkAll(
            config,
            Arb.boolean(),
            Arb.boolean(),
            Arb.boolean(),
            Arb.boolean(),
            Arb.boolean(),
        ) { enabled, locked, relockPending, settingEnabled, modalRequested ->
            // Cold-start null lockState always keeps lock dialog up and suppresses in-app modals.
            val coldGate = resolveAppLockUiGate(
                lockState = null,
                hasLockUseCase = true,
                relockPending = relockPending,
                lockSettingEnabled = settingEnabled,
            )
            coldGate shouldBe AppLockUiGate.LOADING_MASK
            shouldShowLockDialog(coldGate).shouldBeTrue()
            shouldShowInAppModal(isAppLockedForGate(coldGate), modalRequested).shouldBeFalse()

            val state = AppLockState(
                isEnabled = enabled,
                isLocked = locked,
                failedAttempts = 0,
                lockoutUntilMs = 0L,
                remainingLockoutMs = 0L,
            )
            val gate = resolveAppLockUiGate(
                lockState = state,
                hasLockUseCase = true,
                relockPending = relockPending,
                lockSettingEnabled = settingEnabled,
            )
            val appLocked = isAppLockedForGate(gate)
            if (gate != AppLockUiGate.UNLOCKED) {
                shouldShowLockDialog(gate).shouldBeTrue()
                shouldShowInAppModal(appLocked, requested = true).shouldBeFalse()
            } else {
                shouldShowLockDialog(gate).shouldBeFalse()
                shouldShowInAppModal(appLocked, requested = modalRequested) shouldBe modalRequested
            }
        }
    }

    @Test
    fun `REG-03 lock dialog properties enforce non-cancelable fullscreen edge-to-edge isolation`() = runBugProperty(
        bugId = "REG-03",
        testName = "lock_dialog_properties_and_bar_contrast",
        iterations = 1,
    ) { _ ->
        AppLockDialogProperties.usePlatformDefaultWidth.shouldBeFalse()
        AppLockDialogProperties.dismissOnBackPress.shouldBeFalse()
        AppLockDialogProperties.dismissOnClickOutside.shouldBeFalse()
        AppLockDialogProperties.decorFitsSystemWindows.shouldBeFalse()

        isSystemBarAppearanceLight(isDarkTheme = true).shouldBeFalse()
        isSystemBarAppearanceLight(isDarkTheme = false).shouldBeTrue()
    }

    @Test
    fun `REG-03 every UI modal file gates on LocalAppLocked and BiometricPrompt stays host-Activity bound`() = runBugProperty(
        bugId = "REG-03",
        testName = "all_ui_modals_gated_and_biometric_host_safe",
        iterations = 1,
    ) { _ ->
        val repoRoot = locateRepoRoot()
        val uiDir = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui")
        require(uiDir.isDirectory) { "Missing UI directory at ${uiDir.absolutePath}" }

        val modalFiles = uiDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { MODAL_CALL_REGEX.containsMatchIn(it.readText(Charsets.UTF_8)) }
            .toList()

        val modalFileNames = modalFiles.map(File::getName)
        modalFileNames shouldContainAll listOf(
            "SecurityLockDialogs.kt",
            "HomeScreen.kt",
            "TransactionDetailSheet.kt",
            "ConfirmDeleteDialog.kt",
            "AddTransactionSheet.kt",
            "AddSheetPickers.kt",
            "HomePickers.kt",
            "HomeFilterBar.kt",
            "AccountDetailScreen.kt",
            "AccountEditScreen.kt",
            "BudgetManageScreen.kt",
            "CategoryManageScreen.kt",
            "LedgerManageScreen.kt",
            "MerchantRuleManageScreen.kt",
            "RecurringManageScreen.kt",
            "AboutLicenseScreen.kt",
            "DataBackupImportScreen.kt",
            "RootCenterCards.kt",
            "RootCenterBankAndDebugCards.kt",
        )

        val ungated = modalFiles
            .filterNot { it.readText(Charsets.UTF_8).contains("LocalAppLocked") }
            .map { it.relativeTo(repoRoot).invariantSeparatorsPath }
        ungated.shouldBeEmpty()

        val appRootText = File(uiDir, "nav/AppRoot.kt").readText(Charsets.UTF_8)
        appRootText shouldContain "CompositionLocalProvider(LocalAppLocked provides appLocked)"
        appRootText shouldContain "AppLockGateDialog("

        val securityPrefsText = File(uiDir, "mine/SecurityPrefsScreen.kt").readText(Charsets.UTF_8)
        securityPrefsText shouldContain "LocalAppLocked.current"
        securityPrefsText shouldContain "shouldClearSensitiveSecurityDialogs(appLocked)"

        val dialogHostText = File(uiDir, "lock/AppLockDialogHost.kt").readText(Charsets.UTF_8)
        dialogHostText shouldContain "AppLockUiGate.LOADING_MASK"
        dialogHostText shouldContain "AppLockUiGate.LOCKED"
        dialogHostText shouldContain "AppLockUiGate.CONFIG_ERROR"
        dialogHostText shouldContain "Dialog("
        dialogHostText shouldContain "AppLockDialogProperties"

        val configErrorOverlayText = File(uiDir, "lock/AppLockConfigErrorOverlay.kt").readText(Charsets.UTF_8)
        configErrorOverlayText shouldContain "resolveAppLockConfigErrorMode"
        configErrorOverlayText.contains("LocalContext").shouldBeFalse()
        MODAL_CALL_REGEX.containsMatchIn(configErrorOverlayText).shouldBeFalse()
        Regex("""\b(TextField|OutlinedTextField|BasicTextField|EditText)\b""")
            .containsMatchIn(configErrorOverlayText)
            .shouldBeFalse()

        // BiometricPrompt must remain bound directly to MainActivity (`this`), never Dialog's LocalContext.
        val mainActivityText = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/MainActivity.kt")
            .readText(Charsets.UTF_8)
        mainActivityText shouldContain "BiometricPrompt.Builder(this)"
        mainActivityText shouldContain "onLaunchBiometric = ::authenticateWithPlatformBiometric"

        val lockOverlayText = File(uiDir, "lock/AppLockOverlay.kt").readText(Charsets.UTF_8)
        lockOverlayText.contains("LocalContext").shouldBeFalse()
    }

    @Test
    fun `REG-22 host IME dismissal covers LOADING_MASK and LOCKED outside Dialog and keeps PIN keypad EditText-free`() =
        runBugProperty(
            bugId = "REG-22",
            testName = "host_ime_dismissal_and_focus_clear_outside_dialog",
        ) { config ->
            checkAll(
                config.copy(iterations = AppLockUiGate.entries.size),
                Exhaustive.enum<AppLockUiGate>(),
            ) { gate ->
                val expectedDismiss = gate != AppLockUiGate.UNLOCKED
                shouldDismissHostImeForGate(gate) shouldBe expectedDismiss
            }

            APP_LOCK_DIALOG_SOFT_INPUT_MODE shouldBe WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN

            val repoRoot = locateRepoRoot()
            val uiDir = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui")
            val dialogHostText = File(uiDir, "lock/AppLockDialogHost.kt").readText(Charsets.UTF_8)

            // Verify host-Activity focus clearing & IME dismissal run BEFORE Dialog(...) in AppLockDialogHost.
            val hostFnStart = dialogHostText.indexOf("internal fun AppLockDialogHost(")
            val gateFnStart = dialogHostText.indexOf("internal fun AppLockGateDialog(")
            (hostFnStart >= 0 && gateFnStart > hostFnStart).shouldBeTrue()
            val hostFnBody = dialogHostText.substring(hostFnStart, gateFnStart)
            val dialogCallIdx = hostFnBody.indexOf("Dialog(")
            (dialogCallIdx > 0).shouldBeTrue()
            val beforeDialog = hostFnBody.substring(0, dialogCallIdx)
            val insideDialog = hostFnBody.substring(dialogCallIdx)

            beforeDialog shouldContain "LocalView.current"
            beforeDialog shouldContain "LocalFocusManager.current"
            beforeDialog shouldContain "LocalSoftwareKeyboardController.current"
            beforeDialog shouldContain "dismissHostWindowImeAndFocus("
            insideDialog.contains("LocalSoftwareKeyboardController").shouldBeFalse()

            dialogHostText shouldContain "shouldDismissHostImeForGate"
            dialogHostText shouldContain "focusManager.clearFocus(force = true)"
            dialogHostText shouldContain "WindowInsetsCompat.Type.ime()"
            dialogHostText shouldContain "InputMethodManager"
            dialogHostText shouldContain "window.setSoftInputMode(APP_LOCK_DIALOG_SOFT_INPUT_MODE)"

            // AppLockOverlay uses a custom Compose PIN keypad (zero system text input fields),
            // so SOFT_INPUT_STATE_ALWAYS_HIDDEN on the lock Dialog window is safe for PIN entry.
            val lockOverlayText = File(uiDir, "lock/AppLockOverlay.kt").readText(Charsets.UTF_8)
            Regex("""\b(TextField|OutlinedTextField|BasicTextField|EditText)\b""")
                .containsMatchIn(lockOverlayText)
                .shouldBeFalse()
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
