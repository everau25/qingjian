/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

/**
 * Pure-JVM Zero-PII text scrubber shared by [CrashBlackboxHandler], [CrashLogStore],
 * and [DiagnosticBundleExporter]. Redacts personal identifiers, financial numbers,
 * credentials, key-value PII fields, and synthetic canary tokens before writing to disk.
 */
object PiiScrubber {
    private val controlChars = Regex("""[\p{Cntrl}&&[^\n\t]]""")
    private val mainlandId = Regex(
        """(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)""",
    )
    private val groupedBankCard = Regex("""(?<!\d)\d{4}(?:[\s-]\d{4}){2,3}(?:[\s-]\d{1,3})?(?!\d)""")
    private val longDigits = Regex("""(?<!\d)\d{8,36}(?!\d)""")
    private val mainlandPhone = Regex("""(?<!\d)(?:\+?86[\s-]?)?1[3-9]\d(?:[\s-]?\d{4}){2}(?!\d)""")
    private val email = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val ipv4 = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val txToken = Regex("""\b(?:TX|ORD|PAY|REF)[A-Za-z0-9_-]{10,}\b""")
    private val bearerOrSecret = Regex(
        """(?i)(?:Bearer\s+[A-Za-z0-9._~+/=-]+|\b(?:gh[pousr]_|github_pat_|sk-|AIza|AKIA)[A-Za-z0-9_-]{8,}\b)""",
    )
    private val syntheticCanary = Regex("""\bSYNTH_[A-Za-z0-9_-]{3,}\b""")
    private val currencyPrefix = Regex("""(?:[¥￥$€£]|CNY|RMB)\s*[+-]?\d[\d,]*(?:\.\d+)?""", RegexOption.IGNORE_CASE)
    private val currencySuffix = Regex("""[+-]?\d[\d,]*(?:\.\d{1,2})?\s*元""")
    private val sensitiveKeyValue = Regex(
        """(?i)(\b(?:merchant|merch|store|shop|payee|payer|recipient|note|memo|remark|desc|description|""" +
            """account|accountName|name|user|username|phone|mobile|tel|email|idcard|card|cardNo|pin|""" +
            """pass|password|passwd|pwd|token|secret|cookie|auth|authorization|order|orderId|txid|""" +
            """tradeNo|externalTxId|text|rawText|ocr|ocrText|address|title)\b|""" +
            """(?:商户|商家|对方|收款方|付款方|备注|姓名|手机|手机号|电话|身份证|卡号|银行卡|""" +
            """密码|订单|订单号|单号|流水号|交易号|交易单号|金额|实付|实付款|地址))""" +
            """(\s*[:=：]\s*)("[^"\n\r]*"|'[^'\n\r]*'|[^\s,;&|)\]}\n\r]+)""",
    )
    private val jsonSensitiveField = Regex(
        """(?i)("(?:merchant|merch|store|shop|payee|payer|recipient|note|memo|remark|desc|description|""" +
            """account|accountName|name|user|username|phone|mobile|tel|email|idcard|card|cardNo|pin|""" +
            """password|token|secret|orderId|txId|tradeNo|externalTxId|text|rawText|ocrText|address)")""" +
            """(\s*:\s*)("(?:\\.|[^"\\])*"|-?\d+(?:\.\d+)?)""",
    )
    private val cjkRun = Regex("""[\p{IsHan}\u3400-\u4DBF]+""")

    fun scrub(
        input: String,
        redactCjk: Boolean = false,
        extraSensitiveTerms: Iterable<String> = emptyList(),
        maxLength: Int = DEFAULT_MAX_LENGTH,
    ): String {
        if (input.isEmpty()) return ""
        var out = input.replace(controlChars, " ")
        for (term in extraSensitiveTerms) {
            if (term.isNotEmpty() && out.contains(term)) {
                out = out.replace(term, REDACTED)
            }
        }
        out = jsonSensitiveField.replace(out) { m ->
            val key = m.groupValues[1]
            val sep = m.groupValues[2]
            """$key$sep"$REDACTED""""
        }
        out = sensitiveKeyValue.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}$REDACTED"
        }
        out = bearerOrSecret.replace(out, "[SECRET]")
        out = syntheticCanary.replace(out, REDACTED)
        out = mainlandId.replace(out, "[ID]")
        out = groupedBankCard.replace(out, "[CARD]")
        out = mainlandPhone.replace(out, "[PHONE]")
        out = longDigits.replace(out, "[NUM]")
        out = email.replace(out, "[EMAIL]")
        out = ipv4.replace(out, "[IP]")
        out = txToken.replace(out, "[TXID]")
        out = currencyPrefix.replace(out, "[AMOUNT]")
        out = currencySuffix.replace(out, "[AMOUNT]")
        if (redactCjk) {
            out = cjkRun.replace(out, "[CJK]")
        }
        return if (maxLength > 0 && out.length > maxLength) {
            out.take(maxLength) + "...[truncated]"
        } else {
            out
        }
    }

    /** Scrubs a JSON payload string while preserving valid JSON framing where possible. */
    fun scrubJson(
        rawJson: String,
        redactCjk: Boolean = true,
        extraSensitiveTerms: Iterable<String> = emptyList(),
    ): String = scrub(
        input = rawJson,
        redactCjk = redactCjk,
        extraSensitiveTerms = extraSensitiveTerms,
        maxLength = DEFAULT_MAX_LENGTH,
    )

    /**
     * Structure-preserving sanitizer used ONLY during an explicit user-started Manual Debug Session
     * when the user explicitly toggles on "附带去敏页面文本".
     * Preserves CJK UI status words, labels, buttons, and amount formats for bug diagnosis while
     * STILL scrubbing ID cards, phone numbers, full bank card numbers, 8+ digit order/tx numbers,
     * emails, IPs, secrets, and synthetic canary tokens.
     */
    fun scrubForDebugText(
        input: String,
        extraSensitiveTerms: Iterable<String> = emptyList(),
        maxLength: Int = 240,
    ): String {
        if (input.isEmpty()) return ""
        var out = input.replace(controlChars, " ")
        for (term in extraSensitiveTerms) {
            if (term.isNotEmpty() && out.contains(term)) {
                out = out.replace(term, REDACTED)
            }
        }
        out = bearerOrSecret.replace(out, "[SECRET]")
        out = syntheticCanary.replace(out, REDACTED)
        out = mainlandId.replace(out, "[ID]")
        out = groupedBankCard.replace(out, "[CARD]")
        out = mainlandPhone.replace(out, "[PHONE]")
        out = longDigits.replace(out, "[NUM]")
        out = email.replace(out, "[EMAIL]")
        out = ipv4.replace(out, "[IP]")
        out = txToken.replace(out, "[TXID]")
        return if (maxLength > 0 && out.length > maxLength) {
            out.take(maxLength) + "...[truncated]"
        } else {
            out
        }
    }

    const val REDACTED: String = "[REDACTED]"
    const val DEFAULT_MAX_LENGTH: Int = 16_384
}
