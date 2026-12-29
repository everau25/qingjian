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
import android.os.Looper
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
import androidx.lifecycle.Lifecycle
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

/** Raw deep-link extras snapshot extracted from a launch/new [Intent] or saved instance state. */
internal data class RawDeepLinkExtras(
    val editTxId: Long = -1L,
    val openRootCenter: Boolean = false,
    val openAdd: Boolean = false,
    val prefillToken: Long = -1L,
)

/** Returns `true` only for a genuine fresh launch intent (never on config recreation or Recents replay). */
internal fun shouldDispatchLaunchIntent(
    hasSavedInstanceState: Boolean,
    intentFlags: Int,
): Boolean = !hasSavedInstanceState &&
    (intentFlags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0

/** Maps extracted deep-link extras into a one-shot [AppDeepLink] without consuming any prefill token yet. */
internal fun resolveDeepLinkFromExtras(
    extras: RawDeepLinkExtras,
    nextId: () -> Long,
): AppDeepLink? = when {
    extras.editTxId > 0L -> AppDeepLink.EditTransaction(nextId(), extras.editTxId)
    extras.openRootCenter -> AppDeepLink.OpenRootCenter(nextId())
    extras.openAdd || extras.prefillToken > 0L -> AppDeepLink.OpenAdd(
        id = nextId(),
        prefill = null,
        prefillToken = extras.prefillToken.takeIf { it > 0L },
    )
    else -> null
}

/** Returns `true` only when a BiometricPrompt success callback belongs to the active, uncanceled, non-stale prompt. */
internal fun shouldDeliverBiometricSuccess(
    isCurrentSignal: Boolean,
    isSignalCanceled: Boolean,
    promptAuthGeneration: Long,
    currentAuthGeneration: Long,
    isFinishing: Boolean,
    isDestroyed: Boolean,
): Boolean = isCurrentSignal &&
    !isSignalCanceled &&
    promptAuthGeneration == currentAuthGeneration &&
    !isFinishing &&
    !isDestroyed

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
    private var activePromptAuthGen: Long = -1L
    private val authInvalidationListener: (Long) -> Unit = ::cancelStaleBiometricPrompt

    private val qingJianApp: QingJianApp
        get() = application as QingJianApp

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        qingJianApp.relockTracker.addAuthInvalidationListener(authInvalidationListener)
        syncSecureWindowFlag(qingJianApp.preferencesRepository.current.biometricLockEnabled)
        if (savedInstanceState == null) {
            if (shouldDispatchLaunchIntent(hasSavedInstanceState = false, intentFlags = intent?.flags ?: 0)) {
                dispatchIntent(intent)
            } else {
                clearDeepLinkExtras(intent)
            }
        } else {
            restorePendingDeepLink(savedInstanceState)?.let { pendingDeepLink.value = it }
        }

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
                                fullEditHandoff = app.fullEditHandoff,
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        when (val link = pendingDeepLink.value) {
            is AppDeepLink.EditTransaction -> {
                outState.putString(STATE_PENDING_DEEP_LINK_KIND, DEEP_LINK_KIND_EDIT)
                outState.putLong(STATE_PENDING_DEEP_LINK_TX_ID, link.transactionId)
            }
            is AppDeepLink.OpenRootCenter -> {
                outState.putString(STATE_PENDING_DEEP_LINK_KIND, DEEP_LINK_KIND_ROOT_CENTER)
            }
            is AppDeepLink.OpenAdd -> {
                outState.putString(STATE_PENDING_DEEP_LINK_KIND, DEEP_LINK_KIND_OPEN_ADD)
                link.prefillToken?.let { outState.putLong(STATE_PENDING_DEEP_LINK_PREFILL_TOKEN, it) }
            }
            null -> Unit
        }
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
        val app = qingJianApp
        if (isFinishing && !isChangingConfigurations) {
            (pendingDeepLink.value as? AppDeepLink.OpenAdd)?.prefillToken?.let(app::discardUnconsumedPrefill)
        }
        app.relockTracker.removeAuthInvalidationListener(authInvalidationListener)
        activePromptSignal?.cancel()
        activePromptSignal = null
        activePromptAuthGen = -1L
        app.onMainActivityPaused(activityInstanceId)
        app.relockTracker.onActivityDestroy(
            isFinishing = isFinishing,
            isChangingConfigurations = isChangingConfigurations,
            lockUseCase = app.dataLayer?.appLockUseCase,
            instanceId = activityInstanceId,
        )
        super.onDestroy()
    }

    private fun cancelStaleBiometricPrompt(invalidatedGen: Long) {
        val cancelAction = {
            val signal = activePromptSignal
            if (signal != null && activePromptAuthGen < invalidatedGen) {
                activePromptSignal = null
                activePromptAuthGen = -1L
                signal.cancel()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cancelAction()
        } else {
            mainExecutor.execute(cancelAction)
        }
    }

    private fun relockOnNonConfigFinish() {
        if (!isChangingConfigurations) {
            activePromptSignal?.cancel()
            activePromptSignal = null
            activePromptAuthGen = -1L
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
        val extras = RawDeepLinkExtras(
            editTxId = intent.getLongExtra(CaptureRuntimeHost.EXTRA_EDIT_TX_ID, -1L),
            openRootCenter = intent.getBooleanExtra(CaptureRuntimeHost.EXTRA_OPEN_ROOT_CENTER, false),
            openAdd = intent.getBooleanExtra(CaptureRuntimeHost.EXTRA_OPEN_ADD, false),
            prefillToken = intent.getLongExtra(QingJianApp.EXTRA_PREFILL_TOKEN, -1L),
        )
        clearDeepLinkExtras(intent)
        resolveDeepLinkFromExtras(extras) { deepLinkSeq.incrementAndGet() }?.let { link ->
            val prevToken = (pendingDeepLink.value as? AppDeepLink.OpenAdd)?.prefillToken
            val nextToken = (link as? AppDeepLink.OpenAdd)?.prefillToken
            if (prevToken != null && prevToken != nextToken) qingJianApp.discardUnconsumedPrefill(prevToken)
            pendingDeepLink.value = link
        }
    }

    private fun clearDeepLinkExtras(intent: Intent?) {
        if (intent == null) return
        intent.removeExtra(CaptureRuntimeHost.EXTRA_EDIT_TX_ID)
        intent.removeExtra(CaptureRuntimeHost.EXTRA_OPEN_ROOT_CENTER)
        intent.removeExtra(CaptureRuntimeHost.EXTRA_OPEN_ADD)
        intent.removeExtra(QingJianApp.EXTRA_PREFILL_TOKEN)
    }

    private fun restorePendingDeepLink(savedInstanceState: Bundle): AppDeepLink? {
        val extras = when (savedInstanceState.getString(STATE_PENDING_DEEP_LINK_KIND)) {
            DEEP_LINK_KIND_EDIT -> RawDeepLinkExtras(
                editTxId = savedInstanceState.getLong(STATE_PENDING_DEEP_LINK_TX_ID, -1L),
            )
            DEEP_LINK_KIND_ROOT_CENTER -> RawDeepLinkExtras(openRootCenter = true)
            DEEP_LINK_KIND_OPEN_ADD -> RawDeepLinkExtras(
                openAdd = true,
                prefillToken = savedInstanceState.getLong(STATE_PENDING_DEEP_LINK_PREFILL_TOKEN, -1L),
            )
            else -> return null
        }
        return resolveDeepLinkFromExtras(extras) { deepLinkSeq.incrementAndGet() }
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
        if (isFinishing || isDestroyed || !isScreenInteractive() || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            onFailure(null)
            return
        }
        val authenticators = resolvePlatformAuthenticators()
        if (authenticators == null) {
            onFailure("当前设备未启用生物识别或系统锁屏凭证")
            return
        }
        activePromptSignal?.cancel()
        val promptGen = qingJianApp.relockTracker.currentAuthGeneration()
        val signal = CancellationSignal().also {
            activePromptSignal = it
            activePromptAuthGen = promptGen
        }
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
                    val isCurrent = activePromptSignal === signal
                    val canceled = signal.isCanceled
                    if (isCurrent) {
                        activePromptSignal = null
                        activePromptAuthGen = -1L
                    }
                    if (shouldDeliverBiometricSuccess(
                            isCurrentSignal = isCurrent,
                            isSignalCanceled = canceled,
                            promptAuthGeneration = promptGen,
                            currentAuthGeneration = qingJianApp.relockTracker.currentAuthGeneration(),
                            isFinishing = isFinishing,
                            isDestroyed = isDestroyed,
                        )
                    ) {
                        onSuccess()
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val isCurrent = activePromptSignal === signal
                    if (isCurrent) {
                        activePromptSignal = null
                        activePromptAuthGen = -1L
                    }
                    if (!isCurrent) return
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
        private const val STATE_PENDING_DEEP_LINK_KIND = "pending_deep_link_kind"
        private const val STATE_PENDING_DEEP_LINK_TX_ID = "pending_deep_link_tx_id"
        private const val STATE_PENDING_DEEP_LINK_PREFILL_TOKEN = "pending_deep_link_prefill_token"
        private const val DEEP_LINK_KIND_EDIT = "edit"
        private const val DEEP_LINK_KIND_ROOT_CENTER = "root_center"
        private const val DEEP_LINK_KIND_OPEN_ADD = "open_add"
    }
}
