/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.db

import androidx.room.withTransaction
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.SystemClockPort

/**
 * Idempotent initial seed for a fresh [QingJianDatabase].
 * Never overwrites user-edited ledgers, accounts, or categories on subsequent launches.
 */
object DatabaseSeeder {
    const val DEFAULT_LEDGER_UID: String = "default"
    const val OTHER_EXPENSE_UID: String = "other_expense"
    const val OTHER_INCOME_UID: String = "other_income"

    private const val ACC_WECHAT_UID = "acc_wechat"
    private const val ACC_ALIPAY_UID = "acc_alipay"
    private const val ACC_CASH_UID = "acc_cash"

    private data class CategorySeed(
        val uid: String,
        val name: String,
        val direction: Direction,
        val iconKey: String,
        val colorHex: String,
        val isSystem: Boolean = false,
    )

    private val defaultCategories: List<CategorySeed> = listOf(
        // Expense categories (names align with OcrMerchantExtractor.inferCategory)
        CategorySeed("exp_dining", "餐饮美食", Direction.EXPENSE, "category_dining", "#F07A36"),
        CategorySeed("exp_transport", "交通出行", Direction.EXPENSE, "category_transport", "#2C8CE0"),
        CategorySeed("exp_shopping", "购物消费", Direction.EXPENSE, "category_shopping", "#E85D75"),
        CategorySeed("exp_household", "日用购物", Direction.EXPENSE, "category_household", "#17A38E"),
        CategorySeed("exp_medical", "医疗健康", Direction.EXPENSE, "category_medical", "#E04F5F"),
        CategorySeed("exp_housing", "居住物业", Direction.EXPENSE, "category_housing", "#5C7CFA"),
        CategorySeed("exp_telecom", "通讯网络", Direction.EXPENSE, "category_telecom", "#4361EE"),
        CategorySeed("exp_leisure", "休闲娱乐", Direction.EXPENSE, "category_leisure", "#9B63E6"),
        CategorySeed("exp_education", "学习教育", Direction.EXPENSE, "category_education", "#20A47A"),
        CategorySeed("exp_social", "人情往来", Direction.EXPENSE, "category_social", "#EC6A52"),
        CategorySeed("exp_beauty", "服饰美容", Direction.EXPENSE, "category_beauty", "#D958A3"),
        CategorySeed("exp_fitness", "运动健身", Direction.EXPENSE, "category_fitness", "#2EAB6D"),
        CategorySeed(OTHER_EXPENSE_UID, "其他", Direction.EXPENSE, "category_other", "#5B8FB9", isSystem = true),
        // Income categories
        CategorySeed("inc_salary", "工资薪酬", Direction.INCOME, "category_salary", "#159A63"),
        CategorySeed("inc_bonus", "奖金补贴", Direction.INCOME, "category_bonus", "#F29F38"),
        CategorySeed("inc_invest", "理财收益", Direction.INCOME, "category_invest", "#168A7E"),
        CategorySeed("inc_parttime", "兼职副业", Direction.INCOME, "category_parttime", "#36A2B5"),
        CategorySeed("inc_transfer", "转账收款", Direction.INCOME, "category_transfer_in", "#467FD0"),
        CategorySeed("inc_redpacket", "人情红包", Direction.INCOME, "category_redpacket", "#E34B4B"),
        CategorySeed("inc_secondhand", "闲置出售", Direction.INCOME, "category_secondhand", "#7AA642"),
        CategorySeed(OTHER_INCOME_UID, "其他", Direction.INCOME, "category_other", "#3B9A8C", isSystem = true),
    )

    suspend fun seedIfEmpty(
        database: QingJianDatabase,
        clock: ClockPort = SystemClockPort,
    ) {
        val nowMs = clock.nowMillis()
        database.withTransaction {
            seedDefaultLedger(database.ledgerDao(), nowMs)
            seedStarterAccounts(database.accountDao(), database.channelDefaultDao(), nowMs)
            seedDefaultCategories(database.categoryDao())
        }
    }

    private suspend fun seedDefaultLedger(ledgerDao: LedgerDao, nowMs: Long) {
        if (ledgerDao.count() > 0) return
        ledgerDao.insertIgnore(
            LedgerEntity(
                uid = DEFAULT_LEDGER_UID,
                name = "日常账本",
                iconKey = "ledger_default",
                colorHex = "#1A7F72",
                isDefault = true,
                sortOrder = 0,
                createdAtMs = nowMs,
            ),
        )
    }

    private suspend fun seedStarterAccounts(
        accountDao: AccountDao,
        channelDefaultDao: ChannelDefaultDao,
        nowMs: Long,
    ) {
        if (accountDao.count() > 0) return
        val wechatId = insertStarterAccount(
            accountDao = accountDao,
            uid = ACC_WECHAT_UID,
            name = "微信零钱",
            kind = "wechat",
            iconKey = "account_wechat",
            colorHex = "#1E9E5A",
            sortOrder = 0,
            nowMs = nowMs,
        )
        val alipayId = insertStarterAccount(
            accountDao = accountDao,
            uid = ACC_ALIPAY_UID,
            name = "支付宝",
            kind = "alipay",
            iconKey = "account_alipay",
            colorHex = "#1677FF",
            sortOrder = 1,
            nowMs = nowMs,
        )
        insertStarterAccount(
            accountDao = accountDao,
            uid = ACC_CASH_UID,
            name = "现金",
            kind = "cash",
            iconKey = "account_cash",
            colorHex = "#C28B37",
            sortOrder = 2,
            nowMs = nowMs,
        )
        if (wechatId != null) {
            channelDefaultDao.insertIgnore(AccountChannelDefaultEntity("wechat", wechatId))
            channelDefaultDao.insertIgnore(AccountChannelDefaultEntity("default", wechatId))
        }
        if (alipayId != null) {
            channelDefaultDao.insertIgnore(AccountChannelDefaultEntity("alipay", alipayId))
        }
    }

    private suspend fun insertStarterAccount(
        accountDao: AccountDao,
        uid: String,
        name: String,
        kind: String,
        iconKey: String,
        colorHex: String,
        sortOrder: Int,
        nowMs: Long,
    ): Long? {
        val inserted = accountDao.insertIgnore(
            AccountEntity(
                uid = uid,
                name = name,
                nameNormalized = normalizeAccountName(name),
                accountType = AccountType.ASSET.name,
                kind = kind,
                iconKey = iconKey,
                colorHex = colorHex,
                initialBalanceCents = 0L,
                balanceCents = 0L,
                includeInNetWorth = true,
                isArchived = false,
                sortOrder = sortOrder,
                note = "",
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            ),
        )
        return if (inserted > 0L) inserted else accountDao.getByUid(uid)?.id
    }

    private suspend fun seedDefaultCategories(categoryDao: CategoryDao) {
        if (categoryDao.count() > 0) return
        var expenseOrder = 0
        var incomeOrder = 0
        for (seed in defaultCategories) {
            val order = if (seed.direction == Direction.EXPENSE) expenseOrder++ else incomeOrder++
            if (categoryDao.findByDirectionAndName(seed.direction.name, seed.name) != null) continue
            categoryDao.insertIgnore(
                CategoryEntity(
                    uid = seed.uid,
                    name = seed.name,
                    direction = seed.direction.name,
                    iconKey = seed.iconKey,
                    colorHex = seed.colorHex,
                    parentId = null,
                    isSystem = seed.isSystem,
                    isArchived = false,
                    sortOrder = order,
                ),
            )
        }
    }
}
