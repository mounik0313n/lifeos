package com.vaultflow.shared.life

/** Life area ids (also `goals.area` values) and check-in kind prefixes. */
object LifeAreas {
    const val HEALTH = "health"
    const val FITNESS = "fitness"
    const val MEDS = "meds"
    const val WORK = "work"
    const val SKILLS = "skills"
    const val WELLBEING = "wellbeing"
    val ALL = listOf(HEALTH, FITNESS, MEDS, WORK, SKILLS, WELLBEING)

    const val FITNESS_PREFIX = "fitness."
    const val SKILL_PREFIX = "skill."
}

/** What a capture line means for the life areas (null from [LifeCapture.parse] = an ordinary capture). */
sealed interface LifeCaptureIntent {
    data class Dose(val query: String) : LifeCaptureIntent
    data class Workout(val type: String, val minutes: Int) : LifeCaptureIntent
    data class Skill(val skill: String, val minutes: Int) : LifeCaptureIntent
}

/**
 * Deterministic life-capture parser (English + simple Tenglish / Hinglish). Pure, no LLM, no DateParser.
 * Only short first-person statements match; anything else (questions, tasks, "remind me…") returns null
 * so normal capture handles it. Examples:
 * - "took my BP tablet", "tablet vesukunna", "BP goli le li" → Dose
 * - "gym 45 min", "gym ki vellanu 45 min", "ran 5k in 30 mins", "yoga chesanu 20 min" → Workout
 * - "studied Kotlin 30 min", "Kotlin chadivanu 30 min", "practiced guitar for 1 hr" → Skill
 */
object LifeCapture {
    private val minutes = Regex("""(?i)(\d{1,3})\s*(?:m|min|mins|minute|minutes|nimishalu|nimisham|minat)\b""")
    private val hours = Regex("""(?i)(\d{1,2}(?:\.\d)?)\s*(?:h|hr|hrs|hour|hours|ganta|gantalu|ghanta)\b""")
    private val nonWord = Regex("""[^a-z0-9]+""")

    private val doseVerbs = listOf("took", "taken", "had my", "vesukunna", "vesukunnanu", "vesanu", "le li", "li hai", "kha li", "khaa li")
    private val doseNouns = listOf("tablet", "tablets", "pill", "pills", "medicine", "medication", "meds", "capsule", "dose", "goli", "mandu", "syrup", "insulin")

    private val workoutTypes = linkedMapOf(
        "gym" to "gym", "workout" to "workout", "exercise" to "workout", "lifting" to "gym", "weights" to "gym",
        "run" to "run", "ran" to "run", "running" to "run", "jog" to "run", "jogging" to "run",
        "walk" to "walk", "walked" to "walk", "walking" to "walk", "nadaka" to "walk",
        "yoga" to "yoga", "cycle" to "cycle", "cycling" to "cycle", "cycled" to "cycle",
        "swim" to "swim", "swam" to "swim", "swimming" to "swim",
        "cricket" to "sport", "football" to "sport", "badminton" to "sport", "tennis" to "sport",
    )
    private val studyVerbs = listOf(
        "studied", "study", "learned", "learnt", "learning", "practiced", "practised", "practice", "revised", "read",
        "chadivanu", "chadiva", "chaduvukunna", "nerchukunna", "padha", "padhai", "seekha",
    )
    private val fillers = setOf(
        "i", "my", "for", "min", "mins", "minute", "minutes", "hr", "hrs", "hour", "hours", "ki", "ko", "ka", "lo", "ni", "nu",
        "about", "some", "today", "the", "a", "an", "and", "did", "went", "to", "vellanu", "vellina", "chesanu", "chesa", "kiya",
    ) + studyVerbs

    /** Questions / commands are never life logs. */
    private fun looksLikeRequest(t: String): Boolean =
        t.endsWith("?") || listOf("remind", "schedule", "plan ", "add ", "todo", "buy ", "call ", "when ", "how ", "what ").any { t.startsWith(it) || t.contains(" $it") && it == "remind" } ||
            // Final audit 2026-12-26: a future time or an errand verb means a task, not a log of something done
            // ("book cricket ground for 2 hours tomorrow", "walk the dog at 6pm for 30 min", "pick up kids from swimming in 30 min").
            errandStart.any { t.startsWith(it) } || futureMarker.containsMatchIn(t)

    private val errandStart = listOf("book ", "pick ", "pay ", "renew ", "cancel ", "register ", "join ", "drop ", "get ", "order ", "send ", "email ", "meet ")
    private val futureMarker = Regex("""\b(tomorrow|tmrw|tonight|next|later|kal|repu|baje|gantalaki)\b|\b(at|by)\s+\d|\b\d{1,2}(:\d\d)?\s*(am|pm)\b""")

    fun parse(raw: String): LifeCaptureIntent? {
        val t = raw.trim().lowercase()
        if (t.isEmpty() || t.length > 80 || looksLikeRequest(t)) return null
        val words = t.split(nonWord).filter { it.isNotEmpty() }
        val mins = durationMin(t)

        // Dose: a dose verb AND a dose noun, no duration.
        if (mins == null && doseVerbs.any { t.contains(it) } && words.any { it in doseNouns }) {
            val q = words.filterNot { it in doseNouns || it in fillers || it in setOf("took", "taken", "had", "vesukunna", "vesukunnanu", "vesanu", "le", "li", "kha", "khaa", "hai") }
            return LifeCaptureIntent.Dose(q.joinToString(" "))
        }
        if (mins == null || mins !in 1..720) return null

        // Workout: first known workout word.
        words.firstOrNull { it in workoutTypes }?.let { return LifeCaptureIntent.Workout(workoutTypes.getValue(it), mins) }
        if (words.any { it.endsWith("k") && it.dropLast(1).toIntOrNull() != null } && words.contains("ran")) return LifeCaptureIntent.Workout("run", mins)

        // Skill: a study verb + the remaining words as the skill name.
        if (words.any { it in studyVerbs }) {
            val name = words.filterNot { it in fillers || it.toIntOrNull() != null || it.matches(Regex("""\d+(?:m|h|min|hr)""")) }.joinToString(" ")
            if (name.isNotBlank()) return LifeCaptureIntent.Skill(name.take(40), mins)
        }
        return null
    }

