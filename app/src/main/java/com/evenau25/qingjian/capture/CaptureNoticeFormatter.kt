/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId

/**
 * Shared terminal-notice, duplicate-staleness, and diagnostic-JSON formatting helpers
 * extracted from [CaptureProcessor] to keep both files cleanly under the 500 LOC cap.
 */
internal object CaptureNoticeFormatter {
    const val STALE_DUPLICATE_WINDOW_MS = 2 * 60_000L
    const val STALE_DUPLICATE_MESSAGE = "疑似重复账单，未新增记账"
    const val FRESH_DUPLICATE_MESSAGE = "该笔已记录，未重复记账"
    const val ENRICHED_DUPLICATE_MESSAGE = "已补全商户，未重复记账"
    const val ENRICHED_MERCHANT_AND_DISCOUNT_MESSAGE = "已补全商户与优惠"
    const val MERGED_TRANSFER_MESSAGE = "已合并为账户互转"
    const val NO_BILL_MESSAGE = "未识别到单笔账单，可换到账单详情页重试"
    const val COMMIT_FAILED_MESSAGE = "记账保存失败，请稍后重试"
    const val DISMISS_FAILED_MESSAGE = "忽略处理失败，请稍后重试"

    fun formatPrepDuplicateMessage(
        prep: CapturePrepOutcome.DuplicateSkipped,
        nowMs: Long,
        zone: ZoneId,
    ): String = if (prep.mergedAsTransfer) {
        MERGED_TRANSFER_MESSAGE
    } else {
        duplicateTaskMessage(
            record = prep.existing,
            enrichedMerchant = prep.enrichedMerchant,
            nowMs = nowMs,
            zone = zone,
            correctedAmountCents = prep.correctedAmountCents,
            enrichedDiscountCents = prep.enrichedDiscountCents,
        )
    }

    fun formatIngestDuplicateMessage(
        result: CaptureIngestResult.DuplicateSkipped,
        nowMs: Long,
        zone: ZoneId,
    ): String = if (result.mergedAsTransfer) {
        MERGED_TRANSFER_MESSAGE
    } else {
        duplicateTaskMessage(
            record = result.existing,
            enrichedMerchant = result.enrichedMerchant,
            nowMs = nowMs,
            zone = zone,
            correctedAmountCents = result.correctedAmountCents,
            enrichedDiscountCents = result.enrichedDiscountCents,
        )
    }

    fun toDuplicateIngestResult(prep: CapturePrepOutcome.DuplicateSkipped): CaptureIngestResult.DuplicateSkipped =
        CaptureIngestResult.DuplicateSkipped(
            existing = prep.existing,
            enrichedMerchant = prep.enrichedMerchant,
            silentMerge = prep.silentMerge,
            upgradedAccountName = prep.upgradedAccountName,
            mergedAsTransfer = prep.mergedAsTransfer,
            correctedAmountCents = prep.correctedAmountCents,
            enrichedDiscountCents = prep.enrichedDiscountCents,
        )

    /**
     * Distinguishes short same-transaction dedup (`|now - t| <= 2 min` AND same local calendar day)
     * from stale/cross-day duplicate collisions so we never fake a fresh save.
     */
    fun isStaleDuplicateRecord(
        receivedAtMs: Long,
        occurredAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        if (!isWithinAbsoluteWindow(nowMs, receivedAtMs, STALE_DUPLICATE_WINDOW_MS) ||
            !isWithinAbsoluteWindow(nowMs, occurredAtMs, STALE_DUPLICATE_WINDOW_MS)
        ) {
            return true
        }
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val receivedDay = Instant.ofEpochMilli(receivedAtMs).atZone(zone).toLocalDate()
        val occurredDay = Instant.ofEpochMilli(occurredAtMs).atZone(zone).toLocalDate()
        return receivedDay != today || occurredDay != today
    }

    private fun isWithinAbsoluteWindow(a: Long, b: Long, windowMs: Long): Boolean =
        if (a >= b) (a - b) in 0L..windowMs else (b - a) in 0L..windowMs

    fun isStaleDuplicate(
        record: CapturedTxSummary?,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = record == null || isStaleDuplicateRecord(record.createdAtMs, record.occurredAtMs, nowMs, zone)

    /**
     * Returns a concise duplicate-task notice strictly `<= 20` chars that NEVER starts with `"已记账"`.
     */
    fun duplicateTaskMessage(
        record: CapturedTxSummary? = null,
        enrichedMerchant: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        correctedAmountCents: Long? = null,
        enrichedDiscountCents: Long? = null,
    ): String = when {
        correctedAmountCents != null -> "已按实付修正为 ¥${Money.display(correctedAmountCents)}"
        !enrichedMerchant.isNullOrBlank() && enrichedDiscountCents != null && enrichedDiscountCents > 0L ->
            ENRICHED_MERCHANT_AND_DISCOUNT_MESSAGE
        enrichedDiscountCents != null && enrichedDiscountCents > 0L ->
            "已补全优惠 ¥${Money.display(enrichedDiscountCents)}"
        !enrichedMerchant.isNullOrBlank() -> ENRICHED_DUPLICATE_MESSAGE
        isStaleDuplicate(record, nowMs, zone) -> STALE_DUPLICATE_MESSAGE
        else -> FRESH_DUPLICATE_MESSAGE
    }

    fun buildDecisionJson(
        reliable: Boolean,
        hasAmount: Boolean,
        hasDirection: Boolean,
        timeExplicit: Boolean,
    ): String = buildJsonObject {
        put("validated", reliable)
        put("hasAmount", hasAmount)
        put("hasDirection", hasDirection)
        put("timeExplicit", timeExplicit)
    }.toString()
}
