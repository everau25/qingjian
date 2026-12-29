/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.lock

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.ui.nav.AppLockUiGate

/**
 * Ambient lock-gate flag provided by `AppRoot` (`true` whenever `lockGate != UNLOCKED`).
 * In-app `AlertDialog`, `DatePickerDialog`, and `ModalBottomSheet` windows suppress themselves
 * while locked so independent Dialog Windows cannot stay visible or interactive over lock.
 */
val LocalAppLocked: ProvidableCompositionLocal<Boolean> = compositionLocalOf { false }

internal const val APP_LOCK_DIALOG_SOFT_INPUT_MODE: Int =
    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN

internal val AppLockDialogProperties: DialogProperties = DialogProperties(
    dismissOnBackPress = false,
    dismissOnClickOutside = false,
    usePlatformDefaultWidth = false,
    decorFitsSystemWindows = false,
)

internal fun isAppLockedForGate(gate: AppLockUiGate): Boolean =
    gate != AppLockUiGate.UNLOCKED

internal fun shouldShowLockDialog(gate: AppLockUiGate): Boolean =
    gate != AppLockUiGate.UNLOCKED

internal fun shouldDismissHostImeForGate(gate: AppLockUiGate): Boolean =
    gate != AppLockUiGate.UNLOCKED

internal fun shouldShowInAppModal(appLocked: Boolean, requested: Boolean = true): Boolean =
    !appLocked && requested

internal fun shouldClearSensitiveSecurityDialogs(appLocked: Boolean): Boolean =
    appLocked

internal fun isSystemBarAppearanceLight(isDarkTheme: Boolean): Boolean =
    !isDarkTheme

internal data class LockVerifyUiUpdate(
    val nextLockState: AppLockState,
    val nextErrorText: String?,
    val bumpErrorSeq: Boolean,
)

/**
 * Resolves the UI state transition for an asynchronous PIN or biometric unlock attempt.
 * Drops stale `Unlocked` snapshots whenever [currentGeneration] advanced after [attemptGeneration]
 * (e.g. concurrent `ACTION_SCREEN_OFF` relock) so UI state can never revert to unlocked.
 */
internal fun resolvePinVerifyUiUpdate(
    result: PinVerifyResult,
    attemptGeneration: Long,
    currentGeneration: Long,
    includeWrongPinMessage: Boolean = true,
): LockVerifyUiUpdate? = when (result) {
    is PinVerifyResult.Unlocked -> if (currentGeneration == attemptGeneration) {
        LockVerifyUiUpdate(result.state, nextErrorText = null, bumpErrorSeq = false)
    } else {
        null
    }
    is PinVerifyResult.Stale -> LockVerifyUiUpdate(result.state, nextErrorText = null, bumpErrorSeq = false)
    is PinVerifyResult.StorageError -> LockVerifyUiUpdate(result.state, nextErrorText = null, bumpErrorSeq = false)
    is PinVerifyResult.LockedOut -> LockVerifyUiUpdate(
        result.state,
        nextErrorText = "已临时锁定，请稍后再试",
        bumpErrorSeq = true,
    )
    is PinVerifyResult.WrongPin -> LockVerifyUiUpdate(
        result.state,
        nextErrorText = if (includeWrongPinMessage) "PIN 码错误，还可重试 ${result.remainingAttempts} 次" else null,
        bumpErrorSeq = true,
    )
}

/**
 * Fullscreen non-cancelable standalone Compose [Dialog] host covering the entire display with an
 * opaque background (zero dim-gap bleed-through, cutout coverage, matching status/nav icon
 * luminance, and host-Activity focus clearing + IME dismissal outside the `Dialog` scope).
 *
 * Platform `BiometricPrompt` invoked from inside this dialog stays bound to host `MainActivity`
 * through `MainActivity::authenticateWithPlatformBiometric` (`BiometricPrompt.Builder(this)`),
 * never relying on the dialog's wrapped `LocalContext`.
 */
@Composable
internal fun AppLockDialogHost(
    isDarkTheme: Boolean,
    imeDismissKey: Any = Unit,
    secureWindow: Boolean = false,
    content: @Composable () -> Unit,
) {
    val backgroundArgb = MaterialTheme.colorScheme.background.toArgb()
    val hostView = LocalView.current
    val hostFocusManager = LocalFocusManager.current
    val hostKeyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(imeDismissKey, hostView) {
        dismissHostWindowImeAndFocus(
            hostView = hostView,
            focusManager = hostFocusManager,
            keyboardController = hostKeyboardController,
        )
    }
    Dialog(
        onDismissRequest = {},
        properties = AppLockDialogProperties,
    ) {
        val dialogView = LocalView.current
        DisposableEffect(dialogView, backgroundArgb, isDarkTheme, secureWindow) {
            val window = (dialogView.parent as? DialogWindowProvider)?.window
            if (window != null) {
                configureAppLockDialogWindow(
                    window = window,
                    backgroundArgb = backgroundArgb,
                    isDarkTheme = isDarkTheme,
                    secureWindow = secureWindow,
                )
            }
            onDispose {}
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
        ) {
            content()
        }
    }
}

