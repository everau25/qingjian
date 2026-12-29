/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.bank.BankNotificationApp
import java.time.LocalDate
import java.util.Locale

/**
 * Pre-transaction referential, range, date, refund-parent, and identity invariant validator for
 * [QingJianBackupSnapshot], delegated to by [PlainBackupCodec.validateSnapshot].
 */
internal object PlainBackupValidator {
    private val allowedChannels = setOf("wechat", "alipay", "abc", "meituan") +
        BankNotificationApp.allChannelKeys +
        SubChannelResolver.allChannelKeys

    private val allowedBudgetPeriods = setOf("MONTHLY", "WEEKLY", "YEARLY")

    fun validateSnapshot(snapshot: QingJianBackupSnapshot) {
        require(snapshot.format == PlainBackupCodec.QINGJIAN_FORMAT) { "备份格式标识不匹配：${snapshot.format}" }
        require(snapshot.schemaVersion in 1..PlainBackupCodec.CURRENT_SCHEMA_VERSION) {
            "备份版本过高或不支持：v${snapshot.schemaVersion}"
        }
        require(snapshot.exportedAtMs in 1L..PlainBackupCodec.MAX_EPOCH_MS) { "导出时间无效" }
        require(snapshot.ledgers.size <= 100) { "账本数量过多" }
        require(snapshot.accounts.size <= 10_000) { "账户数量过多" }
        require(snapshot.categories.size <= 2_000) { "分类数量过多" }
        require(snapshot.budgets.size <= 10_000) { "预算数量过多" }
        require(snapshot.recurringRules.size <= 10_000) { "周期规则数量过多" }
        require(snapshot.merchantRules.size <= 10_000) { "商户规则数量过多" }
        require(snapshot.transactions.size <= PlainBackupCodec.MAX_TRANSACTIONS) { "交易记录过多" }

        val ledgerIds = mutableSetOf<String>()
        snapshot.ledgers.forEach { ledger ->
            require(ledger.id.isNotBlank() && ledger.name.isNotBlank()) { "账本 ID 或名称为空" }
            require(ledgerIds.add(ledger.id)) { "账本 ID 重复：${ledger.id}" }
        }

        val accountIds = mutableSetOf<String>()
        val normalizedAccountNames = mutableSetOf<String>()
        snapshot.accounts.forEach { account ->
            require(account.id.isNotBlank() && account.name.isNotBlank()) { "账户 ID 或名称为空" }
            require(account.balanceCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "账户余额超出范围" }
            require(accountIds.add(account.id)) { "账户 ID 重复：${account.id}" }
            val normalizedName = account.name.trim().lowercase(Locale.ROOT)
            require(normalizedAccountNames.add(normalizedName)) { "账户名称重复：${account.name}" }
            account.creditLimitCents?.let { require(it in 0L..Money.MAX_CENTS) { "账户信用额度超出范围" } }
            account.billDay?.let { require(it in 1..31) { "账户账单日无效：$it" } }
            account.repayDay?.let { require(it in 1..31) { "账户还款日无效：$it" } }
        }

        val categoriesById = LinkedHashMap<String, BackupCategory>(snapshot.categories.size)
        snapshot.categories.forEach { category ->
            require(category.id.isNotBlank() && category.name.isNotBlank()) { "分类 ID 或名称为空" }
            require(categoriesById.put(category.id, category) == null) { "分类 ID 重复：${category.id}" }
        }
        val rootCatKeys = mutableSetOf<Pair<Direction, String>>()
        snapshot.categories.forEach { category ->
            val parentId = category.parentId
            if (parentId == null) {
                require(rootCatKeys.add(category.direction to category.name)) {
                    "根分类重复：${category.direction}/${category.name}"
                }
            } else {
                require(parentId != category.id) { "分类不可自引用为父分类：${category.id}" }
                val parent = categoriesById[parentId]
                    ?: throw IllegalArgumentException("分类关联的父分类不存在：$parentId")
                require(parent.parentId == null) { "仅支持两级分类结构：${category.id}" }
                require(parent.direction == category.direction) { "子分类收支方向必须与父分类一致：${category.id}" }
            }
        }

        snapshot.defaultAccountId?.let { defId ->
            require(defId in accountIds) { "默认账户不存在：$defId" }
        }
        snapshot.channelDefaults.forEach { (channel, accountId) ->
            require(channel in allowedChannels) { "不支持的支付渠道默认账户：$channel" }
            require(accountId in accountIds) { "渠道默认账户不存在：$accountId" }
        }

        val budgetScopes = mutableSetOf<String>()
        snapshot.budgets.forEach { budget ->
            require(budget.id.isNotBlank()) { "预算 ID 为空" }
            require(budget.limitCents in 1L..Money.MAX_CENTS) { "预算限额无效" }
            require(budget.alertThresholdPct in 1..100) { "预算提醒阈值无效：${budget.alertThresholdPct}" }
            require(budget.period in allowedBudgetPeriods) { "预算周期类型无效：${budget.period}" }
            require(budget.yearMonth >= 0) { "预算年月参数无效：${budget.yearMonth}" }
            if (ledgerIds.isNotEmpty()) {
                require(budget.ledgerId in ledgerIds) { "预算关联账本不存在：${budget.ledgerId}" }
            }
            if (budget.categoryId != null && categoriesById.isNotEmpty()) {
                val cat = categoriesById[budget.categoryId]
                    ?: throw IllegalArgumentException("预算关联分类不存在：${budget.categoryId}")
                require(cat.direction == Direction.EXPENSE) { "预算仅支持支出分类：${budget.categoryId}" }
            }
            val effectiveLedgerKey = if (ledgerIds.isEmpty()) "default" else budget.ledgerId
            val scopeKey = "$effectiveLedgerKey|${budget.categoryId.orEmpty()}|${budget.period}|${budget.yearMonth}"
            require(budgetScopes.add(scopeKey)) { "存在重复范围预算：${budget.id}" }
        }

        val recurringRuleIds = mutableSetOf<String>()
        snapshot.recurringRules.forEach { rule ->
            require(rule.id.isNotBlank() && recurringRuleIds.add(rule.id)) { "周期规则 ID 缺失或重复：${rule.id}" }
            require(rule.kind != TransactionKind.REFUND) { "周期规则不支持退款类型：${rule.id}" }
            require(rule.amountCents in 1L..Money.MAX_CENTS) { "周期金额无效" }
            require(rule.interval in 1..PlainBackupCodec.MAX_RECURRING_INTERVAL && rule.anchorDay in 1..31) { "周期规则参数无效" }
            require(rule.timeOfDayMinutes in 0..1439) { "周期规则执行时间无效：${rule.timeOfDayMinutes}" }
            rule.dayOfWeek?.let { require(it in 1..7) { "周期规则星期参数无效：$it" } }
            rule.monthOfYear?.let { require(it in 1..12) { "周期规则月份参数无效：$it" } }
            val parsedNextDue = runCatching { LocalDate.parse(rule.nextDueDateIso) }
                .getOrElse { throw IllegalArgumentException("周期规则下次执行日期无效：${rule.nextDueDateIso}") }
            require(parsedNextDue.year in RecurringSchedule.MIN_VALID_YEAR..RecurringSchedule.MAX_VALID_YEAR) {
                "周期规则下次执行日期超出范围：${rule.nextDueDateIso}"
            }
            rule.startEpochDay?.let { startDay ->
                require(RecurringSchedule.isEpochDayInRange(startDay)) { "周期规则开始日期超出范围：${rule.id}" }
            }
            rule.endEpochDay?.let { endDay ->
                require(RecurringSchedule.isEpochDayInRange(endDay)) { "周期规则结束日期超出范围：${rule.id}" }
            }
            rule.lastExecutedEpochDay?.let { lastDay ->
                require(RecurringSchedule.isEpochDayInRange(lastDay)) { "周期规则上次执行日期超出范围：${rule.id}" }
            }
            if (rule.startEpochDay != null) {
                require(parsedNextDue.toEpochDay() >= rule.startEpochDay) {
                    "周期规则下次执行日期早于开始日期：${rule.id}"
                }
                if (rule.endEpochDay != null) {
                    require(rule.endEpochDay >= rule.startEpochDay) { "周期规则结束日期早于开始日期" }
                }
            }
            if (ledgerIds.isNotEmpty()) {
                require(rule.ledgerId in ledgerIds) { "周期规则关联账本不存在：${rule.ledgerId}" }
            }
            if (accountIds.isNotEmpty() && rule.accountId != null) {
                require(rule.accountId in accountIds) { "周期规则关联账户不存在：${rule.accountId}" }
            }
            if (rule.kind == TransactionKind.TRANSFER) {
                require(!rule.accountId.isNullOrBlank() && !rule.toAccountId.isNullOrBlank()) {
                    "周期转账规则缺少转出或转入账户：${rule.id}"
                }
                if (accountIds.isNotEmpty()) {
                    require(rule.toAccountId in accountIds) { "周期规则转入账户不存在：${rule.toAccountId}" }
                }
                require(rule.accountId != rule.toAccountId) { "周期转账转出与转入账户不能相同：${rule.id}" }
                require(rule.categoryId == null) { "周期转账规则不可指定分类：${rule.id}" }
            } else {
                require(rule.toAccountId == null) { "非转账周期规则不可指定转入账户：${rule.id}" }
                if (rule.categoryId != null && categoriesById.isNotEmpty()) {
                    require(rule.categoryId in categoriesById) { "周期规则关联分类不存在：${rule.categoryId}" }
                }
            }
        }
        snapshot.merchantRules.forEach { rule ->
            require(rule.pattern.isNotBlank()) { "商户规则关键字为空" }
            if (rule.categoryId != null && categoriesById.isNotEmpty()) {
                require(rule.categoryId in categoriesById) { "商户规则关联分类不存在：${rule.categoryId}" }
            }
            if (rule.accountId != null && accountIds.isNotEmpty()) {
                require(rule.accountId in accountIds) { "商户规则关联账户不存在：${rule.accountId}" }
            }
        }

        val txByUid = LinkedHashMap<String, BackupTransaction>(snapshot.transactions.size)
        val recurringDueKeys = mutableSetOf<Pair<String, Long>>()
        snapshot.transactions.forEach { tx ->
            require(tx.uid.isNotBlank() && txByUid.put(tx.uid, tx) == null) { "交易 UID 缺失或重复：${tx.uid}" }
            require(tx.occurredAtMs in 1L..PlainBackupCodec.MAX_EPOCH_MS && tx.recordedAtMs in 1L..PlainBackupCodec.MAX_EPOCH_MS) { "交易时间无效" }
            require(tx.amountCents in 0L..Money.MAX_CENTS) { "交易金额超出范围" }
            require(tx.amountCents > 0L || tx.refund != null) { "零金额交易缺少退款信息" }
            require(tx.reviewState == "POSTED" || tx.reviewState == "REVIEW") { "交易复核状态无效：${tx.reviewState}" }
            require(tx.accountEffectCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "账户影响值超出范围" }
            require(tx.toAccountEffectCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "转入账户影响值超出范围" }
            if (ledgerIds.isNotEmpty()) {
                require(tx.ledgerId in ledgerIds) { "交易关联账本不存在：${tx.ledgerId}" }
            }
            if (tx.categoryId != null && categoriesById.isNotEmpty()) {
                val cat = categoriesById[tx.categoryId]
                    ?: throw IllegalArgumentException("交易关联分类不存在：${tx.categoryId}")
                if (tx.kind == TransactionKind.REFUND) {
                    require(cat.direction == Direction.EXPENSE) { "退款记录不可使用收入分类：${tx.uid}" }
                }
            }
            if (tx.recurringRuleUid != null) {
                require(tx.recurringRuleUid in recurringRuleIds) { "交易关联周期规则不存在：${tx.recurringRuleUid}" }
                if (tx.recurringDueDay != null) {
                    require(recurringDueKeys.add(tx.recurringRuleUid to tx.recurringDueDay)) {
                        "同一周期规则同日交易重复：${tx.recurringRuleUid}"
                    }
                }
            }
            if (tx.accountId != null && accountIds.isNotEmpty()) {
                require(tx.accountId in accountIds) { "交易关联账户不存在：${tx.accountId}" }
            }
            if (tx.toAccountId != null && accountIds.isNotEmpty()) {
                require(tx.toAccountId in accountIds) { "交易转入账户不存在：${tx.toAccountId}" }
            }
            if (tx.kind == TransactionKind.TRANSFER) {
                require(!tx.accountId.isNullOrBlank() && !tx.toAccountId.isNullOrBlank()) {
                    "转账记录缺少转出或转入账户：${tx.uid}"
                }
                require(tx.accountId != tx.toAccountId) { "转账转出与转入账户不能相同：${tx.uid}" }
            } else {
                require(tx.toAccountId == null) { "非转账记录不可指定转入账户：${tx.uid}" }
            }
            if (tx.kind != TransactionKind.REFUND) {
                require(tx.refundOfUid == null) { "非退款记录不可指定关联原支出：${tx.uid}" }
            }
            tx.refund?.let { r ->
                require(tx.kind == TransactionKind.EXPENSE) { "内嵌退款信息仅支持支出记录：${tx.uid}" }
                require(r.originalAmountCents in 1L..Money.MAX_CENTS && r.refundedCents in 1L..r.originalAmountCents) {
                    "退款金额信息无效"
                }
            }
            BookkeepingMath.validateDiscountCents(
                kind = tx.kind,
                amountCents = tx.refund?.originalAmountCents ?: tx.amountCents,
                discountCents = tx.discountCents,
            )
        }

        val refundSumsByParent = LinkedHashMap<String, Long>()
        snapshot.transactions.forEach { tx ->
            if (tx.kind == TransactionKind.REFUND) {
                val parentUid = tx.refundOfUid
                require(!parentUid.isNullOrBlank() && parentUid != tx.uid) { "退款记录缺少有效关联原支出：${tx.uid}" }
                val parent = txByUid[parentUid]
                require(parent != null && parent.kind == TransactionKind.EXPENSE && parent.refundOfUid == null) {
                    "退款记录关联的原支出不存在或类型无效：${tx.uid} -> $parentUid"
                }
                require(tx.ledgerId == parent.ledgerId) { "退款记录必须与原支出属于同一账本：${tx.uid}" }
                require(!(parent.reviewState == "REVIEW" && tx.reviewState == "POSTED")) {
                    "待核对原支出不可关联已入账退款：${tx.uid}"
                }
                val baseRefunded = refundSumsByParent[parentUid] ?: (parent.refund?.refundedCents ?: 0L)
                val newTotal = runCatching { Math.addExact(baseRefunded, tx.amountCents) }
                    .getOrElse { throw IllegalArgumentException("累计退款金额溢出：${tx.uid}") }
                val parentCap = parent.refund?.originalAmountCents ?: parent.amountCents
                require(newTotal <= parentCap) { "累计退款超过原支出金额：${tx.uid}" }
                refundSumsByParent[parentUid] = newTotal
            }
        }

        snapshot.transactionIdentities.forEach { (uid, ids) ->
            require(uid in txByUid) { "交易标识未关联有效账单：$uid" }
            require(ids.size <= 16) { "单笔交易标识过多" }
            ids.forEach { require(TransactionIdentities.valid(it)) { "无效交易标识：${it.scope}" } }
            require(ids.groupBy { it.scope }.all { (_, list) -> list.size == 1 }) { "同域交易标识冲突" }
            require(
                ids.groupBy { TransactionIdentities.canonicalScope(it.scope) }
                    .all { (_, list) -> list.map { it.value }.distinct().size == 1 },
            ) { "同域交易标识冲突" }
        }
    }
}
