package com.vaultflow.shared.connectors

/**
 * What the notification listener hands over. [title]/[text] are untrusted external text: they are
 * parsed in memory and NEVER logged, stored or put into an event (only parser output is).
 */
data class RawNotification(
    val pkg: String,
    val title: String?,
    val text: String?,
    val postedAt: Long,
    /** OS notification key (opaque); only ever hashed into a signal id. */
    val key: String,
    /** A group summary (e.g. "3 new emails") repeats its children: not counted as mail. */
    val isGroupSummary: Boolean = false,
)

sealed interface UpiParseResult {
    /** The text matched an OTP/PIN/password pattern: nothing about it may be stored. */
    data object DroppedSensitive : UpiParseResult

    /** Package not on the payments allowlist: not even parsed. */
    data object IgnoredPackage : UpiParseResult

    /** From a mail app: counted as `email.received` metadata (pkg + hour only); title/text never read. */
    data object MailCounted : UpiParseResult

    /** From a payments app but not a completed transaction (promo, request, failure, due bill...). */
    data object NotTransaction : UpiParseResult

    data class Transaction(
        val amountPaise: Long,
        val direction: String,
        val counterparty: String,
        val app: String,
    ) : UpiParseResult
}

/**
 * Deterministic parser for common Indian UPI / bank notification formats (GPay, PhonePe, Paytm, BHIM,
 * bank SMS shown by the messaging app). Order is a privacy guarantee:
 *   1. package allowlist → 2. OTP/PIN/password filter (drop BEFORE anything is extracted)
 *   → 3. non-transaction filter → 4. amount → 5. direction → 6. counterparty (minimised).
 */
object UpiNotificationParser {
    /** Package → app label. Anything else is ignored without parsing. */
    val PACKAGES: Map<String, String> = mapOf(
        "com.google.android.apps.nbu.paisa.user" to "gpay",
        "com.phonepe.app" to "phonepe",
        "net.one97.paytm" to "paytm",
        "in.org.npci.upiapp" to "bhim",
        "in.amazon.mShop.android.shopping" to "amazonpay",
        "com.dreamplug.androidapp" to "cred",
        "com.google.android.apps.messaging" to "sms",
        "com.android.mms" to "sms",
        "com.oneplus.mms" to "sms",
        "com.samsung.android.messaging" to "sms",
        "com.csam.icici.bank.imobile" to "bank",
        "com.snapwork.hdfc" to "bank",
        "com.sbi.lotusintouch" to "bank",
        "com.axis.mobile" to "bank",
        "com.msf.kbank.mobile" to "bank",
    )

    private val IC = setOf(RegexOption.IGNORE_CASE)

    /** OTP / PIN / password / CVV / verification codes. A false positive only loses one entry: safe side. */
    private val SENSITIVE = listOf(
        Regex("""\b(?:otp|o\.t\.p)\b""", IC),
        Regex("""\bone[\s-]?time[\s-]?(?:pass(?:word|code)?|code|pin)\b""", IC),
        Regex("""\b(?:verification|security|auth(?:entication)?|login|confirmation|secret)\s+code\b""", IC),
        Regex("""\b(?:pass\s?code|password|passwd)\b""", IC),
        Regex("""\b(?:upi\s*-?\s*pin|m-?pin|t-?pin|atm\s+pin|pin)\b""", IC),
        Regex("""\bcvv\b""", IC),
        Regex("""\bcode\s*(?:is|:)\s*\d{3,8}\b""", IC),
        Regex("""\b\d{4,8}\s+is\s+(?:your|the)\b""", IC),
    )

    private val NOT_TXN = Regex(
        """\b(?:failed|declined|unsuccessful|pending|requested|request(?:ing)?\s+(?:of|for|money)|collect\s+request|""" +
            """cashback|offers?|win|won|rewards?|scratch\s+card|is\s+due|due\s+(?:on|date|by)|will\s+be\s+(?:debited|deducted)|""" +
            """auto-?pay|mandate|scheduled|expir(?:es|ing|ed)|limit\s+(?:of|reached)|add\s+money\s+to)\b""",
        IC,
    )

    private val AMOUNT = Regex("""(?:₹|\brs\.?|\binr)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""", IC)
    private val AMOUNT_BY = Regex("""\b(?:debited|credited)\s+(?:by|with|for)\s+([0-9][0-9,]*(?:\.[0-9]{1,2})?)\b""", IC)

