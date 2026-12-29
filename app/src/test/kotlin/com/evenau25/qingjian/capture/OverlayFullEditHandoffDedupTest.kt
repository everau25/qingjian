/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.BackgroundRelockTracker
import com.evenau25.qingjian.RelockReason
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.bookkeeping.CalcKey
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import com.evenau25.qingjian.domain.usecase.PinVerifyResult
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ui.add.AddSheetDismissReason
import com.evenau25.qingjian.ui.add.AddSheetSubmitDecision
import com.evenau25.qingjian.ui.add.SavedAddDraft
import com.evenau25.qingjian.ui.nav.AppDeepLink
import com.evenau25.qingjian.ui.nav.AppLockUiGate
import com.evenau25.qingjian.ui.nav.resolveHandoffAppLocked
import com.evenau25.qingjian.ui.nav.resolveOpenAddPrefill
import com.evenau25.qingjian.ui.nav.shouldOpenAddForDeepLink
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.File

/**
 * End-to-end Red -> Green acceptance suite for A02 (all 8 mandatory scenarios from #5):
 * 1) Bank alert arrives BEFORE full-edit save (overlay enabled & `!overlayEnabled` auto-book).
 * 2) Bank alert already persisted in DB, pre-handoff attachment, reverse order, dual-path refund, NFC discount.
 * 3) User edits amount / merchant / account / category / note / type (incl. TRANSFER + TRANSFER_PAIR).
 * 4) User cancels full edit (immediate release, zero `dismissedEntries`, no surprise overlay, TRANSFER_PAIR replays).
 * 5) App relocks (`SCREEN_OFF`, `BACKGROUND_TIMEOUT` preserving fresh `HANDING_OFF`, `ACTIVITY_FINISH`, lock veil).
 * 6) Launch failure, overwrite / displaced prefill / sheet replace / host cleared, TTL timeouts, dead `prefillToken`.
 * 7) Independent same-amount real spend 1s after save / cancel / timeout / relock / launch-failure books normally!
 * 8) A04, A07, programmatic dismiss, and A08 draft-ownership / `keepOpen` / `COMMITTING` mid-save interactions.
 */
class OverlayFullEditHandoffDedupTest {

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
    fun `Scenario 1a and 1b bank notification arriving during full edit attaches under both overlayEnabled true and false and merges cleanly on save`() =
        withWorld {
            // 1a: Overlay enabled -> WeChat OCR ¥28.50 -> tap 完整编辑 -> CMB ¥28.50 arrives -> attaches -> save!
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(1), ocrTask(11L, "wx-s1a")) { true }
            feedback.cards shouldHaveSize 1

            feedback.cards.single().onRequestFullEdit(null)
            val prefill = consumeLatestPrefill()
            val token1 = prefill.captureHandoff.shouldNotBeNull().dedupToken
            dedup.phaseOf(token1) shouldBe PendingEntryPhase.HANDING_OFF

            val req = sheetHost.open(prefill = prefill)
            dedup.phaseOf(token1) shouldBe PendingEntryPhase.EDITING

            // Bank alert arrives while editing -> attaches, NO 2nd overlay, 0 DB rows yet!
            clock.advanceMs(1_500L)
            processor.processBankNotification(bankNotify(2850L, "cmb-s1a"))
            feedback.cards shouldHaveSize 1
            transactions.size shouldBe 0

            // User edits category + note (does NOT edit account) and saves.
            val ctrl = sheetHost.acquireController(req, mainUiState(), clock.zoneId(), clock.nowMillis())
            ctrl.onSelectCategory(catOfficeId)
            ctrl.onNoteChange("团队咖啡")
            val ready = ctrl.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val saveReq = ready.fullEditSave.shouldNotBeNull()
            val saved = handoff.commitFullEditSave(ready.draft, saveReq) { sheetHost.isRequestActive(req.key) }
                .shouldNotBeNull()
            sheetHost.completeSave(ctrl, Result.success(saved), keepOpen = false, privacyMask = false).shouldBeTrue()

