/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.diag

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/**
 * Pure-JVM Zero-PII text scrubber shared by [CrashBlackboxHandler], [CrashLogStore],
 * and [DiagnosticBundleExporter]. Redacts personal identifiers, financial numbers,
 * credentials, key-value PII fields, and synthetic canary tokens before writing to disk.
 */
object PiiScrubber {
    private val jsonCodec: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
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
    private val wechatId = Regex(
        """(?i)(微信号|WeChat[ \t]*ID)(?:([ \t]*[:：][ \t]*|[ \t]+)([^\s"'\\}\],，;；|。()（）]+)|([A-Za-z][A-Za-z0-9_-]{4,31}))""",
    )
    private val transferToPerson = Regex(
        """(转账给[ \t]*[:：]?[ \t]*)(?!(?:[¥￥$€£]|(?:CNY|RMB)[ \t]*[+-]?\d|[+-]?\d[\d,]*(?:\.\d+)?[ \t]*元))([^\s"'\\}\]|;；，,。:：¥￥$€£()（）]{1,24}(?:[ \t]+(?!(?:[¥￥$€£]|(?:CNY|RMB)[ \t]*[+-]?\d|[+-]?\d[\d,]*(?:\.\d+)?(?:[ \t]*元)?(?:[ \t]|$)))[^\s"'\\}\]|;；，,。:：¥￥$€£()（）]{1,24}){0,2}(?:[ \t]*(?:\([^()\n\r"'\\]{1,16}\)|（[^（）\n\r"'\\]{1,16}）))?)""",
    )
    private val transferTowardPerson = Regex(
        """((?<![方指倾导面定])向[ \t]*)([^\s"'\\}\]|;；，,。:：¥￥$€£]{1,20}(?:[ \t]+[^\s"'\\}\]|;；，,。:：¥￥$€£]{1,12})?)([ \t]*转账)""",
    )
    private val transferReceivedFromPerson = Regex(
        """(收到[ \t]*)([^\s"'\\}\]|;；，,。:：¥￥$€£]{1,20}(?:[ \t]+[^\s"'\\}\]|;；，,。:：¥￥$€£]{1,12})?)([ \t]*的转账)""",
    )
    private val otpForward = Regex(
        """(?i)((?:(?:短信|动态|手机|交易|支付|登录|注册|身份|安全|一次性)?(?:验证码|校验码|动态码|动态口令|动态密码|确认码|随机码|授权码|安全码|一次性密码|一次性口令)|\b(?:otp|passcode|verification[ \t]+code|verify[ \t]+code|security[ \t]+code|auth(?:entication)?[ \t]+code|sms[ \t]+code|login[ \t]+code|one[- \t]?time[ \t]+(?:password|passcode|code))\b)(?:[ \t\u00A0\u3000]*(?:\([^()\n\r]{1,24}\)|（[^（）\n\r]{1,24}）))?[ \t\u00A0\u3000]*(?:(?:为|是|[:=：]|\bis\b)[ \t\u00A0\u3000]*)*(?:\\"|[(（\[【「“"'])?[ \t\u00A0\u3000]*)(?<![\d¥￥$€£.])(?:\d{4,8}|\d{3}[ \t-]\d{3}|\d{2}[ \t-]\d{2}[ \t-]\d{2})(?!\d|\.\d|-\d{1,2}-|[ \t]*[元年月日%])""",
    )
    private val otpLeading = Regex(
        """(?i)(?<![\d¥￥$€£.])(?:\d{4,8}|\d{3}[ \t-]\d{3}|\d{2}[ \t-]\d{2}[ \t-]\d{2})(?!\d|\.\d|-\d{1,2}-|[ \t]*[元年月日%])([ \t\u00A0\u3000]*(?:[(（\[【][ \t\u00A0\u3000]*(?:(?:短信|动态|手机|交易|支付|登录|安全|一次性)?(?:验证码|校验码|动态码|动态口令|动态密码|确认码|安全码|一次性密码|一次性口令)|\b(?:otp|verification[ \t]+code|verify[ \t]+code|security[ \t]+code|passcode)\b)|(?:为|是)[ \t\u00A0\u3000]*(?:您的|你的|本次|此次|登录|支付|交易|短信|动态|安全|一次性){0,3}(?:验证码|校验码|动态码|动态口令|动态密码|确认码|安全码|一次性密码|一次性口令)|\bis[ \t]+(?:your[ \t]+)?(?:(?:one[- \t]?time[ \t]+)?(?:verification|verify|security|auth(?:entication)?|sms|login)[ \t]+code|otp|passcode|one[- \t]?time[ \t]+(?:password|passcode|code))\b))""",
    )
    private val cardTailRef = Regex(
        """(?i)(\b(?:card_?tail|tail)\b(?:[ \t\u00A0\u3000]*[:=：][ \t\u00A0\u3000]*|[ \t\u00A0\u3000]+)[*＊•·]*|卡?尾号(?:[ \t\u00A0\u3000]*(?:[:=：为是][ \t\u00A0\u3000]*)?(?:[(（\[【「“][ \t\u00A0\u3000]*)?[*＊•·]*[ \t\u00A0\u3000]*))(\d{4})(?!\d)""",
    )
    private val currencyPrefix = Regex("""(?:[¥￥$€£]|CNY|RMB)\s*[+-]?\d[\d,]*(?:\.\d+)?""", RegexOption.IGNORE_CASE)
    private val currencySuffix = Regex("""[+-]?\d[\d,]*(?:\.\d{1,2})?\s*元""")
    private val sensitiveKeyValue = Regex(
        """(?i)(\b(?:merchant|merch|store|shop|payee|payer|recipient|note|memo|remark|desc|description|""" +
            """account|accountName|name|user|username|phone|mobile|tel|email|idcard|card|cardNo|cardTail|card_tail|tail|pin|""" +
            """otp|passcode|verificationCode|verifyCode|smsCode|securityCode|authCode|""" +
            """pass|password|passwd|pwd|token|secret|cookie|auth|authorization|order|orderId|txid|""" +
            """tradeNo|externalTxId|text|rawText|ocr|ocrText|address|title|""" +
            """amount|amountCents|amount_cents|balance|balanceCents|balance_cents|""" +
            """discountCents|discount_cents|totalAmount|paidAmount|refundAmount|money|price)\b|""" +
            """(?:商户|商家|对方|收款方|付款方|备注|姓名|手机|手机号|电话|身份证|卡号|银行卡|卡?尾号(?:为|是)?|""" +
            """验证码|短信验证码|动态验证码|校验码|动态码|动态口令|确认码|安全码|""" +
            """密码|订单|订单号|单号|流水号|交易号|交易单号|金额|实付|实付款|地址))""" +
            """([ \t]*[:=：][ \t]*)(\\"(?:\\[^"\\]|\\\\|[^"\\\n\r])*\\"|"(?:\\.|[^"\\\n\r])*"|'[^'\n\r]*'|\[[A-Z_]+\]|[^\s,;&|)\]}\n\r"'\\]+)""",
    )
    private val jsonSensitiveField = Regex(
        """(?i)("(?:merchant|merch|store|shop|payee|payer|recipient|note|memo|remark|desc|description|reason|""" +
            """account|accountName|name|user|username|phone|mobile|tel|email|idcard|card|cardNo|cardTail|card_tail|tail|pin|""" +
            """otp|passcode|verificationCode|verifyCode|smsCode|securityCode|authCode|""" +
            """pass|password|passwd|pwd|token|secret|cookie|auth|authorization|order|orderId|txId|""" +
            """tradeNo|externalTxId|text|rawText|ocr|ocrText|address|title|wechat|wechatId|wxid|""" +
            """amount|amountCents|amount_cents|balance|balanceCents|balance_cents|""" +
            """discountCents|discount_cents|totalAmount|paidAmount|refundAmount|money|price)")""" +
            """(\s*:\s*)("(?:\\.|[^"\\])*"|-?\d+(?:\.\d+)?)""",
    )
    private val sensitiveJsonKeys: Set<String> = setOf(
        "merchant", "merch", "store", "shop", "payee", "payer", "recipient",
        "note", "memo", "remark", "desc", "description", "reason", "account", "accountname",
        "name", "user", "username", "phone", "mobile", "tel", "email", "idcard",
        "card", "cardno", "cardtail", "card_tail", "tail", "pin", "otp", "passcode",
        "verificationcode", "verifycode", "smscode", "securitycode", "authcode",
        "pass", "password", "passwd", "pwd", "token", "secret", "cookie", "auth",
        "authorization", "order", "orderid", "txid", "tradeno", "externaltxid",
        "text", "rawtext", "ocr", "ocrtext", "address", "title", "wechat", "wechatid", "wxid",
        "amount", "amountcents", "amount_cents", "balance", "balancecents", "balance_cents",
        "discountcents", "discount_cents", "totalamount", "paidamount", "refundamount", "money", "price",
        "商户", "商家", "对方", "收款方", "付款方", "备注", "姓名", "手机", "手机号",
        "电话", "身份证", "卡号", "银行卡", "尾号", "卡尾号", "微信号", "密码",
        "验证码", "短信验证码", "动态验证码", "校验码", "动态码", "动态口令", "确认码", "安全码",
        "订单", "订单号", "单号", "流水号", "交易号", "交易单号", "金额", "实付", "实付款", "地址",
    )
    private val cornerBracketQuoted = Regex("""「(?:\\[^\r\n]|[^」"\\\r\n])*(?:」|(?=["\\\r\n]|$))""")
    private val cjkRun = Regex("""[\p{IsHan}\u3400-\u4DBF]+""")