    private val CREDIT = Regex("""\b(?:received|credited|paid\s+you|sent\s+you|deposited|refund(?:ed)?|reversed|added\s+to\s+your)\b""", IC)
    private val DEBIT = Regex("""\b(?:paid|sent|debited|spent|transferred|trf|withdrawn|deducted|payment\s+of)\b(?!\s+you)""", IC)

    private const val STOP = """(?=\s+(?:on|via|using|ref|refno|upi|from|successfully|for|at|is|has|was|avl|bal|txn|dated)\b|[.;(\n]|$)"""
    private val TO_VPA = Regex("""\bto\s+(?:vpa\s+)?([A-Za-z0-9._-]{2,}@[A-Za-z0-9.]{2,})""", IC)
    private val BY_VPA = Regex("""\b(?:by|from)\s+vpa\s+([A-Za-z0-9._-]{2,}@[A-Za-z0-9.]{2,})""", IC)
    private val TRF_TO = Regex("""\btrf\s+to\s+(.+?)$STOP""", IC)
    private val PAID_TO = Regex("""\b(?:paid|sent|transferred|payment\s+of\s+\S+)\s+(?:₹|rs\.?|inr)?\s*[0-9,.]*\s*to\s+(.+?)$STOP""", IC)
    private val TO_GENERIC = Regex("""\bto\s+(.+?)$STOP""", IC)
    private val FROM = Regex("""\bfrom\s+(.+?)$STOP""", IC)
    private val AT = Regex("""\bat\s+(.+?)$STOP""", IC)
    private val PAID_YOU = Regex("""^\s*(.+?)\s+(?:has\s+)?(?:paid|sent)\s+you\b""", IC)
    private val X_CREDITED = Regex(""";\s*(.+?)\s+credited\b""", IC)

    fun parse(n: RawNotification): UpiParseResult {
        val app = PACKAGES[n.pkg] ?: return UpiParseResult.IgnoredPackage
        val text = listOfNotNull(n.title, n.text).joinToString(" . ")
        if (text.isBlank()) return UpiParseResult.NotTransaction
        if (SENSITIVE.any { it.containsMatchIn(text) }) return UpiParseResult.DroppedSensitive
        if (NOT_TXN.containsMatchIn(text)) return UpiParseResult.NotTransaction

        val amount = (AMOUNT.find(text) ?: AMOUNT_BY.find(text))?.groupValues?.get(1)?.let(::toPaise)
            ?: return UpiParseResult.NotTransaction
        if (amount !in 1L..SignalMinimizer.MAX_PAISE) return UpiParseResult.NotTransaction

        val c = CREDIT.find(text)?.range?.first
        val d = DEBIT.find(text)?.range?.first
        val direction = when {
            c == null && d == null -> return UpiParseResult.NotTransaction
            c == null -> "debit"
            d == null -> "credit"
            else -> if (d < c) "debit" else "credit"
        }
        return UpiParseResult.Transaction(amount, direction, Minimize.counterparty(counterparty(text, direction)), app)
    }

    private fun counterparty(text: String, direction: String): String? {
        val candidates = if (direction == "debit") {
            listOf(TO_VPA, TRF_TO, PAID_TO, X_CREDITED, AT, TO_GENERIC)
        } else {
            listOf(BY_VPA, PAID_YOU, FROM)
        }
        for (r in candidates) {
            val v = r.find(text)?.groupValues?.get(1)?.trim().orEmpty()
            if (v.isNotEmpty() && !looksLikeAccount(v)) return v
        }
        return null
    }

    private fun looksLikeAccount(v: String): Boolean =
        Regex("""(?i)^(?:your\s+)?(?:a/?c|acct|account|card|bank|wallet)\b""").containsMatchIn(v.trim())

    /** "1,250.5" → 125050. Pure integer arithmetic (no floating point). */
    fun toPaise(raw: String): Long? {
        val clean = raw.replace(",", "")
        val parts = clean.split('.')
        if (parts.size > 2) return null
        val rupees = parts[0].toLongOrNull() ?: return null
        if (rupees > SignalMinimizer.MAX_PAISE / 100) return null
        val p = if (parts.size == 2) (parts[1] + "0").take(2).toLongOrNull() ?: return null else 0L
        return rupees * 100 + p
    }
}
