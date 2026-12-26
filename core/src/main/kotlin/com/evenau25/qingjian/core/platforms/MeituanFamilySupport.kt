/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.platforms

import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.DetectionDiagnostic
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.LocalOcrLine
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.OcrTextLexicon
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.normalize

/**
 * Shared rule support for the 3 Meituan-ecosystem apps:
 * - Meituan (`com.sankuai.meituan`)
 * - Meituan Waimai (`com.sankuai.meituan.takeoutnew`)
 * - Dianping (`com.dianping.v1`)
 *
 * Enforces the strict zero-idle-wakeup redline (home/feed/menu/review screens are ALWAYS [ActivityRole.IGNORE])
 * and the 45-second post-cashier window (`recentCashierTransition` is strictly required for automatic matching).
 */
object MeituanFamilySupport {
    const val POST_CASHIER_WINDOW_MS: Long = 45_000L

    val STREAM_PACKAGE_PATTERNS: List<String> = listOf(
        "*com.meituan.android.pay.*",
        "*com.meituan.android.cashier.*",
        "*com.meituan.android.hybridcashier.*",
        "*com.meituan.android.wallet.*",
        "*com.alipay.android.msp.*",
    )

    val COMMON_WAKE_ACTIVITY_TOKENS: List<String> = listOf(
        "*OrderConfirm*",
    )

    fun isPostCaptureBounceActivity(activity: String): Boolean =
        activity == "com.alipay.android.app.pay.MiniLaucherActivity" ||
            activity.endsWith(".WXPayEntryActivity") ||
            activity.contains("MTCashier") ||
            activity.contains("HybridCashier") ||
            activity.contains("PayDesk") ||
            activity.endsWith("CashierActivity")

    private val browsingOrMenuActivity = Regex(
        "(?:^|\\.)(?:[A-Za-z0-9_]*(?:MainActivity|HomeActivity|LaunchActivity|SplashActivity|WelcomeActivity|" +
            "TakeoutMain|WaimaiMain|DianpingMain|FoodPoi|PoiDetail|PoiList|Restaurant|ShopInfo|ShopDetail|" +
            "MerchantDetail|Review|Comment|Search|Feed|Recommend|GoodsDetail|DealDetail|ProductDetail|" +
            "MenuActivity|CartActivity|MineActivity|ProfileActivity|MessageActivity|ChatActivity|" +
            "LoginActivity|CategoryActivity|DiscoveryActivity|ChannelActivity)[A-Za-z0-9_$]*)$",
        RegexOption.IGNORE_CASE,
    )

    private val historyOrUnpaidActivity = Regex(
        "(?:OrderList|OrderHistory|BillList|BillDetail|TransactionRecord|TransferRecord|WaitPay|RefundDetail|History)",
        RegexOption.IGNORE_CASE,
    )

    private val cashierActivityPattern = Regex(
        "(?:Cashier|MTCashier|MeituanPay|PayActivity|WalletPay|HybridCashier|MTWallet|PayDesk|" +
            "PaymentActivity|CheckoutPay|QuickPay|WXPayEntryActivity)",
        RegexOption.IGNORE_CASE,
    )

    private val postCashierResultActivityPattern = Regex(
        "(?:PayResult|PaySuccess|PayComplete|MTPayResult|DianpingPayResult|OrderResult|OrderStatus|" +
            "OrderConfirm|OrderProgress|OrderTrack|TakeoutOrder|WaimaiOrder|WMMPActivity|WMOrderDetailActivity|" +
            "VoucherResult|CouponResult|GroupResult|BikeOrder|PowerBank|MRNBaseActivity|MRNActivity|" +
            "TitansActivity|TitansWebView|KNBWebView|DianpingWebActivity|CommonWebActivity|HybridActivity|WebActivity)",
        RegexOption.IGNORE_CASE,
    )

    private val meituanProhibited = listOf(
        "待付款", "去支付", "确认订单", "立即支付", "立即付款", "提交订单", "去结算", "加入购物车", "选规格",
        "立即购买", "立即抢购", "等待支付", "去付款", "继续支付", "继续付款", "未支付", "未付款",
        "支付剩余", "剩余支付", "订单已取消", "订单已关闭", "交易已取消", "支付失败", "付款失败",
        "退款中", "退款处理中", "已退款", "订单已完成", "已送达", "已签收", "去评价", "写评价",
    )

