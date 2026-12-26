/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

/**
 * Deterministic transfer counterparty account resolver for official WeChat Pay and Alipay CSV
 * statements, rejecting ambiguous/status/period tails without inventing placeholder accounts.
 */
internal object CsvTransferAccountResolver {
    private val genericWechatNonAccounts = setOf(
        "零钱充值", "零钱提现", "零钱通", "转入零钱通", "零钱通转入", "零钱通转出", "转出零钱通",
        "信用卡还款", "财付通", "微信支付", "微信红包", "还款", "提现", "充值",
        "银行卡", "储蓄卡", "信用卡", "借记卡", "银行", "账户", "账号", "卡", "款", "账", "清", "完", "单", "户", "还",
    )

    private val genericAlipayNonAccounts = setOf(
        "余额充值", "余额提现", "充值", "提现", "转账", "投资理财", "信用卡还款", "花呗还款", "还款",
        "银行卡", "储蓄卡", "信用卡", "借记卡", "银行", "账户", "账号", "卡", "款", "账", "清", "完", "单", "户", "还",
        "天弘基金", "蚂蚁基金",
        "支付宝（中国）网络技术有限公司", "支付宝(中国)网络技术有限公司", "支付宝中国网络技术有限公司",
    )

    private fun cleanCell(raw: String): String =
        raw.trim().takeIf { it.isNotEmpty() && it != "/" }.orEmpty()

    private fun normalizeWechatTransferAccount(raw: String): String {
        val cleaned = cleanCell(raw)
        if (cleaned == "零钱" || cleaned == "微信零钱") return "微信零钱"
        return cleaned
    }

    private fun normalizeAlipayTransferAccount(raw: String): String {
        val cleaned = cleanCell(raw)
        if (cleaned == "账户余额" || cleaned == "余额" || cleaned == "支付宝余额" || cleaned == "支付宝") {
            return "支付宝"
        }
        return cleaned
    }

    private val genericNonAccountTargets = setOf(
        "款", "账", "清", "完", "单", "卡", "户", "还",
        "账户", "账号", "本人账户", "银行账户", "个人账户",
        "银行卡", "储蓄卡", "信用卡", "借记卡", "银行",
        "还款", "信用卡还款", "花呗还款", "提现", "充值", "转账", "转出", "转入",
    )

    private val statusOnlyTargetRegex = Regex(
        "^(?:" +
            "(?:已|未|待|实时|快速|普通|次日|预计|即将|2小时|两小时)?(?:到账|入账)(?:中|成功|失败|完成)?" +
            "|(?:已|未|待)?(?:还清|还完)了?" +
            "|(?:(?:已|未|待)?(?:还款|交易|支付|提现|转出|转入|转账|充值|结算|处理))?(?:成功|失败|完成)" +
            "|(?:还款|交易|支付|提现|转出|转入|转账|充值|处理|进行)中" +
            "|(?:待处理|已受理|已提交|已确认|已结算|已完成|已还款|待还款|未还款)" +
            "|(?:自动|主动|分期|最低|全额|按期|到期|延期|提前)还款(?:中|成功|失败|完成|已到账)?" +
            ")$",
    )

    private val periodToken =
        "(?:(?:\\d{2,4}[年\\-/\\.])(?:0?[1-9]|1[0-2])月?|(?:0?[1-9]|1[0-2])月|第?\\d{1,2}期|Q[1-4]|\\d{4}年|(?:19|20)\\d{2}(?:0[1-9]|1[0-2])|本期|当期|上期|下期|本月|上月|当月|月度|季度|年度|历史|全额|最低|分期)"

    private val periodOrBillOnlyTargetRegex = Regex(
        "^(?:" +
            "(?:还|偿还)?(?:信用卡)?(?:$periodToken)?(?:信用卡)?账单(?:(?:$periodToken|还款|已还清|还清|已到账|到账成功|到账中|成功|完成|处理中))*" +
            "|(?:还|偿还)?(?:信用卡)?$periodToken(?:还款|已还清|还清|已到账|成功|完成|处理中)?" +
            ")$",
    )

    private val targetCompoundSeparatorRegex = Regex("[-—:：\\s]+")

    private val creditCardRepaySeparatorRegex = Regex("信用卡还款\\s*[-—:：]")

    private val creditCardPrefixNoiseRegex = Regex(
        "(?:银行卡|信用卡|还款|账单|已还清|还清|已还完|还完|已到账|到账成功|到账中|到账|成功|失败|完成|处理中|进行中|待处理|" +
            "自动|主动|分期|最低|全额|按期|到期|偿还|还|" +
            "(?:\\d{2,4}[年\\-/\\.])(?:0?[1-9]|1[0-2])月?|(?:0?[1-9]|1[0-2])月|第?\\d{1,2}期|(?:19|20)\\d{2}(?:0[1-9]|1[0-2])|\\d{4}年|" +
            "本期|当期|上期|下期|本月|上月|当月|月度|季度|年度|历史|[-—:：\\s，,；;。])+",
    )

