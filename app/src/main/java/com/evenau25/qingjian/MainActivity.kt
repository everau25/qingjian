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
import com.evenau25.qingjian.root.RootPrivilegeManager
import com.evenau25.qingjian.ui.lock.DowngradeBlockedScreen
import com.evenau25.qingjian.ui.nav.AppDeepLink
import com.evenau25.qingjian.ui.nav.AppRoot
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.theme.QingJianTheme
import com.evenau25.qingjian.ui.theme.resolveIsAppDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Single [ComponentActivity] host (no `FragmentActivity` or `androidx.biometric`).
 * Drives edge-to-edge system bar luminance strictly from [resolveIsAppDark], routes deep-link
 * intents, and invokes platform `android.hardware.biometrics.BiometricPrompt` directly.
 */
class MainActivity : ComponentActivity() {

    private val deepLinkSeq = AtomicLong(0L)
    private val pendingDeepLink = MutableStateFlow<AppDeepLink?>(null)
    private var activePromptSignal: CancellationSignal? = null

    private val qingJianApp: QingJianApp
        get() = application as QingJianApp

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        dispatchIntent(intent)

        setContent {
            val app = qingJianApp
            val prefs by app.preferencesRepository.state.collectAsState()
            val openResult by app.dataOpenResult.collectAsState()
            val deepLink by pendingDeepLink.collectAsState()
            val isAppDark = resolveIsAppDark(prefs.themeMode, isSystemInDarkTheme())

            SideEffect {
                val style = if (isAppDark) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }

            QingJianTheme(darkTheme = isAppDark) {
                when (val result = openResult) {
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
                        )
                    }
                    null -> Unit
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val app = qingJianApp
        if (app.isDatabaseAvailable) {
            app.refreshRootHealth()
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { RootPrivilegeManager(this@MainActivity).tryAutoHealOnResume() }
                app.refreshRootHealth()
            }
        }
    }

    override fun onDestroy() {
        activePromptSignal?.cancel()
        activePromptSignal = null
        super.onDestroy()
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

    fun canAuthenticateBiometric(): Boolean {
        val manager = getSystemService(BiometricManager::class.java) ?: return false
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        return runCatching {
            manager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
        }.getOrDefault(false)
    }

    fun authenticateWithPlatformBiometric(
        title: String = "解锁青笺记",
        subtitle: String = "验证身份以查看本地账本",
        onSuccess: () -> Unit,
        onFailure: (String?) -> Unit,
    ) {
        if (!canAuthenticateBiometric()) {
            onFailure(null)
            return
        }
        activePromptSignal?.cancel()
        val signal = CancellationSignal().also { activePromptSignal = it }
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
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
                    onSuccess()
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
}
