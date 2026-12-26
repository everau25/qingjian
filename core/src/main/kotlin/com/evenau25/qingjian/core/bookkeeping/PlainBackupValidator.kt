/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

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

    fun validateSnapshot(snapshot: QingJianBackupSnapshot) {
        require(snapshot.format == PlainBackupCodec.QINGJIAN_FORMAT) { "备份格式标识不匹配：${snapshot.format}" }
        require(snapshot.schemaVersion in 1..PlainBackupCodec.CURRENT_SCHEMA_VERSION) {
            "备份版本过高或不支持：v${snapshot.schemaVersion}"
        }
        require(snapshot.exportedAtMs in 1L..PlainBackupCodec.MAX_EPOCH_MS) { "导出时间无效" }
        require(snapshot.ledgers.size <= 100) { "账本数量过多" }
        require(snapshot.accounts.size <= 10_000) { "账户数量过多" }
        require(snapshot.categories.size <= 2_000) { "分类数量过多" }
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

        val categoryIds = mutableSetOf<String>()
        snapshot.categories.forEach { category ->
            require(category.id.isNotBlank() && category.name.isNotBlank()) { "分类 ID 或名称为空" }
            require(categoryIds.add(category.id)) { "分类 ID 重复：${category.id}" }
        }

        snapshot.defaultAccountId?.let { defId ->
            require(defId in accountIds) { "默认账户不存在：$defId" }
        }
        snapshot.channelDefaults.forEach { (channel, accountId) ->
            require(channel in allowedChannels) { "不支持的支付渠道默认账户：$channel" }
            require(accountId in accountIds) { "渠道默认账户不存在：$accountId" }
        }

        snapshot.budgets.forEach { budget ->
            require(budget.id.isNotBlank()) { "预算 ID 为空" }
            require(budget.limitCents in 1L..Money.MAX_CENTS) { "预算限额无效" }
            require(budget.alertThresholdPct in 1..100) { "预算提醒阈值无效：${budget.alertThresholdPct}" }
        }
        snapshot.recurringRules.forEach { rule ->
            require(rule.id.isNotBlank()) { "周期规则 ID 为空" }
            require(rule.amountCents in 1L..Money.MAX_CENTS) { "周期金额无效" }
            require(rule.interval in 1..PlainBackupCodec.MAX_RECURRING_INTERVAL && rule.anchorDay in 1..31) { "周期规则参数无效" }
            require(rule.timeOfDayMinutes in 0..1439) { "周期规则执行时间无效：${rule.timeOfDayMinutes}" }
            val parsedNextDue = runCatching { LocalDate.parse(rule.nextDueDateIso) }
                .getOrElse { throw IllegalArgumentException("周期规则下次执行日期无效：${rule.nextDueDateIso}") }
            require(parsedNextDue.year in 1970..2100) { "周期规则下次执行日期超出范围：${rule.nextDueDateIso}" }
            if (rule.startEpochDay != null && rule.endEpochDay != null) {
                require(rule.endEpochDay >= rule.startEpochDay) { "周期规则结束日期早于开始日期" }
            }
            if (rule.kind == TransactionKind.TRANSFER) {
                require(!rule.accountId.isNullOrBlank() && !rule.toAccountId.isNullOrBlank()) {
                    "周期转账规则缺少转出或转入账户：${rule.id}"
                }
                require(rule.accountId != rule.toAccountId) { "周期转账转出与转入账户不能相同：${rule.id}" }
            } else if (rule.accountId != null && rule.toAccountId != null) {
                require(rule.accountId != rule.toAccountId) { "周期规则转出与转入账户不能相同：${rule.id}" }
            }
        }
        snapshot.merchantRules.forEach { rule ->
            require(rule.pattern.isNotBlank()) { "商户规则关键字为空" }
            if (rule.categoryId != null && categoryIds.isNotEmpty()) {
                require(rule.categoryId in categoryIds) { "商户规则关联分类不存在：${rule.categoryId}" }
            }
            if (rule.accountId != null && accountIds.isNotEmpty()) {
                require(rule.accountId in accountIds) { "商户规则关联账户不存在：${rule.accountId}" }
            }
        }

        val txByUid = LinkedHashMap<String, BackupTransaction>(snapshot.transactions.size)
        snapshot.transactions.forEach { tx ->
            require(tx.uid.isNotBlank() && txByUid.put(tx.uid, tx) == null) { "交易 UID 缺失或重复：${tx.uid}" }
            require(tx.occurredAtMs in 1L..PlainBackupCodec.MAX_EPOCH_MS && tx.recordedAtMs in 1L..PlainBackupCodec.MAX_EPOCH_MS) { "交易时间无效" }
            require(tx.amountCents in 0L..Money.MAX_CENTS) { "交易金额超出范围" }
            require(tx.amountCents > 0L || tx.refund != null) { "零金额交易缺少退款信息" }
            require(tx.reviewState == "POSTED" || tx.reviewState == "REVIEW") { "交易复核状态无效：${tx.reviewState}" }
            require(tx.accountEffectCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "账户影响值超出范围" }
            require(tx.toAccountEffectCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "转入账户影响值超出范围" }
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
            tx.refund?.let { r ->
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
        snapshot.transactions.forEach { tx ->
            if (tx.kind == TransactionKind.REFUND) {
                val parentUid = tx.refundOfUid
                require(!parentUid.isNullOrBlank() && parentUid != tx.uid) { "退款记录缺少有效关联原支出：${tx.uid}" }
                val parent = txByUid[parentUid]
                require(parent != null && parent.kind == TransactionKind.EXPENSE && parent.refundOfUid == null) {
                    "退款记录关联的原支出不存在或类型无效：${tx.uid} -> $parentUid"
                }
            }
        }

        snapshot.transactionIdentities.forEach { (uid, ids) ->
            require(uid in txByUid) { "交易标识未关联有效账单：$uid" }
            require(ids.size <= 16) { "单笔交易标识过多" }
            ids.forEach { require(TransactionIdentities.valid(it)) { "无效交易标识：${it.scope}" } }
            require(ids.groupBy { it.scope }.all { (_, list) -> list.size == 1 }) { "同域交易标识冲突" }
        }
    }
}