    fun scrub(
        input: String,
        redactCjk: Boolean = false,
        extraSensitiveTerms: Iterable<String> = emptyList(),
        maxLength: Int = DEFAULT_MAX_LENGTH,
    ): String {
        if (input.isEmpty()) return ""
        var out = scrubCorePatterns(input, extraSensitiveTerms)
        out = jsonSensitiveField.replace(out) { m ->
            val key = m.groupValues[1]
            val sep = m.groupValues[2]
            """$key$sep"$REDACTED""""
        }
        out = sensitiveKeyValue.replace(out) { m ->
            val key = m.groupValues[1]
            val sep = m.groupValues[2]
            val value = m.groupValues[3]
            val replacement = when {
                value.startsWith("\\\"") && value.endsWith("\\\"") -> "\\\"$REDACTED\\\""
                value.startsWith("\"") && value.endsWith("\"") -> "\"$REDACTED\""
                value.startsWith("'") && value.endsWith("'") -> "'$REDACTED'"
                else -> REDACTED
            }
            "$key$sep$replacement"
        }
        out = currencyPrefix.replace(out, "[AMOUNT]")
        out = currencySuffix.replace(out, "[AMOUNT]")
        if (redactCjk) {
            out = cornerBracketQuoted.replace(out, REDACTED)
            out = cjkRun.replace(out, "[CJK]")
        }
        return truncate(out, maxLength)
    }

