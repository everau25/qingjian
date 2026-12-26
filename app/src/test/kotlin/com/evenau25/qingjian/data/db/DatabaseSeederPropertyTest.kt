/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.state.accountGroupLabel
import com.evenau25.qingjian.ui.state.accountKindGroupKey
import com.evenau25.qingjian.ui.state.accountKindOptions
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Property-based & real-SQLite tests for T1 default-account generalization (`BUG-T1-SEEDER`):
 * - Fresh [DatabaseSeeder.seedIfEmpty] seeds exactly 3 general accounts (`微信零钱`, `支付宝`, `现金`)
 *   with `sortOrder` 0, 1, 2, zero default `农业银行` / `bank_abc`, and `account_channel_defaults`
 *   seeded strictly with `wechat`, `default`, and `alipay` (no `abc`).
 * - Repeated `seedIfEmpty` invocations are strictly idempotent and never overwrite existing user
 *   accounts (including legacy users' existing `农业银行` accounts).
 * - `accountKindOptions(AccountType.ASSET)` removes hardcoded `"bank_abc" to "农业银行"` while
 *   keeping `"bank" to "银行储蓄"` and preserving legacy `accountKindGroupKey` compatibility.
 */
@OptIn(ExperimentalKotest::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DatabaseSeederPropertyTest {

    private companion object {
        val dbSeq = AtomicInteger(0)
    }

    private val appContext: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun clockAt(epochMsRef: AtomicLong): ClockPort = object : ClockPort {
        override fun nowMillis(): Long = epochMsRef.get()
        override fun today(zoneId: ZoneId): LocalDate =
            Instant.ofEpochMilli(nowMillis()).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
        override fun elapsedRealtimeMs(): Long = 10_000L
    }

    @Test
    fun `BUG-T1-SEEDER fresh database seeds exactly 3 general accounts without ABC and stays idempotent`() =
        runBugProperty(
            bugId = "BUG-T1-SEEDER",
            testName = "fresh_seed_three_general_accounts_and_idempotency",
        ) { config ->
            val boundedConfig = config.copy(iterations = minOf(config.iterations ?: 25, 25))
            val tsArb = Arb.long(1_700_000_000_000L..1_800_000_000_000L)
                .withEdgecases(1_760_000_000_000L)
            val repeatsArb = Arb.int(1..5).withEdgecases(1, 2, 5)

            checkAll(boundedConfig, tsArb, repeatsArb) { firstTs, repeatCalls ->
                val db = Room.inMemoryDatabaseBuilder(appContext, QingJianDatabase::class.java)
                    .allowMainThreadQueries()
                    .build()
                try {
                    val nowRef = AtomicLong(firstTs)
                    val clock = clockAt(nowRef)
                    repeat(repeatCalls) { step ->
                        nowRef.set(firstTs + step * 60_000L)
                        DatabaseSeeder.seedIfEmpty(db, clock)
                    }

                    val ledgers = db.ledgerDao().getAll()
                    ledgers shouldHaveSize 1
                    ledgers.single().uid shouldBe DatabaseSeeder.DEFAULT_LEDGER_UID
                    ledgers.single().isDefault.shouldBeTrue()

                    val accounts = db.accountDao().getAll(includeArchived = true)
                    accounts shouldHaveSize 3
                    accounts.map { it.name } shouldContainExactly listOf("微信零钱", "支付宝", "现金")
                    accounts.map { it.sortOrder } shouldContainExactly listOf(0, 1, 2)
                    accounts.map { it.kind } shouldContainExactly listOf("wechat", "alipay", "cash")
                    accounts.map { it.iconKey } shouldContainExactly listOf(
                        "account_wechat",
                        "account_alipay",
                        "account_cash",
                    )
                    accounts.all { it.accountType == AccountType.ASSET.name }.shouldBeTrue()
                    accounts.all { !it.isArchived && it.includeInNetWorth }.shouldBeTrue()
                    accounts.all { it.createdAtMs == firstTs && it.updatedAtMs == firstTs }.shouldBeTrue()
                    accounts.any {
                        it.uid == "acc_abc" || it.kind == "bank_abc" || it.name.contains("农业银行") || it.name.contains("农行")
                    }.shouldBeFalse()

                    val wechatId = accounts[0].id
                    val alipayId = accounts[1].id
                    val defaults = db.channelDefaultDao().getAll()
                    defaults shouldHaveSize 3
                    defaults.associate { it.channel to it.accountId } shouldBe mapOf(
                        "wechat" to wechatId,
                        "default" to wechatId,
                        "alipay" to alipayId,
                    )
                    db.channelDefaultDao().getAccountId("abc").shouldBeNull()
                } finally {
                    db.close()
                }
            }
        }

    @Test
    fun `BUG-T1-SEEDER existing user accounts including legacy ABC are never overwritten on subsequent seed`() =
        runBugProperty(
            bugId = "BUG-T1-SEEDER",
            testName = "existing_accounts_guard_preserves_legacy_user_data",
        ) { config ->
            val boundedConfig = config.copy(iterations = minOf(config.iterations ?: 20, 20))
            val existingSeedArb = Arb.element(
                Triple("acc_legacy_abc", "农业银行", "bank_abc"),
                Triple("acc_custom", "工资卡", "bank"),
                Triple("acc_wallet", "日常零钱", "ewallet"),
            )
            checkAll(
                boundedConfig,
                existingSeedArb,
                Arb.long(0L..500_000L),
                Arb.boolean(),
            ) { (uid, name, kind), balanceCents, isArchived ->
                val db = Room.inMemoryDatabaseBuilder(appContext, QingJianDatabase::class.java)
                    .allowMainThreadQueries()
                    .build()
                try {
                    val existingId = db.accountDao().insert(
                        AccountEntity(
                            uid = uid,
                            name = name,
                            nameNormalized = normalizeAccountName(name),
                            accountType = AccountType.ASSET.name,
                            kind = kind,
                            iconKey = if (kind == "bank_abc") "account_bank_abc" else "account_bank",
                            colorHex = "#1A7F72",
                            initialBalanceCents = balanceCents,
                            balanceCents = balanceCents,
                            includeInNetWorth = true,
                            isArchived = isArchived,
                            sortOrder = 7,
                            note = "legacy",
                            createdAtMs = 1_700_000_000_000L,
                            updatedAtMs = 1_700_000_000_000L,
                        ),
                    )
                    val clock = clockAt(AtomicLong(1_760_000_000_000L))
                    DatabaseSeeder.seedIfEmpty(db, clock)
                    DatabaseSeeder.seedIfEmpty(db, clock)

                    val accounts = db.accountDao().getAll(includeArchived = true)
                    accounts shouldHaveSize 1
                    accounts.single().id shouldBe existingId
                    accounts.single().name shouldBe name
                    accounts.single().kind shouldBe kind
                    accounts.single().balanceCents shouldBe balanceCents
                    accounts.single().isArchived shouldBe isArchived
                    db.channelDefaultDao().getAll() shouldHaveSize 0
                } finally {
                    db.close()
                }
            }
        }

    @Test
    fun `BUG-T1-SEEDER real file-backed QingJianDatabase open and seed creates 3 accounts and 3 defaults cleanly`() {
        runBlocking {
            val dbName = "seeder_pbt_${dbSeq.incrementAndGet()}.db"
            appContext.deleteDatabase(dbName)
            val db = QingJianDatabase.open(
                context = appContext,
                dbName = dbName,
                allowMainThreadQueries = true,
            )
            try {
                val clock = clockAt(AtomicLong(1_760_000_000_000L))
                DatabaseSeeder.seedIfEmpty(db, clock)
                DatabaseSeeder.seedIfEmpty(db, clock)

                val accounts = db.accountDao().getAll(includeArchived = true)
                accounts shouldHaveSize 3
                accounts.map { it.name } shouldContainExactly listOf("微信零钱", "支付宝", "现金")
                accounts.map { it.sortOrder } shouldContainExactly listOf(0, 1, 2)

                val defaults = db.channelDefaultDao().getAll()
                defaults shouldHaveSize 3
                defaults.map { it.channel }.toSet() shouldBe setOf("wechat", "default", "alipay")
                db.channelDefaultDao().getAccountId("abc").shouldBeNull()
            } finally {
                db.close()
                appContext.deleteDatabase(dbName)
            }
        }
    }

    @Test
    fun `BUG-T1-SEEDER accountKindOptions removes bank_abc while accountKindGroupKey keeps legacy bank compatibility`() =
        runBugProperty(
            bugId = "BUG-T1-SEEDER",
            testName = "account_kind_options_and_legacy_bank_group_compat",
        ) { config ->
            val assetOptions = accountKindOptions(AccountType.ASSET)
            assetOptions.any { it.first == "bank_abc" || it.second == "农业银行" }.shouldBeFalse()
            assetOptions.any { it.first == "bank" && it.second == "银行储蓄" }.shouldBeTrue()

            val bankKindArb = Arb.element("bank", "bank_abc", "bank_icbc", "bank_cmb", "bank_debit")
            checkAll(config, bankKindArb, Arb.boolean()) { kind, isLiability ->
                val account = Account(
                    id = 1L,
                    uid = "acc-legacy-$kind",
                    name = "测试银行卡",
                    nameNormalized = normalizeAccountName("测试银行卡"),
                    accountType = if (isLiability) AccountType.LIABILITY else AccountType.ASSET,
                    kind = kind,
                )
                val groupKey = accountKindGroupKey(account)
                if (isLiability) {
                    groupKey shouldBe "liability"
                    accountGroupLabel(groupKey) shouldBe "信用负债"
                } else {
                    groupKey shouldBe "bank"
                    accountGroupLabel(groupKey) shouldBe "银行储蓄"
                }
            }
        }
}
