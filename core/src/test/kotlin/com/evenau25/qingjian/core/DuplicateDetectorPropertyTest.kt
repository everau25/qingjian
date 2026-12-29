/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldNotBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant

class DuplicateDetectorPropertyTest {
    private val baseTime = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()

    @Test
    fun `BUG-CORE-15 identityScope canonicalizes all 11 apps identically across origin prefixes`() = runBugProperty(
        bugId = "BUG-CORE-15",
        testName = "eleven_app_scope_canonicalization",
    ) { config ->
        val prefixArb = Arb.element("", "payment_auto:", "shake:", "csv:")
        checkAll(config, SyntheticArbs.paymentApp(), prefixArb, SyntheticArbs.source()) { app, prefix, source ->
            val scope = DuplicateDetector.identityScope(Capture(source, "$prefix${app.packageName}", "支付成功"))
            scope shouldBe app.providerKey
        }
        // Douyin and Douyin Mall share canonical "douyin" scope.
        DuplicateDetector.identityScope(Capture(Source.OCR, "payment_auto:${PaymentApps.DOUYIN}", "")) shouldBe "douyin"
        DuplicateDetector.identityScope(Capture(Source.OCR, "shake:${PaymentApps.DOUYIN_MALL}", "")) shouldBe "douyin"
    }