    /** Scrubs a JSON payload string structurally so valid JSON inputs always remain parseable JSON. */
    fun scrubJson(
        rawJson: String,
        redactCjk: Boolean = true,
        extraSensitiveTerms: Iterable<String> = emptyList(),
    ): String {
        if (rawJson.isEmpty()) return ""
        val parsed = runCatching { jsonCodec.parseToJsonElement(rawJson) }.getOrNull()
        if (parsed is JsonObject || parsed is JsonArray) {
            val scrubbed = scrubJsonElement(parsed, redactCjk, extraSensitiveTerms)
            val encoded = jsonCodec.encodeToString(JsonElement.serializer(), scrubbed)
            return if (encoded.length <= DEFAULT_MAX_LENGTH) encoded else TRUNCATED_JSON
        }
        return scrub(
            input = rawJson,
            redactCjk = redactCjk,
            extraSensitiveTerms = extraSensitiveTerms,
            maxLength = DEFAULT_MAX_LENGTH,
        )
    }

    private fun scrubJsonElement(
        element: JsonElement,
        redactCjk: Boolean,
        extraSensitiveTerms: Iterable<String>,
    ): JsonElement = when (element) {
        is JsonObject -> JsonObject(
            buildMap(element.size) {
                for ((rawKey, value) in element) {
                    val isSensitive = rawKey.lowercase(Locale.ROOT) in sensitiveJsonKeys
                    val safeKey = scrubJsonKey(rawKey, redactCjk, extraSensitiveTerms)
                    put(
                        safeKey,
                        if (isSensitive) {
                            JsonPrimitive(REDACTED)
                        } else {
                            scrubJsonElement(value, redactCjk, extraSensitiveTerms)
                        },
                    )
                }
            },
        )
        is JsonArray -> JsonArray(element.map { scrubJsonElement(it, redactCjk, extraSensitiveTerms) })
        is JsonNull -> JsonNull
        is JsonPrimitive -> {
            if (element.isString) {
                JsonPrimitive(
                    scrub(
                        input = element.content,
                        redactCjk = redactCjk,
                        extraSensitiveTerms = extraSensitiveTerms,
                        maxLength = MAX_JSON_STRING_LENGTH,
                    ),
                )
            } else {
                // Keep non-sensitive numeric/boolean primitives (e.g., timestampMs, durationMs, seq, exitCode).
                element
            }
        }
    }

