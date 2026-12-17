/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-or-later).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.evenau25.qingjian.core

import java.util.Locale

/** Device facts only, never identifiers. Paths are search suggestions for pure-Root keep-alive. */
data class DeviceProfile(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val androidVersion: String,
    val sdk: Int,
)

/**
 * Pure-Root OEM & ColorOS 16 keep-alive guidance (ZERO accessibility service instructions).
 * Sanitizes all device strings to strip control characters and enforce length limits.
 */
data class ColorOsGuidance(
    val family: String,
    val label: String,
    val device: DeviceProfile,
    val rootManagerHint: String,
    val overlaySearch: String,
    val batterySearch: String,
    val autostartSearch: String,
    val taskLockInstruction: String,
) {
    val deviceLabel: String
        get() = "$label ${device.model} · Android ${device.androidVersion}"

    val overlayHint: String
        get() = "系统设置搜索「$overlaySearch」，允许青笺记显示悬浮确认卡"

    val batteryHint: String
        get() = "应用信息中检查「$batterySearch」，允许青笺记后台持续守卫"

    val autostartHint: String
        get() = "设置中搜索「$autostartSearch」，开启青笺记自启动以防重启漏记"

    val restrictedHint: String
        get() = if (device.sdk >= 33) {
            "如提示受限，进入应用信息右上角菜单，点击「允许受限设置」并验证解锁"
        } else {
            "如系统拦截悬浮窗或后台权限，请进入应用信息检查相关权限开关"
        }

    companion object {
        private val controlChars = Regex("[\\p{Cntrl}]")

        fun sanitize(value: String, maxLength: Int): String =
            value.replace(controlChars, " ").trim().take(maxLength)

        fun forDevice(device: DeviceProfile): ColorOsGuidance {
            val clean = device.copy(
                manufacturer = sanitize(device.manufacturer, 40),
                brand = sanitize(device.brand, 40),
                model = sanitize(device.model, 64),
                androidVersion = sanitize(device.androidVersion, 24),
            )
            val tokens = listOf(clean.brand, clean.manufacturer).map { it.lowercase(Locale.ROOT) }
            fun any(vararg names: String): Boolean = tokens.any { it in names }

            val family = when {
                any("honor") -> "honor"
                any("huawei") -> "huawei"
                any("oneplus", "oneplus technology (shenzhen) co., ltd.") -> "oneplus"
                any("realme") -> "realme"
                any("oppo") -> "oppo"
                any("iqoo", "vivo") -> "vivo"
                any("xiaomi", "redmi", "poco") -> "xiaomi"
                any("samsung") -> "samsung"
                any("meizu") -> "meizu"
                any("google") -> "google"
                else -> "generic"
            }
            val label = when (family) {
                "xiaomi" -> "小米"
                "oppo" -> "OPPO"
                "oneplus" -> "一加"
                "realme" -> "真我"
                "vivo" -> "vivo"
                "huawei" -> "华为"
                "honor" -> "荣耀"
                "samsung" -> "三星"
                "meizu" -> "魅族"
                "google" -> "Google"
                else -> "此手机"
            }
            val rootHint = "在 SukiSU-Ultra / KernelSU / Magisk 管理器中授予青笺记超级用户权限"
            val overlay = when (family) {
                "oppo", "oneplus", "realme" -> "悬浮窗 / 显示在其他应用上层"
                "xiaomi" -> "显示悬浮窗"
                "vivo" -> "悬浮窗"
                else -> "显示在其他应用上层"
            }
            val battery = when (family) {
                "xiaomi" -> "省电策略 / 无限制"
                "oppo", "oneplus", "realme" -> "耗电管理 / 允许完全后台行为"
                "vivo" -> "后台耗电管理"
                "huawei", "honor" -> "应用启动管理 / 允许后台活动"
                "samsung" -> "电池 / 不受限制"
                "meizu" -> "后台管理"
                else -> "电池 / 后台使用"
            }
            val autostart = when (family) {
                "xiaomi" -> "自启动管理"
                "oppo", "oneplus", "realme", "vivo", "meizu" -> "自启动"
                "huawei", "honor" -> "应用启动管理"
                "samsung" -> "后台使用限制 / 从不休眠的应用"
                else -> "应用后台使用"
            }
            val task = when (family) {
                "xiaomi" -> "最近任务 → 青笺记卡片 → 长按检查锁定选项"
                "oppo", "oneplus", "realme", "vivo" -> "最近任务 → 青笺记卡片菜单 → 锁定应用防清理"
                "huawei", "honor" -> "最近任务 → 青笺记卡片 → 下拉锁定"
                "samsung" -> "最近任务 → 青笺记图标菜单 → 保持打开"
                else -> "最近任务 → 青笺记卡片菜单 → 锁定后台任务"
            }
            return ColorOsGuidance(
                family = family,
                label = label,
                device = clean,
                rootManagerHint = rootHint,
                overlaySearch = overlay,
                batterySearch = battery,
                autostartSearch = autostart,
                taskLockInstruction = task,
            )
        }
    }
}
