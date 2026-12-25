package com.vaultflow.shared.voice

enum class VoiceRoute {
    /** Flow A: the transcript is stored as a capture (CaptureHandler, source `voice`). */
    CAPTURE,

    /** Flow B: the transcript is a request to the brain (`runAgentRequest`). */
    ASK,
    ;

    fun flipped(): VoiceRoute = if (this == CAPTURE) ASK else CAPTURE
}

/**
 * [text] is what goes to the chosen flow (route prefix such as "ask" removed, dictation artefacts
 * normalized). [reason] is a content-free rule id (safe to log).
 */
data class RouteDecision(
    val route: VoiceRoute,
    val text: String,
    val reason: String,
)

/** Deterministic transcript clean-up applied before routing (no AI). */
object VoiceText {
    private val spaces = Regex("\\s+")
    private val pm = Regex("\\b([0-9]{1,2})(:[0-9]{2})?\\s*p\\.\\s?m\\.?", RegexOption.IGNORE_CASE)
    private val am = Regex("\\b([0-9]{1,2})(:[0-9]{2})?\\s*a\\.\\s?m\\.?", RegexOption.IGNORE_CASE)

    /** Whitespace collapsed, `5 p.m.` → `5pm`, trailing `.`/`!`/`,` removed (a `?` is kept). */
    fun normalize(raw: String): String {
        var t = raw.replace(spaces, " ").trim()
        t = pm.replace(t) { m -> "${m.groupValues[1]}${m.groupValues[2]}pm" }
        t = am.replace(t) { m -> "${m.groupValues[1]}${m.groupValues[2]}am" }
        t = t.trimEnd('.', '!', ',', '।', ' ')
        return t.trim()
    }
}

/**
 * Small deterministic router for voice transcripts until `Reflex.route` exists (ARCHITECTURE §16).
 * Order: explicit capture prefixes → explicit ask prefix → question shape (question word at the
 * start, Hinglish question tail, or a trailing `?`) → default capture. English, Hinglish
 * (romanized) and Devanagari question words are covered.
 */
object VoiceRouter {
    private val captureAddPrefix = Regex("^add\\s+(?:an?\\s+)?(?:task|todo|to-do|item|note|reminder)?\\s*(?:to\\s+|:\\s*)?", RegexOption.IGNORE_CASE)
    private val askPrefix = Regex("^(?:ask|question)(?:\\s+vaultflow)?[:,]?\\s+", RegexOption.IGNORE_CASE)

    /** Captures no matter what follows (the user is dictating something to store). */
    private val capturePrefixes = listOf(
        "note:", "note ", "idea:", "idea ", "remind me", "reminder", "remember to", "todo", "to-do", "task:",
        "yaad dila", "mujhe yaad", "याद दिला", "मुझे याद", "नोट",
    )

    private val questionStarts = listOf(
        "what", "what's", "whats", "when", "where", "who", "whom", "whose", "why", "how", "which",
        "should", "shall", "can you", "could you", "would you", "will you", "can i", "do i", "did i", "am i",
        "is there", "are there", "is it", "is my", "are my", "do you", "tell me", "show me", "list", "plan",
        "summarize", "summarise", "explain", "help me", "find", "search",
        "kya", "kab", "kaise", "kaisa", "kyun", "kyu", "kitna", "kitne", "kitni", "kaun", "kahan", "kidhar", "batao", "bata",
        "क्या", "कब", "कैसे", "क्यों", "कितना", "कितने", "कौन", "कहाँ", "कहां", "बताओ", "बता",
    )

    private val hinglishQuestionTails = listOf(
        " kya", " hai kya", " kya hai", " kab hai", " batao", " bata do", " kaise", " kitna hai", " kitne hain",
        " क्या", " क्या है", " बताओ", " कब है",
    )

    fun route(transcript: String): RouteDecision {
        val text = VoiceText.normalize(transcript)
        val lower = text.lowercase()
        if (lower.isEmpty()) return RouteDecision(VoiceRoute.CAPTURE, "", "empty")

        if (capturePrefixes.any { startsWithWord(lower, it) }) {
            return RouteDecision(VoiceRoute.CAPTURE, text.trimEnd('?').trim(), "capture_prefix")
        }
        captureAddPrefix.find(text)?.let { m ->
            val rest = text.substring(m.range.last + 1).trim()
            if (rest.isNotEmpty()) return RouteDecision(VoiceRoute.CAPTURE, rest.trimEnd('?').trim(), "capture_add")
        }
        askPrefix.find(text)?.let { m ->
            val rest = text.substring(m.range.last + 1).trim()
            if (rest.isNotEmpty()) return RouteDecision(VoiceRoute.ASK, rest, "ask_prefix")
        }
        if (lower.endsWith("?")) return RouteDecision(VoiceRoute.ASK, text, "question_mark")
        if (questionStarts.any { startsWithWord(lower, it) }) return RouteDecision(VoiceRoute.ASK, text, "question_word")
        if (hinglishQuestionTails.any { lower.endsWith(it) }) return RouteDecision(VoiceRoute.ASK, text, "question_tail")
        return RouteDecision(VoiceRoute.CAPTURE, text, "default_capture")
    }

    /** [prefix] at the start of [lower], followed by a word boundary (or the prefix ends in punctuation/space). */
    private fun startsWithWord(lower: String, prefix: String): Boolean {
        if (!lower.startsWith(prefix)) return false
        if (lower.length == prefix.length) return true
        val last = prefix.last()
        if (!last.isLetterOrDigit()) return true
        val next = lower[prefix.length]
        // Devanagari combining marks (matras) continue a word; letters/digits too.
        return !(next.isLetterOrDigit() || next in '\u0900'..'\u097F')
    }
}