    private val withdrawTargetPrefixes = listOf(
        Regex("提现到(?!账(?!户))"),
        Regex("提现至"),
    )

    private val transferOutTargetPrefixes = listOf(
        Regex("转出到(?!账(?!户))"),
        Regex("转出至"),
        Regex("提现到(?!账(?!户))"),
        Regex("提现至"),
    )

    private val creditCardRepayTargetPrefixes = listOf(
        Regex("还款给"),
        creditCardRepaySeparatorRegex,
        Regex("还(?![款清完])"),
    )

    private val bankTransferTargetPrefixes = listOf(
        Regex("转账到(?!账(?!户))"),
        Regex("转账至"),
        Regex("转到(?!账(?!户))"),
        Regex("转至"),
    )

    private fun isSingleNonAccountSegment(segment: String): Boolean =
        segment.isEmpty() ||
            segment in genericNonAccountTargets ||
            statusOnlyTargetRegex.matches(segment) ||
            periodOrBillOnlyTargetRegex.matches(segment)

    private fun isNonAccountTarget(raw: String): Boolean {
        val cleaned = cleanCell(raw)
        if (isSingleNonAccountSegment(cleaned)) return true
        val parts = cleaned.split(targetCompoundSeparatorRegex).map { it.trim() }
        return parts.size > 1 && parts.all { isSingleNonAccountSegment(it) }
    }

    private fun hasCreditCardIdentifier(text: String): Boolean {
        val remainder = creditCardPrefixNoiseRegex.replace(text, "").trim()
        return remainder.isNotEmpty() && !isNonAccountTarget(remainder)
    }

    private fun resolveCreditCardProductTarget(product: String): String? {
        val cleaned = cleanCell(product)
        if (cleaned.isEmpty()) return null
        extractExplicitTarget(cleaned, creditCardRepayTargetPrefixes)?.let { return it }
        val sepMatch = creditCardRepaySeparatorRegex.find(cleaned)
        if (sepMatch != null) {
            val prefix = cleaned.substring(0, sepMatch.range.first).trim()
            if (prefix.isNotEmpty() && !isNonAccountTarget(prefix) && hasCreditCardIdentifier(prefix)) {
                return "${prefix}信用卡还款"
            }
            return null
        }
        if ((cleaned.contains("信用卡") || cleaned.contains("银行")) &&
            !isNonAccountTarget(cleaned) &&
            hasCreditCardIdentifier(cleaned)
        ) {
            return cleaned
        }
        return null
    }

    private fun extractExplicitTarget(text: String, prefixes: List<Regex>): String? {
        val cleaned = cleanCell(text)
        if (cleaned.isEmpty()) return null
        for (prefix in prefixes) {
            for (match in prefix.findAll(cleaned)) {
                val tail = cleaned.substring(match.range.last + 1)
                    .substringBefore('；')
                    .substringBefore(';')
                    .substringBefore('，')
                    .substringBefore(',')
                    .substringBefore('。')
                    .trim()
                if (tail.isNotEmpty() && !isNonAccountTarget(tail)) {
                    return when {
                        tail == "零钱" || tail.startsWith("零钱-") || tail.startsWith("零钱（") || tail.startsWith("零钱(") -> "零钱"
                        tail == "余额" || tail.startsWith("余额-") || tail.startsWith("余额（") || tail.startsWith("余额(") -> "余额"
                        tail == "账户余额" || tail.startsWith("账户余额-") || tail.startsWith("账户余额（") || tail.startsWith("账户余额(") -> "账户余额"
                        else -> tail
                    }
                }
            }
        }
        return null
    }

    private fun distinctPairOrNull(from: String?, to: String?): Pair<String, String>? {
        val f = from?.trim().orEmpty()
        val t = to?.trim().orEmpty()
        if (f.isEmpty() || t.isEmpty() || f.equals(t, ignoreCase = true)) return null
        return f to t
    }

