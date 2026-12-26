package com.vaultflow.shared.capture

import com.vaultflow.shared.model.CapSource

/**
 * "Share to Saathi" (P0-3): the pure gate for text another app shares into CORE.
 * - Only an inbound `ACTION_SEND` of `text/plain` is accepted (CORE never sends; it only receives).
 * - The text is UNTRUSTED ([CapSource.SHARE]): it becomes a plain task in the Inbox, never planner context,
 *   never a reminder, never a link that is opened.
 * - Control and bidi-override characters are stripped and the result is capped at [MAX_CHARS].
 */
object ShareIntake {
    /** The inbound share action (read only; CORE never starts it). */
    const val SEND_ACTION = "android.intent.action.SEND"
    const val MIME_TEXT = "text/plain"
    const val SOURCE = "share"
    const val MAX_CHARS = 4000
    val CAPS: List<CapSource> = listOf(CapSource.SHARE)

    fun accepts(action: String?, mimeType: String?): Boolean =
        action == SEND_ACTION && mimeType?.substringBefore(';')?.trim()?.lowercase() == MIME_TEXT

    /** Subject (when the text does not already contain it) + text, cleaned and capped; null when nothing is left. */
    fun sanitize(text: CharSequence?, subject: CharSequence? = null): String? {
        val body = clean(text)
        val subj = clean(subject)
        val joined = when {
            subj.isEmpty() -> body
            body.isEmpty() -> subj
            body.contains(subj) -> body
            else -> "$subj\n$body"
        }
        if (joined.isBlank()) return null
        return cap(joined, MAX_CHARS)
    }

    private fun clean(raw: CharSequence?): String {
        if (raw == null) return ""
        val sb = StringBuilder(minOf(raw.length, MAX_CHARS * 2))
        for (c in raw) {
            when {
                c == '\n' -> sb.append('\n')
                c == '\t' || c == '\r' -> sb.append(' ')
                c.isISOControl() -> Unit
                c in BIDI_AND_INVISIBLE -> Unit
                else -> sb.append(c)
            }
            if (sb.length > MAX_CHARS * 2) break
        }
        return sb.toString()
            .lines().joinToString("\n") { it.trimEnd() }
            .replace(BLANK_RUN, "\n\n")
            .trim()
    }

    /** Cuts at [max] chars without splitting a surrogate pair. */
    internal fun cap(s: String, max: Int): String {
        if (s.length <= max) return s
        var end = max
        if (end > 0 && s[end - 1].isHighSurrogate()) end--
        return s.substring(0, end).trimEnd()
    }

    private val BLANK_RUN = Regex("\n{3,}")
    private val BIDI_AND_INVISIBLE: Set<Char> = buildSet {
        addAll('\u202A'..'\u202E') // LRE RLE PDF LRO RLO
        addAll('\u2066'..'\u2069') // LRI RLI FSI PDI
        add('\u200E'); add('\u200F'); add('\u061C') // LRM RLM ALM
        add('\u200B'); add('\uFEFF') // zero-width space, BOM
    }
}
