/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bank.BankNotificationPatterns
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.Test
import java.io.File

class P26HygieneAndAccuracyTest {

    @Test
    fun `P2-6 MerchantLexicon enforces letter boundaries on UR and ETC without breaking real brands`() {
        // Genuine ETC and UR merchants MUST keep matching.
        MerchantLexicon.inferCategory("粤通卡ETC扣费", Direction.EXPENSE) shouldBe "交通出行"
        MerchantLexicon.inferCategory("ETC高速通行费", Direction.EXPENSE) shouldBe "交通出行"
        MerchantLexicon.inferCategory("UR官方旗舰店", Direction.EXPENSE) shouldBe "服饰美容"
        MerchantLexicon.inferCategory("Urban Revivo / UR", Direction.EXPENSE) shouldBe "服饰美容"

        // English words containing "etc" or "ur" as substrings MUST NOT falsely match 交通出行 / 服饰美容.
        MerchantLexicon.inferCategory("Sketch绘图软件", Direction.EXPENSE) shouldBe "其他"
        MerchantLexicon.inferCategory("Fetch工坊", Direction.EXPENSE) shouldBe "其他"
        MerchantLexicon.inferCategory("BurgerKing", Direction.EXPENSE) shouldBe "其他"
        MerchantLexicon.inferCategory("NatureStudio", Direction.EXPENSE) shouldBe "其他"
        MerchantLexicon.inferCategory("PureWater", Direction.EXPENSE) shouldBe "其他"
        MerchantLexicon.inferCategory("SurfacePro配件", Direction.EXPENSE) shouldBe "其他"
        MerchantLexicon.inferCategory("Azure云服务", Direction.EXPENSE) shouldBe "其他"
    }

    @Test
    fun `P2-6 Money resolveProvider stays SSOT-aligned with PaymentApps and BankNotificationPatterns shortcodes`() {
        for (app in PaymentApp.entries) {
            Money.resolveProvider(app.packageName) shouldBe app.providerKey
            Money.resolveProvider("payment_auto:${app.packageName}") shouldBe app.providerKey
            Money.resolveProvider(app.label) shouldBe app.providerKey
        }
        for (code in BankNotificationPatterns.smsBankShortcodeMap.keys) {
            Money.resolveProvider(code) shouldBe "bank:$code"
        }
        // Legacy Shenzhen/PingAn shortcode remains supported.
        Money.resolveProvider("95501") shouldBe "bank:95501"
    }

    @Test
    fun `P2-6 CSV parser tolerates bare mid-cell quotes in unquoted fields while keeping RFC 4180 safety`() {
        val csv = "日期,类型,备注,金额\n2026-06-01,支出,苹果16\"电脑,5999.00\n2026-06-02,支出,\"带引号\"\"12\"\"披萨\",88.00\n"
        val rows = CsvCodecSupport.parseRfc4180Rows(csv)
        rows.size shouldBe 3
        rows[1] shouldBe listOf("2026-06-01", "支出", "苹果16\"电脑", "5999.00")
        rows[2] shouldBe listOf("2026-06-02", "支出", "带引号\"12\"披萨", "88.00")

        // Unclosed quoted field and trailing garbage after closed quotes MUST still fail.
        shouldThrow<IllegalArgumentException> {
            CsvCodecSupport.parseRfc4180Rows("a,\"unclosed\n")
        }
        shouldThrow<IllegalArgumentException> {
            CsvCodecSupport.parseRfc4180Rows("\"abc\"def,1\n")
        }
        shouldThrow<IllegalArgumentException> {
            CsvCodecSupport.parseRfc4180Rows("a,b\u0000c\n")
        }
    }

    @Test
    fun `P2-6 production Kotlin sources across core domain and app contain zero non-null assertions`() {
        val current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        val repoRoot = generateSequence(current) { it.parentFile }.firstNotNullOfOrNull { dir ->
            when {
                File(dir, "settings.gradle.kts").isFile && File(dir, "core/build.gradle.kts").isFile -> dir
                File(dir, "qingjian/settings.gradle.kts").isFile &&
                    File(dir, "qingjian/core/build.gradle.kts").isFile -> File(dir, "qingjian")
                else -> null
            }
        } ?: error("Unable to locate qingjian repository root")

        val sourceRoots = listOf(
            File(repoRoot, "core/src/main"),
            File(repoRoot, "domain/src/main"),
            File(repoRoot, "app/src/main"),
        )
        val violations = mutableListOf<String>()
        for (root in sourceRoots) {
            if (!root.isDirectory) continue
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                    val stripped = line.substringBefore("//")
                    if (stripped.contains("!!")) {
                        violations += "${file.relativeTo(repoRoot)}:${idx + 1}: ${line.trim()}"
                    }
                }
            }
        }
        violations.shouldBeEmpty()
    }
}
