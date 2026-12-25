package com.vaultflow.shared.health

import kotlin.math.roundToInt

/**
 * Deterministic quick-log parser for captures like "bp 130/85", "sugar 110 fasting", "weight 72.5",
 * "mood 4", "spo2 97", "temp 99.5 f", "bp 130/85 pulse 72", including Tenglish / Hinglish fillers
 * ("bp 130/85 vachindi", "sugar 160 tinna tarvata", "weight 72 hai", "fasting sugar 104 ivala").
 *
 * Conservative on purpose: the WHOLE text must be readings plus known filler words, otherwise it is not a
 * quick log and capture files it as usual ("call doctor about bp 130/85" stays a task). Never calls a model.
 */
object HealthQuickLog {
    sealed interface Result {
        data object NotALog : Result
        data class Readings(val readings: List<VitalReading>) : Result
        /** Looked like a log but a number is implausible (a typo): nothing is stored. */
        data class Implausible(val kind: String, val text: String) : Result
    }

    private const val FAST = "fasting|fbs|empty stomach|khali pet|khaali pet|parigadupuna|pargadupuna|before food|before breakfast"
    private const val POST = "post[- ]?meal|after food|after meal|after lunch|after dinner|after breakfast|ppbs|pp|tinna tarvata|tinna taruvatha|tinnaka|tinnaaka|khane ke baad|khana khane ke baad"
    private const val RAND = "random|rbs"
    private const val QUAL = "$FAST|$POST|$RAND"

    private val BP = Regex("""\b(?:bp|b\.p\.?|blood pressure)\s*[:=]?\s*(\d{2,3})\s*(?:/|\\|over|-)\s*(\d{2,3})""")
    private val PULSE = Regex("""\b(?:pulse|heart rate|hr)\s*[:=]?\s*(\d{2,3})(?:\s*bpm)?""")
    private val SUGAR = Regex("""\b(?:($QUAL)\s+)?(fbs|ppbs|rbs|sugar|glucose|shugar|blood sugar)\s*[:=]?\s*(?:($QUAL)\s+)?(\d{2,3})(?:\s*mg\s*/?\s*dl)?(?:\s+($QUAL)\b)?""")
    private val WEIGHT = Regex("""\b(?:weight|wt|baruvu|bharuvu|baruvu|vajan|wazan|vazan)\s*[:=]?\s*(\d{2,3}(?:\.\d{1,2})?)\s*(kgs?|kilos?|lbs?|pounds)?\b""")
    private val SPO2 = Regex("""\b(?:spo2|sp02|oxygen|o2|saturation|sats?)\s*[:=]?\s*(\d{2,3})\s*%?""")
    private val TEMP = Regex("""\b(?:temp|temperature|fever|jwaram|jvaram|bukhar|bukhaar)\s*[:=]?\s*(\d{2,3}(?:\.\d)?)\s*(?:°\s*)?([cf])?\b""")
    private val SCALE = Regex("""\b(mood|energy)\s*[:=]?\s*(\d)(?:\s*/\s*5)?\b""")

    /** Words allowed around readings (English, Tenglish, Hinglish fillers and units). */
    private val FILLER = setOf(
        "log", "logged", "my", "is", "was", "reading", "today", "now", "and", "with", "at", "the", "of", "mg", "dl", "mg/dl",
        "kg", "kgs", "%", "bpm", "morning", "evening", "night", "afternoon", "check", "checked", "measured",
        "vachindi", "ochindi", "vacchindi", "undi", "unnadi", "unnayi", "ayindi", "aayindi", "ivala", "ivvala", "ippudu", "eroju", "ee", "roju",
        "hai", "tha", "thi", "aaya", "aayi", "aaj", "abhi", "mera", "meri", "ka", "ki", "subah", "shaam", "raat",
    )

    fun parse(text: String): Result {
        val s = text.trim().lowercase()
        if (s.isEmpty() || s.length > 160) return Result.NotALog
        val used = BooleanArray(s.length)
        val readings = mutableListOf<Pair<Int, VitalReading>>()
        var implausible: Result.Implausible? = null

        fun take(re: Regex, build: (MatchResult) -> VitalReading?) {
            for (m in re.findAll(s)) {
                if (m.range.any { used[it] }) continue
                val r = build(m) ?: continue
                for (i in m.range) used[i] = true
                if (r.plausible()) readings += m.range.first to r else if (implausible == null) implausible = Result.Implausible(r.kind, m.value)
            }
        }

        take(BP) { m -> VitalReading(VitalKind.BP, m.groupValues[1].toDouble(), m.groupValues[2].toDouble()) }
        take(SUGAR) { m ->
            val q = listOf(m.groupValues[1], m.groupValues[3], m.groupValues[5]).firstOrNull { it.isNotEmpty() } ?: ""
            val word = m.groupValues[2]
            val kind = when {
                word == "fbs" || Regex("^(?:$FAST)$").matches(q) -> VitalKind.SUGAR_FASTING
                word == "ppbs" || Regex("^(?:$POST)$").matches(q) -> VitalKind.SUGAR_POST
                else -> VitalKind.SUGAR_RANDOM
            }
            VitalReading(kind, m.groupValues[4].toDouble())
        }
        take(WEIGHT) { m ->
            val v = m.groupValues[1].toDouble()
            val unit = m.groupValues[2]
            VitalReading(VitalKind.WEIGHT, if (unit.startsWith("lb") || unit == "pounds") HealthMath.round1(v * 0.45359237) else v)
        }
        take(SPO2) { m -> VitalReading(VitalKind.SPO2, m.groupValues[1].toDouble()) }
        take(TEMP) { m ->
            val v = m.groupValues[1].toDouble()
            val isF = m.groupValues[2] == "f" || (m.groupValues[2].isEmpty() && v > 45.0)
            VitalReading(VitalKind.TEMP, if (isF) ((v - 32.0) * 5.0 / 9.0 * 10.0).roundToInt() / 10.0 else v)
        }
        take(SCALE) { m -> VitalReading(if (m.groupValues[1] == "mood") VitalKind.MOOD else VitalKind.ENERGY, m.groupValues[2].toDouble()) }
        take(PULSE) { m -> VitalReading(VitalKind.PULSE, m.groupValues[1].toDouble()) }

        if (readings.isEmpty() && implausible == null) return Result.NotALog
        // Everything not consumed by a reading must be filler, else this is an ordinary capture.
        val rest = buildString { s.forEachIndexed { i, c -> append(if (used[i]) ' ' else c) } }
        val leftover = rest.split(Regex("""[\s,;.!:+&-]+""")).filter { it.isNotEmpty() && it !in FILLER }
        if (leftover.isNotEmpty()) return Result.NotALog
        implausible?.let { return it }

        // A pulse right after a BP reading belongs to it ("bp 130/85 pulse 72").
        val ordered = readings.sortedBy { it.first }.map { it.second }
        val bp = ordered.firstOrNull { it.kind == VitalKind.BP }
        val pulse = ordered.firstOrNull { it.kind == VitalKind.PULSE }
        val merged = if (bp != null && pulse != null) {
            ordered.filter { it !== pulse }.map { if (it === bp) it.copy(v3 = pulse.v1) else it }
        } else ordered
        return Result.Readings(merged)
    }
}
