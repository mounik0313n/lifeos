package com.vaultflow.shared.skills

import com.vaultflow.shared.engines.WorkBucketing
import com.vaultflow.shared.engines.WorkContext
import com.vaultflow.shared.events.SkillTargetEntry
import com.vaultflow.shared.events.SkillTargetProfile
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.math.exp
import kotlin.math.roundToInt

/** Where a minute of skill evidence came from. */
enum class SkillSource { PRACTICE, LOG, WORK, TASK, HABIT }

/** Inputs (all read by [SkillService] from the read models; USER provenance only for titles). */
data class SignalTask(val id: String, val title: String, val area: String?, val projectId: String?, val done: Boolean, val estimateMin: Int?, val at: Long)
data class SignalWork(val id: String, val at: Long, val app: String, val title: String?, val repo: String?, val minutes: Double)
data class SignalLog(val id: String, val slug: String, val minutes: Int, val at: Long)
data class SignalHabit(val id: String, val title: String, val durationMin: Int, val doneDays: List<String>)
data class SignalTitle(val id: String, val title: String, val area: String)

data class SkillSignalInput(
    val skills: List<SkillRow> = emptyList(),
    val practice: List<PracticeRow> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val tasks: List<SignalTask> = emptyList(),
    val work: List<SignalWork> = emptyList(),
    val logs: List<SignalLog> = emptyList(),
    val habits: List<SignalHabit> = emptyList(),
    val goals: List<SignalTitle> = emptyList(),
    val projects: List<SignalTitle> = emptyList(),
)

enum class SkillTrend { NEW, UP, FLAT, DOWN, NONE }

/** Evidence for one skill (tracked or suggested), all numbers derived from the inputs. */
data class SkillSignal(
    val key: String,
    val name: String,
    val area: String,
    val skillId: String?,
    val minutes7d: Int,
    val minutesPrev7d: Int,
    val minutes30d: Int,
    val minutesAll: Int,
    /** Minutes per IST week (Monday start), oldest first ([SkillSignals.WEEKS] values). */
    val weeks: List<Int>,
    val lastAt: Long?,
    val trend: SkillTrend,
    /** 0..1: how sure the engine is that this is a real skill of the owner's. */
    val confidence: Double,
    val bySource: Map<SkillSource, Int>,
    /** Goal / project / open-task titles naming this skill (owner's own words). */
    val mentions: List<String>,
    /** Repos / projects the work came from (top 3). */
    val contexts: List<String>,
    val evidenceLevel: Int,
) {
    val tracked: Boolean get() = skillId != null
}

data class SkillSuggestion(
    val key: String,
    val name: String,
    val area: String,
    val minutes30d: Int,
    val suggestedLevel: Int,
    val confidence: Double,
    val topSource: SkillSource?,
    val context: String?,
    val mentions: Int,
)

enum class TargetKind { CUSTOM, GOALS, NEXT_LEVEL }

enum class TargetReason { YOURS, GOAL, ACTIVE }

/** The target the gap analysis uses: the owner's own (typed) plus what their goals and current practice imply. */
data class DynamicTarget(
    val kind: TargetKind,
    val profile: SkillTargetProfile,
    val reasons: Map<String, TargetReason>,
    /** Goal titles that set the budget or named a skill (display only). */
    val fromGoals: List<String>,
)

data class SkillSignalsResult(
    val signals: List<SkillSignal>,
    val suggestions: List<SkillSuggestion>,
    val minutes7d: Int,
    val activeSkills: Int,
    val streakDays: Int,
    /** Minutes per IST day for the last 7 days (oldest first), across all visible skills. */
    val days7: List<Int>,
    /**
     * Practised minutes of the skills the owner ADDED, per IST day (`yyyy-MM-dd` → skill name → minutes), from every
     * source except Life quick logs (those are counted by the Life read model itself). Feeds Life / Goals
     * ("Practice a skill 20 minutes a day") so laptop work in a tracked skill moves them (lane skills-work-real).
     */
    val trackedByDay: Map<String, Map<String, Int>> = emptyMap(),
    /** Same, one number per day; a sample that fits two tracked skills counts once. */
    val trackedDayTotal: Map<String, Int> = emptyMap(),
)

