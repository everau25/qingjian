/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import java.time.ZoneId

/**
 * R10 regression tests:
 * Merchant rules whose target accounts/categories have been archived (or deleted/wrong-direction)
 * must have invalid targets stripped BEFORE priority ranking, and rules with no remaining valid
 * targets must be eliminated so lower-priority active rules can still match.
 */
class MerchantRuleArchivedTargetPropertyTest {
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun wechatCapture(ts: Long, merchant: String, text: String = "支付成功\n$merchant\n¥18.00"): Pair<Capture, ParsedBill> =
        Capture(
            source = Source.OCR,
            origin = "payment_auto:${PaymentApps.WECHAT}",
            text = text,
            receivedAt = ts,
        ) to ParsedBill(
            amountCents = 1_800L,
            direction = Direction.EXPENSE,
            merchant = merchant,
            category = "其他",
            occurredAt = ts,
            transactionId = null,
            reliable = true,
            reason = "ok",
            timeExplicit = true,
        )

    @Test
    fun `R10 archived exact pure-account rule never shadows active keyword rule and unarchive restores precedence`() =
        runBugProperty(
            bugId = "R10",
            testName = "archived_exact_rule_falls_through_to_keyword_and_unarchive_restores",
            iterations = 1,
        ) { _ ->
            val baseTs = 1_780_800_000_000L
            val clock = TestClockPort(baseTs, shanghai)
            val db = FakeDomainDatabase()
            val basics = db.seedBasicLedgerAndCategories()
            val accA = db.seedAccount("a_rule_a", "招商储蓄卡", AccountType.ASSET, 100_000L)
            val accB = db.seedAccount("a_rule_b", "备用咖啡卡", AccountType.ASSET, 100_000L)
            val accC = db.seedAccount("a_default_c", "微信", AccountType.ASSET, 100_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", accC.id)

            val fixture = db.useCases(clock)

            // Exact rule -> A; keyword rule -> B (both pure-account rules, categoryId = null)
            fixture.manage.saveMerchantRule(
                id = 0L,
                direction = Direction.EXPENSE,
                matchMode = MerchantMatchMode.EXACT_MERCHANT,
                pattern = "瑞幸咖啡",
                categoryId = null,
                accountId = accA.id,
            )
            fixture.manage.saveMerchantRule(
                id = 0L,
                direction = Direction.EXPENSE,
                matchMode = MerchantMatchMode.CONTAINS_KEYWORD,
                pattern = "瑞幸",
                categoryId = null,
                accountId = accB.id,
            )

            // Before archiving A: exact rule wins -> Account A
            val (cap0, bill0) = wechatCapture(baseTs, "瑞幸咖啡")
            val prep0 = fixture.capture.prepareCandidate(cap0, bill0, "r10-before", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep0.candidate.accountId shouldBe accA.id

            // Add historical tx on A so deleteOrArchiveAccountDetailed archives A instead of hard-deleting it
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 500L,
                    categoryId = basics.foodCategoryId,
                    accountId = accA.id,
                    merchant = "历史消费",
                    occurredAtMs = baseTs - 3_600_000L,
                ),
            )
            val delRes = fixture.manage.deleteOrArchiveAccountDetailed(accA.id)
            delRes.deleted.shouldBeFalse()
            db.accountRepo.getById(accA.id).shouldNotBeNull().isArchived.shouldBeTrue()

            // After archiving A: exact rule has no active target -> MUST fall through to keyword rule -> Account B (NOT default C!)
            val (cap1, bill1) = wechatCapture(baseTs + 10_000L, "瑞幸咖啡")
            val prep1 = fixture.capture.prepareCandidate(cap1, bill1, "r10-archived", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep1.candidate.accountId shouldBe accB.id

            // Unarchive A -> exact rule becomes valid again and regains precedence over keyword rule B!
            fixture.manage.restoreAccount(accA.id)
            db.accountRepo.getById(accA.id).shouldNotBeNull().isArchived.shouldBeFalse()
            val (cap2, bill2) = wechatCapture(baseTs + 20_000L, "瑞幸咖啡")
            val prep2 = fixture.capture.prepareCandidate(cap2, bill2, "r10-unarchived", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep2.candidate.accountId shouldBe accA.id

            // Hard-delete an unused Account D bound to exact rule -> falls through to keyword rule B
            val accD = db.seedAccount("a_rule_d", "临时卡D", AccountType.ASSET, 50_000L)
            fixture.manage.saveMerchantRule(
                id = 0L,
                direction = Direction.EXPENSE,
                matchMode = MerchantMatchMode.EXACT_MERCHANT,
                pattern = "瑞幸咖啡旗舰店",
                categoryId = null,
                accountId = accD.id,
            )
            val hardDel = fixture.manage.deleteOrArchiveAccountDetailed(accD.id)
            hardDel.deleted.shouldBeTrue()
            val (cap3, bill3) = wechatCapture(baseTs + 30_000L, "瑞幸咖啡旗舰店")
            val prep3 = fixture.capture.prepareCandidate(cap3, bill3, "r10-hard-del", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep3.candidate.accountId shouldBe accB.id
        }

    @Test
    fun `R10 partial-archived exact rule retains valid half while fully archived category rule falls through`() =
        runBugProperty(
            bugId = "R10",
            testName = "partial_archived_rule_retains_valid_half_and_archived_category_falls_through",
            iterations = 1,
        ) { _ ->
            val baseTs = 1_780_810_000_000L
            val clock = TestClockPort(baseTs, shanghai)
            val db = FakeDomainDatabase()
            val basics = db.seedBasicLedgerAndCategories()
            val coffeeCatId = db.categoryRepo.upsert(
                Category(uid = "cat_coffee", name = "咖啡饮品", direction = Direction.EXPENSE, isSystem = false),
            )
            val archivedCatId = db.categoryRepo.upsert(
                Category(uid = "cat_old", name = "旧分类", direction = Direction.EXPENSE, isSystem = false, isArchived = true),
            )
            val accA = db.seedAccount("a_arch", "归档卡A", AccountType.ASSET, 100_000L).let {
                db.accountRepo.upsert(it.copy(isArchived = true))
                db.accountRepo.getById(it.id)!!
            }
            val accB = db.seedAccount("a_act_b", "活跃卡B", AccountType.ASSET, 100_000L)
            val accC = db.seedAccount("a_def_c", "微信", AccountType.ASSET, 100_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", accC.id)

            val fixture = db.useCases(clock)

            // 1. Exact rule has ACTIVE category (coffeeCatId) + ARCHIVED account (accA);
            //    Keyword rule has active account (accB).
            //    Exact rule keeps its valid category target (coffeeCatId) and skips archived accA -> channel default C.
            db.merchantRuleRepo.upsert(
                com.evenau25.qingjian.domain.model.MerchantRule(
                    direction = Direction.EXPENSE,
                    matchMode = MerchantMatchMode.EXACT_MERCHANT,
                    pattern = "瑞幸咖啡",
                    patternNormalized = "瑞幸咖啡",
                    categoryId = coffeeCatId,
                    accountId = accA.id,
                    isAutoLearned = false,
                    updatedAtMs = baseTs,
                ),
            )
            fixture.manage.saveMerchantRule(
                id = 0L,
                direction = Direction.EXPENSE,
                matchMode = MerchantMatchMode.CONTAINS_KEYWORD,
                pattern = "瑞幸",
                categoryId = basics.foodCategoryId,
                accountId = accB.id,
            )

            val (cap1, bill1) = wechatCapture(baseTs, "瑞幸咖啡")
            val prep1 = fixture.capture.prepareCandidate(cap1, bill1, "r10-half-valid", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep1.candidate.categoryId shouldBe coffeeCatId
            prep1.candidate.accountId shouldBe accC.id

            // 2. Exact rule has ONLY archived category (archivedCatId, accountId = null);
            //    Keyword rule has active category (coffeeCatId) + active account (accB).
            //    Exact rule has zero valid targets -> eliminated -> keyword rule wins!
            db.merchantRuleRepo.upsert(
                com.evenau25.qingjian.domain.model.MerchantRule(
                    direction = Direction.EXPENSE,
                    matchMode = MerchantMatchMode.EXACT_MERCHANT,
                    pattern = "星巴克臻选",
                    patternNormalized = "星巴克臻选",
                    categoryId = archivedCatId,
                    accountId = null,
                    isAutoLearned = false,
                    updatedAtMs = baseTs,
                ),
            )
            fixture.manage.saveMerchantRule(
                id = 0L,
                direction = Direction.EXPENSE,
                matchMode = MerchantMatchMode.CONTAINS_KEYWORD,
                pattern = "星巴克",
                categoryId = coffeeCatId,
                accountId = accB.id,
            )
            val (cap2, bill2) = wechatCapture(baseTs + 10_000L, "星巴克臻选")
            val prep2 = fixture.capture.prepareCandidate(cap2, bill2, "r10-arch-cat", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep2.candidate.categoryId shouldBe coffeeCatId
            prep2.candidate.accountId shouldBe accB.id
        }

    @Test
    fun `R10 explicit bank card tail overrides merchant rules and backup restore preserves archived rule filtering`() =
        runBugProperty(
            bugId = "R10",
            testName = "card_tail_priority_and_backup_restore_remapping",
            iterations = 1,
        ) { _ ->
            val baseTs = 1_780_820_000_000L
            val clock = TestClockPort(baseTs, shanghai)
            val db = FakeDomainDatabase()
            db.seedBasicLedgerAndCategories()
            val accA = db.seedAccount("a_arch_a", "归档旧卡", AccountType.ASSET, 100_000L).let {
                db.accountRepo.upsert(it.copy(isArchived = true))
                db.accountRepo.getById(it.id)!!
            }
            val accB = db.seedAccount("a_active_b", "活跃卡B", AccountType.ASSET, 100_000L)
            val accC = db.seedAccount("a_default_c", "微信", AccountType.ASSET, 100_000L)
            val card4321 = db.seedAccount("a_abc_4321", "农行储蓄卡(4321)", AccountType.ASSET, 200_000L)
            db.channelDefaultRepo.setChannelDefault("wechat", accC.id)

            val fixture = db.useCases(clock)
            db.merchantRuleRepo.upsert(
                com.evenau25.qingjian.domain.model.MerchantRule(
                    direction = Direction.EXPENSE,
                    matchMode = MerchantMatchMode.EXACT_MERCHANT,
                    pattern = "瑞幸咖啡",
                    patternNormalized = "瑞幸咖啡",
                    categoryId = null,
                    accountId = accA.id,
                    isAutoLearned = false,
                    updatedAtMs = baseTs,
                ),
            )
            fixture.manage.saveMerchantRule(
                id = 0L,
                direction = Direction.EXPENSE,
                matchMode = MerchantMatchMode.CONTAINS_KEYWORD,
                pattern = "瑞幸",
                categoryId = null,
                accountId = accB.id,
            )

            // 1. Explicit 4-digit bank card tail ALWAYS beats merchant rule B
            val bankCap = Capture(
                source = Source.NOTIFICATION,
                origin = "bank_notify:com.android.bankabc",
                text = "您尾号4321的农业银行借记卡在瑞幸咖啡消费18.00元。",
                receivedAt = baseTs,
            )
            val bankBill = ParsedBill(
                amountCents = 1_800L,
                direction = Direction.EXPENSE,
                merchant = "瑞幸咖啡",
                category = "餐饮美食",
                occurredAt = baseTs,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            val prepCard = fixture.capture.prepareCandidate(bankCap, bankBill, "r10-card-tail", requireReview = false)
                .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prepCard.candidate.accountId shouldBe card4321.id

            // 2. Full JSON backup export -> restore into fresh DB (IDs remapped) -> archived exact rule still falls through to B
            val backupJson = fixture.backup.exportJson()
            val db2 = FakeDomainDatabase()
            // Burn a few IDs first so restored account IDs are guaranteed to differ from source DB IDs
            db2.allocId(100L)
            val fixture2 = db2.useCases(clock)
            fixture2.backup.restoreFromJson(backupJson)

            val restoredAccB = db2.accountRepo.getByUid("a_active_b").shouldNotBeNull()
            val (capAfterRestore, billAfterRestore) = wechatCapture(baseTs + 10_000L, "瑞幸咖啡")
            val prepAfterRestore = fixture2.capture.prepareCandidate(
                capAfterRestore, billAfterRestore, "r10-after-restore", requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prepAfterRestore.candidate.accountId shouldBe restoredAccB.id
        }
}