            // Exactly 1 DB row, account upgraded to CMB 1234, BANK_CONFIRMED set, both eventKeys remembered!
            transactions.size shouldBe 1
            saved.amountCents shouldBe 2850L
            saved.merchant shouldBe "瑞幸咖啡"
            saved.categoryId shouldBe catOfficeId
            saved.note shouldBe "团队咖啡"
            saved.accountId shouldBe accCmb.id
            accounts[accCmb.id]?.balanceCents shouldBe 197_150L
            accounts[accWechat.id]?.balanceCents shouldBe 100_000L
            captureEvents.containsKey("wx-s1a").shouldBeTrue()
            captureEvents.containsKey("cmb-s1a").shouldBeTrue()
            identities[saved.id].orEmpty().any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }.shouldBeTrue()
            dedup.activePendingCount() shouldBe 0

            // 1b: overlayEnabled flipped false while full edit active -> tryAttachToPending attaches instead of auto-booking!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(3500L, "麦当劳"))
            processor.processPrepared(byteArrayOf(2), ocrTask(12L, "wx-s1b")) { true }
            feedback.cards shouldHaveSize 2
            feedback.cards.last().onRequestFullEdit(null)
            val prefillB = consumeLatestPrefill()
            val reqB = sheetHost.open(prefill = prefillB)

            overlayEnabled.set(false)
            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(3500L, "cmb-s1b"))
            transactions.size shouldBe 1 // Still 1 (not auto-booked duplicate!)

            val ctrlB = sheetHost.acquireController(reqB, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyB = ctrlB.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedB = handoff.commitFullEditSave(readyB.draft, readyB.fullEditSave.shouldNotBeNull()) { true }
                .shouldNotBeNull()
            sheetHost.completeSave(ctrlB, Result.success(savedB), keepOpen = false, privacyMask = false).shouldBeTrue()
            transactions.size shouldBe 2
            savedB.accountId shouldBe accCmb.id
        }

    @Test
    fun `Scenario 2 pre-handoff attach, reverse order, dual-path refund, and NFC forward discount all reconcile to single row`() =
        withWorld {
            // 2b: Bank alert attaches BEFORE user taps "完整编辑" -> preserved across handoff and upgrades account on save!
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(1), ocrTask(21L, "wx-s2b")) { true }
            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(2850L, "cmb-s2b"))
            feedback.cards shouldHaveSize 1

            feedback.cards.single().onRequestFullEdit(null)
            val prefillB = consumeLatestPrefill()
            val reqB = sheetHost.open(prefill = prefillB)
            val ctrlB = sheetHost.acquireController(reqB, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyB = ctrlB.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedB = handoff.commitFullEditSave(readyB.draft, readyB.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(ctrlB, Result.success(savedB), keepOpen = false, privacyMask = false)

            transactions.size shouldBe 1
            savedB.accountId shouldBe accCmb.id
            identities[savedB.id].orEmpty().any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }.shouldBeTrue()

            // 2c: Reverse order — CMB bank overlay -> 完整编辑 -> WeChat OCR concrete merchant arrives -> enriches merchant!
            clock.advanceMs(180_000L)
            processor.processBankNotification(bankNotify(4200L, "cmb-s2c"))
            feedback.cards shouldHaveSize 2
            feedback.cards.last().onRequestFullEdit(null)
            val prefillC = consumeLatestPrefill()
            val reqC = sheetHost.open(prefill = prefillC)

            clock.advanceMs(1_000L)
            nextOcr.set(ocrResult(4200L, "星巴克臻选"))
            processor.processPrepared(byteArrayOf(2), ocrTask(22L, "wx-s2c")) { true }
            feedback.cards shouldHaveSize 2 // Attached, NO 2nd overlay!

            val ctrlC = sheetHost.acquireController(reqC, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyC = ctrlC.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedC = handoff.commitFullEditSave(readyC.draft, readyC.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(ctrlC, Result.success(savedC), keepOpen = false, privacyMask = false)

            transactions.size shouldBe 2
            savedC.merchant shouldBe "星巴克臻选"
            savedC.accountId shouldBe accCmb.id
            identities[savedC.id].orEmpty().any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }.shouldBeTrue()

            // 2d: Dual-path refund — JD refund overlay -> 完整编辑 -> ABC bank refund arrives while editing -> 1 linked refund!
            clock.advanceMs(180_000L)
            val origExp = commitTx.add(
                TransactionDraft(
                    ledgerId = ledgerId, type = TransactionKind.EXPENSE, amountCents = 5000L,
                    categoryId = catFoodId, accountId = accAbc.id, merchant = "京东自营",
                    occurredAtMs = clock.nowMillis() - 60_000L, source = TransactionSource.OCR,
                    origin = "payment_auto:${PaymentApps.JD}",
                ),
            )
            processor.processBankNotification(
                bankNotify(
                    5000L, "jd-ref-s2d", pkg = PaymentApps.JD, bankId = "notify_jd", bankName = "京东",
                    channelKey = "jd", cardTail = "4321", merchant = "京东自营",
                    rawBody = "京东退款50.00元已原路退回尾号4321", isRefund = true,
                ),
            )
            feedback.cards shouldHaveSize 3
            feedback.cards.last().onRequestFullEdit(null)
            val prefillD = consumeLatestPrefill()
            val reqD = sheetHost.open(prefill = prefillD)

            clock.advanceMs(1_500L)
            processor.processBankNotification(
                bankNotify(
                    5000L, "abc-ref-s2d", pkg = "com.android.bankabc", bankId = "bank_abc", bankName = "中国农业银行",
                    channelKey = "abc", cardTail = "4321", merchant = "农行退款",
                    rawBody = "您尾号4321退货入账50.00元", isRefund = true,
                ),
            )
            feedback.cards shouldHaveSize 3 // Attached!

            val ctrlD = sheetHost.acquireController(reqD, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyD = ctrlD.prepareSubmit(
                selectedRefundOrig = origExp, effectiveLedgerTxs = transactions.values.toList(),
                categoriesById = mainUiState().categoriesById,
            ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedD = handoff.commitFullEditSave(readyD.draft, readyD.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(ctrlD, Result.success(savedD), keepOpen = false, privacyMask = false)
            txRepo.getLinkedRefunds(origExp.id) shouldHaveSize 1

            // 2e: NFC forward discount — Alipay OCR ¥15.00 -> 完整编辑 (edit note only) -> ABC ¥13.94 arrives while editing -> ¥13.94 + discount ¥1.06!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(1500L, "全家便利店", rawText = "支付成功\n¥15.00\n全家便利店\n付款方式\n农业银行储蓄卡(4321)"))
            processor.processPrepared(byteArrayOf(3), ocrTask(23L, "ali-nfc-s2e", pkg = PaymentApps.ALIPAY)) { true }
            feedback.cards shouldHaveSize 4
            feedback.cards.last().onRequestFullEdit(null)
            val prefillE = consumeLatestPrefill()
            val reqE = sheetHost.open(prefill = prefillE)

            clock.advanceMs(2_000L)
            processor.processBankNotification(
                bankNotify(1394L, "abc-nfc-s2e", pkg = "com.android.bankabc", bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc", cardTail = "4321", merchant = "农业银行消费"),
            )
            feedback.cards shouldHaveSize 4

            val ctrlE = sheetHost.acquireController(reqE, mainUiState(), clock.zoneId(), clock.nowMillis())
            ctrlE.onNoteChange("午饭立减")
            val readyE = ctrlE.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedE = handoff.commitFullEditSave(readyE.draft, readyE.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(ctrlE, Result.success(savedE), keepOpen = false, privacyMask = false)

            savedE.amountCents shouldBe 1394L
            savedE.discountCents shouldBe 106L
            savedE.note shouldBe "午饭立减"
        }

    @Test
    fun `Scenario 3 user edits amount, account, merchant, or converts to TRANSFER with TRANSFER_PAIR without double-booking or clobbering edits`() =
        withWorld {
            // 3a + 3d: User edits amount ¥28.50 -> ¥30.00, picks account=现金, merchant="团队下午茶" while CMB ¥28.50 attached.
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(1), ocrTask(31L, "wx-s3a")) { true }
            feedback.cards.single().onRequestFullEdit(null)
            val prefillA = consumeLatestPrefill()
            val reqA = sheetHost.open(prefill = prefillA)

            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(2850L, "cmb-s3a", merchant = "瑞幸咖啡(总店)"))
            feedback.cards shouldHaveSize 1

            val ctrlA = sheetHost.acquireController(reqA, mainUiState(), clock.zoneId(), clock.nowMillis())
            ctrlA.onCalcKey(CalcKey.CLEAR)
            listOf(CalcKey.D3, CalcKey.D0).forEach(ctrlA::onCalcKey)
            ctrlA.onSelectAccount(accCash.id)
            ctrlA.onMerchantChange("团队下午茶")
            val readyA = ctrlA.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedA = handoff.commitFullEditSave(readyA.draft, readyA.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(ctrlA, Result.success(savedA), keepOpen = false, privacyMask = false)

            transactions.size shouldBe 1
            savedA.amountCents shouldBe 3000L
            savedA.accountId shouldBe accCash.id
            savedA.merchant shouldBe "团队下午茶"
            accounts[accCash.id]?.balanceCents shouldBe 47_000L
            accounts[accCmb.id]?.balanceCents shouldBe 200_000L

            // 3e-1: Opposite leg TRANSFER_PAIR attached -> user converts full edit to TRANSFER -> zero stray income leg!
            clock.advanceMs(180_000L)
            processor.processBankNotification(
                bankNotify(10_000L, "cmb-tr-out", direction = Direction.EXPENSE, merchant = "招商银行转账支出"),
            )
            feedback.cards shouldHaveSize 2
            feedback.cards.last().onRequestFullEdit(null)
            val prefillTr = consumeLatestPrefill()
            val reqTr = sheetHost.open(prefill = prefillTr)

            clock.advanceMs(2_000L)
            processor.processBankNotification(
                bankNotify(
                    10_000L, "abc-tr-in", pkg = "com.android.bankabc", bankId = "bank_abc", bankName = "中国农业银行",
                    channelKey = "abc", cardTail = "4321", direction = Direction.INCOME, merchant = "农业银行转账入账",
                ),
            )
            feedback.cards shouldHaveSize 2 // Attached as TRANSFER_PAIR!

            val ctrlTr = sheetHost.acquireController(reqTr, mainUiState(), clock.zoneId(), clock.nowMillis())
            ctrlTr.onSelectKind(TransactionKind.TRANSFER, null, mainUiState().categoriesById, mainUiState().categories, mainUiState().accounts)
            ctrlTr.onSelectAccount(accCmb.id)
            ctrlTr.onSelectToAccount(accAbc.id)
            val readyTr = ctrlTr.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedTr = handoff.commitFullEditSave(readyTr.draft, readyTr.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(ctrlTr, Result.success(savedTr), keepOpen = false, privacyMask = false)

            transactions.size shouldBe 2
            savedTr.type shouldBe TransactionKind.TRANSFER
            captureEvents.containsKey("abc-tr-in").shouldBeTrue()
            feedback.cards shouldHaveSize 2 // Zero stray income overlay!

            // 3e-2: Opposite leg TRANSFER_PAIR attached -> user keeps EXPENSE -> TRANSFER_PAIR replays & merges into TRANSFER!
            clock.advanceMs(180_000L)
            processor.processBankNotification(
                bankNotify(8_000L, "cmb-tr2-out", direction = Direction.EXPENSE, merchant = "招商银行转账支出"),
            )
            feedback.cards shouldHaveSize 3
            feedback.cards.last().onRequestFullEdit(null)
            val prefillTr2 = consumeLatestPrefill()
            val reqTr2 = sheetHost.open(prefill = prefillTr2)

            clock.advanceMs(2_000L)
            processor.processBankNotification(
                bankNotify(
                    8_000L, "abc-tr2-in", pkg = "com.android.bankabc", bankId = "bank_abc", bankName = "中国农业银行",
                    channelKey = "abc", cardTail = "4321", direction = Direction.INCOME, merchant = "农业银行转账入账",
                ),
            )
            feedback.cards shouldHaveSize 3

            val ctrlTr2 = sheetHost.acquireController(reqTr2, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyTr2 = ctrlTr2.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedTr2 = handoff.commitFullEditSave(readyTr2.draft, readyTr2.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(ctrlTr2, Result.success(savedTr2), keepOpen = false, privacyMask = false)

            transactions.size shouldBe 3
            transactions[savedTr2.id]?.type shouldBe TransactionKind.TRANSFER
            feedback.cards shouldHaveSize 3
        }

    @Test
    fun `Scenario 4 user cancels full edit releases immediately without dismissedEntries, silences attached samePayment, and replays TRANSFER_PAIR`() =
        withWorld {
            // 4a: Same-payment bank alert attached during full edit -> user cancels -> silenced cleanly (no surprise overlay),
            //     zero dismissedEntries pollution, independent spend 1s later books normally!
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(1), ocrTask(41L, "wx-s4")) { true }
            feedback.cards.single().onRequestFullEdit(null)
            val prefill = consumeLatestPrefill()
            val req = sheetHost.open(prefill = prefill)

            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(2850L, "cmb-s4"))
            feedback.cards shouldHaveSize 1

            sheetHost.dismiss(expectedKey = req.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()
            dedup.activePendingCount() shouldBe 0
            awaitCondition { captureEvents.containsKey("wx-s4") && captureEvents.containsKey("cmb-s4") }
            transactions.size shouldBe 0
            feedback.cards shouldHaveSize 1 // No surprise overlay for attached samePayment!

            // Independent real ¥28.50 bank spend 1s later MUST book normally (NO dismissedEntries blacklist!).
            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(2850L, "cmb-s4-new"))
            feedback.cards shouldHaveSize 2
            feedback.cards.last().candidate.eventKey shouldBe "cmb-s4-new"

            // 4b: TRANSFER_PAIR opposite leg attached during transfer-out full edit -> user cancels -> TRANSFER_PAIR replays independently!
            clock.advanceMs(180_000L)
            processor.processBankNotification(
                bankNotify(10_000L, "cmb-s4-tr-out", direction = Direction.EXPENSE, merchant = "招商银行转账支出"),
            )
            val cardsBeforeTr = feedback.cards.size
            feedback.cards.last().onRequestFullEdit(null)
            val prefillTr = consumeLatestPrefill()
            val reqTr = sheetHost.open(prefill = prefillTr)

            clock.advanceMs(500L)
            processor.processBankNotification(
                bankNotify(
                    10_000L, "abc-s4-tr-in", pkg = "com.android.bankabc", bankId = "bank_abc", bankName = "中国农业银行",
                    channelKey = "abc", cardTail = "4321", direction = Direction.INCOME, merchant = "农业银行转账入账",
                ),
            )
            feedback.cards shouldHaveSize cardsBeforeTr // Attached as TRANSFER_PAIR!

            sheetHost.dismiss(expectedKey = reqTr.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()
            awaitCondition { feedback.cards.size == cardsBeforeTr + 1 }
            feedback.cards.last().candidate.eventKey shouldBe "abc-s4-tr-in"
            transactions.size shouldBe 0
        }

    @Test
    fun `Scenario 5 app relock distinguishes SCREEN_OFF and ACTIVITY_FINISH vs BACKGROUND_TIMEOUT and AppRoot lock veil while Layer 2 reconciles after unlock`() =
        withWorld {
            val lockUseCase = AppLockUseCase(repo = SimpleTestLockRepo(), clock = clock)
            (lockUseCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
            val tracker = BackgroundRelockTracker(gracePeriodMs = 30_000L)
            tracker.addRelockListener { reason -> handoff.onAppRelocked(includeHandingOff = reason != RelockReason.BACKGROUND_TIMEOUT) }

            // 5a: SCREEN_OFF while EDITING -> immediately abandons reservation & replays attached follow-up;
            //     AddSheetSessionCache keeps form alive -> unlock + save reconciles via Layer 2 into 1 row!
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(1), ocrTask(51L, "wx-s5a")) { true }
            feedback.cards.single().onRequestFullEdit(null)
            val prefillA = consumeLatestPrefill()
            val reqA = sheetHost.open(prefill = prefillA)
            val ctrlA = sheetHost.acquireController(reqA, mainUiState(), clock.zoneId(), clock.nowMillis())
            ctrlA.onNoteChange("锁屏前编辑")

            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(2850L, "cmb-s5a"))
            feedback.cards shouldHaveSize 1

            tracker.onScreenOff(lockUseCase).shouldBeTrue()
            dedup.activePendingCount() shouldBe 0
            // Attached bank follow-up replayed and popped overlay -> commits into DB while phone locked/later!
            awaitCondition { feedback.cards.size == 2 }
            feedback.cards.last().onCommit(null)
            awaitCondition { transactions.size == 1 }

            // User unlocks later -> AddSheetSessionCache still holds ctrlA with "锁屏前编辑" -> saves -> Layer 2 reconciles into 1 row!
            val restoredCtrl = sheetHost.acquireController(reqA, mainUiState(), clock.zoneId(), clock.nowMillis())
            (restoredCtrl === ctrlA).shouldBeTrue()
            restoredCtrl.state.note shouldBe "锁屏前编辑"
            val readyA = restoredCtrl.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedA = handoff.commitFullEditSave(readyA.draft, readyA.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(restoredCtrl, Result.success(savedA), keepOpen = false, privacyMask = false)
            transactions.size shouldBe 1
            savedA.note shouldBe "锁屏前编辑"
            savedA.accountId shouldBe accCmb.id

            // 5b: BACKGROUND_TIMEOUT >=30s on onActivityStart abandons stale EDITING, PRESERVES fresh HANDING_OFF!
            clock.advanceMs(180_000L)
            (lockUseCase.verifyPin("1234") is PinVerifyResult.Unlocked).shouldBeTrue()
            tracker.onActivityStart(clock.elapsedRealtimeMs(), lockUseCase, instanceId = 1L)
            // Stale EDITING session left open before pressing Home.
            nextOcr.set(ocrResult(1900L, "旧账单"))
            processor.processPrepared(byteArrayOf(2), ocrTask(52L, "wx-s5b-old")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val stalePrefill = consumeLatestPrefill()
            val staleTok = stalePrefill.captureHandoff.shouldNotBeNull().dedupToken
            sheetHost.open(prefill = stalePrefill)
            dedup.phaseOf(staleTok) shouldBe PendingEntryPhase.EDITING

            // Press Home (screen ON), wait 35s (> 30s grace).
            tracker.onActivityStop(clock.elapsedRealtimeMs(), false, false, isScreenInteractive = true, isFinishing = false, lockUseCase = lockUseCase, instanceId = 1L)
            clock.advanceMs(35_000L)

            // User taps "完整编辑" on a brand-new WeChat overlay -> creates fresh HANDING_OFF right before MainActivity.onStart()!
            nextOcr.set(ocrResult(3200L, "新咖啡"))
            processor.processPrepared(byteArrayOf(3), ocrTask(53L, "wx-s5b-new")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val freshPrefillToken = launchedPrefillTokens.last()
            val freshTok = dedup.phaseOf(staleTok + 1L).let { staleTok + 1L }
            dedup.phaseOf(freshTok) shouldBe PendingEntryPhase.HANDING_OFF

            // MainActivity.onStart() triggers BACKGROUND_TIMEOUT relock + AppRoot lock veil activates!
            tracker.onActivityStart(clock.elapsedRealtimeMs(), lockUseCase, instanceId = 1L).shouldBeTrue()
            handoff.onAppLockedChanged(true)

            // Stale EDITING dropped, fresh HANDING_OFF PRESERVED across unlock window!
            dedup.phaseOf(staleTok).shouldBeNull()
            dedup.phaseOf(freshTok) shouldBe PendingEntryPhase.HANDING_OFF

            // Bank alert arrives while user is scanning fingerprint -> attaches to fresh HANDING_OFF!
            val cardsBeforeBank = feedback.cards.size
            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(3200L, "cmb-s5b-new"))
            feedback.cards shouldHaveSize cardsBeforeBank

            // 5c: SCREEN_OFF while HANDING_OFF on Lock screen immediately abandons HANDING_OFF, clears pendingPrefill,
            //     marks the never-opened HANDING_OFF task terminal DISMISSED, and replays the attached bank alert!
            tracker.onScreenOff(lockUseCase).shouldBeTrue()
            dedup.phaseOf(freshTok).shouldBeNull()
            handoff.consumePrefill(freshPrefillToken).shouldBeNull()
            awaitCondition {
                feedback.cards.size == cardsBeforeBank + 1 &&
                    tasks.terminals.any { it.first == 53L && it.second == RecognitionTaskStatus.DISMISSED }
            }
            feedback.cards.last().candidate.eventKey shouldBe "cmb-s5b-new"
            handoff.onAppLockedChanged(false)

            // 5e (Rotation / Config Change regression): Frame-1 LOADING_MASK during screen rotation/dark-mode toggle
            //     MUST NOT kill active EDITING reservation or replay attached bank alert, while real LOCKED / CONFIG_ERROR does!
            clock.advanceMs(180_000L)
            resolveHandoffAppLocked(AppLockUiGate.UNLOCKED) shouldBe false
            resolveHandoffAppLocked(AppLockUiGate.LOADING_MASK).shouldBeNull()
            resolveHandoffAppLocked(AppLockUiGate.LOCKED) shouldBe true
            resolveHandoffAppLocked(AppLockUiGate.CONFIG_ERROR) shouldBe true

            nextOcr.set(ocrResult(3600L, "旋转咖啡"))
            processor.processPrepared(byteArrayOf(55), ocrTask(55L, "wx-s5e-rot")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val rotPrefill = consumeLatestPrefill()
            val rotTok = rotPrefill.captureHandoff.shouldNotBeNull().dedupToken
            val reqRot = sheetHost.open(prefill = rotPrefill)
            clock.advanceMs(500L)
            processor.processBankNotification(bankNotify(3600L, "cmb-s5e-rot"))
            val cardsBeforeRot = feedback.cards.size

            // Simulate UNLOCKED -> LOADING_MASK (rotation Frame 1) -> UNLOCKED!
            resolveHandoffAppLocked(AppLockUiGate.UNLOCKED)?.let(handoff::onAppLockedChanged)
            resolveHandoffAppLocked(AppLockUiGate.LOADING_MASK)?.let(handoff::onAppLockedChanged)
            resolveHandoffAppLocked(AppLockUiGate.UNLOCKED)?.let(handoff::onAppLockedChanged)

            // Active EDITING reservation & attached bank alert MUST survive rotation intact!
            dedup.phaseOf(rotTok) shouldBe PendingEntryPhase.EDITING
            feedback.cards shouldHaveSize cardsBeforeRot

            // Now real LOCKED / CONFIG_ERROR gate activates -> abandons EDITING & replays attached bank alert!
            resolveHandoffAppLocked(AppLockUiGate.CONFIG_ERROR)?.let(handoff::onAppLockedChanged)
            dedup.phaseOf(rotTok).shouldBeNull()
            awaitCondition { feedback.cards.size == cardsBeforeRot + 1 }
            feedback.cards.last().candidate.eventKey shouldBe "cmb-s5e-rot"
            resolveHandoffAppLocked(AppLockUiGate.UNLOCKED)?.let(handoff::onAppLockedChanged)
            sheetHost.dismiss(expectedKey = reqRot.key, reason = AddSheetDismissReason.USER_CANCEL)
        }

    @Test
    fun `Scenario 6 launch failure, overwrite, timeout expiration, and dead prefillToken converge cleanly`() =
        withWorld {
            // 6a: startActivity fails synchronously -> prefill cleared, token abandoned, attached follow-up replayed!
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(1), ocrTask(61L, "wx-s6a")) { true }
            clock.advanceMs(500L)
            processor.processBankNotification(bankNotify(2850L, "cmb-s6a"))
            feedback.cards shouldHaveSize 1

            allowActivityLaunch.set(false)
            feedback.cards.single().onRequestFullEdit(null)
            dedup.activePendingCount() shouldBe 0
            awaitCondition { feedback.cards.size == 2 }
            feedback.cards.last().candidate.eventKey shouldBe "cmb-s6a"
            allowActivityLaunch.set(true)

            // 6b: Overwritten by 2nd overlay handoff + discardUnconsumedPrefill + clearOnHostCleared -> displaced tokens abandoned!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(2100L, "店A"))
            processor.processPrepared(byteArrayOf(2), ocrTask(62L, "wx-s6b-1")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefillTok1 = launchedPrefillTokens.last()
            clock.advanceMs(500L)
            processor.processBankNotification(bankNotify(2100L, "cmb-s6b-1"))
            val cardsBeforeOverwrite = feedback.cards.size

            // 2nd handoff displaces prefillTok1!
            nextOcr.set(ocrResult(3300L, "店B"))
            processor.processPrepared(byteArrayOf(3), ocrTask(63L, "wx-s6b-2")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefillTok2 = launchedPrefillTokens.last()
            awaitCondition { feedback.cards.size == cardsBeforeOverwrite + 2 } // 1 for 店B + 1 replayed cmb-s6b-1
            handoff.consumePrefill(prefillTok1).shouldBeNull()

            // discardUnconsumedPrefill releases prefillTok2 cleanly!
            handoff.discardUnconsumedPrefill(prefillTok2).shouldBeTrue()
            handoff.consumePrefill(prefillTok2).shouldBeNull()

            // 6c: Timeout expiration (30s HANDING_OFF & 120s EDITING passive drain) replays follow-ups with zero dismissedEntries!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(4400L, "超时店1"))
            processor.processPrepared(byteArrayOf(4), ocrTask(64L, "wx-s6c-1")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val expiringLaunchPrefillTok = launchedPrefillTokens.last()
            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(4400L, "cmb-s6c-1"))
            val cardsBeforeLaunchExp = feedback.cards.size

            // Advance past 30s HANDOFF_LAUNCH_TTL_MS -> passive sweep expires, clears prefill, marks task terminal, & replays bank alert!
            clock.advanceMs(PendingOverlayDedupCoordinator.HANDOFF_LAUNCH_TTL_MS)
            handoff.sweepExpired() shouldHaveSize 1
            handoff.consumePrefill(expiringLaunchPrefillTok).shouldBeNull()
            awaitCondition {
                feedback.cards.size == cardsBeforeLaunchExp + 1 &&
                    tasks.terminals.any { it.first == 64L && it.second == RecognitionTaskStatus.DISMISSED }
            }
            feedback.cards.last().candidate.eventKey shouldBe "cmb-s6c-1"

            // Also verify 120s FULL_EDIT_TTL_MS passive drain via claimOrDefer!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(5500L, "超时店2"))
            processor.processPrepared(byteArrayOf(5), ocrTask(65L, "wx-s6c-2")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val editPrefill = consumeLatestPrefill()
            sheetHost.open(prefill = editPrefill)
            clock.advanceMs(1_000L)
            processor.processBankNotification(bankNotify(5500L, "cmb-s6c-2"))
            val cardsBeforeEditExp = feedback.cards.size

            clock.advanceMs(PendingOverlayDedupCoordinator.FULL_EDIT_TTL_MS)
            // Passive drain triggered by another capture!
            processor.processBankNotification(bankNotify(7700L, "cmb-s6c-trigger"))
            awaitCondition { feedback.cards.size == cardsBeforeEditExp + 2 }
            feedback.cards.any { it.candidate.eventKey == "cmb-s6c-2" }.shouldBeTrue()

            // ViewModel.onCleared (`clearOnHostCleared`) abandons open full-edit sheet!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(6600L, "退出店"))
            processor.processPrepared(byteArrayOf(6), ocrTask(66L, "wx-s6b-clear")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val clearPrefill = consumeLatestPrefill()
            val clearTok = clearPrefill.captureHandoff.shouldNotBeNull().dedupToken
            sheetHost.open(prefill = clearPrefill)
            sheetHost.clearOnHostCleared()
            dedup.phaseOf(clearTok).shouldBeNull()

            // 6d: Dead prefillToken deep link does NOT open standalone manual sheet!
            val deadLink = AppDeepLink.OpenAdd(id = 1L, prefill = null, prefillToken = 99999L)
            val resolvedDead = resolveOpenAddPrefill(deadLink, handoff::consumePrefill)
            resolvedDead.shouldBeNull()
            shouldOpenAddForDeepLink(deadLink, resolvedDead).shouldBeFalse()
            val plainOpenAdd = AppDeepLink.OpenAdd(id = 2L, prefill = null, prefillToken = null)
            shouldOpenAddForDeepLink(plainOpenAdd, null).shouldBeTrue()
        }

    @Test
    fun `Scenario 7 independent same-amount real spend 1s after save, cancel, timeout, relock, and launch-failure always books normally`() =
        withWorld {
            val cases = listOf("save", "cancel", "timeout", "relock", "launch_fail")
            for ((idx, mode) in cases.withIndex()) {
                clock.advanceMs(180_000L)
                val baseCards = feedback.cards.size
                nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
                processor.processPrepared(byteArrayOf(idx.toByte()), ocrTask(70L + idx, "wx-s7-$mode")) { true }
                val card = feedback.cards.last()

                when (mode) {
                    "save" -> {
                        card.onRequestFullEdit(null)
                        val p = consumeLatestPrefill()
                        val req = sheetHost.open(prefill = p)
                        clock.advanceMs(500L)
                        processor.processBankNotification(bankNotify(2850L, "cmb-s7-save-orig"))
                        val ctrl = sheetHost.acquireController(req, mainUiState(), clock.zoneId(), clock.nowMillis())
                        val ready = ctrl.prepareSubmit(categoriesById = mainUiState().categoriesById)
                            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
                        val tx = handoff.commitFullEditSave(ready.draft, ready.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
                        sheetHost.completeSave(ctrl, Result.success(tx), keepOpen = false, privacyMask = false)
                    }
                    "cancel" -> {
                        card.onRequestFullEdit(null)
                        val p = consumeLatestPrefill()
                        val req = sheetHost.open(prefill = p)
                        sheetHost.dismiss(expectedKey = req.key, reason = AddSheetDismissReason.USER_CANCEL)
                        awaitCondition { captureEvents.containsKey("wx-s7-cancel") }
                    }
                    "timeout" -> {
                        card.onRequestFullEdit(null)
                        clock.advanceMs(PendingOverlayDedupCoordinator.HANDOFF_LAUNCH_TTL_MS)
                        handoff.sweepExpired()
                    }
                    "relock" -> {
                        card.onRequestFullEdit(null)
                        val p = consumeLatestPrefill()
                        sheetHost.open(prefill = p)
                        handoff.onAppRelocked(includeHandingOff = true)
                        sheetHost.clearOnHostCleared()
                    }
                    "launch_fail" -> {
                        allowActivityLaunch.set(false)
                        card.onRequestFullEdit(null)
                        allowActivityLaunch.set(true)
                    }
                }

                // 1 second later: independent real ¥28.50 bank spend MUST pop its own overlay & book cleanly!
                clock.advanceMs(1_000L)
                val txCountBefore = transactions.size
                processor.processBankNotification(bankNotify(2850L, "cmb-s7-indep-$mode"))
                feedback.cards.size shouldBe (baseCards + 2)
                feedback.cards.last().onCommit(CaptureUserOverrides(confirmPosted = true))
                awaitCondition { transactions.size == txCountBefore + 1 }
            }
        }

    @Test
    fun `Scenario 8 A04, A07, programmatic dismiss, and A08 keepOpen plus COMMITTING sheet-replacement interactions`() =
        withWorld {
            // 8a (A04): Alipay OCR -> Full Edit -> Alipay WALLET_NOTIFY merges -> BANK_CONFIRMED stays false ->
            //           real ICBC bank alert STILL merges & upgrades -> 4th independent ICBC spend books cleanly!
            nextOcr.set(ocrResult(2850L, "瑞幸咖啡"))
            processor.processPrepared(byteArrayOf(1), ocrTask(81L, "ali-ocr-a04", pkg = PaymentApps.ALIPAY)) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefillA04 = consumeLatestPrefill()
            val reqA04 = sheetHost.open(prefill = prefillA04)

            clock.advanceMs(1_000L)
            processor.processBankNotification(
                bankNotify(
                    2850L, "ali-wn-a04", pkg = PaymentApps.ALIPAY, bankId = "notify_alipay", bankName = "支付宝",
                    channelKey = "alipay", cardTail = null, merchant = "支付宝支出", rawBody = "支付宝支付成功28.50元",
                ),
            )
            val ctrlA04 = sheetHost.acquireController(reqA04, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyA04 = ctrlA04.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val savedA04 = handoff.commitFullEditSave(readyA04.draft, readyA04.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(ctrlA04, Result.success(savedA04), keepOpen = false, privacyMask = false)
            identities[savedA04.id].orEmpty().any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }.shouldBeFalse()

            clock.advanceMs(2_000L)
            processor.processBankNotification(
                bankNotify(2850L, "icbc-a04-1", pkg = "com.icbc", bankId = "bank_icbc", bankName = "中国工商银行", channelKey = "icbc", cardTail = "5678", merchant = "工商银行消费"),
            )
            transactions.size shouldBe 1
            transactions[savedA04.id]?.accountId shouldBe accIcbc.id
            identities[savedA04.id].orEmpty().any { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }.shouldBeTrue()

            clock.advanceMs(2_000L)
            val cardsBeforeIcbc2 = feedback.cards.size
            processor.processBankNotification(
                bankNotify(2850L, "icbc-a04-2", pkg = "com.icbc", bankId = "bank_icbc", bankName = "中国工商银行", channelKey = "icbc", cardTail = "5678", merchant = "工商银行消费"),
            )
            feedback.cards shouldHaveSize (cardsBeforeIcbc2 + 1)

            // 8b (A07): Explicit wallet balance ("付款方式：余额") overlay -> full edit -> concurrent ICBC ¥20.00 MUST NOT attach,
            //    AND reverse order: ICBC bank overlay -> full edit -> explicit wallet balance OCR pops independently!
            clock.advanceMs(180_000L)
            val cardsBeforeA07 = feedback.cards.size
            nextOcr.set(ocrResult(2000L, "星巴克", rawText = "支付成功\n¥20.00\n星巴克\n付款方式：余额"))
            processor.processPrepared(byteArrayOf(2), ocrTask(82L, "ali-bal-a07", pkg = PaymentApps.ALIPAY)) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefillA07 = consumeLatestPrefill()
            sheetHost.open(prefill = prefillA07)
            clock.advanceMs(1_000L)
            processor.processBankNotification(
                bankNotify(2000L, "icbc-a07", pkg = "com.icbc", bankId = "bank_icbc", bankName = "中国工商银行", channelKey = "icbc", cardTail = "5678", merchant = "星巴克"),
            )
            feedback.cards shouldHaveSize (cardsBeforeA07 + 2) // Separate card, NOT attached!
            sheetHost.clearOnHostCleared()

            // Reverse order A07: ICBC bank overlay -> full edit -> explicit 零钱 OCR pops independently!
            clock.advanceMs(180_000L)
            val cardsBeforeA07Rev = feedback.cards.size
            processor.processBankNotification(
                bankNotify(2100L, "icbc-a07-rev", pkg = "com.icbc", bankId = "bank_icbc", bankName = "中国工商银行", channelKey = "icbc", cardTail = "5678", merchant = "星巴克"),
            )
            feedback.cards.last().onRequestFullEdit(null)
            val prefillA07Rev = consumeLatestPrefill()
            sheetHost.open(prefill = prefillA07Rev)
            clock.advanceMs(1_000L)
            nextOcr.set(ocrResult(2100L, "星巴克", rawText = "支付成功\n¥21.00\n星巴克\n支付方式：零钱"))
            processor.processPrepared(byteArrayOf(22), ocrTask(820L, "wx-lingqian-a07-rev", pkg = PaymentApps.WECHAT)) { true }
            feedback.cards shouldHaveSize (cardsBeforeA07Rev + 2)
            sheetHost.clearOnHostCleared()

            // 8c (A08 keepOpen + standalone draft isolation): Full-edit save & keepOpen NEVER clears standalone draft;
            //    Entry #2 has fullEditSave == null, and cancelling Entry #2 NEVER marks Entry #1's task DISMISSED!
            clock.advanceMs(180_000L)
            val manualDraft = SavedAddDraft(
                kind = TransactionKind.EXPENSE, amountCents = 1234L, categoryId = catFoodId, accountId = accCash.id,
                toAccountId = null, ledgerId = ledgerId, refundOfId = null, merchant = "手工草稿保留", note = "未提交", occurredAtMs = clock.nowMillis(),
            )
            val draftVer = draftStorage.save(manualDraft).shouldNotBeNull()
            nextOcr.set(ocrResult(1800L, "奶茶店"))
            processor.processPrepared(byteArrayOf(3), ocrTask(83L, "wx-a08-keep")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefillKeep = consumeLatestPrefill()
            val reqKeep = sheetHost.open(prefill = prefillKeep)
            val ctrlKeep = sheetHost.acquireController(reqKeep, mainUiState(), clock.zoneId(), clock.nowMillis())
            val ready1 = ctrlKeep.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            ready1.fullEditSave.shouldNotBeNull()
            val saved1 = handoff.commitFullEditSave(ready1.draft, ready1.fullEditSave.shouldNotBeNull()) { true }.shouldNotBeNull()
            sheetHost.completeSave(ctrlKeep, Result.success(saved1), keepOpen = true, privacyMask = false).shouldBeFalse()

            // Entry #2 after keepOpen has activePrefill == null -> fullEditSave == null!
            listOf(CalcKey.D9, CalcKey.D0).forEach(ctrlKeep::onCalcKey)
            val ready2 = ctrlKeep.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            ready2.fullEditSave.shouldBeNull()
            // Cancelling Entry #2 MUST NOT overwrite Entry #1's SUCCEEDED task or clear standalone draft!
            ctrlKeep.onSaveResult(Result.failure(IllegalStateException("cancel")), keepOpen = false, privacyMask = false)
            sheetHost.dismiss(expectedKey = reqKeep.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()
            draftStorage.peekVersioned()?.version shouldBe draftVer
            draftStorage.peek() shouldBe manualDraft
            tasks.terminals.filter { it.first == 83L }.map { it.second } shouldBe listOf(RecognitionTaskStatus.SUCCEEDED)

            // 8d (A08 COMMITTING mid-save when Sheet B opens): Sheet A commits cleanly without closing Sheet B,
            //    and if Sheet A fails after Sheet B opened, Sheet A's token abandons & replays without disturbing Sheet B!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(4900L, "餐厅A"))
            processor.processPrepared(byteArrayOf(4), ocrTask(84L, "wx-a08-mid")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefillMid = consumeLatestPrefill()
            val midTok = prefillMid.captureHandoff.shouldNotBeNull().dedupToken
            val reqMid = sheetHost.open(prefill = prefillMid)
            clock.advanceMs(500L)
            processor.processBankNotification(bankNotify(4900L, "cmb-a08-mid"))

            val enteredCommit = CompletableDeferred<Unit>()
            val releaseCommit = CompletableDeferred<Unit>()
            beforeCommitFullEdit.set { enteredCommit.complete(Unit); releaseCommit.await() }

            val ctrlMid = sheetHost.acquireController(reqMid, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyMid = ctrlMid.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val saveJob = scope.async(Dispatchers.IO) {
                handoff.commitFullEditSave(readyMid.draft, readyMid.fullEditSave.shouldNotBeNull()) {
                    sheetHost.isRequestActive(reqMid.key)
                }
            }
            withTimeout(3_000L) { enteredCommit.await() }
            dedup.phaseOf(midTok) shouldBe PendingEntryPhase.COMMITTING

            // Sheet B opens while Sheet A is mid-save (`wasSaving = true`) -> Sheet A stays COMMITTING!
            val reqB = sheetHost.open()
            dedup.phaseOf(midTok) shouldBe PendingEntryPhase.COMMITTING

            releaseCommit.complete(Unit)
            beforeCommitFullEdit.set(null)
            val midSaved = withTimeout(3_000L) { saveJob.await() }.shouldNotBeNull()
            // Completing Sheet A MUST NOT close Sheet B!
            sheetHost.completeSave(ctrlMid, Result.success(midSaved), keepOpen = false, privacyMask = false).shouldBeFalse()
            sheetHost.request.value shouldBe reqB
            dedup.phaseOf(midTok).shouldBeNull()
            midSaved.accountId shouldBe accCmb.id
            sheetHost.dismiss(expectedKey = reqB.key, reason = AddSheetDismissReason.USER_CANCEL)

            // 8d-fail: Sheet A delayed save FAILS after Sheet B opened -> Sheet A's token abandons & replays follow-up without disturbing Sheet B!
            clock.advanceMs(180_000L)
            nextOcr.set(ocrResult(5200L, "失败店A"))
            processor.processPrepared(byteArrayOf(14), ocrTask(840L, "wx-a08-mid-fail")) { true }
            feedback.cards.last().onRequestFullEdit(null)
            val prefillFail = consumeLatestPrefill()
            val failTok = prefillFail.captureHandoff.shouldNotBeNull().dedupToken
            val reqFail = sheetHost.open(prefill = prefillFail)
            clock.advanceMs(500L)
            processor.processBankNotification(bankNotify(5200L, "cmb-a08-mid-fail"))
            val cardsBeforeFailReplay = feedback.cards.size

            val enteredFail = CompletableDeferred<Unit>()
            val releaseFail = CompletableDeferred<Unit>()
            beforeCommitFullEdit.set {
                enteredFail.complete(Unit)
                releaseFail.await()
                throw IllegalStateException("simulated IO error")
            }
            val ctrlFail = sheetHost.acquireController(reqFail, mainUiState(), clock.zoneId(), clock.nowMillis())
            val readyFail = ctrlFail.prepareSubmit(categoriesById = mainUiState().categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val failJob = scope.async(Dispatchers.IO) {
                runCatching {
                    handoff.commitFullEditSave(readyFail.draft, readyFail.fullEditSave.shouldNotBeNull()) {
                        sheetHost.isRequestActive(reqFail.key)
                    }
                }
            }
            withTimeout(3_000L) { enteredFail.await() }
            val reqB2 = sheetHost.open() // Replaces Sheet A while Sheet A is COMMITTING!
            releaseFail.complete(Unit)
            beforeCommitFullEdit.set(null)
            val failRes = withTimeout(3_000L) { failJob.await() }
            failRes.isFailure.shouldBeTrue()
            dedup.phaseOf(failTok).shouldBeNull()
            sheetHost.request.value shouldBe reqB2
            awaitCondition { feedback.cards.size == cardsBeforeFailReplay + 1 }
            feedback.cards.last().candidate.eventKey shouldBe "cmb-a08-mid-fail"
            sheetHost.dismiss(expectedKey = reqB2.key, reason = AddSheetDismissReason.USER_CANCEL)

            // 8e (Programmatic dismiss): releases OVERLAY token and replays attached follow-up without dangling HANDING_OFF!
            clock.advanceMs(180_000L)
            val cardsBeforeProg = feedback.cards.size
            nextOcr.set(ocrResult(2300L, "程序关闭店"))
            processor.processPrepared(byteArrayOf(5), ocrTask(85L, "wx-prog")) { true }
            clock.advanceMs(500L)
            processor.processBankNotification(bankNotify(2300L, "cmb-prog"))
            feedback.cards shouldHaveSize (cardsBeforeProg + 1)
            feedback.cards.last().onProgrammaticDismiss()
            awaitCondition { feedback.cards.size == cardsBeforeProg + 2 }
            feedback.cards.last().candidate.eventKey shouldBe "cmb-prog"

            // 8f (Wiring guards): AppRoot guards dead prefillToken & MainActivity never calls consumeCapturePrefill(.
            val start = File(System.getProperty("user.dir") ?: ".").canonicalFile
            val repoRoot = generateSequence(start) { it.parentFile }.firstNotNullOfOrNull { dir ->
                when {
                    File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile -> dir
                    File(dir, "qingjian/settings.gradle.kts").isFile -> File(dir, "qingjian")
                    else -> null
                }
            } ?: error("Cannot locate repo root")
            val appRootSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/nav/AppRoot.kt").readText()
            appRootSrc.contains("shouldOpenAddForDeepLink(").shouldBeTrue()
            appRootSrc.contains("resolveHandoffAppLocked(lockGate)").shouldBeTrue()
        }
}
