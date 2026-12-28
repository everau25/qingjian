/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bank

/**
 * Shared offline regexes, noise guard keywords, and SMS bank shortcodes for [BankNotificationParser].
 */
internal object BankNotificationPatterns {
    private const val AMT = BankNotificationParser.AMOUNT_NUMBER_BODY

    val hardNoiseKeywords: List<String> = listOf(
        "验证码", "校验码", "动态码", "动态密码", "确认码", "安全码", "切勿告知", "请勿泄露", "切勿泄露",
        "账单已出", "本期账单", "应还金额", "最低还款", "最后还款日", "还款提醒", "到期还款", "即将到期",
        "额度调整", "额度提升", "固定额度", "临时额度", "提额", "预审批", "分期邀请", "账单分期",
        "登录提醒", "登录成功", "密码修改", "修改密码", "重置密码", "绑定成功", "解绑成功", "签约成功",
        "余额不足", "交易失败", "支付失败", "扣款失败", "转账失败", "汇款失败", "未成功", "已撤销", "已冲正",
        "退款失败", "退货失败", "退款处理中", "退款申请中", "退款审核中",
        "抽奖", "福利活动", "领福利", "享福利", "福利待领", "福利券", "新人福利", "专属福利", "免单福利", "抽奖福利",
        "免费领", "回T", "回复TD", "退订", "积分兑换", "限时活动",
    )

    val balanceClauseRegex = Regex(
        "(?:当前|可用|账户|活期|卡内)?(?:余额|可用额度|剩余额度|本期应还|最低还款)[：:为是]?\\s*(?:人民币|RMB|CNY|¥|￥)?\\s*[+-]?[0-9,]+(?:\\.[0-9]{1,2})?\\s*元?",
    )

    val smsBankShortcodeMap: Map<String, BankNotificationApp> = mapOf(
        "95599" to BankNotificationApp.ABC,
        "95588" to BankNotificationApp.ICBC,
        "95533" to BankNotificationApp.CCB,
        "95566" to BankNotificationApp.BOC,
        "95559" to BankNotificationApp.BOCOM,
        "95555" to BankNotificationApp.CMB,
        "95580" to BankNotificationApp.PSBC,
        "95558" to BankNotificationApp.CITIC,
        "95528" to BankNotificationApp.SPDB,
        "95561" to BankNotificationApp.CIB,
        "95595" to BankNotificationApp.CEB,
        "95568" to BankNotificationApp.CMBC,
        "95511" to BankNotificationApp.PINGAN,
        "95508" to BankNotificationApp.CGB,
        "95577" to BankNotificationApp.HXB,
    )

    val expenseAmountPatterns: List<Regex> = listOf(
        Regex("(?:发生一笔|完成一笔|成功)?(?:消费|刷卡消费|快捷支付|网上支付|线上支付|扫码支付|POS消费|预授权完成|支出|支取|扣款|扣费|代扣|转出|汇出|转账支出|付款|支付|缴费|取款|取现|消费支出|还信用卡|向[^，,。]{0,16}信用卡还款|还款转出|还款支出|还款扣款)(?:金额)?(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[-－]){0,7}$AMT\\s*元?"),
        Regex("(?:[-－]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[-－]\\s*)?$AMT\\s*元?\\s*(?:消费|支出|扣款|扣费|转出|付款|支付)"),
        Regex("[-－]\\s*$AMT\\s*元\\s*(?:消费|支出|扣款|扣费|转出|付款|支付)"),
    )

    val incomeAmountPatterns: List<Regex> = listOf(
        Regex("(?:发生一笔|完成一笔|成功)?(?:收入|入账|到账|转入|汇入|收款|存入|代发工资|工资入账|奖金入账|报销入账|银联入账|网银转入|跨行转入|成功还款|还款成功|还款入账|还款到账|收到还款)(?:金额)?(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[+＋]){0,7}$AMT\\s*元?"),
        Regex("还款(?:金额)?(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[+＋]){0,7}$AMT\\s*元?\\s*(?:已?入账|已?到账|成功)"),
        Regex("(?:[+＋]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[+＋]\\s*)?$AMT\\s*元?\\s*(?:收入|入账|到账|转入|汇入|收款|存入|还款入账|还款到账)"),
        Regex("[+＋]\\s*$AMT\\s*元\\s*(?:收入|入账|到账|转入|汇入|收款|存入)"),
    )

