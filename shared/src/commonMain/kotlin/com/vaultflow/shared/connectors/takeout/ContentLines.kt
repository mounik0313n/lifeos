package com.vaultflow.shared.connectors.takeout

/** One RFC 5545 / RFC 6350 content line: `NAME;PARAM=VALUE:value` (vCard `item1.` group prefix removed). */
internal data class ContentLine(val name: String, val params: Map<String, String>, val value: String) {
    fun param(key: String): String? = params[key]
}

/**
 * Shared iCalendar / vCard line handling (pure Kotlin, no I/O): unfolding (CRLF + space/tab continues the
 * previous line), splitting outside double quotes, text unescaping and vCard 2.1 quoted-printable.
 */
internal object ContentLines {
    const val MAX_LINE = 16_384

    fun unfold(text: String): List<String> {
        val out = ArrayList<String>()
        var pendingSoftBreak = false
        for (raw in text.removePrefix("\uFEFF").split('\n')) {
            val line = raw.removeSuffix("\r")
            when {
                pendingSoftBreak && out.isNotEmpty() -> {
                    // vCard 2.1 quoted-printable soft line break: previous line ended with '='.
                    out[out.size - 1] = (out.last().dropLast(1) + line).take(MAX_LINE)
                }
                (line.startsWith(" ") || line.startsWith("\t")) && out.isNotEmpty() ->
                    out[out.size - 1] = (out.last() + line.substring(1)).take(MAX_LINE)
                line.isNotEmpty() -> out += line.take(MAX_LINE)
            }
            val last = out.lastOrNull()
            pendingSoftBreak = last != null && last.endsWith("=") && last.contains("QUOTED-PRINTABLE", ignoreCase = true)
        }
        return out
    }

    fun parse(line: String): ContentLine? {
        var inQuotes = false
        var colon = -1
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuotes = !inQuotes else if (c == ':' && !inQuotes) { colon = i; break }
        }
        if (colon <= 0) return null
        val head = splitOutsideQuotes(line.substring(0, colon), ';')
        val name = head[0].trim().uppercase().substringAfterLast('.')
        if (name.isEmpty()) return null
        val params = LinkedHashMap<String, String>()
        for (p in head.drop(1)) {
            val eq = p.indexOf('=')
            if (eq <= 0) params[p.trim().uppercase()] = "" else params[p.substring(0, eq).trim().uppercase()] = p.substring(eq + 1).trim().trim('"')
        }
        var value = line.substring(colon + 1)
        if (params["ENCODING"].equals("QUOTED-PRINTABLE", ignoreCase = true) || params.containsKey("QUOTED-PRINTABLE")) {
            value = decodeQuotedPrintable(value)
        }
        return ContentLine(name, params, value)
    }

    fun splitOutsideQuotes(s: String, sep: Char): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inQuotes = false
        for (c in s) {
            when {
                c == '"' -> { inQuotes = !inQuotes; cur.append(c) }
                c == sep && !inQuotes -> { out += cur.toString(); cur.clear() }
                else -> cur.append(c)
            }
        }
        out += cur.toString()
        return out
    }

    /** Splits on unescaped [sep] (`\,` stays inside a value). */
    fun splitUnescaped(s: String, sep: Char): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) { cur.append(c).append(s[i + 1]); i += 2; continue }
            if (c == sep) { out += cur.toString(); cur.clear() } else cur.append(c)
            i++
        }
        out += cur.toString()
        return out
    }

    fun unescapeText(s: String): String {
        val b = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n', 'N' -> b.append('\n')
                    else -> b.append(n)
                }
                i += 2
            } else { b.append(c); i++ }
        }
        return b.toString()
    }

    private fun decodeQuotedPrintable(s: String): String {
        val bytes = ArrayList<Byte>(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '=' && i + 2 < s.length) {
                val v = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (v != null) { bytes += v.toByte(); i += 3; continue }
            }
            c.toString().encodeToByteArray().forEach { bytes += it }
            i++
        }
        return bytes.toByteArray().decodeToString()
    }

    /** Control characters removed, whitespace collapsed per line, at most [max] chars. */
    fun clean(s: String, max: Int): String =
        s.replace(Regex("[\\u0000-\\u0008\\u000B-\\u001F\\u007F]"), " ")
            .lines().joinToString("\n") { it.replace(Regex("[ \\t]+"), " ").trim() }
            .trim().take(max)
}
