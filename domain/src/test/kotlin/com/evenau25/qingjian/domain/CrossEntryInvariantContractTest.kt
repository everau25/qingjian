/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.LocalOcrBillParser
import com.evenau25.qingjian.core.LocalOcrLine
import com.evenau25.qingjian.core.MerchantLexicon
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bank.BankNotificationParser
import com.evenau25.qingjian.core.bookkeeping.AccountBalanceSnapshot
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.CsvImportFormat
import com.evenau25.qingjian.core.bookkeeping.CsvImportParsers
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure-JVM cross-entry invariant contract suite exercising all 5 QingJian write entries together on
 * shared ledgers, accounts, categories, budgets, merchant rules, and recurring schedules:
 * 1. Manual ([CommitTransactionUseCase])
 * 2. Auto-capture ([CapturePipelineUseCase] via [LocalOcrBillParser] & [BankNotificationParser])
 * 3. Scheduled recurring ([RunRecurringUseCase])
 * 4. Plaintext JSON Backup & Restore ([BackupRestoreUseCase])
 * 5. CSV Import & Atomic Batch Undo ([ImportBillsUseCase] + [CsvExporter] / [CsvImportParsers])
 * plus analytics ([ComputeStatsUseCase]) and lifecycle management ([LedgerManagementUseCase]).
 */
class CrossEntryInvariantContractTest {

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val anchorDate: LocalDate = LocalDate.of(2026, 6, 15)
    private val anchorEpochMs: Long =
        anchorDate.atTime(12, 0, 0).atZone(shanghai).toInstant().toEpochMilli()

    private data class ContractEnv(
        val defaultLedgerId: Long,
        val travelLedgerId: Long,
        val expOtherId: Long,
        val expDiningId: Long,
        val expTransportId: Long,
        val expHousingId: Long,
        val expEducationId: Long,
        val expShoppingId: Long,
        val incOtherId: Long,
        val incSalaryId: Long,
        val incTransferId: Long,
        val wechatAcc: Account,
        val alipayAcc: Account,
        val cmbDebitAcc: Account,
        val abcCreditAcc: Account,
        val huabeiAcc: Account,
    )

    private suspend fun seedRichEnvironment(db: FakeDomainDatabase): ContractEnv {
        val defaultLedgerId = db.ledgerRepo.upsert(
            Ledger(uid = "ledger_daily", name = "日常账本", isDefault = true, sortOrder = 0),
        )
        val travelLedgerId = db.ledgerRepo.upsert(
            Ledger(uid = "ledger_travel", name = "旅行账本", isDefault = false, sortOrder = 1),
        )
        val expOtherId = db.categoryRepo.upsert(
            Category(uid = "cat_exp_other", name = "其他", direction = Direction.EXPENSE, isSystem = true, sortOrder = 0),
        )
        val expDiningId = db.categoryRepo.upsert(
            Category(uid = "cat_exp_dining", name = "餐饮美食", direction = Direction.EXPENSE, isSystem = true, sortOrder = 1),
        )
        val expTransportId = db.categoryRepo.upsert(
            Category(uid = "cat_exp_transport", name = "交通出行", direction = Direction.EXPENSE, isSystem = true, sortOrder = 2),
        )
        val expHousingId = db.categoryRepo.upsert(
            Category(uid = "cat_exp_housing", name = "居住物业", direction = Direction.EXPENSE, isSystem = true, sortOrder = 3),
        )
        val expEducationId = db.categoryRepo.upsert(
            Category(uid = "cat_exp_education", name = "学习教育", direction = Direction.EXPENSE, isSystem = true, sortOrder = 4),
        )
        val expShoppingId = db.categoryRepo.upsert(
            Category(uid = "cat_exp_shopping", name = "购物消费", direction = Direction.EXPENSE, isSystem = true, sortOrder = 5),
        )
        val incOtherId = db.categoryRepo.upsert(
            Category(uid = "cat_inc_other", name = "其他", direction = Direction.INCOME, isSystem = true, sortOrder = 0),
        )
        val incSalaryId = db.categoryRepo.upsert(
            Category(uid = "cat_inc_salary", name = "工资薪酬", direction = Direction.INCOME, isSystem = true, sortOrder = 1),
        )
        val incTransferId = db.categoryRepo.upsert(
            Category(uid = "cat_inc_transfer", name = "转账收款", direction = Direction.INCOME, isSystem = true, sortOrder = 2),
        )

        val wechatAcc = db.seedAccount("acc_wechat", "微信零钱", AccountType.ASSET, 100_000L)
        val alipayAcc = db.seedAccount("acc_alipay", "支付宝", AccountType.ASSET, 80_000L)
        val cmbDebitAcc = db.seedAccount("acc_cmb_1001", "招行储蓄卡(1001)", AccountType.ASSET, 500_000L)
        val abcCreditAcc = db.seedAccount("acc_abc_2002", "农行信用卡(2002)", AccountType.LIABILITY, 20_000L)
        val huabeiAcc = db.seedAccount("acc_huabei", "花呗", AccountType.LIABILITY, 5_000L)

        db.channelDefaultRepo.setChannelDefault("default", wechatAcc.id)
        db.channelDefaultRepo.setChannelDefault("wechat", wechatAcc.id)
        db.channelDefaultRepo.setChannelDefault("alipay", alipayAcc.id)
        db.channelDefaultRepo.setChannelDefault("abc", abcCreditAcc.id)
        db.channelDefaultRepo.setChannelDefault("huabei", huabeiAcc.id)

        return ContractEnv(
            defaultLedgerId = defaultLedgerId,
            travelLedgerId = travelLedgerId,
            expOtherId = expOtherId,
            expDiningId = expDiningId,
            expTransportId = expTransportId,
            expHousingId = expHousingId,
            expEducationId = expEducationId,
            expShoppingId = expShoppingId,
            incOtherId = incOtherId,
            incSalaryId = incSalaryId,
            incTransferId = incTransferId,
            wechatAcc = wechatAcc,
            alipayAcc = alipayAcc,
            cmbDebitAcc = cmbDebitAcc,
            abcCreditAcc = abcCreditAcc,
            huabeiAcc = huabeiAcc,
        )
    }

    private suspend fun assertGlobalDbInvariants(db: FakeDomainDatabase) {
        val accounts = db.accountRepo.getAll(includeArchived = true)
        val categoriesById = db.categoryRepo.getAll(includeArchived = true).associateBy { it.id }
        val transactions = db.txRepo.getAll()

        for (acc in accounts) {
            val sumEffects = transactions.sumOf { tx ->
                (if (tx.accountId == acc.id) tx.accountEffectCents else 0L) +
                    (if (tx.toAccountId == acc.id) tx.toAccountEffectCents else 0L)
            }
            acc.balanceCents shouldBe (acc.initialBalanceCents + sumEffects)
        }

        for (tx in transactions) {
            if (tx.reviewState == TransactionReviewState.REVIEW) {
                tx.accountEffectCents shouldBe 0L
                tx.toAccountEffectCents shouldBe 0L
            }
            when (tx.type) {
                TransactionKind.TRANSFER -> {
                    tx.categoryId.shouldBeNull()
                    tx.accountId.shouldNotBeNull()
                    tx.toAccountId.shouldNotBeNull()
                    (tx.accountId != tx.toAccountId).shouldBeTrue()
                }
                TransactionKind.REFUND -> {
                    tx.refundOfId.shouldNotBeNull()
                    tx.toAccountId.shouldBeNull()
                    tx.categoryId?.let { catId ->
                        categoriesById[catId]?.direction shouldBe Direction.EXPENSE
                    }
                }
                TransactionKind.EXPENSE,
                TransactionKind.INCOME,
                -> {
                    tx.toAccountId.shouldBeNull()
                    tx.refundOfId.shouldBeNull()
                }
            }
        }
    }