    val refundAmountPatterns: List<Regex> = listOf(
        Regex("(?:发生一笔|完成一笔|成功)?(?:消费退款|消费退货|消费退回|消费撤销|交易撤销退回|交易撤销|撤消退货|撤销退货|退款入账|退款到账|退货入账|退货到账|退回入账|退回到账|原路退回|收到退款|商户退款|商家退款|银行退款|网银退款|银联退款|退款|退货|退回)(?:金额)?(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[+＋-－]){0,7}$AMT\\s*元?"),
        Regex("(?:[+＋-－]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[+＋-－]\\s*)?$AMT\\s*元?\\s*(?:消费退款|消费退货|消费退回|消费撤销|交易撤销退回|交易撤销|退款入账|退款到账|退货入账|退货到账|原路退回|退款|退货|退回)"),
        Regex("[+＋-－]\\s*$AMT\\s*元\\s*(?:消费退款|消费退货|退款|退货|退回)"),
    )

    val refundCueRegex = Regex(
        "退款|退货|原路退回|消费退回|退回(?:卡|账户|零钱|银行卡|储蓄卡|信用卡|人民币|RMB|CNY|¥|￥|[0-9])|交易撤销|消费撤销|撤消退货|撤销退货",
    )

    val expenseVerbCue = Regex("消费|支出|支取|扣款|扣费|代扣|转出|汇出|快捷支付|网上支付|扫码支付|付款|缴费|取款|取现|还信用卡")
    val incomeVerbCue = Regex("收入|入账|到账|转入|汇入|收款|存入|工资(?!卡)|报销|成功还款|还款成功|还款入账|还款到账|收到还款")

    private val explicitSecondsRegex = Regex("[0-9]{1,2}[:：][0-9]{2}[:：][0-9]{2}")
    private const val NO_TIME_EVENT_BUCKET_MS = 15_000L

    fun formatEventTimeKey(occurredAtMs: Long, timeExplicit: Boolean, normBody: String): String = when {
        timeExplicit && explicitSecondsRegex.containsMatchIn(normBody) -> "s:${occurredAtMs / 1_000L}"
        timeExplicit -> "t:${occurredAtMs / 60_000L}"
        else -> "b:${occurredAtMs / NO_TIME_EVENT_BUCKET_MS}"
    }

    val fullDateTimeRegex = Regex(
        "(20[0-9]{2})[年/.-]([0-9]{1,2})[月/.-]([0-9]{1,2})日?\\s*([0-9]{1,2})[:：]([0-9]{2})(?:[:：]([0-9]{2}))?",
    )
    val monthDayTimeRegex = Regex(
        "([0-9]{1,2})月([0-9]{1,2})日\\s*([0-9]{1,2})[:：]([0-9]{2})(?:[:：]([0-9]{2}))?",
    )

    val merchantPatterns: List<Regex> = listOf(
        Regex("(?:商户|商家|收款方|对方户名|对方账户|交易对方)[：:]\\s*([^，,。.;；\\n]{2,36})"),
        Regex("在\\s*([^，,。.;；\\n]{2,28})\\s*(?:消费|支付|付款|刷卡)"),
        Regex("向\\s*([^，,。.;；\\n]{2,28})\\s*(?:转账|汇款|支付|付款)"),
    )

    val genericMerchantTrim = Regex("^(?:网上|快捷|POS|银联|移动)?(?:消费|支付|付款|交易)$")
    val smsBracketHeaderRegex = Regex("【[^】]{1,24}】")
}
