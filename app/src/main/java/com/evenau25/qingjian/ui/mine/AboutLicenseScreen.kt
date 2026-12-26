/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.BuildConfig
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.LedgerCoverBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.SectionHeaderRow
import com.evenau25.qingjian.ui.components.SettingsRow
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class LicenseRef(
    val name: String = "",
)

@Serializable
private data class NoticeFileRef(
    val file: String = "",
)

@Serializable
private data class InventoryEntry(
    val coordinate: String = "",
    val licenses: List<LicenseRef> = emptyList(),
    @SerialName("original_notices")
    val originalNotices: List<NoticeFileRef> = emptyList(),
)

private val licenseJson = Json { ignoreUnknownKeys = true }

/**
 * Displays app metadata, strict offline privacy pledge, GPL-3.0 `LICENSE` / `NOTICE.md`,
 * and bundled `assets/licenses/inventory.json` third-party attributions.
 */
@Composable
fun AboutLicenseScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val jade = LocalJadeColors.current

    var entries by remember { mutableStateOf<List<InventoryEntry>>(emptyList()) }
    var viewingTitle by remember { mutableStateOf<String?>(null) }
    var viewingBody by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        entries = withContext(Dispatchers.IO) { loadInventory(context) }
    }

    fun openAsset(title: String, fileName: String) {
        scope.launch {
            val content = withContext(Dispatchers.IO) { readLicenseAsset(context, fileName) }
            viewingTitle = title
            viewingBody = content
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { CleanTopBar(title = "关于与开源许可", onBack = onBack) },
    ) { innerPadding ->
        val licenseBadge = resolveBadgeColors("#147A6E", isDark = jade.isDark)
        val noticeBadge = resolveBadgeColors("#5C7CFA", isDark = jade.isDark)
        ResponsiveContentBox(
            maxWidth = 640.dp,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
            ) {
                item(key = "about_header") {
                    PaperCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(JadeSpacing.xl),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(84.dp)
                                    .background(
                                        Brush.radialGradient(
                                            colors = listOf(
                                                MaterialTheme.colorScheme.primary.copy(alpha = if (jade.isDark) 0.24f else 0.16f),
                                                Color.Transparent,
                                            ),
                                        ),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                LedgerCoverBadge(iconKey = "ledger_default", size = 56.dp)
                            }
                            Text(
                                text = "青笺记",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.APPLICATION_ID}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Surface(shape = CircleShape, color = jade.incomeContainer) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CloudOff,
                                        contentDescription = null,
                                        tint = jade.statusHealthy,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "100% 本地离线 · 零网络权限",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = jade.statusHealthy,
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "本应用不包含 INTERNET 权限，不上传任何账单、截图或 OCR 文本。离线识别引擎：${BuildConfig.LOCAL_OCR_LABEL}。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }

                item(key = "core_docs") {
                    PaperCard {
                        SettingsRow(
                            title = "GPL-3.0 开源许可证 (LICENSE)",
                            subtitle = "GNU General Public License v3.0",
                            leadingIcon = Icons.Rounded.Gavel,
                            leadingTint = licenseBadge.foreground,
                            leadingContainerColor = licenseBadge.container,
                            onClick = { openAsset("GPL-3.0 LICENSE", "project-GPL-3.0.txt") },
                        )
                        PaperHairlineDivider(startIndent = 64.dp, endIndent = JadeSpacing.lg)
                        SettingsRow(
                            title = "上游归属与声明 (NOTICE.md)",
                            subtitle = "致谢 AldenHe/huayoupu-ledger 等开源项目",
                            leadingIcon = Icons.Rounded.Description,
                            leadingTint = noticeBadge.foreground,
                            leadingContainerColor = noticeBadge.container,
                            onClick = { openAsset("NOTICE.md", "project-NOTICE.md") },
                        )
                    }
                }

                item(key = "notice_title") {
                    SectionHeaderRow(
                        title = "第三方组件清单",
                        trailingText = "${entries.size} 项",
                    )
                }

                items(entries, key = { "${it.coordinate}_${it.originalNotices.size}" }) { entry ->
                    val licenseText = entry.licenses.joinToString(", ") { it.name }.ifBlank { "见上游声明" }
                    val firstFile = entry.originalNotices.firstOrNull()?.file
                    PaperCard(
                        onClick = firstFile?.let { file -> { openAsset(entry.coordinate, file) } },
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                            Text(
                                text = entry.coordinate,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = licenseText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (entry.originalNotices.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                entry.originalNotices.forEach { notice ->
                                    TextButton(
                                        onClick = { openAsset(notice.file, notice.file) },
                                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                                    ) {
                                        Text("查看 ${notice.file}", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (!LocalAppLocked.current && viewingTitle != null && viewingBody != null) {
        AlertDialog(
            onDismissRequest = { viewingTitle = null; viewingBody = null },
            title = { Text(viewingTitle.orEmpty()) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = viewingBody.orEmpty(),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewingTitle = null; viewingBody = null }) {
                    Text("关闭")
                }
            },
        )
    }
}

private fun loadInventory(context: Context): List<InventoryEntry> = runCatching {
    val raw = context.assets.open("licenses/inventory.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
    licenseJson.decodeFromString<List<InventoryEntry>>(raw)
}.getOrDefault(emptyList())

private fun readLicenseAsset(context: Context, fileName: String): String = runCatching {
    val safeName = fileName.substringAfterLast('/').substringAfterLast('\\')
    context.assets.open("licenses/$safeName").bufferedReader(Charsets.UTF_8).use { it.readText() }
}.getOrElse { "无法读取许可证文件：$fileName（请使用完整构建包查看）" }
