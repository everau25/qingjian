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
package com.evenau25.qingjian.root

import com.evenau25.qingjian.core.PaymentApps

/**
 * Pure POSIX/Android-`mksh` command builder for passive UID-0 `logcat -b events` watching
 * across all 11 supported payment apps.
 *
 * Safety invariants:
 * - Strictly validates `ownPackage` and every target package (no shell metacharacters,
 *   whitespace, or dotless package names).
 * - Emits `echo "HB ready"` BEFORE `while IFS= read -r l` so the 3s watchdog detects live streams.
 * - Uses bare `exec logcat -b events -T 1 -v epoch` with a `trap` covering `TERM INT HUP PIPE EXIT`
 *   that terminates `$LPID` cleanly.
 * - Never emits `*:S`, `grep`, `TMS`, `themis`, `TBMain`, `Chatting`, `LauncherUI`, or
 *   Meituan/Waimai/Dianping browsing/menu activity tokens.
 * - Scopes wakeup strictly to `ownPackage/${RootCaptureService::class.java.name}` with action
 *   `${ownPackage}.ROOT_WAKE`.
 */
object RootEventCommandBuilder {
    const val LOGCAT_EVENTS_COMMAND = "exec logcat -b events -T 1 -v epoch"
    const val WAKE_ACTION_SUFFIX = ".ROOT_WAKE"

    val ROOT_CAPTURE_SERVICE_CLASS: String = RootCaptureService::class.java.name

    /** Focused payment/cashier/transfer/receive tokens only (zero browsing/menu/home/chat tokens). */
    private const val WAKE_ACTIVITY_CASE_PATTERN =
        "*Remittance*|*UIPageFragment*|*Wallet*|*WxaLite*|*Collect*|*Offline*|*CoinPurse*|*OrderInfo*|*Busi*|" +
            "*Msp*|*.msp.*|*FlyBird*|*FBAppWindow*|*Cash*|*Cashier*|*H5Activity*|*H5Trans*|*Pay*|*wxpay*|" +
            "*Osp*|*OnsitePay*|*OfflinePay*|*OPSuccess*|*NResPage*|*Nfc*|*NFC*|*nfc*|*XRiver*|*nebulax*|" +
            "*SchemeLauncher*|*Transfer*|*Payee*|*WebView*|*WebOffLine*|*WebActivity*|*Nebula*|*Qr*|*QR*|" +
            "*Buy*|*Ultron*|*Weex*|*NewPage*|*Lego*|*Counter*|*Dcep*|*MixPay*|*CJPay*|*DyPay*|*Fkm*|*Skm*|" +
            "*BuyNow*|*ChatBuy*|*AnnieX*|*Bullet*|*UPPay*|*UPActivity*|*UnionPay*|*LiteProcess*|" +
            "*OrderConfirm*|*WMMP*|*WMOrderDetail*"

    fun wakeAction(ownPackage: String): String =
        RootPrivilegeCommands.validatePackageName(ownPackage) + WAKE_ACTION_SUFFIX

    /**
     * Strictly self-scoped synchronous Binder RPC (`IBinder.dump`) that unfreezes our UID
     * under ColorOS 16 `OplusHansManager` during active probes.
     */
    fun buildSyncWakeCommand(ownPackage: String): String {
        val pkg = RootPrivilegeCommands.validatePackageName(ownPackage)
        return "dumpsys activity service $pkg/$ROOT_CAPTURE_SERVICE_CLASS"
    }

    /** Strictly self-scoped synchronous unfreeze + FGS wake command for payment transitions. */
    fun buildWakeCommand(ownPackage: String): String {
        val pkg = RootPrivilegeCommands.validatePackageName(ownPackage)
        val action = wakeAction(pkg)
        return "${buildSyncWakeCommand(pkg)} >/dev/null 2>&1; " +
            "am start-foreground-service --user 0 -n $pkg/$ROOT_CAPTURE_SERVICE_CLASS -a $action"
    }

    /**
     * Strictly self-scoped UID-0 cold-start fallback for [RootCaptureService].
     * Always passes `-a sync` (NEVER `-a ROOT_WAKE`).
     */
    fun buildSyncServiceCommand(ownPackage: String): String {
        val pkg = RootPrivilegeCommands.validatePackageName(ownPackage)
        return "${buildSyncWakeCommand(pkg)} >/dev/null 2>&1; " +
            "am start-foreground-service --user 0 -n $pkg/$ROOT_CAPTURE_SERVICE_CLASS -a sync"
    }