/**
 * Deterministic skill-evidence engine (skill-map-dynamic, 2026-12-26). No LLM, no I/O. It tokenises the owner's
 * own task / goal / project / habit titles, skill practice logs and Desk work samples (app, repo and non-private
 * window-title words; private-app titles arrive hashed and are never read) and maps the words to skills through
 * [SkillCatalog] plus each tracked skill's keywords. Work in a repo or project with no skill words is attributed by
 * LEARNED CO-OCCURRENCE: the share of directly-matched minutes per skill in the same repo / project.
 */
object SkillSignals {
    const val WEEKS = 8
    const val MAX_SUGGESTIONS = 6
    const val MIN_SUGGEST_CONFIDENCE = 0.25
    const val DEFAULT_TASK_MIN = 30
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val CONTEXT_MIN_EXPLAINED = 30.0
    private const val CONTEXT_MIN_SHARE = 0.25

    // ---------- tokens ----------

    /** Lower-case words (camelCase split, `c++` / `c#` kept) without stopwords, plus adjacent bigrams. */
    fun terms(text: String): Set<String> {
        val spaced = buildString {
            for ((i, ch) in text.withIndex()) {
                if (i >= 2 && ch.isUpperCase() && text[i - 1].isLowerCase() && text[i - 2].isLetterOrDigit()) append(' ') // camelCase, not iOS
                append(ch)
            }
        }.lowercase()
        val raw = spaced.split(Regex("[^a-z0-9+#]+"))
            .map { if (it.endsWith("++") || it.endsWith("#")) it else it.trim('+', '#') }
            .filter { it.isNotEmpty() }
        val out = LinkedHashSet<String>()
        for (w in raw) if ((w.length >= 2 || w.endsWith("++")) && w !in SkillCatalog.STOPWORDS) out += w
        for (i in 0 until raw.size - 1) out += raw[i] + " " + raw[i + 1]
        return out
    }

    // ---------- lexicon ----------

    private class Lex(
        val key: String,
        val name: String,
        val area: String,
        val skillId: String?,
        val aliases: Set<String>,
        val blockers: Map<String, Set<String>>,
    )

    private fun lexicon(input: SkillSignalInput): List<Lex> {
        val out = mutableListOf<Lex>()
        val used = HashSet<String>()
        for (s in input.skills) {
            val k = SkillEngine.key(s.name)
            val entry = SkillCatalog.ENTRIES.firstOrNull { SkillEngine.key(it.name) == k || k in it.aliases }
            if (entry != null) used += SkillEngine.key(entry.name)
            val own = (s.keywords.ifEmpty { SkillEngine.defaultKeywords(s.name) } + k).map { it.trim().lowercase() }.filter { it.length >= 2 }
            out += Lex(k, s.name, s.area.ifBlank { entry?.area.orEmpty() }, s.id, own.toSet() + entry?.aliases.orEmpty(), entry?.blockers.orEmpty())
        }
        for (e in SkillCatalog.ENTRIES) {
            val k = SkillEngine.key(e.name)
            if (k in used || out.any { it.key == k }) continue
            out += Lex(k, e.name, e.area, null, e.aliases + k, e.blockers)
        }
        return out
    }

    private val catalogLex: List<Lex> by lazy { lexicon(SkillSignalInput()) }

    /** Catalogue skill keys named by [text] (no tracked keywords): used by the Work matcher's skill-domain hint. */
    fun catalogKeys(text: String): Set<String> = match(catalogLex, text)

    /** Catalogue skill keys of one laptop sample: app hint + repo / inferred project + non-private title. */
    fun workKeys(app: String, title: String?, repo: String?): Set<String> = match(catalogLex, workText(app, title, repo))

    private fun workText(app: String, title: String?, repo: String?): String {
        val a = WorkBucketing.normalizeApp(app)
        return listOfNotNull(app, SkillCatalog.APP_HINTS[a], repo?.takeIf { it.isNotBlank() } ?: WorkContext.projectOf(a, title), title).joinToString(" ")
    }

