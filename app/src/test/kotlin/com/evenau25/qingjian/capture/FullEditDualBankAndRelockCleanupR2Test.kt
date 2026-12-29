/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.bookkeeping.CalcKey
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ui.add.AddSheetDismissReason
import com.evenau25.qingjian.ui.add.AddSheetHostCoordinator
import com.evenau25.qingjian.ui.add.AddSheetSubmitDecision
import com.evenau25.qingjian.ui.nav.AppLockUiGate
import com.evenau25.qingjian.ui.nav.resolveHandoffAppLocked
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Red -> Green regression suite for Batch 3:
 * - R01: Two distinct same-amount bank notifications arriving while a full-edit/overlay reservation
 *   is active must NEVER collapse into a single transaction (first bank alert merges & bank-confirms;
 *   second distinct bank alert replays after settlement and books independently).
 * - R06: Cancelling or replacing an open full-edit sheet after relock (`SCREEN_OFF` /
 *   `BACKGROUND_TIMEOUT`) or 120s TTL expiration must transition the original recognition task to
 *   terminal `DISMISSED` once (cleaning up its ephemeral screenshot), while preserving rotation
 *   `LOADING_MASK` and post-unlock Save flows.
 */
class FullEditDualBankAndRelockCleanupR2Test {

    private fun withWorld(block: suspend FullEditHandoffWorld.() -> Unit) = runBlocking {
        LocalOcrResultCache.clear()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val world = FullEditHandoffWorld(scope)
        world.seedDefaults()
        try {
            world.block()
        } finally {
            scope.cancel()
            LocalOcrResultCache.clear()
        }
    }

    @Test
    fun `R01 two distinct same-amount bank alerts during full edit never swallow second charge under overlay on and off`() =
        withWorld {
            // --- Subcase A: overlayEnabled = true ---
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(1), ocrTask(101L, "wx-r01-a")) { true }
            feedback.cards shouldHaveSize 1

            feedback.cards.single().onRequestFullEdit(null)
            val prefillA = consumeLatestPrefill()
            val reqA = sheetHost.open(prefill = prefillA)

            // Bank alert #1 at +1s (balance 1500.00) -> attaches as samePayment
            clock.advanceMs(1_000L)
            processor.processBankNotification(
                bankNotify(
                    amountCents = 2850L,
                    eventId = "abc-r01-a-1",
                    pkg = "com.android.bankabc",
                    bankId = "bank_abc",
                    bankName = "中国农业银行",
                    channelKey = "abc",
                    cardTail = "4321",
                    merchant = "农业银行消费",
                    rawBody = "您尾号4321借记卡完成支出28.50元，余额1500.00元。",
                ),
            )
            // Bank alert #2 at +61s (balance 1471.50, DIFFERENT eventKey) -> must NOT be swallowed!
            clock.advanceMs(60_000L)
            processor.processBankNotification(
                bankNotify(
                    amountCents = 2850L,
                    eventId = "abc-r01-a-2",
                    pkg = "com.android.bankabc",
                    bankId = "bank_abc",
                    bankName = "中国农业银行",
                    channelKey = "abc",
                    cardTail = "4321",
                    merchant = "农业银行消费",
                    rawBody = "您尾号4321借记卡完成支出28.50元，余额1471.50元。",
                ),
            )
            transactions.size shouldBe 0

            // User saves full edit -> Tx #1 merges WeChat + abc-r01-a-1; abc-r01-a-2 replays & pops its own overlay!
            val ctrlA = sheetHost.acquireController(reqA, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyA = ctrlA.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedA = handoff.commitFullEditSave(readyA.draft, readyA.fullEditSave.shouldNotBeNull()) { true }
                .shouldNotBeNull()
            sheetHost.completeSave(ctrlA, Result.success(savedA), keepOpen = false, privacyMask = false).shouldBeTrue()

            // First charge merged into WeChat tx #1
            savedA.accountId shouldBe accAbc.id
            savedA.merchant shouldBe "瑞幸咖啡"
            identities[savedA.id].orEmpty().any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }.shouldBeTrue()
            captureEvents.containsKey("abc-r01-a-1").shouldBeTrue()