    private val meituanStatusSet = OcrTextLexicon.MEITUAN_POST_CASHIER_STATUSES.toSet()

    private val meituanStatusSuffix = Regex(
        "^(?:[，,。.:：!！>〉›》＞»→⟩(（]|预计|约|正在|请|距|还有|已|将|商家|门店|骑手|骑士|¥|￥|[0-9]).{0,80}$",
    )

    private val meituanSummaryPrefix = Regex(
        "^(?:(?<!商品)(?<!今日)(?<!优惠)(?<!红包)(?<!补贴)(?<!满减)(?<!立减)(?<!减免)(?<!退款)(?<!原价)(?:合计|总计|小计))[：:]?",
    )

    private val inlineMeituanSummaryRegex = Regex(
        "(?<!商品)(?<!今日)(?<!优惠)(?<!红包)(?<!补贴)(?<!满减)(?<!立减)(?<!减免)(?<!退款)(?<!原价)(?:合计|总计|小计)[：:]?(?:人民币|RMB|CNY)?(?:¥[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?|Y[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})\\.[0-9]{2})元?|[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元)(?![0-9.])",
    )

    private val trailingMeituanSummaryRegex = Regex(
        "(?<!商品)(?<!今日)(?<!优惠)(?<!红包)(?<!补贴)(?<!满减)(?<!立减)(?<!减免)(?<!退款)(?<!原价)(?:合计|总计|小计)[：:]?$",
    )

    private val inlineMeituanSuccessAmountRegex = Regex(
        "(?:支付成功|付款成功|订单已支付|扣款成功|充电宝扣款成功|单车扣款成功|骑行扣款成功)[：:]?(?:人民币|RMB|CNY)?(?:¥[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?|Y[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})\\.[0-9]{2})元?|([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?元)(?![0-9.])",
    )

    private val standaloneMeituanSuccessAmountLabel = setOf(
        "支付成功", "付款成功", "订单已支付", "扣款成功", "充电宝扣款成功", "单车扣款成功", "骑行扣款成功",
    )

    private val meituanFeeOrPromoLine = Regex(
        "配送费|打包费|包装费|餐盒费|餐具费|冷链费|保温袋|满减|红包|立减|美团神券|神券|津贴|优惠|抵扣|已省|共省|" +
            "预计送达|商品总价|商品小计|商品总计|原价|准时宝|慢必赔|食安险|放心吃|起送|换购|加价购|凑单|" +
            "月付福利|现金券|支付奖励|限时奖励|今日下单奖励|待领|可领取|下次支付|无门槛",
    )

    private val meituanInternalMethodPositive = Regex(
        "(?:支付方式|付款方式|扣款方式|已使用|使用)?[：:\\s]*(?:美团月付|美团钱包|美团支付|美团零钱)(?!.*(?:开通|立减|优惠|补贴|领券|领|福利|奖励|现金券|抵扣|活动|抽奖|返现|红包|新人|随机减|免息|最高|免费|升级|权益|特权))",
    )

    private val meituanInternalPromoGuard = Regex(
        "开通美团月付|免费开通|美团月付立减|美团月付优惠|美团月付随机减|美团月付新人|美团支付立减|" +
            "美团月付福利|月付福利|美团月付奖励|美团月付领|美团支付福利|美团支付奖励|美团钱包福利",
    )

    private val meituanExplicitMethodHeader = setOf("支付方式", "付款方式", "扣款方式", "扣款账户", "付款账户", "支付渠道")
    private val meituanExplicitMethodInline = Regex("(?:支付方式|付款方式|扣款方式|扣款账户|付款账户|支付渠道)[：:\\s]")

    private val branchStorePattern = Regex(
        "^(.{2,40}[（(][^（）()]{1,24}(?:店|广场|中心|分店|直营|外卖|超市|便利店|药房|药店|档口|总店|大厦|路店|街店)[）)])\\s*[>〉›》→]?$",
    )

