/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import android.content.Intent
import android.graphics.Color
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.PowerManager
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.data.DataOpenResult
import com.evenau25.qingjian.ui.lock.BackupFailedScreen
import com.evenau25.qingjian.ui.lock.DowngradeBlockedScreen
import com.evenau25.qingjian.ui.lock.StartupOpeningScreen
import com.evenau25.qingjian.ui.nav.AppDeepLink
import com.evenau25.qingjian.ui.nav.AppRoot
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.theme.QingJianTheme
import com.evenau25.qingjian.ui.theme.resolveIsAppDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/** Returns whether `FLAG_SECURE` should be applied to the activity window for the app lock setting. */
internal fun shouldApplyFlagSecure(biometricLockEnabled: Boolean): Boolean = biometricLockEnabled

/** Dynamically applies or clears [WindowManager.LayoutParams.FLAG_SECURE] on a window. */
internal fun applySecureWindowFlag(
    biometricLockEnabled: Boolean,
    addFlag: (Int) -> Unit,
    clearFlag: (Int) -> Unit,
): Boolean {
    val secure = shouldApplyFlagSecure(biometricLockEnabled)
    if (secure) {
        addFlag(WindowManager.LayoutParams.FLAG_SECURE)
    } else {
        clearFlag(WindowManager.LayoutParams.FLAG_SECURE)
    }
    return secure
}

/**
 * Resolves the strongest available platform authenticator bitmask:
 * 1) `BIOMETRIC_STRONG | DEVICE_CREDENTIAL` (preferred),
 * 2) `DEVICE_CREDENTIAL` alone (fallback when strong biometrics are unavailable but a system
 *    screen-lock PIN/pattern/password is still configured),
 * 3) `null` when neither biometric nor device credential is available.
 */
internal fun resolveAllowedBiometricAuthenticators(
    canAuthenticate: (Int) -> Int,
    strongOrCredentialMask: Int = BiometricManager.Authenticators.BIOMETRIC_STRONG or
        BiometricManager.Authenticators.DEVICE_CREDENTIAL,
    deviceCredentialMask: Int = BiometricManager.Authenticators.DEVICE_CREDENTIAL,
    successCode: Int = BiometricManager.BIOMETRIC_SUCCESS,
): Int? {
    if (runCatching { canAuthenticate(strongOrCredentialMask) == successCode }.getOrDefault(false)) {
        return strongOrCredentialMask
    }
    if (runCatching { canAuthenticate(deviceCredentialMask) == successCode }.getOrDefault(false)) {
        return deviceCredentialMask
    }
    return null
}

/**
 * Single [ComponentActivity] host (no `FragmentActivity` or `androidx.biometric`).
 * Drives edge-to-edge system bar luminance strictly from [resolveIsAppDark], routes deep-link
 * intents, and invokes platform `android.hardware.biometrics.BiometricPrompt` directly.
 */
class MainActivity : ComponentActivity() {

    private val activityInstanceId: Long = nextActivityInstanceId.incrementAndGet()
    private val deepLinkSeq = AtomicLong(0L)
    private val pendingDeepLink = MutableStateFlow<AppDeepLink?>(null)
    private var activePromptSignal: CancellationSignal? = null

    private val qingJianApp: QingJianApp
        get() = application as QingJianApp

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        syncSecureWindowFlag(qingJianApp.preferencesRepository.current.biometricLockEnabled)
        dispatchIntent(intent)