/**
 * Hosts [AppLockUiGate.LOADING_MASK], [AppLockUiGate.LOCKED], and [AppLockUiGate.CONFIG_ERROR]
 * inside a single continuous [AppLockDialogHost] window so transitions never flash underlying UI
 * between window swaps.
 */
@Composable
internal fun AppLockGateDialog(
    lockGate: AppLockUiGate,
    lockState: AppLockState?,
    hasLockUseCase: Boolean,
    hasPin: Boolean,
    canUseBiometric: Boolean,
    errorText: String?,
    errorSeq: Long,
    isVerifying: Boolean,
    isDarkTheme: Boolean,
    onRequestBiometric: () -> Unit,
    onSubmitPin: (String) -> Unit,
    onRefreshLockState: () -> Unit,
    onExitApp: () -> Unit,
    onRecoverNoCredential: () -> Unit = {},
    isRetryingConfig: Boolean = false,
    resetConfirmKey: Long = 0L,
    autoBiometricKey: Long = 0L,
    onRetryConfigRead: () -> Unit = {},
    onRecoverCorruptedWithBiometric: () -> Unit = {},
    onRecoverCorruptedNoCredential: () -> Unit = {},
) {
    if (!shouldShowLockDialog(lockGate)) return
    AppLockDialogHost(
        isDarkTheme = isDarkTheme,
        imeDismissKey = lockGate.takeIf(::shouldDismissHostImeForGate) ?: Unit,
        secureWindow = lockGate == AppLockUiGate.LOCKED || lockGate == AppLockUiGate.CONFIG_ERROR,
    ) {
        when (lockGate) {
            AppLockUiGate.LOADING_MASK -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background),
                )
            }
            AppLockUiGate.LOCKED -> {
                if (lockState != null && hasLockUseCase) {
                    AppLockOverlay(
                        lockState = lockState,
                        hasPin = hasPin,
                        canUseBiometric = canUseBiometric,
                        errorText = errorText,
                        errorSeq = errorSeq,
                        isVerifying = isVerifying,
                        onRequestBiometric = onRequestBiometric,
                        onSubmitPin = onSubmitPin,
                        onRefreshLockState = onRefreshLockState,
                        onExitApp = onExitApp,
                        onRecoverNoCredential = onRecoverNoCredential,
                        autoBiometricKey = autoBiometricKey,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background),
                    )
                }
            }
            AppLockUiGate.CONFIG_ERROR -> {
                val failure = lockState?.storageFailure
                if (failure != null && hasLockUseCase) {
                    AppLockConfigErrorOverlay(
                        failure = failure,
                        canUseBiometric = canUseBiometric,
                        errorText = errorText,
                        isBusy = isRetryingConfig,
                        resetConfirmKey = resetConfirmKey,
                        onRetry = onRetryConfigRead,
                        onRecoverWithBiometric = onRecoverCorruptedWithBiometric,
                        onRecoverNoCredential = onRecoverCorruptedNoCredential,
                        onExitApp = onExitApp,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background),
                    )
                }
            }
            AppLockUiGate.UNLOCKED -> Unit
        }
    }
}

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

private fun dismissHostWindowImeAndFocus(
    hostView: View,
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
) {
    runCatching { focusManager.clearFocus(force = true) }
    val hostActivity = hostView.context.findHostActivity()
    val hostWindow = hostActivity?.window
    val focusedView = hostActivity?.currentFocus
    runCatching { focusedView?.clearFocus() }
    runCatching { hostView.clearFocus() }
    runCatching { keyboardController?.hide() }
    if (hostWindow != null) {
        val targetView = focusedView ?: hostWindow.decorView
        runCatching {
            WindowCompat.getInsetsController(hostWindow, targetView)
                .hide(WindowInsetsCompat.Type.ime())
        }
    }
    val windowToken = focusedView?.windowToken
        ?: hostWindow?.decorView?.windowToken
        ?: hostView.windowToken
    if (windowToken != null) {
        runCatching {
            hostView.context
                .getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(windowToken, 0)
        }
    }
}

private fun configureAppLockDialogWindow(
    window: Window,
    backgroundArgb: Int,
    isDarkTheme: Boolean,
    secureWindow: Boolean,
) {
    window.setLayout(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
    )
    window.setDimAmount(0f)
    window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    if (secureWindow) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    } else {
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    window.setBackgroundDrawable(backgroundArgb.toDrawable())
    window.setWindowAnimations(0)
    window.setSoftInputMode(APP_LOCK_DIALOG_SOFT_INPUT_MODE)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    val attrs = window.attributes
    if (attrs.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        window.attributes = attrs
    }
    val lightBars = isSystemBarAppearanceLight(isDarkTheme)
    WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = lightBars
        isAppearanceLightNavigationBars = lightBars
        hide(WindowInsetsCompat.Type.ime())
    }
}