    fun durationMin(t: String): Int? {
        minutes.find(t)?.let { return it.groupValues[1].toInt() }
        hours.find(t)?.let { m -> return (m.groupValues[1].toDouble() * 60).toInt() }
        return null
    }

    fun slug(s: String): String = s.trim().lowercase().split(nonWord).filter { it.isNotEmpty() }.joinToString("-").take(40)

    /** Display name from a check-in slug: `kotlin-coroutines` → `Kotlin coroutines`. */
    fun display(slug: String): String = slug.replace('-', ' ').replaceFirstChar { it.uppercase() }

    /**
     * Best active medication for a dose query: a medication whose name words all appear in the query, else the
     * only active one when the query names none. Ambiguous → null (the user is asked on the Life screen).
     */
    fun matchMedication(query: String, meds: List<Med>): Med? {
        val q = query.lowercase().split(nonWord).filter { it.isNotEmpty() }.toSet()
        val named = meds.filter { m -> val w = m.name.lowercase().split(nonWord).filter { it.isNotEmpty() }; w.isNotEmpty() && (w.all { it in q } || w.any { it.length >= 2 && it in q }) }
        return when {
            named.size == 1 -> named.single()
            named.isEmpty() && meds.size == 1 -> meds.single()
            else -> null
        }
    }
}

/** App → screen-time category (phone packages and Desk process names). Deterministic, offline. */
object AppCategories {
    const val SOCIAL = "social"
    const val VIDEO = "video"
    const val GAMES = "games"
    const val MESSAGING = "messaging"
    const val BROWSER = "browser"
    const val WORK = "work"
    const val OTHER = "other"

    val LIMITABLE = listOf(SOCIAL, VIDEO, GAMES, MESSAGING, BROWSER)

    /** Categories that count as distraction during a deep-work block. */
    val DISTRACTING = setOf(SOCIAL, VIDEO, GAMES)

    private val exact = mapOf(
        "com.instagram.android" to SOCIAL, "com.facebook.katana" to SOCIAL, "com.twitter.android" to SOCIAL,
        "com.snapchat.android" to SOCIAL, "com.reddit.frontpage" to SOCIAL, "com.zhiliaoapp.musically" to SOCIAL,
        "com.sharechat.app" to SOCIAL, "in.mohalla.sharechat" to SOCIAL, "com.linkedin.android" to SOCIAL,
        "com.google.android.youtube" to VIDEO, "com.netflix.mediaclient" to VIDEO, "in.startv.hotstar" to VIDEO,
        "com.amazon.avod.thirdpartyclient" to VIDEO, "com.jio.media.ondemand" to VIDEO, "tv.twitch.android.app" to VIDEO,
        "com.whatsapp" to MESSAGING, "org.telegram.messenger" to MESSAGING, "com.google.android.apps.messaging" to MESSAGING,
        "com.discord" to MESSAGING, "com.android.chrome" to BROWSER, "org.mozilla.firefox" to BROWSER, "com.brave.browser" to BROWSER,
        "com.slack" to WORK, "com.microsoft.teams" to WORK, "com.google.android.gm" to WORK, "com.google.android.calendar" to WORK,
        // Desk process names (normalised: lower case, no .exe)
        "chrome" to BROWSER, "msedge" to BROWSER, "firefox" to BROWSER, "brave" to BROWSER, "opera" to BROWSER,
        "code" to WORK, "idea64" to WORK, "studio64" to WORK, "windowsterminal" to WORK, "wezterm-gui" to WORK, "alacritty" to WORK,
        "outlook" to WORK, "teams" to WORK, "ms-teams" to WORK, "slack" to WORK, "excel" to WORK, "winword" to WORK, "notion" to WORK,
        "whatsapp" to MESSAGING, "telegram" to MESSAGING, "discord" to MESSAGING, "spotify" to OTHER, "vlc" to VIDEO, "steam" to GAMES,
    )

    /** Browser window keywords (Desk titles) → category. */
    private val titleKeys = listOf("youtube" to VIDEO, "netflix" to VIDEO, "hotstar" to VIDEO, "reddit" to SOCIAL, "x.com" to SOCIAL,
        "twitter" to SOCIAL, "instagram" to SOCIAL, "facebook" to SOCIAL, "linkedin" to SOCIAL)

    fun of(app: String, title: String? = null): String {
        val a = app.trim().lowercase()
        exact[a]?.let { cat ->
            if (cat == BROWSER && title != null) titleKeys.firstOrNull { title.lowercase().contains(it.first) }?.let { return it.second }
            return cat
        }
        return when {
            a.startsWith("com.supercell") || a.startsWith("com.pubg") || a.startsWith("com.tencent.ig") || a.startsWith("com.activision") ||
                a.startsWith("com.dts.freefire") || a.startsWith("com.king.") || a.startsWith("com.miniclip") -> GAMES
            else -> OTHER
        }
    }
}