            // Second charge popped its OWN overlay card (NOT silently swallowed or marked DUPLICATE!)
            feedback.cards shouldHaveSize 2
            feedback.cards.last().candidate.eventKey shouldBe "abc-r01-a-2"
            captureEvents.containsKey("abc-r01-a-2").shouldBeFalse()

            // Confirm 2nd overlay -> 2 independent transactions, ABC balance deducted TWICE (200000 -> 194300)!
            feedback.cards.last().onCommit(CaptureUserOverrides(confirmPosted = true))
            awaitCondition { transactions.size == 2 }
            accounts[accAbc.id]?.balanceCents shouldBe 194_300L
            captureEvents.containsKey("abc-r01-a-2").shouldBeTrue()

            // --- Subcase B: overlayEnabled = false (auto-book) ---
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(2), ocrTask(102L, "wx-r01-b")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefillB = consumeLatestPrefill()
            val reqB = sheetHost.open(prefill = prefillB)

            overlayEnabled.set(false)
            clock.advanceMs(1_000L)
            processor.processBankNotification(
                bankNotify(
                    amountCents = 2850L,
                    eventId = "abc-r01-b-1",
                    pkg = "com.android.bankabc",
                    bankId = "bank_abc",
                    bankName = "中国农业银行",
                    channelKey = "abc",
                    cardTail = "4321",
                    merchant = "农业银行消费",
                    rawBody = "您尾号4321借记卡完成支出28.50元，余额1443.00元。",
                ),
            )
            clock.advanceMs(60_000L)
            processor.processBankNotification(
                bankNotify(
                    amountCents = 2850L,
                    eventId = "abc-r01-b-2",
                    pkg = "com.android.bankabc",
                    bankId = "bank_abc",
                    bankName = "中国农业银行",
                    channelKey = "abc",
                    cardTail = "4321",
                    merchant = "农业银行消费",
                    rawBody = "您尾号4321借记卡完成支出28.50元，余额1414.50元。",
                ),
            )
            // Neither bank alert raced ahead into DB before full-edit save
            transactions.size shouldBe 2

            val ctrlB = sheetHost.acquireController(reqB, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyB = ctrlB.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedB = handoff.commitFullEditSave(readyB.draft, readyB.fullEditSave.shouldNotBeNull()) { true }
                .shouldNotBeNull()
            sheetHost.completeSave(ctrlB, Result.success(savedB), keepOpen = false, privacyMask = false).shouldBeTrue()

            // Immediately 2 NEW transactions committed (total 4), ABC balance deducted twice more (194300 -> 188600)
            transactions.size shouldBe 4
            accounts[accAbc.id]?.balanceCents shouldBe 188_600L
            savedB.accountId shouldBe accAbc.id
            savedB.merchant shouldBe "瑞幸咖啡"
            captureEvents.containsKey("abc-r01-b-1").shouldBeTrue()
            captureEvents.containsKey("abc-r01-b-2").shouldBeTrue()
        }

    @Test
    fun `R01 redelivery stays idempotent, three-source merge works, edit amount and cancel plus refund cap stay exact`() =
        withWorld {
            // 1. Same eventKey redelivery during full edit stays idempotent (1 tx, deducted once)
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(1), ocrTask(201L, "wx-r01-redeliv")) { true }
            feedback.cards.single().onRequestFullEdit(null)
            val req1 = sheetHost.open(prefill = consumeLatestPrefill())
            overlayEnabled.set(false)

            val redelivBank = bankNotify(2850L, "cmb-redeliv-same")
            clock.advanceMs(1_000L)
            processor.processBankNotification(redelivBank)
            clock.advanceMs(1_000L)
            processor.processBankNotification(redelivBank)

            val ctrl1 = sheetHost.acquireController(req1, mainUiState(), clock.zoneId(), clock.nowMillis())
            val ready1 = ctrl1.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val saved1 = handoff.commitFullEditSave(ready1.draft, ready1.fullEditSave.shouldNotBeNull()) { true }
                .shouldNotBeNull()
            sheetHost.completeSave(ctrl1, Result.success(saved1), keepOpen = false, privacyMask = false)
            transactions.size shouldBe 1
            accounts[accCmb.id]?.balanceCents shouldBe (200_000L - 2_850L)