    private fun match(lex: List<Lex>, text: String): Set<String> {
        val t = terms(text)
        if (t.isEmpty()) return emptySet()
        val hit = LinkedHashSet<String>()
        for (l in lex) {
            for (a in l.aliases) {
                if (a !in t) continue
                val block = l.blockers[a]
                if (block != null && block.any { it in t }) continue
                hit += l.key
                break
            }
        }
        return hit
    }

    // ---------- evidence units ----------

    private class Unit(val id: String, val at: Long, val minutes: Double, val source: SkillSource, val skills: Map<String, Double>, val context: String?)

    fun compute(input: SkillSignalInput, nowMs: Long): SkillSignalsResult {
        val lex = lexicon(input).toMutableList()
        val byId = input.skills.associateBy { it.id }
        val units = mutableListOf<Unit>()
        val mentions = HashMap<String, MutableList<String>>()

        // Explicit practice on a tracked skill.
        for (p in input.practice) {
            val s = byId[p.skillId] ?: continue
            units += Unit("p:${p.id}", p.at, p.minutes.toDouble(), SkillSource.PRACTICE, mapOf(SkillEngine.key(s.name) to 1.0), null)
        }
        // Life quick logs ("studied Kotlin 30 min"): a slug with no catalogue match becomes its own skill.
        for (l in input.logs) {
            val text = l.slug.replace('-', ' ')
            var keys = match(lex, text)
            if (keys.isEmpty()) {
                val name = text.trim().replaceFirstChar { it.uppercase() }.take(40)
                val k = SkillEngine.key(name)
                if (k.length < 2) continue
                if (lex.none { it.key == k }) lex += Lex(k, name, "", null, setOf(k), emptyMap())
                keys = setOf(k)
            }
            units += Unit("l:${l.id}", l.at, l.minutes.toDouble(), SkillSource.LOG, keys.associateWith { 1.0 }, null)
        }
        val logDays = units.filter { it.source == SkillSource.LOG }.flatMap { u -> u.skills.keys.map { it to IstTime.toLocalDateTime(u.at).date.toString() } }.toSet()
        // Habits: done days × duration (skipped on a day a quick log already counted the same skill).
        for (h in input.habits) {
            val keys = match(lex, h.title)
            if (keys.isEmpty()) continue
            for (d in h.doneDays) {
                if (keys.any { (it to d) in logDays }) continue
                val at = runCatching { IstTime.toEpochMs(kotlinx.datetime.LocalDateTime(LocalDate.parse(d), kotlinx.datetime.LocalTime(12, 0))) }.getOrNull() ?: continue
                units += Unit("h:${h.id}:$d", at, h.durationMin.toDouble(), SkillSource.HABIT, keys.associateWith { 1.0 }, null)
            }
        }
        // Tasks: done = minutes (estimate or 30), open = a mention. Project id is the co-occurrence context.
        val projectTitles = input.projects.associate { it.id to it.title }
        val pending = mutableListOf<Triple<String, Unit, String?>>() // unmatched done units waiting for context shares
        for (t in input.tasks) {
            val keys = match(lex, t.title) + (t.projectId?.let { projectTitles[it] }?.let { match(lex, it) } ?: emptySet())
            val ctx = t.projectId?.let { "project:$it" }
            if (!t.done) {
                for (k in keys) mentions.getOrPut(k) { mutableListOf() } += t.title
                continue
            }
            val u = Unit("t:${t.id}", t.at, (t.estimateMin ?: DEFAULT_TASK_MIN).coerceIn(5, 480).toDouble(), SkillSource.TASK, keys.associateWith { 1.0 }, ctx)
            if (keys.isEmpty()) pending += Triple(u.id, u, ctx) else units += u
        }
        // Desk work samples: app + what the app itself says (IDE / terminal / git client) + repo (or the project the
        // IDE / terminal title names) + non-private title words (file extensions like `.kt` included).
        for (w in input.work) {
            if (w.minutes <= 0.0) continue
            val keys = match(lex, workText(w.app, w.title, w.repo))
            val project = w.repo?.takeIf { it.isNotBlank() } ?: WorkContext.projectOf(w.app, w.title)
            val ctx = project?.let { "repo:${it.lowercase()}" }
            val u = Unit("w:${w.id}", w.at, w.minutes, SkillSource.WORK, keys.associateWith { 1.0 }, ctx)
            if (keys.isEmpty()) pending += Triple(u.id, u, ctx) else units += u
        }
        // Learned co-occurrence: per context, the share of directly-matched minutes per skill.
        val shares = HashMap<String, MutableMap<String, Double>>()
        for (u in units) {
            val c = u.context ?: continue
            val m = shares.getOrPut(c) { HashMap() }
            for (k in u.skills.keys) m[k] = (m[k] ?: 0.0) + u.minutes
        }
        for ((_, u, ctx) in pending) {
            val m = ctx?.let { shares[it] } ?: continue
            val total = m.values.sum()
            if (total < CONTEXT_MIN_EXPLAINED) continue
            val picked = m.entries.map { it.key to it.value / total }.filter { it.second >= CONTEXT_MIN_SHARE }
                .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first }).take(3)
            if (picked.isEmpty()) continue
            val norm = picked.sumOf { it.second }
            units += Unit(u.id, u.at, u.minutes, u.source, picked.associate { it.first to it.second / norm }, u.context)
        }
        // Goals and projects that name a skill.
        for (g in input.goals + input.projects) for (k in match(lex, g.title)) mentions.getOrPut(k) { mutableListOf() } += g.title

        // ---------- aggregate ----------
        val today = IstTime.toLocalDateTime(nowMs).date
        val thisMonday = today.plus(DatePeriod(days = -today.dayOfWeek.ordinal))
        val weekStarts = (WEEKS - 1 downTo 0).map { thisMonday.plus(DatePeriod(days = -7 * it)) }
        val since7 = nowMs - 7 * DAY_MS
        val since14 = nowMs - 14 * DAY_MS
        val since30 = nowMs - 30 * DAY_MS
        val contextLabel: (String) -> String = { c ->
            if (c.startsWith("project:")) projectTitles[c.removePrefix("project:")] ?: "project" else c.removePrefix("repo:")
        }
        val signals = lex.mapNotNull { l ->
            val mine = units.filter { l.key in it.skills }
            val men = mentions[l.key].orEmpty().distinct()
            if (mine.isEmpty() && men.isEmpty() && l.skillId == null) return@mapNotNull null
            fun sum(from: Long, to: Long = Long.MAX_VALUE) = mine.filter { it.at in from until to }.sumOf { it.minutes * it.skills.getValue(l.key) }
            val m7 = sum(since7).roundToInt()
            val p7 = sum(since14, since7).roundToInt()
            val m30 = sum(since30).roundToInt()
            val all = mine.sumOf { it.minutes * it.skills.getValue(l.key) }.roundToInt()
            val weeks = weekStarts.map { ws ->
                val we = ws.plus(DatePeriod(days = 7))
                mine.filter { IstTime.toLocalDateTime(it.at).date.let { d -> d >= ws && d < we } }.sumOf { it.minutes * it.skills.getValue(l.key) }.roundToInt()
            }
            val bySource = mine.filter { it.at >= since30 }.groupBy { it.source }
                .mapValues { (_, v) -> v.sumOf { it.minutes * it.skills.getValue(l.key) }.roundToInt() }.filterValues { it > 0 }
            val contexts = mine.mapNotNull { it.context }.groupingBy { it }.eachCount().entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).take(3).map { contextLabel(it.key) }
            SkillSignal(
                key = l.key, name = l.name, area = l.area, skillId = l.skillId,
                minutes7d = m7, minutesPrev7d = p7, minutes30d = m30, minutesAll = all, weeks = weeks,
                lastAt = mine.maxOfOrNull { it.at }, trend = trend(m7, p7),
                confidence = confidence(m30, bySource.keys, men.size),
                bySource = bySource, mentions = men.take(5), contexts = contexts,
                evidenceLevel = SkillEngine.evidenceLevel(all),
            )
        }
        val suggestions = signals.filter { !it.tracked && it.key !in input.hidden && it.confidence >= MIN_SUGGEST_CONFIDENCE }
            .sortedWith(compareByDescending<SkillSignal> { it.confidence }.thenByDescending { it.minutes30d }.thenBy { it.key })
            .take(MAX_SUGGESTIONS)
            .map { s ->
                SkillSuggestion(
                    key = s.key, name = s.name, area = s.area, minutes30d = s.minutes30d,
                    suggestedLevel = s.evidenceLevel, confidence = s.confidence,
                    topSource = s.bySource.maxByOrNull { it.value }?.key, context = s.contexts.firstOrNull(), mentions = s.mentions.size,
                )
            }
        // Totals over skills the owner can see (tracked + not hidden); each unit counts once.
        val visible = signals.filter { it.tracked || it.key !in input.hidden }.map { it.key }.toSet()
        val counted = units.filter { u -> u.skills.keys.any { it in visible } }.distinctBy { it.id }
        val days7 = (6 downTo 0).map { back ->
            val d = today.plus(DatePeriod(days = -back))
            counted.filter { IstTime.toLocalDateTime(it.at).date == d }.sumOf { it.minutes }.roundToInt()
        }
        val activeDays = counted.map { IstTime.toLocalDateTime(it.at).date }.toSet()
        var streak = 0
        var d = if (today in activeDays) today else today.plus(DatePeriod(days = -1))
        while (d in activeDays) {
            streak++
            d = d.plus(DatePeriod(days = -1))
        }
        // Practised minutes of ADDED skills per IST day (quick logs excluded: the Life read model counts those).
        val trackedNames = lex.filter { it.skillId != null }.associate { it.key to it.name }
        val byDay = HashMap<String, HashMap<String, Double>>()
        val dayTotal = HashMap<String, Double>()
        for (u in units.distinctBy { it.id }) {
            if (u.source == SkillSource.LOG || u.skills.keys.none { it in trackedNames }) continue
            val dk = IstTime.toLocalDateTime(u.at).date.toString()
            val m = byDay.getOrPut(dk) { HashMap() }
            var share = 0.0
            for ((k, wgt) in u.skills) {
                val name = trackedNames[k] ?: continue
                m[name] = (m[name] ?: 0.0) + u.minutes * wgt
                share += wgt
            }
            dayTotal[dk] = (dayTotal[dk] ?: 0.0) + u.minutes * share.coerceAtMost(1.0)
        }
        return SkillSignalsResult(
            trackedByDay = byDay.mapValues { (_, m) -> m.mapValues { it.value.roundToInt() }.filterValues { it > 0 } }.filterValues { it.isNotEmpty() },
            trackedDayTotal = dayTotal.mapValues { it.value.roundToInt() }.filterValues { it > 0 },
            signals = signals.sortedWith(compareByDescending<SkillSignal> { it.tracked }.thenByDescending { it.minutes30d }.thenBy { it.key }),
            suggestions = suggestions,
            minutes7d = counted.filter { it.at >= since7 }.sumOf { it.minutes }.roundToInt(),
            activeSkills = signals.count { it.tracked && it.minutes7d > 0 },
            streakDays = streak,
            days7 = days7,
        )
    }

    fun trend(m7: Int, prev7: Int): SkillTrend = when {
        m7 == 0 && prev7 == 0 -> SkillTrend.NONE
        prev7 == 0 -> SkillTrend.NEW
        m7 > prev7 * 1.2 + 10 -> SkillTrend.UP
        m7 < prev7 * 0.8 - 10 -> SkillTrend.DOWN
        else -> SkillTrend.FLAT
    }

    /**
     * `1 − e^(−m30 / 240)` (4 h in 30 days ≈ 0.63) + 0.08 per extra kind of evidence + 0.12 per mention (max 3) +
     * 0.2 when the owner logged it themselves; clamped to 0..1, two decimals.
     */
    fun confidence(minutes30d: Int, sources: Set<SkillSource>, mentions: Int): Double {
        val base = 1.0 - exp(-minutes30d / 240.0)
        val diversity = 0.08 * (sources.size - 1).coerceAtLeast(0)
        val men = 0.12 * mentions.coerceAtMost(3)
        val explicit = if (SkillSource.LOG in sources || SkillSource.PRACTICE in sources) 0.2 else 0.0
        return ((base + diversity + men + explicit).coerceIn(0.0, 1.0) * 100).roundToInt() / 100.0
    }

    // ---------- dynamic target ----------

    /**
     * Weekly practice budget from the owner's skills goals: "20 minutes a day" → 140, "5 hours a week" → 300,
     * "1 h daily" → 420. Null when no goal states one.
     */
    fun budgetFromGoals(goals: List<SignalTitle>): Pair<Int, String>? {
        val re = Regex("""(\d{1,3})\s*(minutes|minute|mins|min|hours|hour|hrs|hr|h)\b(?:\s*(?:a|per|each|every)?\s*(day|daily|week|weekly))?""")
        val learning = listOf("practice", "practise", "learn", "study", "skill")
        for (g in goals.filter { g -> g.area == SkillService.AREA_SKILLS || learning.any { it in g.title.lowercase() } }) {
            val m = re.find(g.title.lowercase()) ?: continue
            val n = m.groupValues[1].toIntOrNull() ?: continue
            val unitMin = if (m.groupValues[2].startsWith("h")) 60 else 1
            val per = m.groupValues[3]
            val perWeek = if (per.startsWith("week")) 1 else 7 // "a day", "daily" or unstated → daily
            return (n * unitMin * perWeek).coerceIn(SkillEngine.BLOCK_MIN, SkillEngine.BLOCK_MIN * SkillEngine.MAX_BLOCKS) to g.title
        }
        return null
    }

    /**
     * The target the gap analysis uses (no event is written): the owner's typed target (kept as is) + every skill a
     * goal / project names (target = max(3, level + 2), capped at 5) + every tracked skill practised in the last
     * 30 days (target = level + 1). Null when there is nothing to aim at yet.
     */
    fun dynamicTarget(state: SkillState, result: SkillSignalsResult, goals: List<SignalTitle>, projects: List<SignalTitle>): DynamicTarget? {
        val custom = state.target
        val entries = LinkedHashMap<String, SkillTargetEntry>()
        val reasons = LinkedHashMap<String, TargetReason>()
        val bySig = result.signals.associateBy { it.key }
        val byName = state.skills.associateBy { SkillEngine.key(it.name) }
        fun levelOf(key: String): Int {
            val own = byName[key]?.level ?: 0
            return maxOf(own, bySig[key]?.evidenceLevel ?: 0)
        }
        custom?.targets?.forEach { t ->
            entries[SkillEngine.key(t.skill)] = t
            reasons[SkillEngine.key(t.skill)] = TargetReason.YOURS
        }
        val goalTitles = (goals + projects).map { it.title }.toSet()
        val fromGoals = mutableListOf<String>()
        for (s in result.signals) {
            if (s.key in entries) continue
            val named = s.mentions.filter { it in goalTitles }
            if (named.isEmpty() || (!s.tracked && s.key in state.hidden)) continue
            entries[s.key] = SkillTargetEntry(s.name, maxOf(3, levelOf(s.key) + 2).coerceAtMost(SkillFold.MAX_LEVEL))
            reasons[s.key] = TargetReason.GOAL
            fromGoals += named
        }
        for (s in result.signals.filter { it.tracked && it.minutes30d > 0 }) {
            if (s.key in entries) continue
            val lvl = levelOf(s.key)
            if (lvl >= SkillFold.MAX_LEVEL) continue
            entries[s.key] = SkillTargetEntry(s.name, lvl + 1)
            reasons[s.key] = TargetReason.ACTIVE
        }
        val budget = budgetFromGoals(goals)
        budget?.second?.let { fromGoals += it }
        if (entries.isEmpty() && custom == null) return null
        val kind = when {
            custom != null -> TargetKind.CUSTOM
            reasons.values.any { it == TargetReason.GOAL } || budget != null -> TargetKind.GOALS
            else -> TargetKind.NEXT_LEVEL
        }
        val name = custom?.name ?: if (kind == TargetKind.GOALS) "From your goals" else "Next level"
        val weekly = custom?.weeklyMinutes ?: budget?.first ?: DEFAULT_WEEKLY_MIN
        return DynamicTarget(
            kind = kind,
            profile = SkillTargetProfile(name, entries.values.toList().take(SkillService.MAX_TARGETS), weekly),
            reasons = reasons,
            fromGoals = fromGoals.distinct().take(3),
        )
    }

    const val DEFAULT_WEEKLY_MIN = 180
}