    private val meituanChromeWords = Regex(
        "^(?:美团|美团外卖|美团专送|美团快送|美团跑腿|大众点评|美团买菜|美团优选|美团闪购|美团月付|美团钱包|美团支付|美团神券|准时宝|预计送达|等待商家接单|商家已接单|骑手已接单|骑士已接单|支付成功|付款成功|订单已支付|团购券可用|代金券购买成功|联系商家|联系骑手|取消订单|催单|申请退款|再来一单|配送费|打包费|餐盒费|实付|实付款|合计|总计|小计)$",
    )

    fun classifyActivity(activityName: String): ActivityRole {
        if (activityName.isBlank()) return ActivityRole.IGNORE
        if (CapturePrivacy.isSensitiveActivity(activityName)) return ActivityRole.SENSITIVE
        if (browsingOrMenuActivity.containsMatchIn(activityName)) return ActivityRole.IGNORE
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return ActivityRole.IGNORE
        if (historyOrUnpaidActivity.containsMatchIn(activityName)) return ActivityRole.HISTORY
        if (isCashierActivity(activityName)) return ActivityRole.CASHIER
        if (isPostCashierResultActivity(activityName)) return ActivityRole.POST_CASHIER_RESULT
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return ActivityRole.HISTORY
        return ActivityRole.IGNORE
    }