    private suspend fun computeNetWorth(db: FakeDomainDatabase): Long =
        BookkeepingMath.netWorthCents(
            db.accountRepo.getAll(includeArchived = true).map {
                AccountBalanceSnapshot(
                    type = it.accountType,
                    balanceCents = it.balanceCents,
                    includedInAssets = it.includeInNetWorth,
                )
            },
        )

    private suspend fun exportQingJianCsvBytes(db: FakeDomainDatabase): ByteArray {
        val ledgersById = db.ledgerRepo.getAll().associateBy { it.id }
        val accountsById = db.accountRepo.getAll(includeArchived = true).associateBy { it.id }
        val categoriesById = db.categoryRepo.getAll(includeArchived = true).associateBy { it.id }
        val rows = db.txRepo.getAll().map { tx ->
            CsvExportRow(
                uid = tx.uid,
                occurredAtMs = tx.occurredAtMs,
                kind = tx.type,
                amountCents = tx.amountCents,
                category = tx.categoryId?.let { categoriesById[it]?.name }
                    ?: if (tx.type == TransactionKind.TRANSFER) "转账" else "其他",
                accountName = tx.accountId?.let { accountsById[it]?.name }.orEmpty(),
                toAccountName = tx.toAccountId?.let { accountsById[it]?.name }.orEmpty(),
                merchant = tx.merchant,
                note = tx.note,
                source = tx.source.toCoreSource(),
                origin = tx.origin,
                transactionId = tx.externalTxId,
                recordedAtMs = tx.createdAtMs,
                timeExplicit = tx.timeExplicit,
                ledgerName = ledgersById[tx.ledgerId]?.name ?: "默认账本",
                externalRefundId = tx.externalRefundId,
            )
        }
        return CsvExporter.exportToBytes(rows, shanghai)
    }

    private fun buildWechatOfficialCsv(rows: List<List<String>>): ByteArray {
        val header = listOf(
            "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)",
            "支付方式", "当前状态", "交易单号", "商户单号", "备注",
        )
        val body = buildString {
            append("微信支付账单明细\r\n")
            append("--------\r\n")
            append(CsvCodecSupport.formatCsvRow(header)).append("\r\n")
            for (row in rows) {
                append(CsvCodecSupport.formatCsvRow(row)).append("\r\n")
            }
        }
        return body.toByteArray(Charsets.UTF_8)
    }

    private fun buildAlipayOfficialCsv(rows: List<List<String>>): ByteArray {
        val header = listOf(
            "交易时间", "交易分类", "交易对方", "对方账号", "商品说明", "收/支",
            "金额", "收/付款方式", "交易状态", "交易订单号", "备注",
        )
        val body = buildString {
            append("支付宝交易记录明细查询\r\n")
            append("--------\r\n")
            append(CsvCodecSupport.formatCsvRow(header)).append("\r\n")
            for (row in rows) {
                append(CsvCodecSupport.formatCsvRow(row)).append("\r\n")
            }
        }
        return body.toByteArray(Charsets.UTF_8)
    }

    private fun buildExpenseOcrLines(
        merchant: String,
        amountYuan: String,
        txId: String,
        extraMethodLine: String? = null,
    ): List<LocalOcrLine> = buildList {
        add(LocalOcrLine("支付成功", 380, 200, 700, 260))
        add(LocalOcrLine(merchant, 360, 320, 720, 380))
        add(LocalOcrLine("¥$amountYuan", 340, 410, 740, 520))
        if (extraMethodLine != null) {
            add(LocalOcrLine(extraMethodLine, 120, 680, 760, 730))
        }
        add(LocalOcrLine("交易单号：$txId", 120, 780, 920, 840))
        add(LocalOcrLine("完成", 460, 2100, 620, 2160))
    }

