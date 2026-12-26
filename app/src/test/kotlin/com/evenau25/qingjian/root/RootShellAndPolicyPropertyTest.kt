/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual as shouldBeLongGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

/**
 * Property-based tests for [ShellRunner], [SuShellRunner], and [RootActivityPolicy]
 * covering `BUG-ROOT-08` and `BUG-ROOT-16`.
 */
class RootShellAndPolicyPropertyTest {

    private val pngMagic = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    @Test
    fun frameFingerprintIsDeterministicAndSensitiveToSingleBitFlip() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "frameFingerprintIsDeterministicAndSensitiveToSingleBitFlip",
    ) { config ->
        val bytesArb = Arb.byteArray(Arb.int(0..4096), Arb.byte())
            .withEdgecases(ByteArray(0), byteArrayOf(0), byteArrayOf(0xFF.toByte()))
        checkAll(config, bytesArb, Arb.int(0..4095), Arb.int(0..7)) { data, rawIdx, bit ->
            val fp1 = ShellRunner.frameFingerprint(data)
            val fp2 = ShellRunner.frameFingerprint(data.copyOf())
            fp1 shouldBe fp2
            fp1.size shouldBe data.size

            if (data.isNotEmpty()) {
                val idx = rawIdx % data.size
                val flipped = data.copyOf()
                flipped[idx] = (flipped[idx].toInt() xor (1 shl bit)).toByte()
                ShellRunner.frameFingerprint(flipped) shouldNotBe fp1
            }
        }
    }

    @Test
    fun isPngNeverThrowsAndMatchesExactEightByteMagic() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "isPngNeverThrowsAndMatchesExactEightByteMagic",
    ) { config ->
        val rawArb = Arb.byteArray(Arb.int(0..1024), Arb.byte())
            .withEdgecases(ByteArray(0), pngMagic.copyOf(7), pngMagic.copyOf())
        val validPngArb = Arb.byteArray(Arb.int(0..512), Arb.byte()).map { pngMagic + it }

        checkAll(config, rawArb) { data ->
            val expected = data.size >= 8 && pngMagic.indices.all { data[it] == pngMagic[it] }
            ShellRunner.isPng(data) shouldBe expected
        }
        checkAll(config, validPngArb, Arb.int(0..7), Arb.int(0..7)) { png, headerIdx, bit ->
            ShellRunner.isPng(png).shouldBeTrue()
            val corrupted = png.copyOf()
            corrupted[headerIdx] = (corrupted[headerIdx].toInt() xor (1 shl bit)).toByte()
            ShellRunner.isPng(corrupted).shouldBeFalse()
        }
    }

    @Test
    fun computeInSampleSizeIsPowerOfTwoWithExactBounds() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "computeInSampleSizeIsPowerOfTwoWithExactBounds",
    ) { config ->
        val dimArb = Arb.choice(
            Arb.int(-10..10_000),
            Arb.of(-1, 0, 1, 2, 1800, 3600, 3601, Int.MAX_VALUE / 2, Int.MAX_VALUE),
        )
        val maxEdgeArb = Arb.choice(
            Arb.int(-10..10_000),
            Arb.of(-1, 0, 1, 720, 1800, Int.MAX_VALUE),
        )
        checkAll(config, dimArb, dimArb, maxEdgeArb) { w, h, maxEdge ->
            val s = ShellRunner.computeInSampleSize(w, h, maxEdge)
            s shouldBeGreaterThanOrEqual 1
            // Exact power of two
            (s and (s - 1)) shouldBe 0

            val longest = maxOf(w, h)
            if (w < 1 || h < 1 || maxEdge < 1 || longest < maxEdge) {
                s shouldBe 1
            } else {
                (longest / s) shouldBeGreaterThanOrEqual maxEdge
                val doubled = s.toLong() * 2L
                (longest.toLong() / doubled < maxEdge.toLong()).shouldBeTrue()
            }
        }
    }

    @Test
    fun postCashierBackoffIsMonotonicAndReasonSetsAreDisjoint() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "postCashierBackoffIsMonotonicAndReasonSetsAreDisjoint",
    ) { config ->
        checkAll(config, Arb.int(1..50), Arb.int(1..50)) { a, b ->
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            RootActivityPolicy.postCashierRetryDelayMs(hi) shouldBeLongGreaterThanOrEqual
                RootActivityPolicy.postCashierRetryDelayMs(lo)
        }

        val reasonArb = Arb.choice(
            Arb.of(
                "no_expense_status",
                "no_meituan_post_cashier_status",
                "ecommerce_prohibited:0",
                "meituan_prohibited:2",
                "amounts_count:0",
                "amounts_count:2",
                "taobao_flash_structure",
                "taobao_structure",
                "non_positive_amount",
                "history_header",
                "sensitive",
                "sensitive_activity",
                "sensitive_text",
                "matched_expense",
                "",
            ),
            Arb.element("ecommerce_prohibited:", "meituan_prohibited:", "amounts_count:", "sensitive")
                .map { "$it${42}" },
            Arb.string(0..40),
        )
        checkAll(config, reasonArb) { reason ->
            val isTransition = RootActivityPolicy.isPostCashierTransitionReason(reason)
            val isAmountWait = RootActivityPolicy.isPostCashierAmountWaitReason(reason)
            (isTransition && isAmountWait).shouldBeFalse()
            if (reason == "history_header" || reason.startsWith("sensitive")) {
                isTransition.shouldBeFalse()
                isAmountWait.shouldBeFalse()
            }
        }
    }

    @Test
    fun terminateAsyncReturnsImmediatelyOffCallerForStubbornProcess() = runBugProperty(
        bugId = "BUG-ROOT-08",
        testName = "terminateAsyncReturnsImmediatelyOffCallerForStubbornProcess",
        iterations = 12,
    ) { config ->
        // Warm up the single-thread terminator executor once so thread startup is not counted.
        val warmupDone = CountDownLatch(1)
        SuShellRunner.terminateAsync(StubbornProcess(blockMs = 1L, ignoreGraceful = false)) {
            warmupDone.countDown()
        }
        warmupDone.await(2, TimeUnit.SECONDS).shouldBeTrue()

        val blockMsArb = Arb.long(300L..1_500L).withEdgecases(300L, 600L, 1_500L)
        val spawned = mutableListOf<StubbornProcess>()
        try {
            checkAll(config, blockMsArb) { blockMs ->
                val proc = StubbornProcess(blockMs = blockMs, ignoreGraceful = true)
                spawned += proc
                val callerThread = Thread.currentThread()
                val startNs = System.nanoTime()
                SuShellRunner.terminateAsync(proc)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                elapsedMs shouldBeLessThan 100L
                val observedThread = proc.destroyThread
                if (observedThread != null) {
                    (observedThread !== callerThread).shouldBeTrue()
                }
            }
            // Verify at least the first stubborn process actually entered terminate on the background thread
            val first = spawned.first()
            first.destroyCalled.await(2, TimeUnit.SECONDS).shouldBeTrue()
            (first.destroyThread !== Thread.currentThread()).shouldBeTrue()
        } finally {
            // Release all latched dummy waitFor calls immediately so executor drains with zero sleep.
            spawned.forEach(StubbornProcess::release)
        }
    }

    @Test
    fun `BUG-ROOT-16 loading and heads-up reminder cues keep payment in progress unless completed or excluded`() = runBugProperty(
        bugId = "BUG-ROOT-16",
        testName = "loading_and_headsup_reminder_keywords_in_progress_gate",
    ) { config ->
        // Pin exact seq 23 truncated loading frame ("正在加..") from real WeChat QR capture.
        val exactSeq23 = listOf("A", "付款", "付款给巴比馒头", "金额", "￥4", "添加备注", "正在加..")
        RootActivityPolicy.isPaymentInProgressText(exactSeq23).shouldBeTrue()

        val cueArb = Arb.of(
            "正在加..",
            "正在加载",
            "交易提醒",
            "支付提醒",
            "付款提醒",
            "动账提醒",
        )
        val completedMarkerArb = Arb.of(
            "支付成功",
            "付款成功",
            "转账成功",
            "交易成功",
            "支付完成",
            "付款完成",
            "已收钱",
            "已收款",
            "收款到账",
        )
        val walletExclusionArb = Arb.of(
            "我的零钱",
            "零钱明细",
            "余额查询",
            "账户明细",
            "交易明细",
            "账单查询",
            "商品详情",
            "猜你喜欢",
        )

        checkAll(
            config,
            cueArb,
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.realisticBillCents().withEdgecases(100L, 400L, 5410L),
            completedMarkerArb,
            walletExclusionArb,
            SyntheticArbs.syntheticRecipientHandle(),
        ) { cue, merchant, cents, completedMarker, exclusionMarker, recipient ->
            val amtStr = Money.format(cents)
            val inProgressTexts = listOf(cue, "耳刚刚", merchant, "¥$amtStr", "完成")
            RootActivityPolicy.isPaymentInProgressText(inProgressTexts).shouldBeTrue()

            // Whitespace-split OCR variants still resolve to in-progress.
            val spacedCue = cue.toCharArray().joinToString(" ")
            RootActivityPolicy.isPaymentInProgressText(listOf(spacedCue, merchant, "¥$amtStr")).shouldBeTrue()

            // Completed result markers override in-progress cues.
            RootActivityPolicy.isPaymentInProgressText(inProgressTexts + completedMarker).shouldBeFalse()

            // Wallet-home / browsing exclusions without payment override keywords suppress in-progress.
            RootActivityPolicy.isPaymentInProgressText(inProgressTexts + exclusionMarker).shouldBeFalse()

            // Outgoing awaiting-recipient summary without active auth keywords suppresses in-progress.
            RootActivityPolicy.isPaymentInProgressText(
                inProgressTexts + listOf("待${recipient}确认收款", "1天内对方未确认，将退还给你"),
            ).shouldBeFalse()
        }

        // WeChat/Alipay initiation tracking stays decoupled from Taobao/Meituan strict postCashierMode.
        RootActivityPolicy.isPaymentSessionInitiationActivity(
            PaymentApps.WECHAT,
            "com.tencent.mm.plugin.remittance.ui.RemittanceBusiUI",
        ).shouldBeTrue()
        RootActivityPolicy.isPaymentSessionInitiationActivity(
            PaymentApps.ALIPAY,
            "com.alipay.mobile.payee.ui.PayeeQRPayFormActivity",
        ).shouldBeTrue()
        RootActivityPolicy.supportsPostCashierWindow(PaymentApps.WECHAT).shouldBeFalse()
        RootActivityPolicy.supportsPostCashierWindow(PaymentApps.ALIPAY).shouldBeFalse()
        RootActivityPolicy.supportsPostCashierWindow(PaymentApps.TAOBAO).shouldBeTrue()
        RootActivityPolicy.supportsPostCashierWindow(PaymentApps.MEITUAN).shouldBeTrue()
        RootActivityPolicy.supportsPostCashierWindow(PaymentApps.MEITUAN_WAIMAI).shouldBeTrue()
        RootActivityPolicy.supportsPostCashierWindow(PaymentApps.DIANPING).shouldBeTrue()
    }

    @Test
    fun `BUG-ROOT-16 banner titles passive branding and loading cues never self-bootstrap confirmed payment flow`() = runBugProperty(
        bugId = "BUG-ROOT-16",
        testName = "confirmed_active_payment_flow_blocks_self_bootstrapping",
    ) { config ->
        // Pin exact verifier repro: bank heads-up banner ("动账提醒") keeps retry alive but NEVER
        // self-bootstraps sawActivePaymentFlow into post_auth_occluded on the next frame.
        val bannerRepro = listOf("银行动账提醒", "耳刚刚", "账户余额¥8888.88", "巴比馒头（**亮）", "¥4.00", "完成")
        RootActivityPolicy.isPaymentInProgressText(bannerRepro).shouldBeTrue()
        RootActivityPolicy.isConfirmedActivePaymentFlowText(bannerRepro).shouldBeFalse()

        // Pin exact passive WeChat branding on non-payment screen.
        val passiveWechat = listOf("微信支付", "巴比馒头（**亮）", "¥4.00", "完成")
        RootActivityPolicy.isPaymentInProgressText(passiveWechat).shouldBeTrue()
        RootActivityPolicy.isConfirmedActivePaymentFlowText(passiveWechat).shouldBeFalse()

        // Pin exact seq 22 / 23 pre-payment frames -> confirmed active payment flow MUST be true.
        val exactSeq22 = listOf("K", "付款", "付款给巴比馒头", "金额", "¥4", "付款给巴比馒头(**亮)", "￥4.00", "微信支付")
        val exactSeq23 = listOf("A", "付款", "付款给巴比馒头", "金额", "￥4", "添加备注", "正在加..")
        RootActivityPolicy.isConfirmedActivePaymentFlowText(exactSeq22).shouldBeTrue()
        RootActivityPolicy.isConfirmedActivePaymentFlowText(exactSeq23).shouldBeTrue()

        val nonBootstrappingCueArb = Arb.of(
            "交易提醒",
            "支付提醒",
            "付款提醒",
            "动账提醒",
            "银行动账提醒",
            "微信支付",
            "花呗",
            "余额宝",
            "正在加载",
            "正在加..",
            "支付方式",
            "付款方式",
            "待你收款",
            "待你确认收款",
            "确认收款",
            "24小时内未确认",
        )
        val confirmedFlowCueArb = Arb.of(
            "付款给",
            "转账给",
            "添加备注",
            "确认付款",
            "确认支付",
            "立即付款",
            "立即支付",
            "请输入支付密码",
            "指纹支付",
            "指纹验证",
            "支付中",
            "选择付款方式",
            "确认订单",
            "提交订单",
        )
        val historyDetailArb = Arb.of("账单详情", "交易详情", "转账详情", "全部账单")

        checkAll(
            config,
            nonBootstrappingCueArb,
            confirmedFlowCueArb,
            historyDetailArb,
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.realisticBillCents().withEdgecases(100L, 400L, 5410L),
        ) { passiveCue, activeCue, historyHeader, merchant, cents ->
            val amtStr = Money.format(cents)
            val passiveFrame = listOf(passiveCue, "耳刚刚", merchant, "¥$amtStr", "完成")
            RootActivityPolicy.isConfirmedActivePaymentFlowText(passiveFrame).shouldBeFalse()

            val activeFrame = listOf(activeCue, merchant, "¥$amtStr")
            RootActivityPolicy.isConfirmedActivePaymentFlowText(activeFrame).shouldBeTrue()
            RootActivityPolicy.isPaymentInProgressText(activeFrame).shouldBeTrue()

            // History detail headers suppress confirmed active payment flow even if a cue appears.
            RootActivityPolicy.isConfirmedActivePaymentFlowText(activeFrame + historyHeader).shouldBeFalse()
        }

        // Non-sensitive navigation transitions (LauncherUI / ChattingUI / LauncherActivity) clear
        // stale recentInitiationAtByPkg, while sensitive auth and payment hosts preserve it.
        val clearCases = listOf(
            PaymentApps.WECHAT to "com.tencent.mm.ui.LauncherUI",
            PaymentApps.WECHAT to "com.tencent.mm.ui.chatting.ChattingUI",
            PaymentApps.WECHAT to "com.tencent.mm.plugin.scanner.ui.BaseScanUI",
            PaymentApps.ALIPAY to "com.alipay.mobile.quinox.LauncherActivity",
        )
        clearCases.forEach { (pkg, act) ->
            RootActivityPolicy.shouldClearInitiationOnNavigation(pkg, act).shouldBeTrue()
        }
        val preserveCases = listOf(
            PaymentApps.WECHAT to "com.tencent.mm.framework.app.UIPageFragmentActivity",
            PaymentApps.WECHAT to "com.tencent.mm.plugin.remittance.ui.RemittanceBusiUI",
            PaymentApps.WECHAT to "com.tencent.mm.plugin.wallet.pwd.ui.WalletCheckPwdUI",
            PaymentApps.ALIPAY to "com.alipay.mobile.payee.ui.PayeeQRPayerPayResultActivity",
            PaymentApps.ALIPAY to "com.alipay.mobile.verifyidentity.ui.VerifyIdentityActivity",
            PaymentApps.ALIPAY to "com.eg.android.AlipayGphone.AlipayLogin",
            PaymentApps.WECHAT to "com.android.systemui.biometrics.FingerprintAuthActivity",
        )
        preserveCases.forEach { (pkg, act) ->
            RootActivityPolicy.shouldClearInitiationOnNavigation(pkg, act).shouldBeFalse()
        }
    }

    @Test
    fun `BUG-004b drainBinaryStream handles exact hint, smaller, overflow, chunked, and truncated streams`() = runBugProperty(
        bugId = "BUG-004b",
        testName = "drain_binary_stream_zero_copy_hint_and_chunked_overflow",
        iterations = 20,
    ) { config ->
        val chunk = SuShellRunner.BINARY_CHUNK_BYTES
        val sizeArb = Arb.of(0, 17, 4096, chunk - 1, chunk, chunk + 1, chunk * 2 + 123)
        val hintArb = Arb.of(0, chunk, chunk * 2, chunk * 3)
        checkAll(config, sizeArb, hintArb) { size, hint ->
            val expected = ByteArray(size) { i -> ((i * 31 + 7) and 0xFF).toByte() }
            val (actual, truncated) = SuShellRunner.drainBinaryStream(
                stream = ByteArrayInputStream(expected),
                maxBytes = chunk * 4,
                initialCapacityBytes = hint,
            )
            truncated.shouldBeFalse()
            actual.contentEquals(expected).shouldBeTrue()
        }
        // Truncation strictly drops payload and flags truncated=true when exceeding maxBytes.
        val oversized = ByteArray(chunk + 512) { 0x5A }
        val (truncBytes, wasTruncated) = SuShellRunner.drainBinaryStream(
            stream = ByteArrayInputStream(oversized),
            maxBytes = chunk,
            initialCapacityBytes = chunk,
        )
        wasTruncated.shouldBeTrue()
        truncBytes.size shouldBe 0
    }

    private class StubbornProcess(
        private val blockMs: Long,
        private val ignoreGraceful: Boolean,
    ) : Process() {
        private val releaseLatch = CountDownLatch(1)
        private val alive = AtomicBoolean(true)
        val destroyCalled = CountDownLatch(1)
        val destroyCount = AtomicInteger(0)
        @Volatile var destroyThread: Thread? = null

        fun release() {
            alive.set(false)
            releaseLatch.countDown()
        }

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            releaseLatch.await(blockMs, TimeUnit.MILLISECONDS)
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (!alive.get()) return true
            val waitMs = minOf(blockMs, unit.toMillis(timeout).coerceAtLeast(1L))
            releaseLatch.await(waitMs, TimeUnit.MILLISECONDS)
            return !alive.get()
        }

        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0

        override fun destroy() {
            destroyThread = Thread.currentThread()
            destroyCount.incrementAndGet()
            destroyCalled.countDown()
            if (!ignoreGraceful) {
                release()
            }
        }

        override fun destroyForcibly(): Process {
            destroyThread = Thread.currentThread()
            destroyCount.incrementAndGet()
            destroyCalled.countDown()
            return this
        }
    }
}
