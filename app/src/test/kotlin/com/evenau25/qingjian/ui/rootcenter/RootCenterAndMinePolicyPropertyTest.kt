/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.rootcenter

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.Lifecycle
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.collection
import io.kotest.property.exhaustive.enum
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File

/**
 * Unit & property-based tests for `BUG-030c`:
 * 1. Bank notification "全选默认 / 全部关闭" preserves independent WeChat fallback switch orthogonally
 *    (including atomic DataStore persistence via [AppPreferencesRepository.updateEnabledBankNotifyIds]).
 * 2. Auto-capture target ledger display matches backend `CapturePipelineUseCase` + `LedgerDao.getDefault()`
 *    (`ORDER BY is_default DESC, sort_order ASC, id ASC LIMIT 1`), never `state.activeLedger`.
 * 3. Dry-run preview feedback message truthfully reflects overlay/notification/style states.
 * 4. Both `RootCenterScreen` and `MineHubScreen` refresh permissions on `Lifecycle.Event.ON_RESUME`,
 *    and `RootCenterCards` exposes basic `POST_NOTIFICATIONS` status.
 */
@OptIn(ExperimentalKotest::class)
class RootCenterAndMinePolicyPropertyTest {

    @Test
    fun `BUG-030c bank notify toggle-all strictly preserves independent WeChat switch`() = runBugProperty(
        bugId = "BUG-030c",
        testName = "bank_notify_toggle_all_preserves_wechat_switch",
    ) { config ->
        val allBankIds = BankNotificationApp.entries.map { it.id }
        val subsetArb = Arb.list(Arb.boolean(), allBankIds.size..allBankIds.size)
            .map { flags ->
                buildSet {
                    allBankIds.forEachIndexed { idx, id -> if (flags[idx]) add(id) }
                }
            }
            .withEdgecases(
                emptySet(),
                allBankIds.toSet(),
                setOf(BankNotificationApp.WECHAT_NOTIFY.id),
                BankNotificationApp.defaultEnabledIds,
            )

        checkAll(config, subsetArb, Arb.boolean()) { currentIds, enableAllDefaults ->
            val hadWechat = BankNotificationApp.WECHAT_NOTIFY.id in currentIds
            val next = computeBankNotifyToggleAllIds(currentIds, enableAllDefaults)

            (BankNotificationApp.WECHAT_NOTIFY.id in next) shouldBe hadWechat
            val standardOnly = next - BankNotificationApp.WECHAT_NOTIFY.id
            if (enableAllDefaults) {
                standardOnly shouldContainExactlyInAnyOrder BankNotificationApp.defaultEnabledIds
            } else {
                standardOnly shouldBe emptySet()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `BUG-030c AppPreferencesRepository updateEnabledBankNotifyIds atomically preserves WeChat in DataStore`() =
        runTest {
            val backingStore = object : DataStore<Preferences> {
                private val mutex = Mutex()
                private val state = MutableStateFlow(emptyPreferences())
                override val data: Flow<Preferences> = state
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                    mutex.withLock {
                        val updated = transform(state.value)
                        state.value = updated
                        updated
                    }
            }
            val repo = AppPreferencesRepository(dataStore = backingStore, scope = backgroundScope)
            runCurrent()
            repo.isLoaded.value.shouldBeTrue()

            // User enables WeChat fallback, then disables one bank, then taps "全选默认"
            repo.setBankNotifyAppEnabled(BankNotificationApp.WECHAT_NOTIFY.id, true)
            runCurrent()
            repo.current.enabledBankNotifyIds shouldContain BankNotificationApp.WECHAT_NOTIFY.id

            repo.setBankNotifyAppEnabled(BankNotificationApp.ABC.id, false)
            runCurrent()
            repo.current.enabledBankNotifyIds shouldContain BankNotificationApp.WECHAT_NOTIFY.id
            repo.current.enabledBankNotifyIds shouldNotContain BankNotificationApp.ABC.id

            repo.updateEnabledBankNotifyIds { current ->
                computeBankNotifyToggleAllIds(current, enableAllDefaults = true)
            }
            runCurrent()

            val afterSelectAll = repo.current.enabledBankNotifyIds
            afterSelectAll shouldContain BankNotificationApp.WECHAT_NOTIFY.id
            afterSelectAll shouldContain BankNotificationApp.ABC.id
            (afterSelectAll - BankNotificationApp.WECHAT_NOTIFY.id) shouldContainExactlyInAnyOrder
                BankNotificationApp.defaultEnabledIds

            // User taps "全部关闭" on standard sources: WeChat fallback remains enabled
            repo.updateEnabledBankNotifyIds { current ->
                computeBankNotifyToggleAllIds(current, enableAllDefaults = false)
            }
            runCurrent()
            repo.current.enabledBankNotifyIds shouldBe setOf(BankNotificationApp.WECHAT_NOTIFY.id)

            // If WeChat is OFF and user taps "全选默认", WeChat stays OFF
            repo.setBankNotifyAppEnabled(BankNotificationApp.WECHAT_NOTIFY.id, false)
            repo.updateEnabledBankNotifyIds { current ->
                computeBankNotifyToggleAllIds(current, enableAllDefaults = true)
            }
            runCurrent()
            val afterDefaultOnly = repo.current.enabledBankNotifyIds
            afterDefaultOnly shouldNotContain BankNotificationApp.WECHAT_NOTIFY.id
            afterDefaultOnly shouldContainExactlyInAnyOrder BankNotificationApp.defaultEnabledIds
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `P1-2 AppPreferencesRepository setters publish current snapshot synchronously before collector drains and resist stale emissions`() =
        runTest {
            val backingStore = object : DataStore<Preferences> {
                private val mutex = Mutex()
                private val state = MutableStateFlow(emptyPreferences())
                override val data: Flow<Preferences> = state
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                    mutex.withLock {
                        val updated = transform(state.value)
                        state.value = updated
                        updated
                    }
            }
            // Do NOT advance backgroundScope collector (`runCurrent()` intentionally omitted):
            // callers reading `repo.current` right after `set*` (e.g. `syncRootService` / `stopOrSyncRootService`)
            // MUST observe the freshly persisted value immediately without waiting for async flow collection.
            val repo = AppPreferencesRepository(dataStore = backingStore, scope = backgroundScope)

            repo.setAutoBookkeepingEnabled(true)
            repo.current.autoBookkeepingEnabled.shouldBeTrue()
            repo.isLoaded.value.shouldBeTrue()

            repo.setBankNotifyEnabled(false)
            repo.current.bankNotifyEnabled.shouldBeFalse()

            val alipayPkg = com.evenau25.qingjian.core.PaymentApps.allPackageNames.first()
            repo.setPaymentAppEnabled(alipayPkg, false)
            repo.current.enabledPaymentApps shouldNotContain alipayPkg

            repo.setEnabledPaymentApps(setOf(alipayPkg))
            repo.current.enabledPaymentApps shouldBe setOf(alipayPkg)

            repo.setBankNotifyAppEnabled(BankNotificationApp.ABC.id, false)
            repo.current.enabledBankNotifyIds shouldNotContain BankNotificationApp.ABC.id

            repo.updateEnabledBankNotifyIds { current ->
                computeBankNotifyToggleAllIds(current, enableAllDefaults = false)
            }
            repo.current.enabledBankNotifyIds shouldBe emptySet()

            repo.setOverlayCountdownSec(8)
            repo.current.overlayCountdownSec shouldBe 8

            repo.setFeedbackStyle(FeedbackStyle.LIVE_ONLY)
            repo.current.feedbackStyle shouldBe FeedbackStyle.LIVE_ONLY

            // After background collector finally drains, state MUST remain at the latest committed values.
            runCurrent()
            repo.current.autoBookkeepingEnabled.shouldBeTrue()
            repo.current.bankNotifyEnabled.shouldBeFalse()
            repo.current.enabledPaymentApps shouldBe setOf(alipayPkg)
            repo.current.enabledBankNotifyIds shouldBe emptySet()
            repo.current.overlayCountdownSec shouldBe 8
            repo.current.feedbackStyle shouldBe FeedbackStyle.LIVE_ONLY

            // External writer (e.g. DataStoreAppLockRepository setting biometric_lock_enabled) still propagates via collector.
            val lockKey = androidx.datastore.preferences.core.booleanPreferencesKey("biometric_lock_enabled")
            backingStore.updateData { prefs ->
                prefs.toMutablePreferences().apply { this[lockKey] = true }.toPreferences()
            }
            runCurrent()
            repo.current.biometricLockEnabled.shouldBeTrue()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `U-3 AppPreferencesRepository smoothly upgrades catalog v2 to v3 enabling JD and PDD without enabling WeChat or reverting user disables`() =
        runTest {
            val v2IdsKey = androidx.datastore.preferences.core.stringSetPreferencesKey("enabled_bank_notify_ids")
            val catalogVerKey = androidx.datastore.preferences.core.intPreferencesKey("notify_catalog_version")
            // Simulate a v1.2.1 user (catalogVersion = 2) who manually disabled ABC and kept WeChat OFF.
            val v2SavedPrefs = androidx.datastore.preferences.core.preferencesOf(
                v2IdsKey to setOf(BankNotificationApp.ALIPAY_NOTIFY.id, BankNotificationApp.ICBC.id),
                catalogVerKey to 2,
            )
            val backingStore = object : DataStore<Preferences> {
                private val mutex = Mutex()
                private val state = MutableStateFlow(v2SavedPrefs)
                override val data: Flow<Preferences> = state
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                    mutex.withLock {
                        val updated = transform(state.value)
                        state.value = updated
                        updated
                    }
            }
            val repo = AppPreferencesRepository(dataStore = backingStore, scope = backgroundScope)
            runCurrent()
            repo.isLoaded.value.shouldBeTrue()

            val upgraded = repo.current.enabledBankNotifyIds
            upgraded shouldContain "notify_jd"
            upgraded shouldContain "notify_pdd"
            upgraded shouldContain BankNotificationApp.ALIPAY_NOTIFY.id
            upgraded shouldContain BankNotificationApp.ICBC.id
            // Must preserve prior user disables (ABC, CGB) and NEVER turn on opt-in WeChat!
            upgraded shouldNotContain BankNotificationApp.ABC.id
            upgraded shouldNotContain BankNotificationApp.CGB.id
            upgraded shouldNotContain BankNotificationApp.WECHAT_NOTIFY.id
        }

    @Test
    fun `BUG-030c resolveAutoCaptureTargetLedger matches backend default ordering and ignores activeLedger`() =
        runBugProperty(
            bugId = "BUG-030c",
            testName = "resolve_auto_capture_target_ledger_matches_backend_default",
        ) { config ->
            val idArb = Arb.long(1L..50L)
            val sortArb = Arb.int(-5..10)

            checkAll(
                config,
                Arb.list(idArb, 1..8),
                Arb.list(sortArb, 8..8),
                Arb.list(Arb.boolean(), 8..8),
                Arb.long(0L..60L),
            ) { rawIds, sorts, defaults, overrideId ->
                val uniqueIds = rawIds.distinct()
                val ledgers = uniqueIds.mapIndexed { idx, id ->
                    Ledger(
                        id = id,
                        uid = "ledger-$id",
                        name = "账本$id",
                        isDefault = defaults[idx],
                        sortOrder = sorts[idx],
                    )
                }

                val resolved = resolveAutoCaptureTargetLedger(ledgers, overrideId)
                val expected = if (overrideId > 0L && ledgers.any { it.id == overrideId }) {
                    ledgers.first { it.id == overrideId }
                } else {
                    ledgers.sortedWith(
                        compareByDescending<Ledger> { it.isDefault }
                            .thenBy { it.sortOrder }
                            .thenBy { it.id },
                    ).first()
                }
                resolved shouldBe expected
            }

            // Empty list returns null
            resolveAutoCaptureTargetLedger(emptyList(), 0L).shouldBeNull()
            resolveAutoCaptureTargetLedger(emptyList(), 5L).shouldBeNull()

            // Explicit example: activeLedger is #2 (non-default), autoCaptureLedgerId is 0L or deleted #99 -> must resolve #1 (default)
            val defaultLedger = Ledger(id = 1L, uid = "l1", name = "日常账本", isDefault = true, sortOrder = 1)
            val travelLedger = Ledger(id = 2L, uid = "l2", name = "旅游账本", isDefault = false, sortOrder = 0)
            resolveAutoCaptureTargetLedger(listOf(travelLedger, defaultLedger), 0L) shouldBe defaultLedger
            resolveAutoCaptureTargetLedger(listOf(travelLedger, defaultLedger), 99L) shouldBe defaultLedger
            resolveAutoCaptureTargetLedger(listOf(travelLedger, defaultLedger), 2L) shouldBe travelLedger
        }

    @Test
    fun `BUG-030c dryRunPreviewFeedbackMessage accurately reflects all 24 state combinations`() = runBugProperty(
        bugId = "BUG-030c",
        testName = "dry_run_preview_feedback_message_truthfulness",
    ) { config ->
        checkAll(
            config.copy(iterations = 24),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.enum<FeedbackStyle>(),
        ) { overlayShown, overlayAllowed, notifyEnabled, style ->
            val msg = dryRunPreviewFeedbackMessage(
                overlayShown = overlayShown,
                overlayAllowed = overlayAllowed,
                notificationsEnabled = notifyEnabled,
                feedbackStyle = style,
            )
            msg.shouldNotBeBlank()
            if (style == FeedbackStyle.LIVE_ONLY) {
                msg shouldContain "仅实况"
                msg shouldNotContain "未授权悬浮窗"
                msg shouldNotContain "跳过演示预览"
                if (notifyEnabled) {
                    msg shouldContain "已试发实况通知预览"
                } else {
                    msg shouldNotContain "已试发实况通知预览"
                    msg shouldContain "通知"
                }
                return@checkAll
            }
            if (style == FeedbackStyle.OVERLAY_ONLY || !notifyEnabled) {
                msg shouldNotContain "实况通知预览"
            }
            if (overlayShown) {
                msg shouldContain "悬浮确认卡"
            } else if (overlayAllowed) {
                msg shouldNotContain "未授权悬浮窗"
            } else {
                msg shouldContain "未授权悬浮窗"
            }
        }
    }

    @Test
    fun `BUG-030c ON_RESUME refresh filter and screen wiring guards hold`() {
        for (event in Lifecycle.Event.entries) {
            if (event == Lifecycle.Event.ON_RESUME) {
                shouldRefreshPermissionsOnLifecycleEvent(event).shouldBeTrue()
            } else {
                shouldRefreshPermissionsOnLifecycleEvent(event).shouldBeFalse()
            }
        }

        val repoRoot = locateRepoRoot()
        val rootCenter = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/rootcenter/RootCenterScreen.kt",
        ).readText(Charsets.UTF_8)
        val rootCards = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/rootcenter/RootCenterCards.kt",
        ).readText(Charsets.UTF_8)
        val mineHub = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/mine/MineHubScreen.kt",
        ).readText(Charsets.UTF_8)

        rootCenter shouldContain "LocalLifecycleOwner.current"
        rootCenter shouldContain "LifecycleEventObserver"
        rootCenter shouldContain "resolveAutoCaptureTargetLedger"
        rootCenter shouldNotContain "state.activeLedger"

        rootCards shouldContain "POST_NOTIFICATIONS"
        rootCards shouldContain "notificationsEnabled"
        rootCards shouldContain "maskMoneyInMessage"

        mineHub shouldContain "LocalLifecycleOwner.current"
        mineHub shouldContain "Lifecycle.Event.ON_RESUME"
        mineHub shouldContain "maskMoneyInMessage"
    }

    @Test
    fun `P1-21 shouldProbeRootLiveOnRefresh re-probes su on ON_RESUME only when not yet granted and avoids switch noise`() =
        runBugProperty(
            bugId = "P1-21",
            testName = "root_center_live_probe_on_resume_when_ungranted",
        ) { config ->
            val nullableGranted = listOf(null, false, true)
            val visited = mutableSetOf<Triple<Boolean, Boolean, Boolean?>>()

            checkAll(
                config.copy(iterations = 12),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.collection(nullableGranted),
            ) { initialLiveChecked, resumeTickAdvanced, lastGranted ->
                visited += Triple(initialLiveChecked, resumeTickAdvanced, lastGranted)
                val lastTick = 1
                val currentTick = if (resumeTickAdvanced) 2 else 1
                val shouldProbe = shouldProbeRootLiveOnRefresh(
                    initialLiveChecked = initialLiveChecked,
                    resumeRefreshTick = currentTick,
                    lastLiveProbeResumeTick = lastTick,
                    lastSnapshotRootGranted = lastGranted,
                )
                val expected = !initialLiveChecked || (resumeTickAdvanced && lastGranted != true)
                shouldProbe shouldBe expected
            }
            visited.size shouldBe 12

            // Structural guard: RootCenterScreen must wire shouldProbeRootLiveOnRefresh with resumeRefreshTick.
            val repoRoot = locateRepoRoot()
            val rootCenter = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/rootcenter/RootCenterScreen.kt",
            ).readText(Charsets.UTF_8)
            rootCenter shouldContain "shouldProbeRootLiveOnRefresh("
            rootCenter shouldContain "lastLiveProbeResumeTick"
        }

    @Test
    fun `P2-7 recognition task origin labels cover all bank notifications and generic non-ROM copy holds`() {
        // Every BankNotificationApp package under Source.NOTIFICATION resolves to its real bank/channel label (never "手动").
        for (app in BankNotificationApp.entries) {
            for (pkg in app.packageNames) {
                val label = resolveRecognitionTaskOriginLabel(
                    source = com.evenau25.qingjian.core.Source.NOTIFICATION,
                    origin = "${com.evenau25.qingjian.core.bank.ParsedBankNotification.ORIGIN_PREFIX}$pkg",
                )
                label shouldBe app.label
                label shouldNotContain "手动"
            }
        }
        // Unknown notification source falls back to "动账通知", never "手动".
        resolveRecognitionTaskOriginLabel(
            source = com.evenau25.qingjian.core.Source.NOTIFICATION,
            origin = "bank_notify:com.unknown.bank",
        ) shouldBe "动账通知"

        // Screen OCR sources resolve to PaymentApps labels; manual/unknown falls back to "手动".
        for (payApp in com.evenau25.qingjian.core.PaymentApps.entries) {
            resolveRecognitionTaskOriginLabel(
                source = com.evenau25.qingjian.core.Source.OCR,
                origin = "payment_auto:${payApp.packageName}",
            ) shouldBe payApp.label
        }
        resolveRecognitionTaskOriginLabel(
            source = com.evenau25.qingjian.core.Source.IMAGE,
            origin = "manual",
        ) shouldBe "手动"

        // Generic multi-ROM / multi-Root-manager copy checks + SSOT wiring across RootCenterCards & MineHubComponents.
        val repoRoot = locateRepoRoot()
        val rootCards = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/rootcenter/RootCenterCards.kt",
        ).readText(Charsets.UTF_8)
        val mineComponents = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/mine/MineHubComponents.kt",
        ).readText(Charsets.UTF_8)

        rootCards shouldContain "resolveRecognitionTaskOriginLabel("
        rootCards shouldContain "后台保活与 Doze 白名单"
        rootCards shouldNotContain "ColorOS 16"

        mineComponents shouldContain "resolveRecognitionTaskOriginLabel("

        com.evenau25.qingjian.root.RootPrivilegeManager.ROOT_DENIED_MESSAGE shouldNotContain "SukiSU-Ultra"
        com.evenau25.qingjian.root.RootPrivilegeManager.ROOT_DENIED_MESSAGE shouldContain "Root 管理器"
    }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").isFile && File(current, "app/build.gradle.kts").isFile) {
                return current
            }
            val child = File(current, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                return child
            }
            current = current.parentFile
        }
        error("Unable to locate repository root")
    }
}
