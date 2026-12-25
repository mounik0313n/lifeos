package com.vaultflow.shared.engines

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate

/**
 * One ideal-week slot (a soft reservation for [DayPlanner]): [area] + [label] on [days] (RFC 5545 codes)
 * from [startMin] to [endMin] (IST minutes of the day).
 */
data class SlotTemplate(
    val id: String,
    val area: String,
    val label: String,
    val days: Set<String>,
    val startMin: Int,
    val endMin: Int,
    /** When the template was first added (event HLC); the coach counts occurrences only from then. */
    val createdAtMs: Long = 0L,
) {
    val durationMin: Int get() = endMin - startMin
    fun appliesOn(day: LocalDate): Boolean = SlotTemplates.code(day.dayOfWeek) in days
    val isDeepWork: Boolean get() = area == SlotTemplates.AREA_WORK && label.lowercase().contains("deep")
}

/** Parsed "gym mon wed fri 07:00-08:00" (no id yet). */
data class SlotTemplateDraft(val area: String, val label: String, val days: List<String>, val startMin: Int, val endMin: Int)

/**
 * Pure helpers for ideal-week templates: which tasks/habits a slot attracts, and a deterministic
 * one-line parser for the Life screen ("gym mon wed fri 7-8", "deep work weekdays 09:30-12:00",
 * "learning daily 21:00-21:30"). Matching is keyword + area based, never an LLM.
 */
object SlotTemplates {
    const val AREA_FITNESS = "fitness"
    const val AREA_SKILLS = "skills"
    const val AREA_WORK = "work"
    const val AREA_HEALTH = "health"
    const val AREA_WELLBEING = "wellbeing"
    const val AREA_OTHER = "other"
    val AREAS = listOf(AREA_FITNESS, AREA_SKILLS, AREA_WORK, AREA_HEALTH, AREA_WELLBEING, AREA_OTHER)
    val DAY_CODES = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")

    /** Title keywords per area (English + common Telugu/Hindi transliterations). */
    val AREA_KEYWORDS: Map<String, List<String>> = mapOf(
        AREA_FITNESS to listOf("gym", "workout", "exercise", "run", "running", "jog", "walk", "yoga", "swim", "cycling", "cycle", "cricket",
            "badminton", "football", "stretch", "cardio", "weights", "pushup", "vyayamam", "kasrat"),
        AREA_SKILLS to listOf("learn", "learning", "study", "course", "practice", "practise", "read", "reading", "revise", "lesson", "tutorial",
            "leetcode", "dsa", "kotlin", "chaduvu", "padhai"),
        AREA_WORK to listOf("deep work", "focus", "code", "coding", "write", "design", "review", "build"),
        AREA_HEALTH to listOf("meditate", "meditation", "sleep", "doctor", "meds", "medicine", "therapy", "dhyanam"),
        AREA_WELLBEING to listOf("family", "friends", "call", "social", "hobby", "music", "relax", "walk with"),
        AREA_OTHER to emptyList(),
    )

    fun code(d: DayOfWeek): String = DAY_CODES[d.ordinal]

    /**
     * Does a task / habit belong in [t]? Deep-work slots attract deep tasks (energy ≥ 4) and work-area tasks;
     * other slots attract the same area or a title containing the label or one of the area's keywords.
     */
    fun matches(t: SlotTemplate, title: String, area: String?, energyNeed: Int, isHabit: Boolean): Boolean {
        val lower = title.lowercase()
        if (t.isDeepWork) return !isHabit && (energyNeed >= 4 || area == AREA_WORK)
        if (area != null && area == t.area) return true
        val words = (t.label.lowercase().split(' ').filter { it.length >= 3 } + AREA_KEYWORDS[t.area].orEmpty())
        return words.any { w -> containsWord(lower, w) }
    }

    fun areaFor(label: String): String {
        val l = label.lowercase()
        if (l.contains("deep")) return AREA_WORK
        return AREAS.firstOrNull { a -> AREA_KEYWORDS[a].orEmpty().any { containsWord(l, it) } } ?: AREA_OTHER
    }