    fun isCashierActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (browsingOrMenuActivity.containsMatchIn(activityName)) return false
        if (historyOrUnpaidActivity.containsMatchIn(activityName)) return false
        return PlatformDetectionSupport.isSharedThirdPartyPaySdk(activityName) ||
            cashierActivityPattern.containsMatchIn(activityName)
    }

    fun isPostCashierResultActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (browsingOrMenuActivity.containsMatchIn(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (historyOrUnpaidActivity.containsMatchIn(activityName)) return false
        if (isCashierActivity(activityName)) return false
        return postCashierResultActivityPattern.containsMatchIn(activityName)
    }

    fun isEligibleActivity(activityName: String): Boolean {
        val role = classifyActivity(activityName)
        return role == ActivityRole.CASHIER || role == ActivityRole.POST_CASHIER_RESULT
    }

    /** Zero-idle-wakeup redline: only active cashier surfaces may auto-probe; post-cashier containers require recentCashierTransition. */
    fun isAutoProbeActivity(activityName: String): Boolean =
        classifyActivity(activityName) == ActivityRole.CASHIER

    /** True only when the text carries an explicit Meituan internal payment channel (excluding promotional upsells). */
    fun hasMeituanInternalPaymentHint(rawText: String): Boolean {
        if (rawText.isBlank()) return false
        val lines = normalize(rawText).lines().map(String::trim).filter(String::isNotEmpty)
        if (lines.isEmpty()) return false

        val explicitLines = ArrayList<String>(2)
        for (i in lines.indices) {
            val line = lines[i]
            val prevHeader = i > 0 && lines[i - 1].trimEnd(':', '：') in meituanExplicitMethodHeader
            if (prevHeader || meituanExplicitMethodInline.containsMatchIn(line)) {
                explicitLines.add(line)
            }
        }
        val pool = if (explicitLines.isNotEmpty()) explicitLines else lines
        return pool.any { line ->
            !meituanInternalPromoGuard.containsMatchIn(line) &&
                meituanInternalMethodPositive.containsMatchIn(line)
        }
    }

    fun extractMeituanPaidAmounts(orderedTexts: List<String>): List<Long> {
        // Tier 1: explicit paid labels (实付/实付款/实付金额/实际支付/已支付/付款金额...)
        val tier1 = PlatformAmountMatcher.extractActualAmounts(orderedTexts).toMutableList()
        // Tier 1b: inline "支付成功 ¥xx" / "单车扣款成功 xx元" or standalone success label directly preceding amount
        orderedTexts.forEachIndexed { index, text ->
            val beforeCount = tier1.size
            inlineMeituanSuccessAmountRegex.findAll(text).forEach { m ->
                val raw = m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { m.groupValues[3] }
                Money.parseCents(raw)?.let { tier1 += it }
            }
            if (tier1.size == beforeCount && text.trimEnd(':', '：') in standaloneMeituanSuccessAmountLabel) {
                val next = orderedTexts.getOrNull(index + 1).orEmpty()
                if (!isMeituanFeeOrPromo(next)) {
                    tier1 += PlatformAmountMatcher.parseLabeledAmount(next)
                }
            }
        }
        val distinctTier1 = tier1.distinct()
        if (distinctTier1.isNotEmpty()) return distinctTier1

        // Tier 2: explicit summary total labels (合计/总计/小计), excluding 商品总价/商品总计/配送费/打包费/满减/红包/美团神券.
        return orderedTexts.flatMapIndexed { index, text ->
            val found = mutableListOf<Long>()
            val prefixMatch = meituanSummaryPrefix.find(text)
            if (prefixMatch != null) {
                val remainder = text.substring(prefixMatch.range.last + 1).trimStart(':', '：')
                val own = PlatformAmountMatcher.parseLabeledAmount(remainder)
                when {
                    own.isNotEmpty() -> found += own
                    remainder.isEmpty() -> {
                        val next = orderedTexts.getOrNull(index + 1).orEmpty()
                        if (!isMeituanFeeOrPromo(next)) found += PlatformAmountMatcher.parseLabeledAmount(next)
                    }
                }
            }
            if (found.isEmpty()) {
                inlineMeituanSummaryRegex.findAll(text).forEach { m ->
                    val raw = m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { m.groupValues[3] }
                    Money.parseCents(raw)?.let { found += it }
                }
            }
            if (found.isEmpty() && trailingMeituanSummaryRegex.containsMatchIn(text)) {
                val next = orderedTexts.getOrNull(index + 1).orEmpty()
                if (!isMeituanFeeOrPromo(next)) found += PlatformAmountMatcher.parseLabeledAmount(next)
            }
            found
        }.distinct()
    }

    fun hasMeituanPostCashierStatus(rawTexts: List<String>, compactTexts: List<String>): Boolean {
        val candidates = rawTexts + compactTexts
        return candidates.any { raw ->
            val cleaned = PlatformDetectionSupport.cleanStatusLine(raw)
            if (cleaned.isEmpty()) return@any false
            val compact = cleaned.replace(PlatformDetectionSupport.whitespace, "")
            if (compact in meituanStatusSet) return@any true
            OcrTextLexicon.MEITUAN_POST_CASHIER_STATUSES.any { status ->
                when {
                    cleaned.startsWith(status) -> {
                        val rest = cleaned.removePrefix(status)
                        rest.isEmpty() ||
                            (rest.length <= 80 && (rest.first().isWhitespace() || meituanStatusSuffix.matches(rest.replace(PlatformDetectionSupport.whitespace, ""))))
                    }
                    compact.startsWith(status) -> {
                        val rest = compact.removePrefix(status)
                        rest.isEmpty() || meituanStatusSuffix.matches(rest)
                    }
                    else -> false
                }
            }
        }
    }

    fun detectPage(page: PaymentPage, ctx: DetectionContext): DetectionDiagnostic {
        val role = classifyActivity(page.activity)
        if (role == ActivityRole.SENSITIVE) return DetectionDiagnostic(null, "sensitive")
        if (role == ActivityRole.HISTORY) return DetectionDiagnostic(null, "history_activity")
        if (role == ActivityRole.IGNORE) return DetectionDiagnostic(null, "ineligible_activity")

        // Strict 45s post-cashier window gate applies to POST_CASHIER_RESULT containers;
        // an active CASHIER surface (e.g. MTCashierActivity / HybridCashierActivity) displaying
        // an explicit in-cashier success screen ("支付成功 ¥16.99") is already inside the cashier.
        val isInCashier = role == ActivityRole.CASHIER
        if (!isInCashier && !ctx.recentCashierTransition) {
            return DetectionDiagnostic(null, "no_recent_cashier_transition")
        }

        val prepared = PlatformDetectionSupport.preparePage(page)
        PlatformDetectionSupport.checkCommonPrelude(
            page = page,
            prepared = prepared,
            blockedHeaders = PlatformDetectionSupport.ecommerceBlockedHeaders,
            includeEcommerceSummary = true,
        )?.let { return it }

        val paidAmounts = extractMeituanPaidAmounts(prepared.orderedTexts)
        val joinedForProhibited = prepared.joined.replace("已提交订单", "")
        val prohibitedIndex = meituanProhibited.indexOfFirst(joinedForProhibited::contains)
        if (prohibitedIndex >= 0) {
            return DetectionDiagnostic(
                null,
                "meituan_prohibited:$prohibitedIndex",
                PlatformDetectionSupport.buildSignals(prepared, "prohibited", paidAmounts, paidAmounts, includeEcommerceSummary = true),
            )
        }

        val explicitStatus = hasMeituanPostCashierStatus(page.texts, prepared.texts)
        val hasOrderControl = prepared.texts.any {
            PlatformDetectionSupport.stripTrailingArrows(it) in OcrTextLexicon.MEITUAN_ORDER_CONTROLS
        }
        val heuristicStatus = !isInCashier &&
            !explicitStatus &&
            paidAmounts.size == 1 &&
            OcrTextLexicon.MEITUAN_PROGRESS_CUE.containsMatchIn(prepared.joined) &&
            hasOrderControl

        if (!explicitStatus && !heuristicStatus) {
            return DetectionDiagnostic(
                null,
                "no_meituan_post_cashier_status",
                PlatformDetectionSupport.buildSignals(prepared, "none", paidAmounts, paidAmounts, includeEcommerceSummary = true),
            )
        }

        // Strict dish-price & fee guard: ONLY accept an explicit single labeled paid total.
        if (paidAmounts.size != 1) {
            return DetectionDiagnostic(
                null,
                "amounts_count:${paidAmounts.size}",
                PlatformDetectionSupport.buildSignals(prepared, "meituan_post_cashier", paidAmounts, paidAmounts, includeEcommerceSummary = true),
            )
        }

        val signals = PlatformDetectionSupport.buildSignals(
            prepared = prepared,
            statusKind = if (explicitStatus) "explicit_success" else "meituan_live",
            actualAmounts = paidAmounts,
            selectedAmounts = paidAmounts,
            includeEcommerceSummary = true,
        )
        return PlatformDetectionSupport.finalizeSingleAmountMatch(
            page = page,
            texts = prepared.texts,
            selectedAmounts = paidAmounts,
            visitId = ctx.visitId,
            direction = Direction.EXPENSE,
            matchedReason = "matched_expense",
            signals = signals,
        )
    }

    /** Extracts a restaurant/store name from Meituan/Waimai/Dianping order lines when unambiguous. */
    fun extractMerchant(lines: List<LocalOcrLine>): String? {
        val branchCandidates = lines.mapNotNull { line ->
            val trimmed = normalize(line.text).trim()
            val match = branchStorePattern.matchEntire(trimmed) ?: return@mapNotNull null
            val candidate = match.groupValues[1].trim()
            if (candidate.length in 2..80 && !meituanChromeWords.matches(candidate) && !isMeituanFeeOrPromo(candidate)) {
                candidate
            } else null
        }.distinct()
        branchCandidates.singleOrNull()?.let { return it }
        return null
    }

    fun isMeituanFeeOrPromo(text: String): Boolean {
        val compact = text.replace(PlatformDetectionSupport.whitespace, "")
        return (meituanFeeOrPromoLine.containsMatchIn(compact) || PlatformAmountMatcher.isPromotionOrFeeLine(compact)) &&
            !PlatformAmountMatcher.containsActualAmountLabel(compact)
    }

    fun extractOverrides(lines: List<LocalOcrLine>): PlatformParseHints {
        val ordered = lines.map { it.text.replace(PlatformDetectionSupport.whitespace, "") }.filter(String::isNotBlank)
        val paidAmounts = extractMeituanPaidAmounts(ordered)
        return PlatformParseHints(
            preferredAmountCents = paidAmounts.singleOrNull()?.takeIf { it > 0L },
            extraAcceptedExpense = hasMeituanPostCashierStatus(lines.map { it.text }, ordered),
        )
    }
}
