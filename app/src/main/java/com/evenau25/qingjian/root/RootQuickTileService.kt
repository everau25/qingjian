/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Android Quick Settings tile reflecting live Pure-Root stream connectivity.
 * - When the guard is running, tapping collapses the shade and triggers a one-tap manual capture.
 * - When paused (and Root was previously authorized), tapping toggles the guard back on.
 * - When Root is unauthorized, tapping opens the Root Center screen.
 */
class RootQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val appContext = applicationContext
        val host = CaptureRuntimeHost.from(appContext)
        val authorized = RootPrivilegeManager.isRootEverAuthorized(appContext)

        if (!authorized) {
            openRootCenter(host)
            refreshTile()
            return
        }

        if (RootCaptureService.running && RootCaptureService.current != null) {
            unlockAndRun {
                val scope = host?.applicationScope
                if (scope != null) {
                    scope.launch(Dispatchers.IO) {
                        runCatching { SuShellRunner.run("cmd statusbar collapse", timeoutMs = 1_500L) }
                        delay(SHADE_COLLAPSE_SETTLE_MS)
                        RootCaptureService.triggerOneTapCapture()
                    }
                } else {
                    RootCaptureService.triggerOneTapCapture()
                }
            }
        } else {
            host?.setAutoBookkeepingEnabled(true)
            val started = RootCaptureService.sync(appContext)
            if (!started && host != null) {
                host.applicationScope.launch(Dispatchers.IO) {
                    runCatching {
                        SuShellRunner.run(RootPrivilegeCommands.buildSyncServiceCommand(appContext.packageName))
                    }
                    refreshTile()
                }
            } else {
                refreshTile()
            }
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val authorized = RootPrivilegeManager.isRootEverAuthorized(applicationContext)
        val running = RootCaptureService.running && RootCaptureService.current != null
        val connected = RootCaptureService.isStreamConnected()
        val debugRecording = CaptureRuntimeHost.from(applicationContext)?.manualDebugRecorder?.isRecording == true
        tile.label = "青笺记"
        when {
            !authorized -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "未授权 Root"
            }
            running && debugRecording -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "调试录制中 · 点按抓屏"
            }
            running && connected -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "点按识别账单"
            }
            running -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "守卫重连中"
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "已暂停 · 点按开启"
            }
        }
        tile.updateTile()
    }

    private fun openRootCenter(host: CaptureRuntimeHost?) {
        val intent: Intent = host?.createRootCenterIntent()
            ?: CaptureRuntimeHost.defaultRootCenterIntent(applicationContext)
        if (Build.VERSION.SDK_INT >= 34) {
            val pending = PendingIntent.getActivity(
                applicationContext,
                TILE_OPEN_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        private const val SHADE_COLLAPSE_SETTLE_MS = 350L
        private const val TILE_OPEN_REQUEST_CODE = 4730
    }
}
