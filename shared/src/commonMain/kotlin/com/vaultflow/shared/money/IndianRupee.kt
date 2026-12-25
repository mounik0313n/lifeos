package com.vaultflow.shared.money

/**
 * Indian ₹ formatting with lakh / crore grouping (last 3 digits, then groups of 2): amounts are stored in
 * paise (Long), never floating point.
 * - [format]: `123456789` paise → `₹12,34,567.89`
 * - [formatWhole]: rounded to whole rupees (half up) → `₹12,34,568`
 * - [formatShort]: compact for chips / tiles → `₹12.3 L`, `₹4.5 Cr`, `₹950`
 */
object IndianRupee {
    const val SYMBOL = "₹"

    fun format(paise: Long): String {
        val neg = paise < 0
        val abs = if (neg) -paise else paise
        val rupees = abs / 100
        val p = (abs % 100).toInt()
        return (if (neg) "-" else "") + SYMBOL + group(rupees) + "." + p.toString().padStart(2, '0')
    }

    fun formatWhole(paise: Long): String {
        val neg = paise < 0
        val abs = if (neg) -paise else paise
        val rupees = (abs + 50) / 100
        return (if (neg) "-" else "") + SYMBOL + group(rupees)
    }

    fun formatShort(paise: Long): String {
        val neg = paise < 0
        val abs = if (neg) -paise else paise
        val rupees = abs / 100
        val body = when {
            rupees >= CRORE -> oneDecimal(abs, CRORE * 100) + " Cr"
            rupees >= LAKH -> oneDecimal(abs, LAKH * 100) + " L"
            else -> group((abs + 50) / 100)
        }
        return (if (neg) "-" else "") + SYMBOL + body
    }

    /** Digits of a non-negative whole-rupee amount with Indian grouping: 1234567 → `12,34,567`. */
    fun group(rupees: Long): String {
        require(rupees >= 0) { "group() takes a non-negative amount" }
        val s = rupees.toString()
        if (s.length <= 3) return s
        val last3 = s.takeLast(3)
        var head = s.dropLast(3)
        val parts = ArrayDeque<String>()
        while (head.length > 2) {
            parts.addFirst(head.takeLast(2))
            head = head.dropLast(2)
        }
        if (head.isNotEmpty()) parts.addFirst(head)
        return parts.joinToString(",") + "," + last3
    }

    /**
     * Parses user input such as `5000`, `5,000`, `₹ 5,000.50`, `Rs 1.5` into paise. Null for anything else
     * (letters, more than 2 decimals, negative, > ₹100 crore).
     */
    fun parseToPaise(text: String): Long? {
        var t = text.trim().replace(" ", "")
        for (prefix in listOf(SYMBOL, "Rs.", "Rs", "rs.", "rs", "INR", "inr")) {
            if (t.startsWith(prefix)) {
                t = t.removePrefix(prefix)
                break
            }
        }
        t = t.replace(",", "")
        if (t.isEmpty() || !t.all { it.isDigit() || it == '.' } || t.count { it == '.' } > 1) return null
        val whole = t.substringBefore('.').ifEmpty { "0" }
        val frac = if ('.' in t) t.substringAfter('.') else ""
        if (frac.length > 2 || whole.length > 12) return null
        val rupees = whole.toLongOrNull() ?: return null
        val p = frac.padEnd(2, '0').ifEmpty { "00" }.toLong()
        val total = rupees * 100 + p
        return if (total > MAX_PAISE) null else total
    }

    private fun oneDecimal(paise: Long, unitPaise: Long): String {
        val tenths = (paise * 10 + unitPaise / 2) / unitPaise
        val whole = tenths / 10
        val d = tenths % 10
        return if (d == 0L) group(whole) else group(whole) + "." + d
    }

    private const val LAKH = 1_00_000L
    private const val CRORE = 1_00_00_000L
    private const val MAX_PAISE = 100L * CRORE * 100L
}