    private val DAY_WORDS = mapOf(
        "mon" to "MO", "monday" to "MO", "mo" to "MO", "tue" to "TU", "tues" to "TU", "tuesday" to "TU", "tu" to "TU",
        "wed" to "WE", "wednesday" to "WE", "we" to "WE", "thu" to "TH", "thur" to "TH", "thurs" to "TH", "thursday" to "TH", "th" to "TH",
        "fri" to "FR", "friday" to "FR", "fr" to "FR", "sat" to "SA", "saturday" to "SA", "sa" to "SA", "sun" to "SU", "sunday" to "SU", "su" to "SU",
    )
    private val TIME_RANGE = Regex("""^(\d{1,2})(?::(\d{2}))?\s*(am|pm)?\s*(?:-|–|to)\s*(\d{1,2})(?::(\d{2}))?\s*(am|pm)?$""")

    /** "gym mon wed fri 07:00-08:00" → draft, or null when days or the time range are missing / invalid. */
    fun parse(raw: String): SlotTemplateDraft? {
        val text = raw.trim().lowercase().replace(",", " ").replace(Regex("""\s*(-|–)\s*"""), "-").replace(" to ", "-")
        if (text.isEmpty() || text.length > 80) return null
        val tokens = text.split(Regex("""\s+"""))
        val range = tokens.lastOrNull()?.let { TIME_RANGE.matchEntire(it) } ?: return null
        val days = linkedSetOf<String>()
        val label = mutableListOf<String>()
        for (t in tokens.dropLast(1)) {
            when (t) {
                "daily", "everyday", "roju", "rozana", "roz" -> days += DAY_CODES
                "weekdays", "weekday" -> days += DAY_CODES.take(5)
                "weekends", "weekend" -> days += listOf("SA", "SU")
                else -> DAY_WORDS[t]?.let { days += it } ?: label.add(t)
            }
        }
        if (days.isEmpty() || label.isEmpty()) return null
        val (g1, g2, g3, g4, g5, g6) = range.destructured
        val start = toMin(g1, g2, g3.ifEmpty { g6 }) ?: return null
        var end = toMin(g4, g5, g6) ?: return null
        if (end <= start && g6.isEmpty() && g4.toInt() < 12) end += 12 * 60 // "7-8" stays 07:00-08:00; "11-1" → 11:00-13:00
        if (end <= start || end > 24 * 60 || end - start !in 15..360) return null
        val name = label.joinToString(" ").replaceFirstChar { it.uppercase() }.take(40)
        return SlotTemplateDraft(areaFor(name), name, DAY_CODES.filter { it in days }, start, end)
    }

    fun hhmm(min: Int): String = "${(min / 60).toString().padStart(2, '0')}:${(min % 60).toString().padStart(2, '0')}"

    fun daysLabel(days: Collection<String>): String = when {
        days.size == 7 -> "Daily"
        days.toSet() == DAY_CODES.take(5).toSet() -> "Weekdays"
        days.toSet() == setOf("SA", "SU") -> "Weekends"
        else -> DAY_CODES.filter { it in days }.joinToString(" ") { it.lowercase().replaceFirstChar { c -> c.uppercase() } }
    }

    private fun toMin(h: String, m: String, ampm: String): Int? {
        var hour = h.toIntOrNull() ?: return null
        val minute = m.ifEmpty { "0" }.toIntOrNull() ?: return null
        if (minute !in 0..59) return null
        when (ampm) {
            "am" -> { if (hour !in 1..12) return null; if (hour == 12) hour = 0 }
            "pm" -> { if (hour !in 1..12) return null; if (hour != 12) hour += 12 }
            else -> if (hour !in 0..24) return null
        }
        return hour * 60 + minute
    }

    private fun containsWord(text: String, w: String): Boolean =
        Regex("""(^|[^a-z])${Regex.escape(w)}($|[^a-z])""").containsMatchIn(text)
}