        setContent {
            val app = qingJianApp
            val prefs by app.preferencesRepository.state.collectAsState()
            val openResult by app.dataOpenResult.collectAsState()
            val deepLink by pendingDeepLink.collectAsState()
            val lockRefresh by app.relockTracker.lockRefreshSeq.collectAsState()
            val isAppDark = resolveIsAppDark(prefs.themeMode, isSystemInDarkTheme())

            SideEffect {
                val style = if (isAppDark) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                syncSecureWindowFlag(prefs.biometricLockEnabled)
            }

            QingJianTheme(darkTheme = isAppDark) {
                when (val result = openResult) {
                    DataOpenResult.Opening -> {
                        StartupOpeningScreen()
                    }
                    is DataOpenResult.BackupFailed -> {
                        BackupFailedScreen(
                            reason = result.reason,
                            onRetry = { app.retryOpenDatabase() },
                            onExitApp = { finishAffinity() },
                        )
                    }
                    is DataOpenResult.DowngradeBlocked -> {
                        DowngradeBlockedScreen(
                            installedDbVersion = result.installedDbVersion,
                            existingDbVersion = result.existingDbVersion,
                            onExitApp = { finishAffinity() },
                        )
                    }
                    is DataOpenResult.Ready -> {
                        val vm: LedgerViewModel = viewModel(
                            factory = LedgerViewModel.Factory(
                                data = result.data,
                                prefsRepo = app.preferencesRepository,
                                rootHealthy = app.rootHealthy,
                            ),
                        )
                        AppRoot(
                            app = app,
                            viewModel = vm,
                            pendingDeepLink = deepLink,
                            onConsumeDeepLink = { id ->
                                if (pendingDeepLink.value?.id == id) {
                                    pendingDeepLink.value = null
                                }
                            },
                            canUseBiometric = ::canAuthenticateBiometric,
                            onLaunchBiometric = ::authenticateWithPlatformBiometric,
                            onExitApp = { finish() },
                            lockRefreshSeq = lockRefresh,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val app = qingJianApp
        app.relockTracker.onActivityStart(
            elapsedRealtimeMs = app.clock.elapsedRealtimeMs(),
            lockUseCase = app.dataLayer?.appLockUseCase,
            instanceId = activityInstanceId,
        )
    }

    override fun onResume() {
        super.onResume()
        val app = qingJianApp
        if (app.onMainActivityResumed(activityInstanceId)) {
            app.refreshRootHealth()
            lifecycleScope.launch(Dispatchers.IO) {
                app.runResumeAutoHeal()
            }
        }
    }

    override fun onPause() {
        qingJianApp.onMainActivityPaused(activityInstanceId)
        super.onPause()
    }

    override fun finish() {
        super.finish()
        relockOnNonConfigFinish()
    }

    override fun finishAffinity() {
        super.finishAffinity()
        relockOnNonConfigFinish()
    }

    override fun finishAndRemoveTask() {
        super.finishAndRemoveTask()
        relockOnNonConfigFinish()
    }

    override fun onStop() {
        val app = qingJianApp
        app.relockTracker.onActivityStop(
            elapsedRealtimeMs = app.clock.elapsedRealtimeMs(),
            isChangingConfigurations = isChangingConfigurations,
            isBiometricPromptActive = activePromptSignal != null,
            isScreenInteractive = isScreenInteractive(),
            isFinishing = isFinishing,
            lockUseCase = app.dataLayer?.appLockUseCase,
            instanceId = activityInstanceId,
        )
        super.onStop()
    }

    override fun onDestroy() {
        activePromptSignal?.cancel()
        activePromptSignal = null
        val app = qingJianApp
        app.onMainActivityPaused(activityInstanceId)
        app.relockTracker.onActivityDestroy(
            isFinishing = isFinishing,
            isChangingConfigurations = isChangingConfigurations,
            lockUseCase = app.dataLayer?.appLockUseCase,
            instanceId = activityInstanceId,
        )
        super.onDestroy()
    }

    private fun relockOnNonConfigFinish() {
        if (!isChangingConfigurations) {
            activePromptSignal?.cancel()
            activePromptSignal = null
        }
        val app = qingJianApp
        app.relockTracker.onActivityFinish(
            isChangingConfigurations = isChangingConfigurations,
            lockUseCase = app.dataLayer?.appLockUseCase,
            instanceId = activityInstanceId,
        )
    }

    private fun syncSecureWindowFlag(biometricLockEnabled: Boolean) {
        val hostWindow: Window? = window
        if (hostWindow != null) {
            applySecureWindowFlag(
                biometricLockEnabled = biometricLockEnabled,
                addFlag = hostWindow::addFlags,
                clearFlag = hostWindow::clearFlags,
            )
        }
    }

    private fun isScreenInteractive(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return true
        return runCatching { pm.isInteractive }.getOrDefault(true)
    }

    private fun dispatchIntent(intent: Intent?) {
        if (intent == null) return
        val editTxId = intent.getLongExtra(CaptureRuntimeHost.EXTRA_EDIT_TX_ID, -1L)
        val openRootCenter = intent.getBooleanExtra(CaptureRuntimeHost.EXTRA_OPEN_ROOT_CENTER, false)
        val openAdd = intent.getBooleanExtra(CaptureRuntimeHost.EXTRA_OPEN_ADD, false)
        val prefillToken = intent.getLongExtra(QingJianApp.EXTRA_PREFILL_TOKEN, -1L)
        val prefill = if (prefillToken > 0L) qingJianApp.consumeCapturePrefill(prefillToken) else null

        val link = when {
            editTxId > 0L -> AppDeepLink.EditTransaction(deepLinkSeq.incrementAndGet(), editTxId)
            openRootCenter -> AppDeepLink.OpenRootCenter(deepLinkSeq.incrementAndGet())
            openAdd || prefill != null -> AppDeepLink.OpenAdd(deepLinkSeq.incrementAndGet(), prefill)
            else -> null
        }
        if (link != null) {
            pendingDeepLink.value = link
        }
    }

    private fun resolvePlatformAuthenticators(): Int? {
        val manager = getSystemService(BiometricManager::class.java) ?: return null
        return resolveAllowedBiometricAuthenticators(manager::canAuthenticate)
    }

    fun canAuthenticateBiometric(): Boolean = resolvePlatformAuthenticators() != null

    fun authenticateWithPlatformBiometric(
        title: String = "解锁青笺记",
        subtitle: String = "验证身份以查看本地账本",
        onSuccess: () -> Unit,
        onFailure: (String?) -> Unit,
    ) {
        if (isFinishing || isDestroyed) {
            onFailure(null)
            return
        }
        val authenticators = resolvePlatformAuthenticators()
        if (authenticators == null) {
            onFailure("当前设备未启用生物识别或系统锁屏凭证")
            return
        }
        activePromptSignal?.cancel()
        val signal = CancellationSignal().also { activePromptSignal = it }
        val prompt = BiometricPrompt.Builder(this)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators)
            .build()
        prompt.authenticate(
            signal,
            mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    activePromptSignal = null
                    if (!isFinishing && !isDestroyed) {
                        onSuccess()
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    activePromptSignal = null
                    val userCancelled = errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                    onFailure(if (userCancelled) null else errString.toString())
                }

                override fun onAuthenticationFailed() {
                    // Prompt stays open for retry; let user fallback to PIN if desired.
                }
            },
        )
    }

    companion object {
        private val nextActivityInstanceId = AtomicLong(0L)
    }
}
