/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantLexicon
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.MerchantRuleMatcher
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant

/**
 * Property-based tests for M5 offline merchant learning, 12-category Chinese lexicon,
 * card-tail precedence, manual-rule priority, and JSON backup round-trip (`BUG-DOMAIN-12`).
 */
class MerchantLearningAndLexiconPropertyTest {

    @Test
    fun `BUG-DOMAIN-12 offline 12-category lexicon maps daily Chinese merchants and rejects generic auto-learning`() {
        MerchantLexicon.inferCategory("瑞幸咖啡(万象城店)", Direction.EXPENSE) shouldBe "餐饮美食"
        MerchantLexicon.inferCategory("盒马鲜生", Direction.EXPENSE) shouldBe "日用购物"
        MerchantLexicon.inferCategory("国家电网电费", Direction.EXPENSE) shouldBe "居住物业"
        MerchantLexicon.inferCategory("中国移动话费", Direction.EXPENSE) shouldBe "通讯网络"
        MerchantLexicon.inferCategory("上海地铁乘车码", Direction.EXPENSE) shouldBe "交通出行"
        MerchantLexicon.inferCategory("万达影城电影票", Direction.EXPENSE) shouldBe "休闲娱乐"
        MerchantLexicon.inferCategory("新华书店购书", Direction.EXPENSE) shouldBe "学习教育"
        MerchantLexicon.inferCategory("乐刻健身月卡", Direction.EXPENSE) shouldBe "运动健身"
        MerchantLexicon.inferCategory("优衣库官方旗舰店", Direction.EXPENSE) shouldBe "服饰美容"
        MerchantLexicon.inferCategory("代发工资", Direction.INCOME) shouldBe "工资薪酬"
        MerchantLexicon.inferCategory("余额宝收益", Direction.INCOME) shouldBe "理财收益"

        // Branch-suffix stripping unifies chain stores cleanly
        MerchantRuleMatcher.normalizeMerchantKey("瑞幸咖啡(万象城店)") shouldBe
            MerchantRuleMatcher.normalizeMerchantKey("瑞幸咖啡（高新分店）")

        // Generic platform/bank names MUST NEVER pollute merchant_rules
        for (generic in listOf("微信支出", "支付宝消费", "美团平台商户", "农业银行信用卡消费", "123456", "a")) {
            MerchantRuleMatcher.isLearnableMerchant(generic).shouldBeFalse()
        }
        MerchantRuleMatcher.isLearnableMerchant("瑞幸咖啡(万象城店)").shouldBeTrue()
    }

    @Test
    fun `BUG-DOMAIN-12 overlay override silently learns merchant preference while card tail always wins account`() = runBugProperty(
        bugId = "BUG-DOMAIN-12",
        testName = "silent_merchant_learning_card_tail_precedence_and_backup_roundtrip",
    ) { config ->
        val storeArb = Arb.of("星云烘焙坊(高新店)", "青木书屋(中心店)", "极光健身工作室", "蓝鲸洗衣店(南区店)")
        checkAll(config, storeArb, SyntheticArbs.realisticBillCents(), Arb.int(1000..9999)) { store, cents, tailNum ->
            val tail = tailNum.toString()
            val baseMs = Instant.parse("2026-12-24T11:00:00Z").toEpochMilli()
            val clock = TestClockPort(baseMs)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            db.seedBasicLedgerAndCategories()
            val leisureCatId = db.categoryRepo.upsert(
                Category(uid = "cat_leisure", name = "休闲娱乐", direction = Direction.EXPENSE),
            )
            val eduCatId = db.categoryRepo.upsert(
                Category(uid = "cat_edu", name = "学习教育", direction = Direction.EXPENSE),
            )
            val wechat = db.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 500_000L)
            val card = db.seedAccount("a_card_$tail", "招行信用卡 $tail", AccountType.LIABILITY, 0L)
            db.channelDefaultRepo.setChannelDefault("wechat", wechat.id)

            // 1. First purchase falls back to "其他", user edits category -> leisureCatId & account -> wechat on overlay
            val prep1 = fixture.capture.prepareCandidate(
                capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "支付成功\n$store\n¥${Money.format(cents)}", baseMs),
                bill = ParsedBill(cents, Direction.EXPENSE, store, "其他", baseMs, null, true, "ok"),
                eventKey = "m1:$store:$cents",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            fixture.capture.commitCandidate(
                prep1.candidate,
                CaptureUserOverrides(categoryId = leisureCatId, accountId = wechat.id),
            ).shouldBeInstanceOf<CaptureIngestResult.Saved>()

            // Verify silent auto-learned rule persisted
            db.merchantRuleRepo.getAll().size shouldBe 1

            // 2. Second purchase at same chain (even different branch!) with explicit 4-digit bank card tail:
            //    - Category MUST auto-hit learned `leisureCatId`
            //    - Account MUST still honor explicit 4-digit card tail (`card.id`), NOT learned `wechat.id`!
            val branchVariant = store.substringBefore('(') + "(科技园店)"
            val t2 = baseMs + 600_000L
            val prep2 = fixture.capture.prepareCandidate(
                capture = Capture(
                    Source.OCR,
                    "payment_auto:${PaymentApps.WECHAT}",
                    "支付成功\n$branchVariant\n¥${Money.format(cents)}\n支付方式\n招商银行信用卡($tail)",
                    t2,
                ),
                bill = ParsedBill(cents, Direction.EXPENSE, branchVariant, "其他", t2, null, true, "ok"),
                eventKey = "m2:$branchVariant:$cents",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep2.candidate.categoryId shouldBe leisureCatId
            prep2.candidate.accountId shouldBe card.id

            // 3. Manual keyword rule MUST override auto-learned rule & never be overwritten by auto-learning
            val keyword = store.take(2)
            db.merchantRuleRepo.upsert(
                MerchantRule(
                    direction = Direction.EXPENSE,
                    matchMode = MerchantMatchMode.CONTAINS_KEYWORD,
                    pattern = keyword,
                    patternNormalized = MerchantRuleMatcher.normalizeKeywordKey(keyword),
                    categoryId = eduCatId,
                    accountId = null,
                    isAutoLearned = false,
                    updatedAtMs = t2,
                ),
            )
            val t3 = t2 + 600_000L
            val prep3 = fixture.capture.prepareCandidate(
                capture = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "支付成功\n$branchVariant\n¥${Money.format(cents)}", t3),
                bill = ParsedBill(cents, Direction.EXPENSE, branchVariant, "其他", t3, null, true, "ok"),
                eventKey = "m3:$branchVariant:$cents",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep3.candidate.categoryId shouldBe eduCatId

            // 4. Plaintext JSON backup export + restore preserves merchantRules cleanly
            val json = fixture.backup.exportJson("1.1.0")
            val restoredDb = FakeDomainDatabase()
            val restoredFix = restoredDb.useCases(clock)
            val summary = restoredFix.backup.restoreFromJson(json)
            summary.merchantRuleCount shouldBe 2
            restoredDb.merchantRuleRepo.getAll().size shouldBe 2
        }
    }
}
