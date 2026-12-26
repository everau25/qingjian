/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.lock

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.BuildConfig
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/** Minimal themed loading screen shown while [com.evenau25.qingjian.data.QingJianDataLayer.openGuarded] runs on IO. */
@Composable
fun StartupOpeningScreen() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(32.dp),
                strokeWidth = 3.dp,
            )
            Text(
                text = "正在安全打开账本…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Fail-closed guard screen shown when the mandatory pre-upgrade cold backup fails
 * (e.g. insufficient storage). Original ledger data remains untouched and the user can retry.
 */
@Composable
fun BackupFailedScreen(
    reason: String,
    onRetry: () -> Unit,
    onExitApp: () -> Unit,
) {
    val jade = LocalJadeColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .padding(JadeSpacing.xl),
        contentAlignment = Alignment.Center,
    ) {
        PaperCard(
            modifier = Modifier.widthIn(max = 480.dp),
            cornerRadius = JadeRadii.hero,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(JadeSpacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(jade.expenseContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = jade.statusError,
                        modifier = Modifier.size(32.dp),
                    )
                }
                Text(
                    text = "升级前冷备未能完成",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = reason.ifBlank { "升级前自动冷备快照写入失败，请清理部分存储空间后重试。" },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "为保护您的历史账本，应用尚未执行升级且未修改任何原有账本数据。释放存储空间后可点击「重试」。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(JadeSpacing.sm))
                Button(
                    onClick = onRetry,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = "重试")
                }
                OutlinedButton(
                    onClick = onExitApp,
                    shape = CircleShape,
                    border = BorderStroke(JadeRadii.hairline, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = "退出应用")
                }
            }
        }
    }
}

/**
 * Fail-closed guard screen shown when an older APK attempts to open a newer Room schema.
 * No database bytes are opened or modified, and no background Root service is started.
 */
@Composable
fun DowngradeBlockedScreen(
    installedDbVersion: Int,
    existingDbVersion: Int,
    onExitApp: () -> Unit,
) {
    val jade = LocalJadeColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .padding(JadeSpacing.xl),
        contentAlignment = Alignment.Center,
    ) {
        PaperCard(
            modifier = Modifier.widthIn(max = 480.dp),
            cornerRadius = JadeRadii.hero,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(JadeSpacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(jade.expenseContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = jade.statusError,
                        modifier = Modifier.size(32.dp),
                    )
                }
                Text(
                    text = "已阻止降级打开账本",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "本机现有账本数据库版本（v$existingDbVersion）高于当前安装包支持的版本（v$installedDbVersion）。为保护您的账本数据，应用已停止打开数据库且未修改任何字节。",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "当前版本：${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n请重新安装较新版本的「青笺记」后再打开。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(JadeSpacing.sm))
                Button(
                    onClick = onExitApp,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = "安全退出")
                }
            }
        }
    }
}