            // 2. Three-source merge (Alipay OCR + Alipay WALLET_NOTIFY + ICBC #1) + 2nd distinct ICBC #2 -> 2 txs!
            clock.advanceMs(180_000L)
            overlayEnabled.set(true)
            nextOcr.set(ocrResult(3200L, "星巴克"))
            processor.processPrepared(byteArrayOf(2), ocrTask(202L, "ali-r01-3src", pkg = PaymentApps.ALIPAY)) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val req2 = sheetHost.open(prefill = consumeLatestPrefill())
            overlayEnabled.set(false)

            clock.advanceMs(1_000L)
            processor.processBankNotification(
                bankNotify(
                    3200L, "ali-wn-3src", pkg = PaymentApps.ALIPAY, bankId = "notify_alipay", bankName = "支付宝",
                    channelKey = "alipay", cardTail = null, merchant = "支付宝支出", rawBody = "支付宝支付成功32.00元",
                ),
            )
            clock.advanceMs(1_000L)
            processor.processBankNotification(
                bankNotify(
                    3200L, "icbc-3src-1", pkg = "com.icbc", bankId = "bank_icbc", bankName = "中国工商银行",
                    channelKey = "icbc", cardTail = "5678", merchant = "工商银行消费",
                    rawBody = "您尾号5678消费32.00元，余额2000.00元。",
                ),
            )
            clock.advanceMs(30_000L)
            processor.processBankNotification(
                bankNotify(
                    3200L, "icbc-3src-2", pkg = "com.icbc", bankId = "bank_icbc", bankName = "中国工商银行",
                    channelKey = "icbc", cardTail = "5678", merchant = "工商银行消费",
                    rawBody = "您尾号5678消费32.00元，余额1968.00元。",
                ),
            )

            val ctrl2 = sheetHost.acquireController(req2, mainUiState(), clock.zoneId(), clock.nowMillis())
            val ready2 = ctrl2.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val saved2 = handoff.commitFullEditSave(ready2.draft, ready2.fullEditSave.shouldNotBeNull()) { true }
                .shouldNotBeNull()
            sheetHost.completeSave(ctrl2, Result.success(saved2), keepOpen = false, privacyMask = false)
            transactions.size shouldBe 3 // 1 from #1 + 2 from #2
            saved2.merchant shouldBe "星巴克"
            saved2.accountId shouldBe accIcbc.id
            accounts[accIcbc.id]?.balanceCents shouldBe (200_000L - 6_400L)

            // 3. User edits amount (28.50 -> 30.00) while 2 distinct CMB alerts arrive -> 1st absorbed without clobbering, 2nd books independently!
            clock.advanceMs(180_000L)
            overlayEnabled.set(true)
            nextOcr.set(ocrResult(2850L, "肯德基"))
            processor.processPrepared(byteArrayOf(3), ocrTask(203L, "wx-r01-edit")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val req3 = sheetHost.open(prefill = consumeLatestPrefill())
            overlayEnabled.set(false)

            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(2850L, "cmb-edit-1", rawBody = "尾号1234消费28.50元，余额900.00元"))
            clock.advanceMs(40_000L)
            processor.processBankNotification(bankNotify(2850L, "cmb-edit-2", rawBody = "尾号1234消费28.50元，余额871.50元"))

            val ctrl3 = sheetHost.acquireController(req3, mainUiState(), clock.zoneId(), clock.nowMillis())
            ctrl3.onCalcKey(CalcKey.CLEAR)
            listOf(CalcKey.D3, CalcKey.D0).forEach(ctrl3::onCalcKey)
            val ready3 = ctrl3.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val saved3 = handoff.commitFullEditSave(ready3.draft, ready3.fullEditSave.shouldNotBeNull()) { true }
                .shouldNotBeNull()
            sheetHost.completeSave(ctrl3, Result.success(saved3), keepOpen = false, privacyMask = false)
            saved3.amountCents shouldBe 3_000L
            transactions.size shouldBe 5 // +2 (30.00 + independent 28.50)