    private fun scrubJsonKey(
        rawKey: String,
        redactCjk: Boolean,
        extraSensitiveTerms: Iterable<String>,
    ): String {
        var out = scrubCorePatterns(rawKey, extraSensitiveTerms)
        if (redactCjk) {
            out = cornerBracketQuoted.replace(out, REDACTED)
            out = cjkRun.replace(out, "[CJK]")
        }
        return truncate(out, MAX_JSON_KEY_LENGTH)
    }

    /**
     * Structure-preserving sanitizer used ONLY during an explicit user-started Manual Debug Session
     * when the user explicitly toggles on "附带去敏页面文本".
     * Preserves CJK UI status words, labels, buttons, and amount formats for bug diagnosis while
     * STILL scrubbing ID cards, phone numbers, full bank card numbers, card-tail refs (`尾号XXXX`),
     * OTP codes, 8+ digit order/tx numbers, emails, IPs, secrets, WeChat IDs, transfer recipient
     * names, and synthetic canary tokens.
     */
    fun scrubForDebugText(
        input: String,
        extraSensitiveTerms: Iterable<String> = emptyList(),
        maxLength: Int = 240,
    ): String {
        if (input.isEmpty()) return ""
        return truncate(scrubCorePatterns(input, extraSensitiveTerms), maxLength)
    }

    private fun scrubCorePatterns(
        input: String,
        extraSensitiveTerms: Iterable<String>,
    ): String {
        var out = input.replace(controlChars, " ")
        for (term in extraSensitiveTerms) {
            if (term.isNotEmpty() && out.contains(term)) {
                out = out.replace(term, REDACTED)
            }
        }
        out = bearerOrSecret.replace(out, "[SECRET]")
        out = syntheticCanary.replace(out, REDACTED)
        out = wechatId.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}[WECHAT_ID]" }
        out = transferToPerson.replace(out) { m -> "${m.groupValues[1]}[PERSON]" }
        out = transferTowardPerson.replace(out) { m ->
            val candidate = m.groupValues[2]
            if (candidate.all { it.isDigit() || it == '.' || it == ',' || it == '元' }) {
                m.value
            } else {
                "${m.groupValues[1]}[PERSON]${m.groupValues[3]}"
            }
        }
        out = transferReceivedFromPerson.replace(out) { m -> "${m.groupValues[1]}[PERSON]${m.groupValues[3]}" }
        out = otpForward.replace(out) { m -> "${m.groupValues[1]}[OTP]" }
        out = otpLeading.replace(out) { m -> "[OTP]${m.groupValues[1]}" }
        out = cardTailRef.replace(out) { m -> "${m.groupValues[1]}$REDACTED" }
        out = mainlandId.replace(out, "[ID]")
        out = groupedBankCard.replace(out, "[CARD]")
        out = mainlandPhone.replace(out, "[PHONE]")
        out = longDigits.replace(out, "[NUM]")
        out = email.replace(out, "[EMAIL]")
        out = ipv4.replace(out, "[IP]")
        out = txToken.replace(out, "[TXID]")
        return out
    }

    private fun truncate(out: String, maxLength: Int): String =
        if (maxLength > 0 && out.length > maxLength) out.take(maxLength) + "...[truncated]" else out

    const val REDACTED: String = "[REDACTED]"
    const val DEFAULT_MAX_LENGTH: Int = 16_384
    private const val MAX_JSON_KEY_LENGTH: Int = 128
    private const val MAX_JSON_STRING_LENGTH: Int = 4_096
    private const val TRUNCATED_JSON: String = """{"truncated":true}"""
}
