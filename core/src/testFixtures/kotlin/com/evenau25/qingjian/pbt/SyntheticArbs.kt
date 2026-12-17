/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.pbt

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.LocalOcrLine
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID

/**
 * Reusable zero-PII synthetic Kotest generators shared across `:core`, `:domain`, and `:app`.
 * Never embeds real user names, phone numbers, ID cards, or real order identifiers.
 */
object SyntheticArbs {
    val testLocales: List<Locale> = listOf(
        Locale.US,
        Locale.SIMPLIFIED_CHINESE,
        Locale.GERMANY,
        Locale.FRANCE,
        Locale.ROOT,
    )

    val testZoneIds: List<ZoneId> = listOf(
        ZoneId.of("Asia/Shanghai"),
        ZoneId.of("UTC"),
        ZoneId.of("America/Los_Angeles"),
        ZoneId.of("Europe/Berlin"),
        ZoneOffset.ofTotalSeconds(10),
    )

    private val merchantPrefixes = listOf(
        "青禾", "松月", "竹溪", "星澜", "云杉", "清风", "晨光", "南山", "木棉", "枫桥",
        "白露", "青石", "山茶", "银杏", "兰亭", "海棠", "琥珀", "琥悦", "明湖", "碧水",
    )

    private val merchantTypes = listOf(
        "面馆", "小厨", "茶舍", "烘焙坊", "书屋", "生鲜馆", "杂货铺", "果蔬坊", "花艺馆", "轻食社",
        "文具店", "咖啡馆", "点心铺", "粉面屋", "鲜果行",
    )

    private val branchAreas = listOf(
        "高新店", "南山广场店", "科创中心店", "西湖路店", "锦江分店", "滨海直营店", "东湖总店", "星河店",
    )

    private val accountBaseNames = listOf(
        "零钱钱包", "日常储蓄卡", "备用现金", "交通卡", "餐补账户", "家庭公账", "旅行基金", "信用花销卡",
    )

    private val alphaNumChars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val digitsChars = "0123456789"

    fun locale(): Arb<Locale> = Arb.element(testLocales)

    fun zoneId(): Arb<ZoneId> = Arb.element(testZoneIds)

    fun paymentApp(): Arb<PaymentApp> = Arb.enum()

    fun direction(): Arb<Direction> = Arb.enum()

    fun source(): Arb<Source> = Arb.enum()

    fun accountType(): Arb<AccountType> = Arb.enum()

    fun transactionKind(): Arb<TransactionKind> = Arb.enum()

    /** Valid non-negative cents across the full supported `[0, Money.MAX_CENTS]` domain with pinned edge cases. */
    fun nonNegativeCents(): Arb<Long> = Arb.choice(
        Arb.long(0L..100_000L),
        Arb.long(0L..Money.MAX_CENTS),
    ).withEdgecases(0L, 1L, 10L, 99L, 100L, 1990L, 5410L, 10_000L, Money.MAX_CENTS - 1L, Money.MAX_CENTS)

    /** Valid strictly positive cents (`1..Money.MAX_CENTS`). */
    fun positiveCents(max: Long = Money.MAX_CENTS): Arb<Long> = Arb.choice(
        Arb.long(1L..minOf(50_000L, max)),
        Arb.long(1L..max),
    ).withEdgecases(
        listOf(1L, 10L, 99L, 100L, 680L, 1990L, 5410L, 123_456L, max).filter { it in 1L..max }.distinct(),
    )

    /** Realistic retail bill amounts (`0.01..9999.99` yuan). */
    fun realisticBillCents(): Arb<Long> = Arb.long(1L..999_999L)
        .withEdgecases(1L, 10L, 99L, 100L, 680L, 689L, 1234L, 1990L, 3850L, 5410L, 99_999L, 999_999L)

    /** Malformed amount strings that [Money.parseCents] must always reject. */
    fun malformedAmountString(): Arb<String> = Arb.choice(
        // Negative numbers
        Arb.long(1L..100_000L).map { "-${Money.format(it)}" },
        // >= 3 decimal digits
        Arb.bind(Arb.int(0..9999), Arb.int(100..999)) { w, f -> "$w.$f" },
        // Scientific notation
        Arb.bind(Arb.int(1..99), Arb.int(1..9)) { m, e -> "${m}e$e" },
        // Exceeding MAX_CENTS
        Arb.long(Money.MAX_CENTS + 1L..Money.MAX_CENTS + 10_000_000L).map { Money.format(it) },
        // Bad comma grouping
        Arb.of("1,23.45", "12,34.56", ",100.00", "1,,000.00", "1,2,3.00", "1,0000.00"),
        // Non-numeric / empty / double dots
        Arb.of("", "   ", "¥", "元", "12..34", ".50", "12.", "abc", "12.3a", "NaN", "Infinity"),
    )

    /** Synthetic clean merchant name (guaranteed zero PII and never collides with OCR UI chrome). */
    fun syntheticMerchant(): Arb<String> = Arb.bind(
        Arb.element(merchantPrefixes),
        Arb.element(merchantTypes),
        Arb.int(1..99),
    ) { prefix, type, num ->
        "$prefix$type${num}号"
    }

    /** Synthetic branch store name matching `店名(XX店)` convention used on delivery receipts. */
    fun syntheticBranchStore(): Arb<String> = Arb.bind(
        Arb.element(merchantPrefixes),
        Arb.element(merchantTypes),
        Arb.element(branchAreas),
        Arb.boolean(),
    ) { prefix, type, branch, fullWidth ->
        if (fullWidth) "$prefix$type（$branch）" else "$prefix$type($branch)"
    }