    @Test
    fun `contract 1 five-entry chained conservation across manual capture recurring backup restore csv re-import and undo`() =
        runTest {
            val clock = TestClockPort(anchorEpochMs, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val env = seedRichEnvironment(db)

            fixture.manage.saveBudget(
                Budget(
                    ledgerId = env.defaultLedgerId,
                    categoryId = null,
                    periodType = BudgetPeriodType.MONTHLY,
                    yearMonth = 202606,
                    limitCents = 200_000L,
                    alertThresholdPct = 80,
                ),
            )
            val initialNetWorth = computeNetWorth(db)
            initialNetWorth shouldBe 655_000L

            // Entry 1: Manual (EXPENSE with scoped wechat identity + INCOME + ASSET->LIABILITY repayment TRANSFER)
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 15_000L,
                    categoryId = env.expDiningId,
                    accountId = env.wechatAcc.id,
                    merchant = "示例食堂",
                    note = "手动记账午餐",
                    occurredAtMs = anchorEpochMs - 3_600_000L,
                    origin = "manual:${PaymentApps.WECHAT}",
                    externalTxId = "WX2026061500000001",
                    identities = listOf(TransactionIdentity("wechat", "WX2026061500000001")),
                ),
            )
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.INCOME,
                    amountCents = 300_000L,
                    categoryId = env.incSalaryId,
                    accountId = env.cmbDebitAcc.id,
                    merchant = "示例科技发薪",
                    occurredAtMs = anchorEpochMs - 7_200_000L,
                ),
            )
            val netWorthBeforeTransfer = computeNetWorth(db)
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.TRANSFER,
                    amountCents = 10_000L,
                    accountId = env.cmbDebitAcc.id,
                    toAccountId = env.abcCreditAcc.id,
                    merchant = "信用卡还款",
                    occurredAtMs = anchorEpochMs - 1_800_000L,
                ),
            )
            computeNetWorth(db) shouldBe netWorthBeforeTransfer

            // Entry 2: Auto-capture (WeChat OCR + ABC Bank notification + idempotency & scoped-ID dedup)
            val wechatOcrLines = buildExpenseOcrLines(
                merchant = "瑞幸咖啡",
                amountYuan = "45.00",
                txId = "WX2026061500000002",
                extraMethodLine = "支付方式：微信零钱",
            )
            val wechatOcrBill = LocalOcrBillParser.parse(
                lines = wechatOcrLines,
                width = 1080,
                height = 2400,
                capturedAt = anchorEpochMs,
                livePaymentAt = anchorEpochMs,
                expenseOnly = true,
                origin = "ocr:${PaymentApps.WECHAT}",
            ).shouldNotBeNull()
            wechatOcrBill.amountCents shouldBe 4_500L
            wechatOcrBill.merchant shouldBe "瑞幸咖啡"
            wechatOcrBill.category shouldBe "餐饮美食"
            wechatOcrBill.transactionId shouldBe "WX2026061500000002"

            val wechatCapture = Capture(
                source = Source.OCR,
                origin = "ocr:${PaymentApps.WECHAT}",
                text = wechatOcrLines.joinToString("\n") { it.text },
                receivedAt = anchorEpochMs,
            )
            val ocrReady = fixture.capture.prepareCandidate(
                capture = wechatCapture,
                bill = wechatOcrBill,
                eventKey = "ev_ocr_wechat_01",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val ocrSaved = fixture.capture.commitCandidate(ocrReady.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            ocrSaved.summary.accountName shouldBe "微信零钱"
            ocrSaved.summary.categoryName shouldBe "餐饮美食"

            // Scoped identity dedup blocks a second capture carrying the same WeChat txId
            fixture.capture.prepareCandidate(
                capture = wechatCapture,
                bill = wechatOcrBill,
                eventKey = "ev_ocr_wechat_dup_different_key",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.DuplicateSkipped>()

            val bankRes = BankNotificationParser.parse(
                packageName = "com.android.bankabc",
                title = "中国农业银行",
                body = "您尾号为2002的农行信用卡于06月15日11:45发生一笔消费88.00元，在星巴克咖啡消费，详情请查询。",
                postedAtMs = anchorEpochMs,
                zoneId = shanghai,
            )
            bankRes.reason shouldBe "matched_expense"
            val bankParsed = bankRes.parsed.shouldNotBeNull()
            val bankCapture = bankParsed.toCapture(anchorEpochMs)
            val bankBill = bankParsed.toParsedBill()
            val bankReady = fixture.capture.prepareCandidate(
                capture = bankCapture,
                bill = bankBill,
                eventKey = bankParsed.eventIdentity,
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val bankSaved = fixture.capture.commitCandidate(bankReady.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            bankSaved.summary.accountName shouldBe "农行信用卡(2002)"
            bankSaved.summary.amountCents shouldBe 8_800L
            bankSaved.summary.categoryName shouldBe "餐饮美食"

            // Event-key idempotency ignores replayed bank notification
            fixture.capture.prepareCandidate(
                capture = bankCapture,
                bill = bankBill,
                eventKey = bankParsed.eventIdentity,
                requireReview = false,
            ) shouldBe CapturePrepOutcome.Ignored

            // Entry 3: Recurring (monthly rent + idempotent 2nd run)
            fixture.manage.saveRecurringRule(
                RecurringRule(
                    uid = "rec_monthly_rent",
                    name = "每月房租",
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 50_000L,
                    categoryId = env.expHousingId,
                    accountId = env.cmbDebitAcc.id,
                    merchant = "示例物业房租",
                    note = "定期房租",
                    frequency = RecurrenceFrequency.MONTHLY,
                    intervalCount = 1,
                    dayOfMonth = 15,
                    timeOfDayMinutes = 9 * 60,
                    startEpochDay = anchorDate.toEpochDay(),
                    nextDueEpochDay = anchorDate.toEpochDay(),
                    autoPost = true,
                    isEnabled = true,
                ),
            )
            val firstRecurring = fixture.recurring.runDue()
            firstRecurring.createdCount shouldBe 1
            firstRecurring.failedRules.shouldBeEmpty()
            val secondRecurring = fixture.recurring.runDue()
            secondRecurring.createdCount shouldBe 0
            secondRecurring.failedRules.shouldBeEmpty()

            // Verify exact pre-backup balances, net-worth conservation, and monthly stats
            assertGlobalDbInvariants(db)
            val preBalancesByUid = db.accountRepo.getAll(includeArchived = true).associate { it.uid to it.balanceCents }
            preBalancesByUid shouldBe mapOf(
                "acc_wechat" to 80_500L,
                "acc_alipay" to 80_000L,
                "acc_cmb_1001" to 740_000L,
                "acc_abc_2002" to 18_800L,
                "acc_huabei" to 5_000L,
            )
            val preNetWorth = computeNetWorth(db)
            preNetWorth shouldBe 876_700L
            preNetWorth shouldBe (initialNetWorth + 300_000L - 78_300L)

            val preStats = fixture.stats.loadForPeriod(env.defaultLedgerId, StatsPeriodType.MONTH, anchorDate)
            preStats.grossExpenseCents shouldBe 78_300L
            preStats.refundedCents shouldBe 0L
            preStats.netExpenseCents shouldBe 78_300L
            preStats.totalIncomeCents shouldBe 300_000L
            preStats.netBalanceCents shouldBe 221_700L
            preStats.transactionCount shouldBe 5
            preStats.categoryBreakdown.sumOf { it.amountCents } shouldBe 78_300L
            preStats.incomeCategoryBreakdown.sumOf { it.amountCents } shouldBe 300_000L
            preStats.budgetStatuses shouldHaveSize 1
            preStats.budgetStatuses.single().spentCents shouldBe 78_300L

            // Entry 4: Export JSON + QingJian CSV -> Invalid JSON non-destructive guard -> Dirty DB Restore
            val backupJson = fixture.backup.exportJson("1.2.0-contract")
            val qingjianCsvBytes = exportQingJianCsvBytes(db)
            val parsedQjCsv = CsvImportParsers.parseBytes(qingjianCsvBytes, shanghai)
            parsedQjCsv.format shouldBe CsvImportFormat.QINGJIAN
            parsedQjCsv.errors.shouldBeEmpty()
            parsedQjCsv.rows shouldHaveSize 6

            val restoredDb = FakeDomainDatabase()
            val restoredFixture = restoredDb.useCases(clock)
            val dirtyBasics = restoredDb.seedBasicLedgerAndCategories()
            val dirtyAcc = restoredDb.seedAccount("acc_dirty", "脏数据账户", AccountType.ASSET, 999_999L)
            restoredFixture.commit.add(
                TransactionDraft(
                    ledgerId = dirtyBasics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 12_345L,
                    categoryId = dirtyBasics.fallbackExpenseCategoryId,
                    accountId = dirtyAcc.id,
                    occurredAtMs = anchorEpochMs,
                ),
            )
            val dirtySnap = restoredDb.snapshot()

            // Invalid JSON must fail BEFORE touching existing DB state
            shouldThrow<Exception> {
                restoredFixture.backup.restoreFromJson("{ \"format\": \"invalid\", \"broken\": true")
            }
            restoredDb.snapshot() shouldBe dirtySnap

            val restoreSummary = restoredFixture.backup.restoreFromJson(backupJson)
            restoreSummary.transactionCount shouldBe 6
            // 2 scoped WeChat IDs (manual + OCR) + 1 persisted explicit_non_bank marker from OCR "支付方式：微信零钱" (R03)
            restoreSummary.identityCount shouldBe 3
            restoreSummary.recurringRuleCount shouldBe 1
            restoreSummary.budgetCount shouldBe 1
            restoredDb.accountRepo.getByUid("acc_dirty").shouldBeNull()

            assertGlobalDbInvariants(restoredDb)
            val postRestoreBalancesByUid =
                restoredDb.accountRepo.getAll(includeArchived = true).associate { it.uid to it.balanceCents }
            postRestoreBalancesByUid shouldBe preBalancesByUid
            computeNetWorth(restoredDb) shouldBe preNetWorth

            val restoredDefaultLedgerId = restoredDb.ledgerRepo.getDefault().shouldNotBeNull().id
            val postRestoreStats = restoredFixture.stats.loadForPeriod(
                restoredDefaultLedgerId,
                StatsPeriodType.MONTH,
                anchorDate,
            )
            postRestoreStats.grossExpenseCents shouldBe preStats.grossExpenseCents
            postRestoreStats.refundedCents shouldBe preStats.refundedCents
            postRestoreStats.netExpenseCents shouldBe preStats.netExpenseCents
            postRestoreStats.totalIncomeCents shouldBe preStats.totalIncomeCents
            postRestoreStats.netBalanceCents shouldBe preStats.netBalanceCents
            postRestoreStats.transactionCount shouldBe preStats.transactionCount
            postRestoreStats.categoryBreakdown.map { it.categoryName to it.amountCents } shouldBe
                preStats.categoryBreakdown.map { it.categoryName to it.amountCents }
            postRestoreStats.incomeCategoryBreakdown.map { it.categoryName to it.amountCents } shouldBe
                preStats.incomeCategoryBreakdown.map { it.categoryName to it.amountCents }
            postRestoreStats.budgetStatuses.map { it.spentCents to it.limitCents } shouldBe
                preStats.budgetStatuses.map { it.spentCents to it.limitCents }

            // Recurring schedule state survives restore with zero duplicate firing
            restoredFixture.recurring.runDue().createdCount shouldBe 0

            // Entry 5a: Re-import QingJian CSV -> 100% deduplicated via UID
            val qjPreview = restoredFixture.importer.preview(qingjianCsvBytes, "qingjian_roundtrip.csv")
            qjPreview.format shouldBe ImportBatchFormat.QINGJIAN_CSV
            qjPreview.errorCount shouldBe 0
            qjPreview.totalRows shouldBe 6
            qjPreview.duplicateCount shouldBe 6
            qjPreview.newRowCount shouldBe 0
            val qjCommit = restoredFixture.importer.commit(qjPreview, restoredDefaultLedgerId, skipDuplicates = true)
            qjCommit.importedTransactionIds.shouldBeEmpty()
            qjCommit.batch.duplicateCount shouldBe 6
            computeNetWorth(restoredDb) shouldBe preNetWorth

            // Entry 5b: Re-import WeChat Official CSV (2 existing via restored scoped identities + 1 new) + undoBatch
            val wechatCsvBytes = buildWechatOfficialCsv(
                listOf(
                    listOf("2026-06-15 11:00:00", "商户消费", "示例食堂", "午餐", "支出", "¥150.00", "微信零钱", "支付成功", "WX2026061500000001", "M1", "/"),
                    listOf("2026-06-15 12:00:00", "商户消费", "瑞幸咖啡", "拿铁", "支出", "¥45.00", "微信零钱", "支付成功", "WX2026061500000002", "M2", "/"),
                    listOf("2026-06-15 12:30:00", "商户消费", "新华书店", "技术图书", "支出", "¥22.00", "微信零钱", "支付成功", "WX2026061500000009", "M9", "/"),
                ),
            )
            val wxPreview = restoredFixture.importer.preview(wechatCsvBytes, "wechat_202606.csv")
            wxPreview.format shouldBe ImportBatchFormat.WECHAT_CSV
            wxPreview.errorCount shouldBe 0
            wxPreview.duplicateCount shouldBe 2
            wxPreview.newRowCount shouldBe 1

            val wxCommit = restoredFixture.importer.commit(wxPreview, restoredDefaultLedgerId, skipDuplicates = true)
            wxCommit.importedTransactionIds shouldHaveSize 1
            wxCommit.batch.duplicateCount shouldBe 2
            wxCommit.createdAccountCount shouldBe 0
            assertGlobalDbInvariants(restoredDb)
            restoredDb.accountRepo.getByUid("acc_wechat").shouldNotBeNull().balanceCents shouldBe 78_300L
            computeNetWorth(restoredDb) shouldBe (preNetWorth - 2_200L)
            restoredFixture.stats.loadForPeriod(restoredDefaultLedgerId, StatsPeriodType.MONTH, anchorDate)
                .netExpenseCents shouldBe 80_500L

            val undo = restoredFixture.importer.undoBatch(wxCommit.batch.id)
            undo.found.shouldBeTrue()
            undo.deletedTransactionCount shouldBe 1
            assertGlobalDbInvariants(restoredDb)
            restoredDb.txRepo.getAll() shouldHaveSize 6
            restoredDb.accountRepo.getAll(includeArchived = true).associate { it.uid to it.balanceCents } shouldBe
                preBalancesByUid
            computeNetWorth(restoredDb) shouldBe preNetWorth
            restoredFixture.stats.loadForPeriod(restoredDefaultLedgerId, StatsPeriodType.MONTH, anchorDate)
                .netExpenseCents shouldBe 78_300L
        }

    @Test
    fun `contract 2 cross-entry linked refund invariants across manual capture csv import backup restore and stats`() =
        runTest {
            val clock = TestClockPort(anchorEpochMs, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val env = seedRichEnvironment(db)

            // Seed unrelated POSTED income to prove refunds NEVER inflate INCOME totals
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.INCOME,
                    amountCents = 200_000L,
                    categoryId = env.incSalaryId,
                    accountId = env.cmbDebitAcc.id,
                    merchant = "示例公司发薪",
                    occurredAtMs = anchorEpochMs - 3_600_000L,
                ),
            )

            // 1. Manual: REVIEW parent guard, INCOME category rejection, cumulative cap & parent mutation locks
            val reviewParent = fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 10_000L,
                    categoryId = env.expDiningId,
                    accountId = env.wechatAcc.id,
                    merchant = "示例餐厅",
                    occurredAtMs = anchorEpochMs - 1_800_000L,
                    origin = "ocr:${PaymentApps.ALIPAY}",
                    externalTxId = "ALI2026061500000101",
                    reviewState = TransactionReviewState.REVIEW,
                    identities = listOf(TransactionIdentity("alipay", "ALI2026061500000101")),
                ),
            )
            reviewParent.accountEffectCents shouldBe 0L
            db.accountRepo.getById(env.wechatAcc.id).shouldNotBeNull().balanceCents shouldBe 100_000L

            shouldThrow<DomainValidationException> {
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = env.defaultLedgerId,
                        type = TransactionKind.REFUND,
                        amountCents = 3_000L,
                        categoryId = env.expDiningId,
                        accountId = env.wechatAcc.id,
                        refundOfId = reviewParent.id,
                        occurredAtMs = anchorEpochMs,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
            }.message.shouldNotBeNull() shouldContain "待核对"

            val manualReviewRefund = fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 2_000L,
                    categoryId = env.incSalaryId, // INCOME category MUST be rejected and fall back to EXPENSE category
                    accountId = env.wechatAcc.id,
                    refundOfId = reviewParent.id,
                    occurredAtMs = anchorEpochMs,
                    reviewState = TransactionReviewState.REVIEW,
                ),
            )
            manualReviewRefund.reviewState shouldBe TransactionReviewState.REVIEW
            manualReviewRefund.accountEffectCents shouldBe 0L
            manualReviewRefund.categoryId shouldBe env.expDiningId

            val postedParent = fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 12_000L,
                    categoryId = env.expShoppingId,
                    accountId = env.alipayAcc.id,
                    merchant = "示例百货",
                    occurredAtMs = anchorEpochMs - 1_200_000L,
                    origin = "ocr:${PaymentApps.WECHAT}",
                    externalTxId = "WX2026061500000201",
                    identities = listOf(TransactionIdentity("wechat", "WX2026061500000201")),
                ),
            )
            db.accountRepo.getById(env.alipayAcc.id).shouldNotBeNull().balanceCents shouldBe 68_000L

            val manualPostedRefund = fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 3_000L,
                    categoryId = env.incOtherId, // INCOME category blocked -> falls back to parent's expShoppingId
                    accountId = env.alipayAcc.id,
                    refundOfId = postedParent.id,
                    occurredAtMs = anchorEpochMs - 600_000L,
                ),
            )
            manualPostedRefund.categoryId shouldBe env.expShoppingId
            manualPostedRefund.accountEffectCents shouldBe 3_000L
            db.accountRepo.getById(env.alipayAcc.id).shouldNotBeNull().balanceCents shouldBe 71_000L

            // Parent with POSTED linked refund cannot be demoted, retyped, moved to another ledger, or shrunk below refunded sum
            val baseEditDraft = TransactionDraft(
                uid = postedParent.uid,
                ledgerId = postedParent.ledgerId,
                type = postedParent.type,
                amountCents = postedParent.amountCents,
                categoryId = postedParent.categoryId,
                accountId = postedParent.accountId,
                merchant = postedParent.merchant,
                occurredAtMs = postedParent.occurredAtMs,
            )
            shouldThrow<DomainValidationException> {
                fixture.commit.update(postedParent.id, baseEditDraft.copy(reviewState = TransactionReviewState.REVIEW))
            }.message.shouldNotBeNull() shouldContain "待核对"
            shouldThrow<DomainValidationException> {
                fixture.commit.update(postedParent.id, baseEditDraft.copy(type = TransactionKind.INCOME))
            }.message.shouldNotBeNull() shouldContain "交易类型"
            shouldThrow<DomainValidationException> {
                fixture.commit.update(postedParent.id, baseEditDraft.copy(ledgerId = env.travelLedgerId))
            }.message.shouldNotBeNull() shouldContain "所属账本"
            shouldThrow<DomainValidationException> {
                fixture.commit.update(postedParent.id, baseEditDraft.copy(amountCents = 2_999L))
            }.message.shouldNotBeNull() shouldContain "退款总额"
            shouldThrow<DomainValidationException> {
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = env.defaultLedgerId,
                        type = TransactionKind.REFUND,
                        amountCents = 9_001L,
                        categoryId = env.expShoppingId,
                        accountId = env.alipayAcc.id,
                        refundOfId = postedParent.id,
                        occurredAtMs = anchorEpochMs,
                    ),
                )
            }.message.shouldNotBeNull() shouldContain "超过原支出金额"

            // 2. Auto-capture: forces REVIEW on REVIEW parent even with confirmPosted=true, blocks INCOME override & over-cap
            val reviewRefundCapture = Capture(
                source = Source.OCR,
                origin = "ocr:${PaymentApps.ALIPAY}",
                text = "退款成功\n支付宝交易号：ALI2026061500000101\n本次退款金额 ¥15.00\n退款单号：ALI_RF_CAP_01",
                receivedAt = anchorEpochMs,
            )
            val reviewRefundBill = ParsedBill(
                amountCents = 8_500L,
                direction = Direction.EXPENSE,
                merchant = "示例餐厅",
                category = "餐饮美食",
                occurredAt = anchorEpochMs,
                transactionId = "ALI2026061500000101",
                reliable = true,
                reason = "已识别",
                timeExplicit = true,
                refund = RefundInfo("alipay", 10_000L, 1_500L, "single", "ALI_RF_CAP_01"),
            )
            val reviewPrep = fixture.capture.prepareCandidate(
                capture = reviewRefundCapture,
                bill = reviewRefundBill,
                eventKey = "ev_rf_review_cap_01",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            reviewPrep.candidate.reviewState shouldBe TransactionReviewState.REVIEW

            val reviewCapSaved = fixture.capture.commitCandidate(
                candidate = reviewPrep.candidate,
                overrides = CaptureUserOverrides(categoryId = env.incSalaryId, confirmPosted = true),
            ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
            reviewCapSaved.isRefundDelta.shouldBeTrue()
            val persistedReviewCap = db.txRepo.getById(reviewCapSaved.summary.transactionId).shouldNotBeNull()
            persistedReviewCap.reviewState shouldBe TransactionReviewState.REVIEW
            persistedReviewCap.accountEffectCents shouldBe 0L
            persistedReviewCap.categoryId shouldBe env.expDiningId
            db.accountRepo.getById(env.wechatAcc.id).shouldNotBeNull().balanceCents shouldBe 100_000L

            // Auto-captured single partial refund on POSTED parent succeeds; over-cap refund is skipped
            val postedCapCapture = Capture(
                source = Source.OCR,
                origin = "ocr:${PaymentApps.WECHAT}",
                text = "退款成功\n微信支付单号：WX2026061500000201\n本次退款金额 ¥40.00\n退款单号：WX_RF_CAP_01",
                receivedAt = anchorEpochMs,
            )
            val postedCapBill = ParsedBill(
                amountCents = 8_000L,
                direction = Direction.EXPENSE,
                merchant = "示例百货",
                category = "购物消费",
                occurredAt = anchorEpochMs,
                transactionId = "WX2026061500000201",
                reliable = true,
                reason = "已识别",
                timeExplicit = true,
                refund = RefundInfo("wechat", 12_000L, 4_000L, "single", "WX_RF_CAP_01"),
            )
            val postedPrep = fixture.capture.prepareCandidate(
                capture = postedCapCapture,
                bill = postedCapBill,
                eventKey = "ev_rf_posted_cap_01",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val postedCapSaved = fixture.capture.commitCandidate(
                candidate = postedPrep.candidate,
                overrides = CaptureUserOverrides(categoryId = env.incOtherId, confirmPosted = true),
            ).shouldBeInstanceOf<CaptureIngestResult.Saved>()
            val persistedPostedCap = db.txRepo.getById(postedCapSaved.summary.transactionId).shouldNotBeNull()
            persistedPostedCap.categoryId shouldBe env.expShoppingId
            persistedPostedCap.amountCents shouldBe 4_000L
            db.accountRepo.getById(env.alipayAcc.id).shouldNotBeNull().balanceCents shouldBe 75_000L

            val overCapBill = postedCapBill.copy(
                refund = RefundInfo("wechat", 12_000L, 5_001L, "single", "WX_RF_CAP_OVER"),
            )
            val overCapPrep = fixture.capture.prepareCandidate(
                capture = postedCapCapture,
                bill = overCapBill,
                eventKey = "ev_rf_posted_cap_over",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Skipped>()
            overCapPrep.reason shouldContain "超过原支出"

            // 3. CSV Import: standalone REFUND inherits parent REVIEW state & EXPENSE category, enforces cap, and protects undoBatch
            val refundCsvBytes = buildAlipayOfficialCsv(
                listOf(
                    listOf("2026-06-15 11:30:00", "餐饮美食", "示例餐厅", "", "退款-示例餐厅", "不计收支", "15.00", "微信零钱", "退款成功", "ALI2026061500000101_RFCSV1", ""),
                    listOf("2026-06-15 11:35:00", "餐饮美食", "示例餐厅", "", "退款-示例餐厅", "不计收支", "60.00", "微信零钱", "退款成功", "ALI2026061500000101_RFCSV2", ""),
                ),
            )
            val rfPreview = fixture.importer.preview(refundCsvBytes, "alipay_refunds.csv")
            rfPreview.errorCount shouldBe 0
            rfPreview.rows shouldHaveSize 2
            val rfCommit = fixture.importer.commit(rfPreview, env.defaultLedgerId, skipDuplicates = true)
            rfCommit.linkedRefundCount shouldBe 1
            rfCommit.batch.skippedCount shouldBe 1
            val importedReviewRefund = db.txRepo.getById(rfCommit.importedTransactionIds.single()).shouldNotBeNull()
            importedReviewRefund.refundOfId shouldBe reviewParent.id
            importedReviewRefund.reviewState shouldBe TransactionReviewState.REVIEW
            importedReviewRefund.categoryId shouldBe env.expDiningId
            importedReviewRefund.accountEffectCents shouldBe 0L

            // Re-previewing the same refund CSV marks the already-imported distinct refund ID as duplicate
            val rfSecondPreview = fixture.importer.preview(refundCsvBytes, "alipay_refunds.csv")
            rfSecondPreview.duplicateCount shouldBe 1

            // undoBatch refuses to delete an imported parent expense once an external refund links to it
            val batchExpenseCsv = buildAlipayOfficialCsv(
                listOf(
                    listOf("2026-06-15 11:20:00", "餐饮美食", "示例面馆", "", "牛肉面", "支出", "50.00", "支付宝", "交易成功", "ALI2026061500000301", ""),
                ),
            )
            val batchPreview = fixture.importer.preview(batchExpenseCsv, "alipay_expense.csv")
            val batchCommit = fixture.importer.commit(batchPreview, env.defaultLedgerId, skipDuplicates = true)
            val importedParentId = batchCommit.importedTransactionIds.single()
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 1_000L,
                    categoryId = env.incSalaryId,
                    accountId = env.alipayAcc.id,
                    refundOfId = importedParentId,
                    occurredAtMs = anchorEpochMs,
                ),
            )
            db.accountRepo.getById(env.alipayAcc.id).shouldNotBeNull().balanceCents shouldBe 71_000L

            shouldThrow<DomainValidationException> {
                fixture.importer.undoBatch(batchCommit.batch.id)
            }.message.shouldNotBeNull() shouldContain "非本批次关联退款"
            db.txRepo.getById(importedParentId).shouldNotBeNull()

            // 4. Backup Restore + ComputeStatsUseCase: exact netExpense = gross - refunded, income untouched, REVIEW excluded
            assertGlobalDbInvariants(db)
            val statsBefore = fixture.stats.loadForPeriod(env.defaultLedgerId, StatsPeriodType.MONTH, anchorDate)
            statsBefore.grossExpenseCents shouldBe 17_000L
            statsBefore.refundedCents shouldBe 8_000L
            statsBefore.netExpenseCents shouldBe 9_000L
            statsBefore.totalIncomeCents shouldBe 200_000L
            statsBefore.categoryBreakdown.sumOf { it.amountCents } shouldBe 9_000L
            statsBefore.categoryBreakdown.associate { it.categoryName to it.amountCents } shouldBe mapOf(
                "购物消费" to 5_000L,
                "餐饮美食" to 4_000L,
            )

            val backupJson = fixture.backup.exportJson("1.2.0-contract")
            val restoredDb = FakeDomainDatabase()
            val restoredFixture = restoredDb.useCases(clock)
            restoredFixture.backup.restoreFromJson(backupJson)
            assertGlobalDbInvariants(restoredDb)

            val restoredLedgerId = restoredDb.ledgerRepo.getDefault().shouldNotBeNull().id
            val statsAfter = restoredFixture.stats.loadForPeriod(restoredLedgerId, StatsPeriodType.MONTH, anchorDate)
            statsAfter.grossExpenseCents shouldBe 17_000L
            statsAfter.refundedCents shouldBe 8_000L
            statsAfter.netExpenseCents shouldBe 9_000L
            statsAfter.totalIncomeCents shouldBe 200_000L
            statsAfter.categoryBreakdown.sumOf { it.amountCents } shouldBe 9_000L
            statsAfter.categoryBreakdown.associate { it.categoryName to it.amountCents } shouldBe mapOf(
                "购物消费" to 5_000L,
                "餐饮美食" to 4_000L,
            )
        }

    @Test
    fun `contract 3 cross-entry category ssot account-type lock lifecycle guards and routing priority`() =
        runTest {
            val clock = TestClockPort(anchorEpochMs, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val env = seedRichEnvironment(db)

            // 1. Category SSOT across OCR->Capture, Bank->Capture, and WeChat CSV->Import
            val expenseMerchants = listOf(
                "瑞幸咖啡" to "餐饮美食",
                "上海地铁乘车码" to "交通出行",
                "新华书店" to "学习教育",
            )
            expenseMerchants.forEach { (merchant, expected) ->
                MerchantLexicon.inferCategory(merchant, Direction.EXPENSE) shouldBe expected
            }
            MerchantLexicon.inferCategory("代发工资", Direction.INCOME) shouldBe "工资薪酬"

            // Path 1: OCR -> CapturePipelineUseCase
            expenseMerchants.forEachIndexed { idx, (merchant, expectedCat) ->
                val txId = "OCRSSOT000000000${idx + 1}"
                val lines = buildExpenseOcrLines(merchant, "12.00", txId)
                val parsed = LocalOcrBillParser.parse(
                    lines = lines,
                    width = 1080,
                    height = 2400,
                    capturedAt = anchorEpochMs,
                    livePaymentAt = anchorEpochMs,
                    expenseOnly = true,
                    origin = "ocr:${PaymentApps.WECHAT}",
                ).shouldNotBeNull()
                parsed.category shouldBe expectedCat
                val ready = fixture.capture.prepareCandidate(
                    capture = Capture(Source.OCR, "ocr:${PaymentApps.WECHAT}", lines.joinToString("\n") { it.text }, anchorEpochMs),
                    bill = parsed,
                    eventKey = "ev_ssot_ocr_exp_$idx",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val saved = fixture.capture.commitCandidate(ready.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved.summary.categoryName shouldBe expectedCat
            }
            val salaryOcrLines = listOf(
                LocalOcrLine("收款成功", 380, 200, 700, 260),
                LocalOcrLine("到账金额 ¥8000.00", 120, 420, 880, 480),
                LocalOcrLine("交易对方：代发工资", 120, 560, 760, 620),
                LocalOcrLine("交易单号：OCRSSOT0000000004", 120, 660, 920, 720),
            )
            val salaryOcrBill = LocalOcrBillParser.parse(
                lines = salaryOcrLines,
                width = 1080,
                height = 2400,
                capturedAt = anchorEpochMs,
                livePaymentAt = anchorEpochMs,
                expenseOnly = false,
                origin = "ocr:${PaymentApps.ABC_BANK}",
            ).shouldNotBeNull()
            salaryOcrBill.direction shouldBe Direction.INCOME
            salaryOcrBill.category shouldBe "工资薪酬"
            val salaryOcrReady = fixture.capture.prepareCandidate(
                capture = Capture(Source.OCR, "ocr:${PaymentApps.ABC_BANK}", salaryOcrLines.joinToString("\n") { it.text }, anchorEpochMs),
                bill = salaryOcrBill,
                eventKey = "ev_ssot_ocr_inc_salary",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val salaryOcrSaved = fixture.capture.commitCandidate(salaryOcrReady.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            salaryOcrSaved.summary.categoryName shouldBe "工资薪酬"

            // Path 2: Bank Notification -> CapturePipelineUseCase
            expenseMerchants.forEachIndexed { idx, (merchant, expectedCat) ->
                val bankRes = BankNotificationParser.parse(
                    packageName = "cmb.pb",
                    title = "招商银行",
                    body = "您尾号为1001的招行储蓄卡于06月15日10:0${idx + 1}在${merchant}消费25.00元，余额9999.00元。",
                    postedAtMs = anchorEpochMs,
                    zoneId = shanghai,
                )
                bankRes.reason shouldBe "matched_expense"
                val parsed = bankRes.parsed.shouldNotBeNull()
                val bill = parsed.toParsedBill()
                bill.category shouldBe expectedCat
                val ready = fixture.capture.prepareCandidate(
                    capture = parsed.toCapture(anchorEpochMs),
                    bill = bill,
                    eventKey = "ev_ssot_bank_exp_$idx",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val saved = fixture.capture.commitCandidate(ready.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved.summary.categoryName shouldBe expectedCat
                saved.summary.accountName shouldBe "招行储蓄卡(1001)"
            }
            val salaryBankRes = BankNotificationParser.parse(
                packageName = "cmb.pb",
                title = "招商银行",
                body = "您尾号为1001的招行储蓄卡于06月15日09:00代发工资5000.00元，余额19999.00元。",
                postedAtMs = anchorEpochMs,
                zoneId = shanghai,
            )
            salaryBankRes.reason shouldBe "matched_income"
            val salaryBankParsed = salaryBankRes.parsed.shouldNotBeNull()
            salaryBankParsed.toParsedBill().category shouldBe "工资薪酬"
            val salaryBankReady = fixture.capture.prepareCandidate(
                capture = salaryBankParsed.toCapture(anchorEpochMs),
                bill = salaryBankParsed.toParsedBill(),
                eventKey = "ev_ssot_bank_inc_salary",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            val salaryBankSaved = fixture.capture.commitCandidate(salaryBankReady.candidate)
                .shouldBeInstanceOf<CaptureIngestResult.Saved>()
            salaryBankSaved.summary.categoryName shouldBe "工资薪酬"

            // Path 3: WeChat Official CSV -> ImportBillsUseCase
            val ssotCsvBytes = buildWechatOfficialCsv(
                listOf(
                    listOf("2026-06-15 10:10:00", "商户消费", "瑞幸咖啡", "拿铁", "支出", "¥38.00", "微信零钱", "支付成功", "WXSSOT0000000001", "M1", "/"),
                    listOf("2026-06-15 10:15:00", "商户消费", "上海地铁乘车码", "地铁出行", "支出", "¥38.00", "微信零钱", "支付成功", "WXSSOT0000000002", "M2", "/"),
                    listOf("2026-06-15 10:20:00", "商户消费", "新华书店", "图书", "支出", "¥38.00", "微信零钱", "支付成功", "WXSSOT0000000003", "M3", "/"),
                    listOf("2026-06-15 10:25:00", "代发工资", "示例公司", "月度工资", "收入", "¥6000.00", "微信零钱", "已存入零钱", "WXSSOT0000000004", "M4", "/"),
                    listOf("2026-06-15 10:30:00", "转账", "示例好友", "微信转账", "收入", "¥50.00", "微信零钱", "已存入零钱", "WXSSOT0000000005", "M5", "/"),
                ),
            )
            val ssotPreview = fixture.importer.preview(ssotCsvBytes, "wechat_ssot.csv")
            ssotPreview.errorCount shouldBe 0
            val ssotCommit = fixture.importer.commit(ssotPreview, env.defaultLedgerId, skipDuplicates = true)
            ssotCommit.importedTransactionIds shouldHaveSize 5
            val categoriesById = db.categoryRepo.getAll(includeArchived = true).associateBy { it.id }
            val importedCatNames = ssotCommit.importedTransactionIds.map { txId ->
                val tx = db.txRepo.getById(txId).shouldNotBeNull()
                val cat = categoriesById[tx.categoryId].shouldNotBeNull()
                val expectedDir = if (tx.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                cat.direction shouldBe expectedDir
                cat.name
            }
            importedCatNames shouldBe listOf("餐饮美食", "交通出行", "学习教育", "工资薪酬", "转账收款")

            // 2. RefundCategoryPolicy via CommitTransactionUseCase & LedgerManagementUseCase.saveTransaction
            val policyRoot = fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 8_000L,
                    categoryId = env.expDiningId,
                    accountId = env.wechatAcc.id,
                    merchant = "示例烘焙店",
                    occurredAtMs = anchorEpochMs,
                ),
            )
            val managedRefund = fixture.manage.saveTransaction(
                draft = TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 2_000L,
                    categoryId = env.incSalaryId,
                    accountId = env.wechatAcc.id,
                    refundOfId = policyRoot.id,
                    merchant = "示例烘焙店",
                    occurredAtMs = anchorEpochMs + 1_000L,
                ),
                editTransactionId = null,
            )
            managedRefund.categoryId shouldBe env.expDiningId

            val editedManagedRefund = fixture.manage.saveTransaction(
                draft = TransactionDraft(
                    uid = managedRefund.uid,
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 2_500L,
                    categoryId = env.incTransferId,
                    accountId = env.wechatAcc.id,
                    refundOfId = policyRoot.id,
                    merchant = "示例烘焙店",
                    occurredAtMs = anchorEpochMs + 1_000L,
                ),
                editTransactionId = managedRefund.id,
            )
            editedManagedRefund.categoryId shouldBe env.expDiningId

            // Batch delete deletes child REFUND before parent EXPENSE regardless of set order
            val balanceBeforePairDelete = db.accountRepo.getById(env.wechatAcc.id).shouldNotBeNull().balanceCents
            val deletedPair = fixture.manage.deleteTransactionsBatch(linkedSetOf(policyRoot.id, editedManagedRefund.id))
            deletedPair shouldBe 2
            db.accountRepo.getById(env.wechatAcc.id).shouldNotBeNull().balanceCents shouldBe
                (balanceBeforePairDelete + 8_000L - 2_500L)

            // 3. Account-type lock (ASSET<->LIABILITY allowed before history; blocked after history from ANY of the 5 entries)
            val flexId = fixture.manage.saveAccount(
                Account(
                    uid = "acc_flex",
                    name = "可切换新账户",
                    nameNormalized = "",
                    accountType = AccountType.ASSET,
                    initialBalanceCents = 5_000L,
                ),
            )
            val flexLiability = db.accountRepo.getById(flexId).shouldNotBeNull().copy(
                accountType = AccountType.LIABILITY,
                creditLimitCents = 100_000L,
                billDay = 5,
                repayDay = 25,
            )
            fixture.manage.saveAccount(flexLiability)
            db.accountRepo.getById(flexId).shouldNotBeNull().accountType shouldBe AccountType.LIABILITY
            fixture.manage.saveAccount(
                db.accountRepo.getById(flexId).shouldNotBeNull().copy(accountType = AccountType.ASSET),
            )
            val flexBackToAsset = db.accountRepo.getById(flexId).shouldNotBeNull()
            flexBackToAsset.accountType shouldBe AccountType.ASSET
            flexBackToAsset.creditLimitCents.shouldBeNull()
            flexBackToAsset.billDay.shouldBeNull()
            flexBackToAsset.repayDay.shouldBeNull()

            // Entry-specific history locks (Manual, Capture, Recurring, Import)
            val accManual = db.seedAccount("acc_lock_manual", "手工锁定账户", AccountType.ASSET, 10_000L)
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 1_000L,
                    categoryId = env.expOtherId,
                    accountId = accManual.id,
                    occurredAtMs = anchorEpochMs,
                ),
            )
            shouldThrow<DomainValidationException> {
                fixture.manage.saveAccount(db.accountRepo.getById(accManual.id).shouldNotBeNull().copy(accountType = AccountType.LIABILITY))
            }.message.shouldNotBeNull() shouldContain "不可切换资产/负债属性"

            val accCapture = db.seedAccount("acc_lock_capture", "捕获锁定卡(3003)", AccountType.ASSET, 10_000L)
            val lockBankParsed = BankNotificationParser.parse(
                packageName = "cmb.pb",
                title = "招商银行",
                body = "您尾号为3003的招行储蓄卡于06月15日11:10在示例商铺消费15.00元，余额9985.00元。",
                postedAtMs = anchorEpochMs,
                zoneId = shanghai,
            ).parsed.shouldNotBeNull()
            val lockCapReady = fixture.capture.prepareCandidate(
                capture = lockBankParsed.toCapture(anchorEpochMs),
                bill = lockBankParsed.toParsedBill(),
                eventKey = "ev_lock_capture_3003",
                requireReview = false,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            lockCapReady.candidate.accountId shouldBe accCapture.id
            fixture.capture.commitCandidate(lockCapReady.candidate).shouldBeInstanceOf<CaptureIngestResult.Saved>()
            shouldThrow<DomainValidationException> {
                fixture.manage.saveAccount(db.accountRepo.getById(accCapture.id).shouldNotBeNull().copy(accountType = AccountType.LIABILITY))
            }.message.shouldNotBeNull() shouldContain "不可切换资产/负债属性"

            val accRecurring = db.seedAccount("acc_lock_recurring", "周期锁定账户", AccountType.ASSET, 20_000L)
            fixture.manage.saveRecurringRule(
                RecurringRule(
                    uid = "rec_lock_acc",
                    name = "周期锁定扣款",
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2_000L,
                    categoryId = env.expOtherId,
                    accountId = accRecurring.id,
                    frequency = RecurrenceFrequency.MONTHLY,
                    dayOfMonth = 15,
                    timeOfDayMinutes = 8 * 60,
                    startEpochDay = anchorDate.toEpochDay(),
                    nextDueEpochDay = anchorDate.toEpochDay(),
                ),
            )
            fixture.recurring.runDue().createdCount shouldBe 1
            shouldThrow<DomainValidationException> {
                fixture.manage.saveAccount(db.accountRepo.getById(accRecurring.id).shouldNotBeNull().copy(accountType = AccountType.LIABILITY))
            }.message.shouldNotBeNull() shouldContain "不可切换资产/负债属性"

            val accImport = db.seedAccount("acc_lock_import", "导入锁定账户", AccountType.ASSET, 20_000L)
            val importLockCsv = buildWechatOfficialCsv(
                listOf(
                    listOf("2026-06-15 11:40:00", "商户消费", "示例便利店", "零食", "支出", "¥18.00", "导入锁定账户", "支付成功", "WXLOCK000000000001", "ML1", "/"),
                ),
            )
            val importLockPreview = fixture.importer.preview(importLockCsv, "lock_import.csv")
            fixture.importer.commit(importLockPreview, env.defaultLedgerId).importedTransactionIds shouldHaveSize 1
            shouldThrow<DomainValidationException> {
                fixture.manage.saveAccount(db.accountRepo.getById(accImport.id).shouldNotBeNull().copy(accountType = AccountType.LIABILITY))
            }.message.shouldNotBeNull() shouldContain "不可切换资产/负债属性"

            // Account archive-on-history + restore & Category duplicate/system guards
            fixture.manage.deleteOrArchiveAccount(accManual.id).shouldBeFalse()
            db.accountRepo.getById(accManual.id).shouldNotBeNull().isArchived.shouldBeTrue()
            fixture.manage.restoreAccount(accManual.id).isArchived.shouldBeFalse()

            val customCatId = fixture.manage.saveCategory(
                Category(uid = "", name = "咖啡甜品", direction = Direction.EXPENSE, isSystem = false),
            )
            shouldThrow<DomainValidationException> {
                fixture.manage.saveCategory(Category(uid = "", name = "咖啡甜品", direction = Direction.EXPENSE))
            }.message.shouldNotBeNull() shouldContain "已存在分类"
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 1_600L,
                    categoryId = customCatId,
                    accountId = env.wechatAcc.id,
                    merchant = "示例手工茶馆",
                    occurredAtMs = anchorEpochMs,
                ),
            )
            fixture.manage.deleteCategory(customCatId).shouldBeFalse()
            shouldThrow<DomainValidationException> {
                fixture.manage.saveCategory(Category(uid = "", name = "咖啡甜品", direction = Direction.EXPENSE))
            }.message.shouldNotBeNull() shouldContain "已归档分类"
            fixture.manage.restoreCategory(customCatId).isArchived.shouldBeFalse()
            shouldThrow<DomainValidationException> {
                fixture.manage.deleteCategory(env.expOtherId)
            }.message.shouldNotBeNull() shouldContain "系统默认"

            // 4. Routing priority: explicit card tail & sub-channel 花呗 beat learned merchant preference, surviving Backup Restore
            fixture.capture.learnMerchantPreference(
                direction = Direction.EXPENSE,
                merchant = "星巴克咖啡",
                categoryId = env.expDiningId,
                accountId = env.wechatAcc.id,
            )
            // Edit-time learning on a manual transaction records category preference silently
            val teaTx = fixture.commit.add(
                TransactionDraft(
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2_400L,
                    categoryId = env.expOtherId,
                    accountId = env.wechatAcc.id,
                    merchant = "示例手冲茶馆",
                    occurredAtMs = anchorEpochMs,
                ),
            )
            fixture.manage.saveTransaction(
                draft = TransactionDraft(
                    uid = teaTx.uid,
                    ledgerId = env.defaultLedgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2_400L,
                    categoryId = env.expDiningId,
                    accountId = env.wechatAcc.id,
                    merchant = "示例手冲茶馆",
                    occurredAtMs = anchorEpochMs,
                ),
                editTransactionId = teaTx.id,
            )

            suspend fun assertRoutingPriority(targetFixture: DomainTestFixture, suffix: String) {
                // Baseline: plain Alipay OCR without card tail or sub-channel -> learned merchant account (微信零钱)
                val plainLines = buildExpenseOcrLines("星巴克咖啡", "31.00", "ROUTEPLAIN00000$suffix")
                val plainBill = LocalOcrBillParser.parse(
                    lines = plainLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = anchorEpochMs,
                    livePaymentAt = anchorEpochMs,
                    expenseOnly = true,
                    origin = "ocr:${PaymentApps.ALIPAY}",
                ).shouldNotBeNull()
                val plainReady = targetFixture.capture.prepareCandidate(
                    capture = Capture(Source.OCR, "ocr:${PaymentApps.ALIPAY}", plainLines.joinToString("\n") { it.text }, anchorEpochMs),
                    bill = plainBill,
                    eventKey = "ev_route_plain_$suffix",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                plainReady.candidate.accountName shouldBe "微信零钱"
                plainReady.candidate.categoryName shouldBe "餐饮美食"

                // Explicit sub-channel (花呗) beats learned 微信零钱
                val huabeiLines = buildExpenseOcrLines(
                    merchant = "星巴克咖啡",
                    amountYuan = "32.00",
                    txId = "ROUTEHUABEI000$suffix",
                    extraMethodLine = "支付方式：花呗",
                )
                val huabeiBill = LocalOcrBillParser.parse(
                    lines = huabeiLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = anchorEpochMs,
                    livePaymentAt = anchorEpochMs,
                    expenseOnly = true,
                    origin = "ocr:${PaymentApps.ALIPAY}",
                ).shouldNotBeNull()
                val huabeiReady = targetFixture.capture.prepareCandidate(
                    capture = Capture(Source.OCR, "ocr:${PaymentApps.ALIPAY}", huabeiLines.joinToString("\n") { it.text }, anchorEpochMs),
                    bill = huabeiBill,
                    eventKey = "ev_route_huabei_$suffix",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                huabeiReady.candidate.accountName shouldBe "花呗"
                huabeiReady.candidate.categoryName shouldBe "餐饮美食"

                // Explicit 4-digit card tail (2002) beats learned 微信零钱
                val tailParsed = BankNotificationParser.parse(
                    packageName = "com.android.bankabc",
                    title = "中国农业银行",
                    body = "您尾号为2002的农行信用卡于06月15日12:15在星巴克咖啡消费33.00元，余额1000.00元。",
                    postedAtMs = anchorEpochMs,
                    zoneId = shanghai,
                ).parsed.shouldNotBeNull()
                val tailReady = targetFixture.capture.prepareCandidate(
                    capture = tailParsed.toCapture(anchorEpochMs),
                    bill = tailParsed.toParsedBill(),
                    eventKey = "ev_route_tail_$suffix",
                    requireReview = false,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                tailReady.candidate.accountName shouldBe "农行信用卡(2002)"
                tailReady.candidate.categoryName shouldBe "餐饮美食"
            }

            assertRoutingPriority(fixture, "01")

            // 5. Backup Restore preserves Entry-5 account-type lock, merchant rules, and routing priority
            assertGlobalDbInvariants(db)
            val backupJson = fixture.backup.exportJson("1.2.0-contract")
            val restoredDb = FakeDomainDatabase()
            val restoredFixture = restoredDb.useCases(clock)
            val restoreSummary = restoredFixture.backup.restoreFromJson(backupJson)
            restoreSummary.merchantRuleCount shouldBe 2
            assertGlobalDbInvariants(restoredDb)

            // Entry-5 lock: accounts with restored history cannot flip ASSET <-> LIABILITY
            val restoredLockedAcc = restoredDb.accountRepo.getByUid("acc_lock_manual").shouldNotBeNull()
            shouldThrow<DomainValidationException> {
                restoredFixture.manage.saveAccount(restoredLockedAcc.copy(accountType = AccountType.LIABILITY))
            }.message.shouldNotBeNull() shouldContain "不可切换资产/负债属性"

            // Untouched account with zero history after restore can still switch cleanly
            val restoredFlexAcc = restoredDb.accountRepo.getByUid("acc_flex").shouldNotBeNull()
            restoredFixture.manage.saveAccount(restoredFlexAcc.copy(accountType = AccountType.LIABILITY))
            restoredDb.accountRepo.getByUid("acc_flex").shouldNotBeNull().accountType shouldBe AccountType.LIABILITY

            // Learned merchant rule + card-tail / 花呗 priority survive Backup Restore intact
            assertRoutingPriority(restoredFixture, "02")
        }
}