            // 4. Cancelling Payment #1 must still replay independent 2nd bank charge!
            clock.advanceMs(180_000L)
            overlayEnabled.set(true)
            nextOcr.set(ocrResult(1900L, "便利蜂"))
            processor.processPrepared(byteArrayOf(4), ocrTask(204L, "wx-r01-cancel")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val req4 = sheetHost.open(prefill = consumeLatestPrefill())
            val cardsBeforeCancel = feedback.cards.size

            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(1900L, "cmb-can-1", rawBody = "尾号1234消费19.00元，余额800.00元"))
            clock.advanceMs(40_000L)
            processor.processBankNotification(bankNotify(1900L, "cmb-can-2", rawBody = "尾号1234消费19.00元，余额781.00元"))

            sheetHost.dismiss(expectedKey = req4.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()
            awaitCondition { feedback.cards.size == cardsBeforeCancel + 1 }
            feedback.cards.last().candidate.eventKey shouldBe "cmb-can-2"
            captureEvents.containsKey("cmb-can-1").shouldBeTrue()
            captureEvents.containsKey("cmb-can-2").shouldBeFalse()

            // 5. Dual-path refund with 2 distinct bank refunds across two ¥50.00 JD orders + refund cap enforcement
            clock.advanceMs(180_000L)
            overlayEnabled.set(true)
            val origExp1 = commitTx.add(
                TransactionDraft(
                    ledgerId = ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 5_000L,
                    categoryId = catFoodId,
                    accountId = accAbc.id,
                    merchant = "京东自营",
                    occurredAtMs = clock.nowMillis() - 120_000L,
                    source = TransactionSource.OCR,
                    origin = "payment_auto:${PaymentApps.JD}",
                ),
            )
            val origExp2 = commitTx.add(
                TransactionDraft(
                    ledgerId = ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 5_000L,
                    categoryId = catFoodId,
                    accountId = accAbc.id,
                    merchant = "京东自营",
                    occurredAtMs = clock.nowMillis() - 60_000L,
                    source = TransactionSource.OCR,
                    origin = "payment_auto:${PaymentApps.JD}",
                ),
            )
            val cardsBeforeJdRef = feedback.cards.size
            processor.processBankNotification(
                bankNotify(
                    5_000L, "jd-ref-r01", pkg = PaymentApps.JD, bankId = "notify_jd", bankName = "京东",
                    channelKey = "jd", cardTail = "4321", merchant = "京东自营",
                    rawBody = "京东退款50.00元已原路退回尾号4321", isRefund = true,
                ),
            )
            feedback.cards shouldHaveSize (cardsBeforeJdRef + 1)
            feedback.cards.last().onRequestFullEdit(null)
            val req5 = sheetHost.open(prefill = consumeLatestPrefill())
            overlayEnabled.set(false)

            clock.advanceMs(1_000L)
            processor.processBankNotification(
                bankNotify(
                    5_000L, "abc-ref-r01-1", pkg = "com.android.bankabc", bankId = "bank_abc", bankName = "中国农业银行",
                    channelKey = "abc", cardTail = "4321", merchant = "农行退款",
                    rawBody = "您尾号4321退货入账50.00元，余额1500.00元", isRefund = true,
                ),
            )
            clock.advanceMs(40_000L)
            processor.processBankNotification(
                bankNotify(
                    5_000L, "abc-ref-r01-2", pkg = "com.android.bankabc", bankId = "bank_abc", bankName = "中国农业银行",
                    channelKey = "abc", cardTail = "4321", merchant = "农行退款",
                    rawBody = "您尾号4321退货入账50.00元，余额1550.00元", isRefund = true,
                ),
            )

            val ctrl5 = sheetHost.acquireController(req5, mainUiState(), clock.zoneId(), clock.nowMillis())
            val ready5 = ctrl5.prepareSubmit(
                selectedRefundOrig = origExp2,
                effectiveLedgerTxs = transactions.values.toList(),
                categoriesById = mainUiState().categoriesById,
            ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val saved5 = handoff.commitFullEditSave(ready5.draft, ready5.fullEditSave.shouldNotBeNull()) { true }
                .shouldNotBeNull()
            sheetHost.completeSave(ctrl5, Result.success(saved5), keepOpen = false, privacyMask = false)
            txRepo.getLinkedRefunds(origExp2.id) shouldHaveSize 1
            txRepo.sumLinkedRefunds(origExp2.id) shouldBe 5_000L
            txRepo.getLinkedRefunds(origExp1.id) shouldHaveSize 1
            txRepo.sumLinkedRefunds(origExp1.id) shouldBe 5_000L

            // A 3rd ¥50.00 refund when both orders are already fully refunded MUST NOT exceed either refund cap!
            clock.advanceMs(10_000L)
            processor.processBankNotification(
                bankNotify(
                    5_000L, "abc-ref-r01-3", pkg = "com.android.bankabc", bankId = "bank_abc", bankName = "中国农业银行",
                    channelKey = "abc", cardTail = "4321", merchant = "农行退款",
                    rawBody = "您尾号4321退货入账50.00元，余额1600.00元", isRefund = true,
                ),
            )
            txRepo.getLinkedRefunds(origExp1.id) shouldHaveSize 1
            txRepo.getLinkedRefunds(origExp2.id) shouldHaveSize 1
            (txRepo.sumLinkedRefunds(origExp1.id) + txRepo.sumLinkedRefunds(origExp2.id)) shouldBe 10_000L

            // 6. Direct Layer-2 absorption guard check: calling absorbFullEditFollowUp on an already bank-confirmed tx
            //    with a 2nd distinct bank notification MUST return null and MUST NOT remember its eventKey!
            val rejectedSecondBank = pipeline.absorbFullEditFollowUp(
                savedTxId = saved2.id,
                context = ready2.fullEditSave.shouldNotBeNull().context,
                capture = bankNotify(3200L, "icbc-direct-reject", pkg = "com.icbc", bankId = "bank_icbc", bankName = "中国工商银行", channelKey = "icbc", cardTail = "5678").toCapture(clock.nowMillis()),
                bill = bankNotify(3200L, "icbc-direct-reject", pkg = "com.icbc", bankId = "bank_icbc", bankName = "中国工商银行", channelKey = "icbc", cardTail = "5678").toParsedBill(),
                eventKey = "icbc-direct-reject",
            )
            (rejectedSecondBank == null).shouldBeTrue()
            captureEvents.containsKey("icbc-direct-reject").shouldBeFalse()
        }

    @Test
    fun `R06 cancelling or replacing full edit after relock or 120s expiry finalizes original task once while preserving save and rotation`() =
        withWorld {
            // 1. SCREEN_OFF while EDITING -> unlock -> USER_CANCEL -> original task 11 MUST reach terminal DISMISSED once!
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(11), ocrTask(11L, "wx-r06-screenoff")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefill11 = consumeLatestPrefill()
            val req11 = sheetHost.open(prefill = prefill11)

            handoff.onAppRelocked(includeHandingOff = true)
            dedup.activePendingCount() shouldBe 0
            // Task 11 is NOT terminal yet because the user's sheet is still open after unlock!
            tasks.terminals.none { it.first == 11L }.shouldBeTrue()

            // User unlocks and taps Cancel -> task 11 MUST transition to terminal DISMISSED (and remember wx eventKey)
            sheetHost.dismiss(expectedKey = req11.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()
            awaitCondition { tasks.terminals.any { it.first == 11L && it.second == RecognitionTaskStatus.DISMISSED } }
            tasks.terminals.count { it.first == 11L } shouldBe 1
            captureEvents.containsKey("wx-r06-screenoff").shouldBeTrue()

            // Idempotency: calling onSheetCancelled a second time MUST NOT double-terminate task 11
            handoff.onSheetCancelled(prefill11.captureHandoff.shouldNotBeNull(), wasSaving = false)
            tasks.terminals.count { it.first == 11L } shouldBe 1

            // 2. BACKGROUND_TIMEOUT while EDITING -> unlock -> USER_CANCEL -> original task 12 reaches DISMISSED!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(2100L, "星巴克"))
            processor.processPrepared(byteArrayOf(12), ocrTask(12L, "wx-r06-bg")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val req12 = sheetHost.open(prefill = consumeLatestPrefill())

            handoff.onAppRelocked(includeHandingOff = false)
            dedup.activePendingCount() shouldBe 0
            sheetHost.dismiss(expectedKey = req12.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()
            awaitCondition { tasks.terminals.any { it.first == 12L && it.second == RecognitionTaskStatus.DISMISSED } }
            tasks.terminals.count { it.first == 12L } shouldBe 1

            // 3. 120s FULL_EDIT_TTL_MS expiry -> later USER_CANCEL -> original task 13 reaches DISMISSED!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(1800L, "便利店"))
            processor.processPrepared(byteArrayOf(13), ocrTask(13L, "wx-r06-ttl")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val req13 = sheetHost.open(prefill = consumeLatestPrefill())

            clock.advanceMs(PendingOverlayDedupCoordinator.FULL_EDIT_TTL_MS)
            handoff.sweepExpired() shouldHaveSize 1
            dedup.activePendingCount() shouldBe 0
            tasks.terminals.none { it.first == 13L }.shouldBeTrue()

            sheetHost.dismiss(expectedKey = req13.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()
            awaitCondition { tasks.terminals.any { it.first == 13L && it.second == RecognitionTaskStatus.DISMISSED } }
            tasks.terminals.count { it.first == 13L } shouldBe 1

            // 4. SCREEN_OFF while EDITING -> unlock -> replaced by opening a new manual sheet -> task 14 reaches DISMISSED!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(2400L, "麦当劳"))
            processor.processPrepared(byteArrayOf(14), ocrTask(14L, "wx-r06-replace")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            sheetHost.open(prefill = consumeLatestPrefill())

            handoff.onAppRelocked(includeHandingOff = true)
            // User opens a plain new manual sheet, displacing the open full-edit sheet
            val replacementReq = sheetHost.open()
            awaitCondition { tasks.terminals.any { it.first == 14L && it.second == RecognitionTaskStatus.DISMISSED } }
            tasks.terminals.count { it.first == 14L } shouldBe 1
            sheetHost.dismiss(expectedKey = replacementReq.key, reason = AddSheetDismissReason.USER_CANCEL)

            // 5. SCREEN_OFF while EDITING -> unlock -> user SAVES -> task 15 reaches SUCCEEDED (NOT DISMISSED)
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(3300L, "喜茶"))
            processor.processPrepared(byteArrayOf(15), ocrTask(15L, "wx-r06-save")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefill15 = consumeLatestPrefill()
            val req15 = sheetHost.open(prefill = prefill15)

            handoff.onAppRelocked(includeHandingOff = true)
            val ctrl15 = sheetHost.acquireController(req15, mainUiState(), clock.zoneId(), clock.nowMillis())
            val ready15 = ctrl15.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val saved15 = handoff.commitFullEditSave(ready15.draft, ready15.fullEditSave.shouldNotBeNull()) { true }
                .shouldNotBeNull()
            sheetHost.completeSave(ctrl15, Result.success(saved15), keepOpen = false, privacyMask = false).shouldBeTrue()
            tasks.terminals.single { it.first == 15L }.second shouldBe RecognitionTaskStatus.SUCCEEDED
            // Stale cancel after save must remain a no-op
            handoff.onSheetCancelled(prefill15.captureHandoff.shouldNotBeNull(), wasSaving = false)
            tasks.terminals.count { it.first == 15L } shouldBe 1

            // 6. Rotation Frame-1 LOADING_MASK never kills active EDITING reservation or task 16
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(1600L, "蜜雪冰城"))
            processor.processPrepared(byteArrayOf(16), ocrTask(16L, "wx-r06-rot")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefill16 = consumeLatestPrefill()
            val tok16 = prefill16.captureHandoff.shouldNotBeNull().dedupToken
            val req16 = sheetHost.open(prefill = prefill16)

            resolveHandoffAppLocked(AppLockUiGate.LOADING_MASK)?.let(handoff::onAppLockedChanged)
            dedup.phaseOf(tok16) shouldBe PendingEntryPhase.EDITING
            tasks.terminals.none { it.first == 16L }.shouldBeTrue()

            sheetHost.dismiss(expectedKey = req16.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()
            awaitCondition { tasks.terminals.any { it.first == 16L && it.second == RecognitionTaskStatus.DISMISSED } }
        }

    @Test
    fun `R06 cancelling full edit after relock or 120s expiry deletes ephemeral screenshot file on disk`() =
        withWorld {
            val tempDir = Files.createTempDirectory("r06_task_images").toFile()
            try {
                val imageStorage = FileTaskImageStorage(tempDir)
                val diskTerminals = CopyOnWriteArrayList<Pair<Long, RecognitionTaskStatus>>()
                val diskTaskPort = object : RecognitionTaskPort {
                    override suspend fun create(
                        source: Source, origin: String, allowIncome: Boolean, paymentIdentity: String?, livePaymentAtMs: Long?,
                    ): Long = 900L
                    override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean = imageStorage.write(taskId, jpegBytes)
                    override suspend fun markRecognizing(taskId: Long) = Unit
                    override suspend fun markPendingOverlay(taskId: Long, message: String) = Unit
                    override suspend fun markTerminal(
                        taskId: Long, status: RecognitionTaskStatus, message: String, transactionId: Long?, decisionJson: String?,
                    ) {
                        diskTerminals += taskId to status
                        imageStorage.delete(taskId)
                    }
                    override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = emptyList()
                    override suspend fun readImage(taskId: Long): ByteArray? = imageStorage.read(taskId)
                    override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = Unit
                }

                val localDedup = PendingOverlayDedupCoordinator()
                val tokens = CopyOnWriteArrayList<Long>()
                val diskHandoff = FullEditHandoffCoordinator(
                    pendingOverlayDedup = localDedup,
                    runtimeScope = scope,
                    ledgerProvider = { pipeline },
                    tasksProvider = { diskTaskPort },
                    commitFullEdit = { draft, ctx -> pipeline.commitFullEditHandoff(draft, ctx) },
                    absorbFollowUp = { txId, ctx, cap, bill, key -> pipeline.absorbFullEditFollowUp(txId, ctx, cap, bill, key) },
                    launchFullEditActivity = { tok -> tokens += tok; true },
                    replayFollowUp = { _, _, _ -> },
                    nowMs = clock::nowMillis,
                    zoneId = clock::zoneId,
                )
                val localSheetHost = AddSheetHostCoordinator(
                    onRequestOpened = { req -> req.prefill?.captureHandoff?.let(diskHandoff::onSheetOpened) },
                    onRequestCancelled = { req, wasSaving -> req.prefill?.captureHandoff?.let { diskHandoff.onSheetCancelled(it, wasSaving) } },
                    onRequestAbandoned = { req, wasSaving -> req.prefill?.captureHandoff?.let { diskHandoff.onSheetAbandoned(it, wasSaving) } },
                )

                val cand1 = pipeline.prepareCandidate(
                    capture = com.evenau25.qingjian.core.Capture(Source.OCR, "payment_auto:${PaymentApps.WECHAT}", "支付成功\n瑞幸\n¥28.50", clock.nowMillis()),
                    bill = ocrResult(2850L, "瑞幸").bill!!,
                    eventKey = "r06-disk-1",
                    requireReview = false,
                ).shouldBeInstanceOf<com.evenau25.qingjian.domain.port.CapturePrepOutcome.Ready>().candidate

                // Stage task 91 image on disk -> start full edit -> open -> SCREEN_OFF -> cancel -> image file deleted!
                imageStorage.write(91L, byteArrayOf(1, 2, 3, 4)).shouldBeTrue()
                imageStorage.exists(91L).shouldBeTrue()
                diskHandoff.startStandaloneHandoff(cand1, null, taskId = 91L, decisionMeta = "{}").shouldBeTrue()
                val p91 = diskHandoff.consumePrefill(tokens.last()).shouldNotBeNull()
                val r91 = localSheetHost.open(prefill = p91)

                diskHandoff.onAppRelocked(includeHandingOff = true)
                imageStorage.exists(91L).shouldBeTrue() // Still open in UI, not deleted yet

                localSheetHost.dismiss(expectedKey = r91.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()
                awaitCondition { !imageStorage.exists(91L) && diskTerminals.any { it.first == 91L && it.second == RecognitionTaskStatus.DISMISSED } }
                imageStorage.exists(91L).shouldBeFalse()
            } finally {
                tempDir.deleteRecursively()
            }
        }
}