    /** Synthetic account display name. */
    fun syntheticAccountName(): Arb<String> = Arb.bind(
        Arb.element(accountBaseNames),
        Arb.int(1..999),
    ) { base, idx -> "$base$idx" }

    /** Synthetic short person/recipient handle (zero real names, avoids WeChat reserved words). */
    fun syntheticRecipientHandle(): Arb<String> = Arb.bind(
        Arb.element(listOf("青木", "星河", "云朵", "松果", "竹叶", "海风", "晨星", "白帆")),
        Arb.int(1..99),
    ) { stem, num -> "$stem$num" }

    /** Synthetic alphanumeric transaction identifier (16..28 chars). */
    fun syntheticTxId(): Arb<String> = arbitrary { rs ->
        val len = rs.random.nextInt(16, 29)
        buildString(len) {
            append("TX")
            repeat(len - 2) {
                append(alphaNumChars[rs.random.nextInt(alphaNumChars.length)])
            }
        }
    }

    /** Synthetic purely numeric 16..24-digit transaction/order number. */
    fun syntheticNumericTxId(): Arb<String> = arbitrary { rs ->
        val len = rs.random.nextInt(16, 25)
        buildString(len) {
            append('4')
            repeat(len - 1) {
                append(digitsChars[rs.random.nextInt(digitsChars.length)])
            }
        }
    }

    /** Deterministic UUID generated from Arb random state. */
    fun syntheticUuid(): Arb<String> = arbitrary { rs ->
        UUID(rs.random.nextLong(), rs.random.nextLong()).toString()
    }

    /** Synthetic zero-PII canary string safe for public repositories (never matches real ID/secret regexes). */
    fun canaryToken(label: String = "CANARY"): Arb<String> = Arb.int(10000..99999).map {
        "SYNTH_${label}_$it"
    }

    /** Valid [LocalDateTime] in `2000-01-01T00:00:00`..`2099-12-31T23:59:59`. */
    fun localDateTime2000To2099(): Arb<LocalDateTime> = arbitrary { rs ->
        val year = rs.random.nextInt(2000, 2100)
        val month = rs.random.nextInt(1, 13)
        val maxDay = YearMonth.of(year, month).lengthOfMonth()
        val day = rs.random.nextInt(1, maxDay + 1)
        val hour = rs.random.nextInt(0, 24)
        val minute = rs.random.nextInt(0, 60)
        val second = rs.random.nextInt(0, 60)
        LocalDateTime.of(year, month, day, hour, minute, second)
    }.withEdgecases(
        LocalDateTime.of(2000, 1, 1, 0, 0, 0),
        LocalDateTime.of(2024, 2, 29, 23, 59, 59),
        LocalDateTime.of(2026, 10, 18, 12, 34, 56),
        LocalDateTime.of(2099, 12, 31, 23, 59, 59),
    )

    /** Valid [LocalDate] in `yearStart..yearEnd`. */
    fun localDate(yearStart: Int = 2000, yearEnd: Int = 2099): Arb<LocalDate> = arbitrary { rs ->
        val year = rs.random.nextInt(yearStart, yearEnd + 1)
        val month = rs.random.nextInt(1, 13)
        val maxDay = YearMonth.of(year, month).lengthOfMonth()
        val day = rs.random.nextInt(1, maxDay + 1)
        LocalDate.of(year, month, day)
    }.withEdgecases(
        LocalDate.of(2000, 2, 29),
        LocalDate.of(2024, 2, 29),
        LocalDate.of(2026, 1, 31),
        LocalDate.of(2026, 2, 28),
        LocalDate.of(2026, 12, 31),
    )

    /** Whole-second epoch millis between 2020-01-01 and 2035-01-01 (lossless under second-resolution CSV/OCR). */
    fun wholeSecondEpochMs(): Arb<Long> = Arb.long(1_577_836_800L..2_051_222_400L)
        .map { it * 1_000L }
        .withEdgecases(
            Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(),
            Instant.parse("2026-06-15T12:30:45Z").toEpochMilli(),
            Instant.parse("2026-12-31T23:59:59Z").toEpochMilli(),
        )

    /** Valid CSV/Backup tag lists (0..5 unique trimmed non-control strings <= 24 chars). */
    fun validTagList(): Arb<List<String>> = Arb.list(
        Arb.of("餐饮", "通勤", "出差", "团队聚餐", "日用品", "月度固定", "可报销项目", "咖啡☕", "A/B测试", "家庭"),
        0..5,
    ).map { it.distinct() }.withEdgecases(emptyList(), listOf("餐饮"), listOf("出差", "咖啡☕"))

    /** Helper to create a clean [LocalOcrLine] with explicit width and height. */
    fun ocrLine(text: String, left: Int, top: Int, width: Int = 180, height: Int = 44): LocalOcrLine =
        LocalOcrLine(text = text, left = left, top = top, right = left + width, bottom = top + height)

    /** Shuffles a list deterministically using Kotest's random source. */
    fun <T> shuffled(items: List<T>): Arb<List<T>> = arbitrary { rs ->
        items.shuffled(rs.random)
    }

    /** Arbitrary non-empty synthetic note containing safe punctuation/Unicode/emoji/quotes. */
    fun richNoteText(): Arb<String> = Arb.choice(
        Arb.constant(""),
        Arb.of(
            "普通备注",
            "含,逗号与\"双引号\"",
            "多行备注\n第二行\r\n第三行",
            "表情☕🍜🎉",
            "=SUM(A1:A5)",
            "+CMD|' /C calc'!A0",
            "-2+3",
            "@HYPERLINK(\"http://example.invalid\")",
            "  =1+1",
            "\t=2+2",
            "'leadingQuote",
            "123456789012345678",
        ),
        Arb.string(1..20).map { it.replace('\u0000', ' ') },
    )
}