    fun resolveWechatTransferAccounts(
        txType: String,
        counterparty: String,
        product: String,
        payMethod: String,
    ): Pair<String, String>? {
        fun explicitAccount(raw: String, exclude: String? = null): String? =
            normalizeWechatTransferAccount(raw).takeIf {
                it.isNotEmpty() &&
                    it !in genericWechatNonAccounts &&
                    !isNonAccountTarget(it) &&
                    (exclude == null || !it.equals(exclude, ignoreCase = true))
            }

        return when {
            txType.contains("零钱充值") -> {
                val from = explicitAccount(payMethod, exclude = "微信零钱")
                distinctPairOrNull(from, "微信零钱")
            }

            txType.contains("零钱提现") -> {
                val to = explicitAccount(payMethod, exclude = "微信零钱")
                    ?: extractExplicitTarget(product, withdrawTargetPrefixes)
                        ?.let { explicitAccount(it, exclude = "微信零钱") }
                    ?: explicitAccount(counterparty, exclude = "微信零钱")
                distinctPairOrNull("微信零钱", to)
            }

            txType.contains("零钱通") -> {
                val dirText = "$txType $product"
                val isOut = dirText.contains("转出") || dirText.contains("取出") ||
                    dirText.contains("赎回") || dirText.contains("提现")
                val isIn = dirText.contains("转入") || dirText.contains("存入") || dirText.contains("充值")
                when {
                    isIn && !isOut -> {
                        val from = explicitAccount(payMethod, exclude = "零钱通")
                        distinctPairOrNull(from, "零钱通")
                    }

                    isOut && !isIn -> {
                        val to = explicitAccount(payMethod, exclude = "零钱通")
                            ?: extractExplicitTarget(product, transferOutTargetPrefixes)
                                ?.let { explicitAccount(it, exclude = "零钱通") }
                            ?: explicitAccount(counterparty, exclude = "零钱通")
                        distinctPairOrNull("零钱通", to)
                    }

                    else -> null
                }
            }

            txType.contains("信用卡还款") -> {
                val from = explicitAccount(payMethod) ?: return null
                val to = explicitAccount(counterparty, exclude = from)
                    ?: resolveCreditCardProductTarget(product)
                        ?.let { explicitAccount(it, exclude = from) }
                distinctPairOrNull(from, to)
            }

            else -> null
        }
    }

    fun resolveAlipayTransferAccounts(
        alipayCategory: String,
        counterparty: String,
        product: String,
        payMethod: String,
    ): Pair<String, String>? {
        fun explicitAccount(raw: String, exclude: String? = null): String? =
            normalizeAlipayTransferAccount(raw).takeIf {
                it.isNotEmpty() &&
                    it !in genericAlipayNonAccounts &&
                    !isNonAccountTarget(it) &&
                    (exclude == null || !it.equals(exclude, ignoreCase = true))
            }

        return when {
            product.contains("余额宝") || counterparty.trim() == "余额宝" -> {
                val isOut = product.contains("转出") || product.contains("取出") ||
                    product.contains("赎回") || product.contains("提现")
                val isIn = product.contains("转入") || product.contains("存入") ||
                    product.contains("充值") || product.contains("买入")
                when {
                    isIn && !isOut -> {
                        val from = explicitAccount(payMethod, exclude = "余额宝")
                            ?: if (product.contains("余额自动转入") || product.contains("从余额转入") || product.contains("由余额转入")) {
                                "支付宝"
                            } else {
                                null
                            }
                        distinctPairOrNull(from, "余额宝")
                    }

                    isOut && !isIn -> {
                        val to = explicitAccount(payMethod, exclude = "余额宝")
                            ?: extractExplicitTarget(product, transferOutTargetPrefixes)
                                ?.let { explicitAccount(it, exclude = "余额宝") }
                            ?: explicitAccount(counterparty, exclude = "余额宝")
                                ?.takeIf { it == "支付宝" || it.contains("银行") || it.contains("卡") }
                        distinctPairOrNull("余额宝", to)
                    }

                    else -> null
                }
            }

            product.contains("花呗") && product.contains("还款") -> {
                val from = explicitAccount(payMethod, exclude = "花呗")
                distinctPairOrNull(from, "花呗")
            }

            product.contains("信用卡还款") || alipayCategory.contains("信用卡还款") -> {
                val from = explicitAccount(payMethod) ?: return null
                val to = explicitAccount(counterparty, exclude = from)
                    ?.takeIf { !it.equals("支付宝", ignoreCase = true) }
                    ?: resolveCreditCardProductTarget(product)
                        ?.let { explicitAccount(it, exclude = from) }
                        ?.takeIf { !it.equals("支付宝", ignoreCase = true) }
                distinctPairOrNull(from, to)
            }

            product.contains("充值") -> {
                val from = explicitAccount(payMethod, exclude = "支付宝")
                distinctPairOrNull(from, "支付宝")
            }

            product.contains("提现") -> {
                val to = explicitAccount(payMethod, exclude = "支付宝")
                    ?: extractExplicitTarget(product, withdrawTargetPrefixes)
                        ?.let { explicitAccount(it, exclude = "支付宝") }
                    ?: explicitAccount(counterparty, exclude = "支付宝")
                distinctPairOrNull("支付宝", to)
            }

            (alipayCategory.contains("转账") || product.contains("转账") ||
                product.contains("转到") || product.contains("转至")) &&
                (product.contains("银行卡") || product.contains("银行") ||
                    product.contains("账户") || counterparty.contains("银行")) -> {
                val from = explicitAccount(payMethod) ?: return null
                val to = extractExplicitTarget(product, bankTransferTargetPrefixes)
                    ?.let { explicitAccount(it, exclude = from) }
                    ?: explicitAccount(counterparty, exclude = from)
                        ?.takeIf { !it.equals("支付宝", ignoreCase = true) && (it.contains("银行") || it.contains("卡")) }
                distinctPairOrNull(from, to)
            }

            else -> null
        }
    }
}