    /**
     * Builds the passive `logcat -b events` command dynamically from [targetPackages] and optional
     * [bankNotificationPackages] (UID-0 `notification_enqueue` / `notification_posted` watching
     * with ZERO `BIND_NOTIFICATION_LISTENER_SERVICE`).
     */
    fun buildEventStreamCommand(
        ownPackage: String,
        targetPackages: Collection<String> = PaymentApps.allPackageNames,
        bankNotificationPackages: Collection<String> = emptyList(),
    ): String {
        val pkg = RootPrivilegeCommands.validatePackageName(ownPackage)
        val validatedTargets = targetPackages
            .map(RootPrivilegeCommands::validatePackageName)
            .distinct()
        val validatedBankPkgs = bankNotificationPackages
            .map(RootPrivilegeCommands::validatePackageName)
            .distinct()
        if (validatedTargets.isEmpty() && validatedBankPkgs.isEmpty()) {
            return "echo \"HB ready\"; $LOGCAT_EVENTS_COMMAND"
        }

        val pkgPatterns = ArrayList<String>(validatedTargets.size + 12)
        for (target in validatedTargets) {
            pkgPatterns.add("*$target*")
            when (target) {
                PaymentApps.ALIPAY -> {
                    pkgPatterns.add("*com.alipay.*")
                    pkgPatterns.add("*com.flybird.*")
                }
                PaymentApps.TAOBAO -> {
                    pkgPatterns.add("*com.alibaba.android.ultron.*")
                    pkgPatterns.add("*com.alipay.android.msp.*")
                }
                PaymentApps.MEITUAN, PaymentApps.MEITUAN_WAIMAI, PaymentApps.DIANPING -> {
                    pkgPatterns.add("*com.meituan.android.pay.*")
                    pkgPatterns.add("*com.meituan.android.cashier.*")
                    pkgPatterns.add("*com.meituan.android.hybridcashier.*")
                    pkgPatterns.add("*com.meituan.android.wallet.*")
                    pkgPatterns.add("*com.alipay.android.msp.*")
                }
                PaymentApps.JD -> {
                    pkgPatterns.add("*com.jd.*")
                    pkgPatterns.add("*com.wangyin.payment.jdpaysdk.*")
                }
                PaymentApps.DOUYIN, PaymentApps.DOUYIN_MALL -> {
                    pkgPatterns.add("*com.android.ttcjpaysdk.*")
                    pkgPatterns.add("*com.bytedance.ttcjpaysdk.*")
                    pkgPatterns.add("*com.bytedance.android.shopping.*")
                    pkgPatterns.add("*com.ss.android.commerce.chatbuy.*")
                }
                PaymentApps.ABC_BANK -> {
                    pkgPatterns.add("*com.abchina.*")
                    pkgPatterns.add("*com.umap.allinone.*")
                    pkgPatterns.add("*com.unionpay.*")
                    pkgPatterns.add("*com.alipay.mobile.nebulacore.*")
                }
            }
        }
        val pkgCase = pkgPatterns.distinct().joinToString("|")
        val wakeCmd = buildWakeCommand(pkg)
        val activityWakeClause = if (pkgCase.isNotEmpty()) {
            "case \"\$l\" in $pkgCase) " +
                "case \"\$l\" in $WAKE_ACTIVITY_CASE_PATTERN) " +
                "now=\$SECONDS; " +
                "if [ \$((now - lw)) -ge 1 ]; then lw=\$now; ( $wakeCmd >/dev/null 2>&1 ) & fi ;; " +
                "esac ;; " +
                "esac; "
        } else {
            ""
        }
        val notifBranch = if (validatedBankPkgs.isNotEmpty()) {
            val bankCase = validatedBankPkgs.joinToString("|") { "*$it*" }
            "*notification_enqueue*|*notification_posted*) " +
                "case \"\$l\" in $bankCase) " +
                "echo \"\$l\" || break; " +
                "now=\$SECONDS; " +
                "if [ \$((now - lw)) -ge 1 ]; then lw=\$now; ( $wakeCmd >/dev/null 2>&1 ) & fi ;; " +
                "esac ;; "
        } else {
            ""
        }

        return "sh -c 'echo \"PID \$\$\"; $LOGCAT_EVENTS_COMMAND' | { " +
            "LPID=\"\"; " +
            "trap 'rc=\$?; test -n \"\$LPID\" && kill \"\$LPID\" 2>/dev/null; trap - EXIT; exit \$rc' TERM INT HUP PIPE EXIT; " +
            "IFS= read -r first || exit 0; " +
            "case \"\$first\" in \"PID \"*) LPID=\${first#PID }; case \"\$LPID\" in *[!0-9]*|\"\") LPID=\"\" ;; esac ;; esac; " +
            "echo \"HB ready\" || exit 0; " +
            "lw=-10; " +
            "while IFS= read -r l; do " +
            "case \"\$l\" in " +
            "*wm_set_resumed_activity*|*wm_on_resume_called*) " +
            "echo \"\$l\" || break; " +
            activityWakeClause +
            ";; " +
            "*wm_pause_activity*) " +
            "echo \"\$l\" || break ;; " +
            notifBranch +
            "esac; " +
            "done; " +
            "test -n \"\$LPID\" && kill \"\$LPID\" 2>/dev/null; }"
    }

    /** UID-0 command to read unredacted active notifications without BIND_NOTIFICATION_LISTENER_SERVICE. */
    fun buildNotificationDumpCommand(): String = "dumpsys notification --noredact"

    /** Pure-POSIX foreground-activity query fallback (no external `grep` binary). */
    fun buildTopResumedQueryCommand(): String =
        "dumpsys activity activities | while IFS= read -r l; do " +
            "case \"\$l\" in *topResumedActivity*|*mResumedActivity*) echo \"\$l\" ;; esac; done"
}
