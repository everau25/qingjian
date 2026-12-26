/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.math.BigDecimal
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * Unit & property-based tests for `BUG-028` global privacy masking helpers:
 * - [maskMoneyInMessage] redacts embedded `¥`, `￥`, `CNY`, `RMB`, and `元` amounts in freeform text
 *   (including `RecognitionTask.message`) when `privacyMask == true`, returns original verbatim when
 *   `false`, preserves non-monetary text/timestamps/punctuation, and is idempotent.
 * - [formatKindDisplayMoney] & [formatDisplayMoney] mask all amounts to [PRIVACY_MASK_TEXT] (`"****"`)
 *   with zero digit/currency leakage when enabled and preserve exact formatted amounts when disabled.
 */
class PrivacyMaskHelperPropertyTest {

    private fun formatGroupedYuan(cents: Long): String {
        val symbols = DecimalFormatSymbols(Locale.ROOT)
        val df = DecimalFormat("#,##0.00", symbols)
        return df.format(BigDecimal.valueOf(cents, 2))
    }

    @Test
    fun `BUG-028 maskMoneyInMessage returns original verbatim when disabled and redacts all currency forms when enabled`() =
        runBugProperty(
            bugId = "BUG-028",
            testName = "mask_money_in_message_currency_variants_and_idempotence",
        ) { config ->
            val centsArb = Arb.long(0L..99_999_999L).withEdgecases(0L, 1L, 50L, 100L, 1_234L, 123_456L, 12_345_678L)
            val prefixArb = Arb.element("待确认 ", "已记账 ", "金额待核对 ", "支出 ", "消费 ", "")
            val styleArb = Arb.element("yen_half", "yen_full_grouped", "yuan_suffix", "yuan_grouped_space", "signed_neg_yen", "signed_pos_yen", "yen_neg", "cny", "rmb", "yen_with_yuan")
            val suffixArb = Arb.element("", " · 12-25 14:30", ", 已入账", "。", "（微信）")

            checkAll(config, centsArb, prefixArb, styleArb, suffixArb, Arb.boolean()) { cents, prefix, style, suffix, privacyMask ->
                val plain = BookkeepingMath.formatCents(cents, includeSymbol = false)
                val grouped = formatGroupedYuan(cents)
                val token = when (style) {
                    "yen_half" -> "¥$plain"
                    "yen_full_grouped" -> "￥$grouped"
                    "yuan_suffix" -> "${plain}元"
                    "yuan_grouped_space" -> "$grouped 元"
                    "signed_neg_yen" -> "-¥$plain"
                    "signed_pos_yen" -> "+¥$plain"
                    "yen_neg" -> "¥-$plain"
                    "cny" -> "CNY $grouped"
                    "rmb" -> "RMB$plain"
                    else -> "¥${plain}元"
                }
                val message = "$prefix$token$suffix"
                val result = maskMoneyInMessage(message, privacyMask)

                if (!privacyMask) {
                    result shouldBe message
                } else {
                    result shouldBe "$prefix$PRIVACY_MASK_TEXT$suffix"
                    result shouldNotContain "¥"
                    result shouldNotContain "￥"
                    result shouldNotContain plain
                    if (grouped != plain) result shouldNotContain grouped
                    // Idempotence: masking an already masked string is a strict no-op.
                    maskMoneyInMessage(result, privacyMask = true) shouldBe result
                }
            }
        }

    @Test
    fun `BUG-028 maskMoneyInMessage handles CaptureProcessor messages, multi-amount text, and preserves non-monetary info`() {
        // Real CaptureProcessor task.message formats
        maskMoneyInMessage("待确认 ¥${Money.display(2850L)}", true) shouldBe "待确认 ****"
        maskMoneyInMessage("已记账 ¥${Money.display(123456L)}", true) shouldBe "已记账 ****"
        maskMoneyInMessage("金额待核对 ¥${Money.display(100L)}", true) shouldBe "金额待核对 ****"
        maskMoneyInMessage("待确认 ¥28.50", false) shouldBe "待确认 ¥28.50"

        // Multiple embedded amounts in a single message
        maskMoneyInMessage("原价¥99.00，实付￥1,234.56，优惠 12.34元", true) shouldBe
            "原价****，实付****，优惠 ****"
        maskMoneyInMessage("退款 -12.34元 / 补贴 +50元", true) shouldBe
            "退款 **** / 补贴 ****"

        // Trailing punctuation, dash separators, and multiline preservation
        maskMoneyInMessage("已记账 ¥120, 已入账", true) shouldBe "已记账 ****, 已入账"
        maskMoneyInMessage("已记账 ¥120.", true) shouldBe "已记账 ****."
        maskMoneyInMessage("瑞幸咖啡 - ¥28.50", true) shouldBe "瑞幸咖啡 - ****"
        maskMoneyInMessage("瑞幸咖啡 - 28.50元", true) shouldBe "瑞幸咖啡 - ****"
        maskMoneyInMessage("已记账 ¥12.34\n次行 56.78元", true) shouldBe "已记账 ****\n次行 ****"
        maskMoneyInMessage("符号¥\n12.34", true) shouldBe "符号¥\n12.34"

        // Non-monetary messages, timestamps, counts, and empty input stay completely unchanged
        val untouched = listOf(
            "",
            "疑似重复账单，未新增记账",
            "该笔已记录，未重复记账",
            "已补全商户，未重复记账",
            "已合并为账户互转",
            "已忽略，未记账",
            "支付验证页，暂不记账",
            "未识别到单笔账单，可换到账单详情页重试",
            "微信 · 2026-12-25 14:30 · 11/11 · 5 条",
        )
        for (msg in untouched) {
            maskMoneyInMessage(msg, true) shouldBe msg
            maskMoneyInMessage(msg, false) shouldBe msg
        }
    }

    @Test
    fun `BUG-028 formatKindDisplayMoney and formatDisplayMoney completely hide digits when masked and match exact format when unmasked`() =
        runBugProperty(
            bugId = "BUG-028",
            testName = "kind_and_display_money_privacy_mask_invariants",
        ) { config ->
            val centsArb = Arb.long(0L..999_999_999L).withEdgecases(0L, 1L, 100L, 2_850L, 100_000L, 999_999_999L)
            val signedBalanceArb = Arb.long(-999_999_999L..999_999_999L).withEdgecases(-50_000L, -1L, 0L, 1L, 250_000L)

            checkAll(config, centsArb, signedBalanceArb, Arb.enum<TransactionKind>(), Arb.boolean()) {
                txCents, accountBalanceCents, kind, privacyMask ->
                val kindText = formatKindDisplayMoney(txCents, kind, privacyMask)
                val balanceText = formatDisplayMoney(accountBalanceCents, privacyMask, includeSymbol = true)
                val expectedRaw = BookkeepingMath.formatCents(txCents, includeSymbol = true)

                if (privacyMask) {
                    kindText shouldBe PRIVACY_MASK_TEXT
                    balanceText shouldBe PRIVACY_MASK_TEXT
                    kindText.none(Char::isDigit) shouldBe true
                    balanceText.none(Char::isDigit) shouldBe true
                } else {
                    balanceText shouldBe BookkeepingMath.formatCents(accountBalanceCents, includeSymbol = true)
                    when (kind) {
                        TransactionKind.EXPENSE -> kindText shouldBe "-$expectedRaw"
                        TransactionKind.INCOME, TransactionKind.REFUND -> kindText shouldBe "+$expectedRaw"
                        TransactionKind.TRANSFER -> kindText shouldBe expectedRaw
                    }
                    kindText shouldContain "¥"
                }
            }
        }
}
