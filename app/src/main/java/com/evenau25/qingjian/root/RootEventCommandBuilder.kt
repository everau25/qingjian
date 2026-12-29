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
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry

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

    /** Bounded UID-0 keep-alive parameters (active ONLY during allowlisted payment/receipt stays, 0 idle wakeups). */
    const val PAYMENT_KEEPALIVE_INTERVAL_SEC = 2
    const val PAYMENT_KEEPALIVE_MAX_BEATS = 9
    const val PAYMENT_KEEPALIVE_MAX_DURATION_MS =
        PAYMENT_KEEPALIVE_INTERVAL_SEC * PAYMENT_KEEPALIVE_MAX_BEATS * 1_000L

    val ROOT_CAPTURE_SERVICE_CLASS: String = RootCaptureService::class.java.name

    /** Focused payment/cashier/transfer/receive tokens only (zero browsing/menu/home/chat tokens). */
    private val WAKE_ACTIVITY_CASE_PATTERN: String =
        PaymentPlatformRegistry.allWakeActivityTokens().joinToString("|")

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
     * Strictly self-scoped, bounded UID-0 keep-alive subshell used ONLY while an allowlisted
     * payment/receipt Activity stays in foreground so ColorOS 16 HANS cannot freeze mid-probe.
     * Sends [PAYMENT_KEEPALIVE_MAX_BEATS] sync Binder unfreeze pings every
     * [PAYMENT_KEEPALIVE_INTERVAL_SEC]s (18s max), kills its `sleep` immediately on SIGTERM/SIGINT,
     * and self-terminates unconditionally when the beat budget finishes.
     */
    fun buildPaymentKeepAliveSubshell(ownPackage: String): String {
        val syncWake = buildSyncWakeCommand(ownPackage)
        return "( SPID=\"\"; " +
            "trap 'test -n \"\$SPID\" && kill \"\$SPID\" 2>/dev/null; exit 0' TERM INT HUP; " +
            "i=0; while [ \$i -lt $PAYMENT_KEEPALIVE_MAX_BEATS ]; do " +
            "sleep $PAYMENT_KEEPALIVE_INTERVAL_SEC & SPID=\$!; wait \"\$SPID\" || exit 0; SPID=\"\"; " +
            "$syncWake >/dev/null 2>&1; i=\$((i+1)); done )"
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

        val pkgCase = validatedTargets
            .flatMap(PaymentPlatformRegistry::streamPackagePatternsFor)
            .distinct()
            .joinToString("|")
        val wakeCmd = buildWakeCommand(pkg)
        val stopKeepAlive = "test -n \"\$KPID\" && kill \"\$KPID\" 2>/dev/null; KPID=\"\"; "
        val keepAliveSubshell = buildPaymentKeepAliveSubshell(pkg)
        val activityWakeClause = if (pkgCase.isNotEmpty()) {
            stopKeepAlive +
                "case \"\$l\" in $pkgCase) " +
                "case \"\$l\" in $WAKE_ACTIVITY_CASE_PATTERN) " +
                "now=\$SECONDS; " +
                "if [ \$((now - lw)) -ge 1 ]; then lw=\$now; ( $wakeCmd >/dev/null 2>&1 ) & fi; " +
                "$keepAliveSubshell & KPID=\$! ;; " +
                "esac ;; " +
                "esac; "
        } else {
            ""
        }
        val pauseStopClause = if (pkgCase.isNotEmpty()) stopKeepAlive else ""
        val notifBranch = if (validatedBankPkgs.isNotEmpty()) {
            val passivePkgs = validatedBankPkgs.filter { target ->
                target == PaymentApps.WECHAT || BankNotificationApp.byPackage(target)?.isEcommerceNotify == true
            }
            val activeWakePkgs = validatedBankPkgs.filterNot { it in passivePkgs }
            val cases = buildString {
                if (activeWakePkgs.isNotEmpty()) {
                    val bankCase = activeWakePkgs.joinToString("|") { "*$it*" }
                    append("$bankCase) ")
                    append("echo \"\$l\" || break; ")
                    append("now=\$SECONDS; ")
                    append("if [ \$((now - lw)) -ge 1 ]; then lw=\$now; ( $wakeCmd >/dev/null 2>&1 ) & fi ;; ")
                }
                if (passivePkgs.isNotEmpty()) {
                    // Emit WeChat & e-commerce notification events passively without triggering FGS wake on chats/ads.
                    val passiveCase = passivePkgs.joinToString("|") { "*$it*" }
                    append("$passiveCase) echo \"\$l\" || break ;; ")
                }
            }
            val cancelBranch = buildString {
                // Forward passive notification_cancel ONLY for low-frequency bank/wallet/SMS apps (zero ROOT_WAKE).
                // High-frequency WeChat/e-commerce apps rely on mCreationTimeMs change + empty dump reconciliation.
                if (activeWakePkgs.isNotEmpty()) {
                    val cancelCase = activeWakePkgs.joinToString("|") { "*$it*" }
                    append("*notification_cancel:*) case \"\$l\" in $cancelCase) echo \"\$l\" || break ;; esac ;; ")
                }
                append("*notification_cancel_all*) echo \"\$l\" || break ;; ")
            }
            "*notification_enqueue*|*notification_posted*) case \"\$l\" in $cases esac ;; $cancelBranch"
        } else {
            ""
        }

        return "sh -c 'echo \"PID \$\$\"; $LOGCAT_EVENTS_COMMAND' | { " +
            "LPID=\"\"; KPID=\"\"; " +
            "trap 'rc=\$?; test -n \"\$KPID\" && kill \"\$KPID\" 2>/dev/null; test -n \"\$LPID\" && kill \"\$LPID\" 2>/dev/null; trap - EXIT; exit \$rc' TERM INT HUP PIPE EXIT; " +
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
            pauseStopClause +
            "echo \"\$l\" || break ;; " +
            notifBranch +
            "esac; " +
            "done; " +
            "test -n \"\$KPID\" && kill \"\$KPID\" 2>/dev/null; " +
            "test -n \"\$LPID\" && kill \"\$LPID\" 2>/dev/null; }"
    }

    /** UID-0 command to read unredacted active notifications without BIND_NOTIFICATION_LISTENER_SERVICE. */
    fun buildNotificationDumpCommand(): String = "dumpsys notification --noredact"

    private const val WECHAT_DUMP_KW_PATTERN =
        "*微信支付*|*微信收款*|*收款到账*|*二维码收款*|*付款成功*|*支付成功*|*扣款成功*|*零钱*"
    private const val ECOMMERCE_REFUND_DUMP_KW_PATTERN =
        "*退款成功*|*已退款*|*退款到账*|*退款入账*|*原路退回*"

    /**
     * Pure-POSIX UID-0 shell-pruned notification dump for [targetPackage]:
     * - Stops forwarding immediately at `mArchive:` / `Notification History:` /
     *   `Historical Notifications:` while draining remaining bytes to `/dev/null` so upstream
     *   `dumpsys` completes cleanly without `SIGPIPE` false failures.
     * - Propagates upstream `dumpsys` exit status over an isolated sideband FD (`3`) immune to
     *   in-band notification-body spoofing, exiting `0` ONLY when BOTH a valid dump header was
     *   observed AND `dumpsys` exited `0` (safe on POSIX `/system/bin/sh` without `pipefail`).
     * - Emits ONLY active `NotificationRecord` blocks belonging to [targetPackage] (~2KB instead
     *   of 2–5MB). When [wechatPaymentKeywordFilter] or [ecommerceRefundKeywordFilter] is true,
     *   buffers each block inside UID-0 shell and drops ordinary chats/ads/logistics before JVM.
     */
    fun buildScopedNotificationDumpCommand(
        targetPackage: String,
        wechatPaymentKeywordFilter: Boolean = false,
        ecommerceRefundKeywordFilter: Boolean = BankNotificationApp.byPackage(targetPackage)?.isEcommerceNotify == true,
    ): String {
        val pkg = RootPrivilegeCommands.validatePackageName(targetPackage)
        val kwPattern = when {
            wechatPaymentKeywordFilter -> WECHAT_DUMP_KW_PATTERN
            ecommerceRefundKeywordFilter -> ECOMMERCE_REFUND_DUMP_KW_PATTERN
            else -> null
        }
        val drainArchive = "cat >/dev/null 2>/dev/null || while IFS= read -r x; do :; done; break"
        val consumer = if (kwPattern == null) {
            "{ hdr=0; keep=0; while IFS= read -r l || [ -n \"\$l\" ]; do " +
                "case \"\$l\" in " +
                "*\"Notification List:\"*|*\"Current Notification Manager state:\"*|*mNotificationList*) hdr=1 ;; " +
                "*mArchive:*|*\"Notification History:\"*|*\"Historical Notifications:\"*) hdr=1; keep=0; $drainArchive ;; " +
                "*\"NotificationRecord(\"*) hdr=1; " +
                "case \"\$l\" in *\"pkg=$pkg \"*|*\"pkg=$pkg)\"*) keep=1; printf '%s\\n' \"\$l\" ;; *) keep=0 ;; esac ;; " +
                "*) if [ \"\$keep\" = 1 ]; then printf '%s\\n' \"\$l\"; fi ;; " +
                "esac; done; test \"\$hdr\" = 1; }"
        } else {
            "{ hdr=0; keep=0; hit=0; buf=\"\"; while IFS= read -r l || [ -n \"\$l\" ]; do " +
                "case \"\$l\" in " +
                "*\"Notification List:\"*|*\"Current Notification Manager state:\"*|*mNotificationList*) hdr=1 ;; " +
                "*mArchive:*|*\"Notification History:\"*|*\"Historical Notifications:\"*) hdr=1; " +
                "if [ \"\$keep\" = 1 ] && [ \"\$hit\" = 1 ]; then printf '%s' \"\$buf\"; fi; " +
                "keep=0; hit=0; buf=\"\"; $drainArchive ;; " +
                "*\"NotificationRecord(\"*) hdr=1; " +
                "if [ \"\$keep\" = 1 ] && [ \"\$hit\" = 1 ]; then printf '%s' \"\$buf\"; fi; " +
                "buf=\"\"; hit=0; " +
                "case \"\$l\" in *\"pkg=$pkg \"*|*\"pkg=$pkg)\"*) keep=1; buf=\"\$l\n\" ;; *) keep=0 ;; esac ;; " +
                "*) if [ \"\$keep\" = 1 ]; then " +
                "buf=\"\${buf}\${l}\n\"; " +
                "case \"\$l\" in $kwPattern) hit=1 ;; esac; " +
                "fi ;; " +
                "esac; done; " +
                "if [ \"\$keep\" = 1 ] && [ \"\$hit\" = 1 ]; then printf '%s' \"\$buf\"; fi; test \"\$hdr\" = 1; }"
        }
        return "{ rc=\$( { { dumpsys notification --noredact 3>&- 4>&-; printf '%d\\n' \"\$?\" >&3; } | " +
            "$consumer >&4 3>&- 4>&-; } 3>&1 ); cres=\$?; " +
            "case \"\$cres:\$rc\" in " +
            "0:0) : ;; " +
            "0:[1-9]|0:[1-9][0-9]|0:1[0-9][0-9]|0:2[0-4][0-9]|0:25[0-5]) (exit \"\$rc\") ;; " +
            "*) false ;; " +
            "esac; } 4>&1"
    }

    /** Pure-POSIX foreground-activity query fallback (no external `grep` binary). */
    fun buildTopResumedQueryCommand(): String =
        "dumpsys activity activities | while IFS= read -r l; do " +
            "case \"\$l\" in *topResumedActivity*|*mResumedActivity*) echo \"\$l\" ;; esac; done"
}