    @Test
    fun `BUG-CORE-15 direction isolation distinct txId and exact scope rules hold universally`() = runBugProperty(
        bugId = "BUG-CORE-15",
        testName = "direction_isolation_and_txid_scope_rules",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.paymentApp(),
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.direction(),
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.syntheticTxId(),
            SyntheticArbs.syntheticTxId(),
        ) { app, amount, dir, merchant, tx1, rawTx2 ->
            val tx2 = if (rawTx2 == tx1) "${rawTx2}X" else rawTx2
            val oppositeDir = if (dir == Direction.EXPENSE) Direction.INCOME else Direction.EXPENSE
            val otherApp = PaymentApp.entries.first { it.providerKey != app.providerKey }

            val capture = Capture(Source.OCR, "payment_auto:${app.packageName}", "支付成功 ¥${Money.format(amount)}", baseTime)
            val bill = ParsedBill(
                amountCents = amount,
                direction = dir,
                merchant = merchant,
                category = "餐饮美食",
                occurredAt = baseTime,
                transactionId = tx1,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )

            // 1. Same txId + same scope + same direction + same amount -> Exact
            val sameOld = ExistingBill(
                id = 101L,
                source = Source.IMAGE,
                origin = "shake:${app.packageName}",
                text = "历史图片",
                amountCents = amount,
                direction = dir,
                merchant = merchant,
                occurredAt = baseTime - 3_600_000L,
                transactionId = tx1,
                timeExplicit = true,
            )
            DuplicateDetector.find(capture, bill, listOf(sameOld)) shouldBe Duplicate.Exact(101L)

            // 2. Opposite direction -> ALWAYS None (even with identical txId, amount, merchant, time)
            val oppositeOld = sameOld.copy(id = 102L, direction = oppositeDir, occurredAt = baseTime)
            DuplicateDetector.find(capture, bill, listOf(oppositeOld)) shouldBe Duplicate.None

            // 3. Distinct non-blank txId in same scope -> ALWAYS None (even with identical merchant, amount, time)
            val distinctTxOld = sameOld.copy(id = 103L, transactionId = tx2, occurredAt = baseTime)
            DuplicateDetector.find(capture, bill, listOf(distinctTxOld)) shouldBe Duplicate.None

            // 4. Different scope with same txId -> NEVER Exact
            val diffScopeOld = sameOld.copy(id = 104L, origin = "shake:${otherApp.packageName}")
            DuplicateDetector.find(capture, bill, listOf(diffScopeOld))
                .shouldNotBeInstanceOf<Duplicate.Exact>()

            // 5. Null txId -> NEVER Exact (even with identical payload text)
            val noTxBill = bill.copy(transactionId = null)
            val identicalPayloadOld = ExistingBill(
                id = 105L,
                source = Source.OCR,
                origin = capture.origin,
                text = capture.text,
                amountCents = amount,
                direction = dir,
                merchant = merchant,
                occurredAt = baseTime,
                transactionId = null,
                timeExplicit = true,
            )
            val noTxDup = DuplicateDetector.find(capture, noTxBill, listOf(identicalPayloadOld))
            noTxDup.shouldNotBeInstanceOf<Duplicate.Exact>()
            noTxDup.shouldBeInstanceOf<Duplicate.Possible>()

            // 6. Different amounts without matching txId -> ALWAYS None
            val diffAmountOld = identicalPayloadOld.copy(id = 106L, amountCents = amount + 1L)
            DuplicateDetector.find(capture, noTxBill, listOf(diffAmountOld)) shouldBe Duplicate.None
        }
    }

    @Test
    fun `BUG-CORE-15 generic merchants and implicit image time never forge false duplicates`() = runBugProperty(
        bugId = "BUG-CORE-15",
        testName = "generic_merchant_and_implicit_image_time_guard",
    ) { config ->
        val genericArb = Arb.of(
            "未知商户", "微信二维码收款", "微信支出", "支付宝支出", "美团平台商户", "美团点评", "淘宝闪购",
        )
        val deltaArb = Arb.long(0L..120_000L).withEdgecases(0L, 1_000L, 120_000L)

        checkAll(config, genericArb, SyntheticArbs.realisticBillCents(), deltaArb) { genericMerchant, amount, delta ->
            val cap1 = Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "收款到账1 ¥${Money.format(amount)}", baseTime)
            val bill1 = ParsedBill(
                amountCents = amount,
                direction = Direction.INCOME,
                merchant = genericMerchant,
                category = "其他",
                occurredAt = baseTime,
                transactionId = null,
                reliable = true,
                reason = "ok",
                timeExplicit = true,
            )
            val oldGeneric = ExistingBill(
                id = 201L,
                source = Source.OCR,
                origin = "payment_auto:${PaymentApps.WECHAT}",
                text = "收款到账2 ¥${Money.format(amount)}",
                amountCents = amount,
                direction = Direction.INCOME,
                merchant = genericMerchant,
                occurredAt = baseTime - delta,
                transactionId = null,
                timeExplicit = true,
            )
            // Distinct captures with generic merchant MUST NOT collide.
            DuplicateDetector.find(cap1, bill1, listOf(oldGeneric)) shouldBe Duplicate.None

            // Implicit image capture time (timeExplicit == false) MUST NEVER forge proximity.
            val namedOld = oldGeneric.copy(id = 202L, merchant = "青禾茶舍1号", timeExplicit = true)
            val implicitImageBill = bill1.copy(merchant = "青禾茶舍1号", timeExplicit = false)
            DuplicateDetector.find(
                Capture(Source.IMAGE, "shake:${PaymentApps.WECHAT}", "截屏A", baseTime),
                implicitImageBill,
                listOf(namedOld),
            ) shouldBe Duplicate.None

            // Existing image with timeExplicit != true also cannot match by proximity.
            val oldImplicitImage = namedOld.copy(id = 203L, source = Source.IMAGE, timeExplicit = false)
            DuplicateDetector.find(
                Capture(Source.IMAGE, "shake:${PaymentApps.WECHAT}", "截屏B", baseTime),
                implicitImageBill.copy(timeExplicit = true),
                listOf(oldImplicitImage),
            ) shouldBe Duplicate.None
        }
    }

    @Test
    fun `BUG-CORE-15 TransactionIdentities detects same-scope conflict and round-trips JSON safely`() = runBugProperty(
        bugId = "BUG-CORE-15",
        testName = "transaction_identities_conflict_merge_and_json",
    ) { config ->
        val scopes = Arb.element("wechat", "alipay", "taobao", "meituan", "meituan_waimai", "dianping", "abc_bank")
        checkAll(
            config,
            scopes,
            SyntheticArbs.syntheticTxId(),
            SyntheticArbs.syntheticTxId(),
        ) { scope1, id1, rawId2 ->
            val id2 = if (rawId2 == id1) "${rawId2}Z" else rawId2
            val scope2 = if (scope1 == "wechat") "alipay" else "wechat"

            val existing = listOf(TransactionIdentity(scope1, id1))
            val conflicting = listOf(TransactionIdentity(scope1, id2))
            val compatible = listOf(TransactionIdentity(scope2, id2))

            TransactionIdentities.hasSameScopeConflict(existing, conflicting).shouldBeTrue()
            TransactionIdentities.hasSameScopeConflict(existing, compatible).shouldBeFalse()

            // Conflicting merge leaves existing completely untouched.
            TransactionIdentities.mergeNonConflictingIdentities(existing, conflicting) shouldBe existing

            // Non-conflicting merge preserves all existing scopes and appends new scope.
            val merged = TransactionIdentities.mergeNonConflictingIdentities(existing, compatible)
            merged shouldBe listOf(TransactionIdentity(scope1, id1), TransactionIdentity(scope2, id2))

            // JSON encode/decode lossless round-trip.
            val encoded = TransactionIdentities.encode(merged)
            TransactionIdentities.decode(encoded) shouldBe merged
            TransactionIdentities.decode("[]") shouldBe emptyList()
        }
    }

    @Test
    fun `BUG-003 Taobao and Meituan explicit labels align with identityScope while staying compatible with legacy app scopes`() = runBugProperty(
        bugId = "BUG-003",
        testName = "taobao_meituan_scope_alignment_and_legacy_compat",
    ) { config ->
        val platformCaseArb = Arb.element(
            Triple("淘宝订单号", PaymentApps.TAOBAO, "taobao"),
            Triple("美团订单号", PaymentApps.MEITUAN, "meituan"),
        )
        checkAll(
            config,
            platformCaseArb,
            SyntheticArbs.syntheticTxId(),
            SyntheticArbs.syntheticTxId(),
        ) { (label, pkg, canonical), orderId, rawOtherId ->
            val otherId = if (rawOtherId == orderId) "${rawOtherId}Q" else rawOtherId
            val legacyScope = "app:$pkg"

            // 1. Explicit label on a cross-app capture (e.g. Alipay/WeChat) emits canonical scope matching DuplicateDetector.identityScope.
            val explicitCap = Capture(Source.OCR, "payment_auto:${PaymentApps.ALIPAY}", "支付成功\n$label：$orderId", baseTime)
            val explicitBill = ParsedBill(1990L, Direction.EXPENSE, "测试店", "购物消费", baseTime, null, true, "ok", true)
            val explicitIds = TransactionIdentities.from(explicitCap, explicitBill)
            explicitIds shouldBe listOf(TransactionIdentity(canonical, orderId))

            val nativeCap = Capture(Source.OCR, "payment_auto:$pkg", "支付成功\n订单编号：$orderId", baseTime)
            val nativeBill = ParsedBill(1990L, Direction.EXPENSE, "测试店", "购物消费", baseTime, orderId, true, "ok", true)
            DuplicateDetector.identityScope(nativeCap) shouldBe canonical
            TransactionIdentities.from(nativeCap, nativeBill) shouldBe listOf(TransactionIdentity(canonical, orderId))

            // 2. Historical app:<pkg> scope remains valid and maps to canonical scope for conflict checks & lookup.
            TransactionIdentities.validScope(legacyScope).shouldBeTrue()
            TransactionIdentities.canonicalScope(legacyScope) shouldBe canonical
            TransactionIdentities.lookupScopes(canonical) shouldBe listOf(canonical, legacyScope)
            TransactionIdentities.lookupScopes(legacyScope) shouldBe listOf(canonical, legacyScope)

            val legacyList = listOf(TransactionIdentity(legacyScope, orderId))
            val sameCanonical = listOf(TransactionIdentity(canonical, orderId))
            val diffCanonical = listOf(TransactionIdentity(canonical, otherId))

            TransactionIdentities.hasSameScopeConflict(legacyList, sameCanonical).shouldBeFalse()
            TransactionIdentities.hasSameScopeConflict(legacyList, diffCanonical).shouldBeTrue()
            TransactionIdentities.mergeNonConflictingIdentities(legacyList, diffCanonical) shouldBe legacyList

            // Legacy JSON payload decodes cleanly without breaking existing backups.
            val legacyEncoded = TransactionIdentities.encode(legacyList)
            TransactionIdentities.decode(legacyEncoded) shouldBe legacyList
        }
    }

    @Test
    fun `A01 TransactionIdentities filters internal marker scopes from dedup and lookup while preserving persistence`() = runBugProperty(
        bugId = "A01",
        testName = "internal_marker_scope_dedup_filter_and_persistence_parity",
    ) { config ->
        val markers = listOf(
            TransactionIdentity(
                scope = TransactionIdentities.BANK_CONFIRMED_SCOPE,
                value = TransactionIdentities.BANK_CONFIRMED_VALUE,
            ),
            TransactionIdentity(
                scope = TransactionIdentities.EXPLICIT_NON_BANK_SCOPE,
                value = TransactionIdentities.EXPLICIT_NON_BANK_VALUE,
            ),
        )
        val scopes = Arb.element(
            "wechat",
            "alipay",
            "taobao",
            "meituan",
            "pinduoduo",
            "app:${PaymentApps.TAOBAO}",
            "app:${PaymentApps.MEITUAN}",
            "app:${PaymentApps.PINDUODUO}",
        )
        checkAll(config, scopes, SyntheticArbs.syntheticTxId()) { realScope, txId ->
            val realId = TransactionIdentity(realScope, txId)

            // 1. Internal markers are strictly excluded from dedupIdentities & lookupScopes.
            TransactionIdentities.isInternalMarkerScope(realScope).shouldBeFalse()
            for (marker in markers) {
                TransactionIdentities.isInternalMarkerScope(marker.scope).shouldBeTrue()
                TransactionIdentities.lookupScopes(marker.scope) shouldBe emptyList()
                TransactionIdentities.dedupIdentities(listOf(marker)) shouldBe emptyList()
                TransactionIdentities.dedupIdentities(listOf(marker, realId)) shouldBe listOf(realId)
                TransactionIdentities.dedupIdentities(listOf(realId, marker)) shouldBe listOf(realId)

                // 2. Internal markers remain valid for storage, merge, and backup JSON round-trip.
                TransactionIdentities.validScope(marker.scope).shouldBeTrue()
                TransactionIdentities.valid(marker).shouldBeTrue()
                val merged = TransactionIdentities.mergeNonConflictingIdentities(listOf(realId), listOf(marker))
                merged shouldBe listOf(realId, marker)
                TransactionIdentities.decode(TransactionIdentities.encode(merged)) shouldBe merged
            }
            TransactionIdentities.dedupIdentities(markers + realId) shouldBe listOf(realId)
        }
    }
}
