package com.vaultflow.shared.brain

import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import kotlinx.datetime.number
import kotlinx.datetime.plus

/**
 * QA fix (docs/plans/brain-quality-fix.md): every date, weekday and time the owner reads in an Ask reply is
 * rendered HERE from a resolved epoch, never typed by the model.
 */
object FriendlyTime {
    private val DOW = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    private val MON = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    fun dow(d: DayOfWeek): String = DOW[d.ordinal]

    fun date(d: LocalDate): String = "${dow(d.dayOfWeek)} ${d.day} ${MON[d.month.number - 1]}"

    /** `today 17:00`, `tomorrow (Sat 26 Dec) 17:00`, `Mon 28 Dec 10:00`; a 23:59 date-only due reads `by Fri 1 Jan`. */
    fun format(ms: Long, nowMs: Long): String {
        val dt = IstTime.toLocalDateTime(ms)
        val today = IstTime.toLocalDateTime(nowMs).date
        val dateOnly = dt.hour == 23 && dt.minute == 59
        val day = when (dt.date) {
            today -> "today"
            today.plus(DatePeriod(days = 1)) -> "tomorrow (${date(dt.date)})"
            else -> date(dt.date)
        }
        if (dateOnly) return "by $day"
        return "$day ${dt.hour.toString().padStart(2, '0')}:${dt.minute.toString().padStart(2, '0')}"
    }

    /** `today=2026-12-25 fri, 2026-12-26 sat (tomorrow), ...` for the planner prompt (7 days). */
    fun calendarLine(nowMs: Long): String {
        val today = IstTime.toLocalDateTime(nowMs).date
        return (0 until 7).joinToString(", ") { i ->
            val d = today.plus(DatePeriod(days = i))
            val tag = when (i) {
                0 -> " (today)"
                1 -> " (tomorrow)"
                else -> ""
            }
            "$d ${d.dayOfWeek.name.lowercase().take(3)}$tag"
        }
    }

    /** Relative label for context rows: `tomorrow sat`, `today fri`, `overdue`, `wed 30 dec`. */
    fun relative(ms: Long, nowMs: Long): String {
        val d = IstTime.toLocalDateTime(ms).date
        val today = IstTime.toLocalDateTime(nowMs).date
        val dow = d.dayOfWeek.name.lowercase().take(3)
        return when {
            ms < nowMs -> "overdue"
            d == today -> "today $dow"
            d == today.plus(DatePeriod(days = 1)) -> "tomorrow $dow"
            else -> dow
        }
    }

    private val MONTHS_RE = "(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*"
    private val DAYS_RE = "(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)"
    private val WEEKDAY_DATE = Regex("""\b$DAYS_RE,?\s+(\d{1,2})(?:st|nd|rd|th)?\s+$MONTHS_RE\b""", RegexOption.IGNORE_CASE)
    private val DATE_WEEKDAY = Regex("""\b(\d{1,2})(?:st|nd|rd|th)?\s+$MONTHS_RE,?\s+\(?$DAYS_RE\)?""", RegexOption.IGNORE_CASE)
    private val ISO_IN_TEXT = Regex("""\b(\d{4}-\d{2}-\d{2})T(\d{2}):(\d{2})\b""")

    /**
     * Deterministic repair of a model-written chat reply: a "Monday 26 Dec" whose weekday is wrong for that date is
     * rewritten from the calendar ("Sat 26 Dec"), and raw ISO stamps become friendly text.
     */
    fun fixDates(text: String, nowMs: Long): String {
        val year = IstTime.toLocalDateTime(nowMs).date.year
        val today = IstTime.toLocalDateTime(nowMs).date
        fun resolve(dayNum: String, mon: String): LocalDate? {
            val m = MON.indexOfFirst { mon.lowercase().startsWith(it.lowercase()) }
            if (m < 0) return null
            val d = dayNum.toIntOrNull() ?: return null
            val cand = runCatching { LocalDate(year, Month.entries[m], d) }.getOrNull() ?: return null
            // A date more than ~2 months in the past means next year (replies talk about upcoming days).
            return if (cand < today.plus(DatePeriod(days = -60))) runCatching { LocalDate(year + 1, Month.entries[m], d) }.getOrNull() else cand
        }
        var out = WEEKDAY_DATE.replace(text) { m -> resolve(m.groupValues[2], m.groupValues[3])?.let(::date) ?: m.value }
        out = DATE_WEEKDAY.replace(out) { m -> resolve(m.groupValues[1], m.groupValues[2])?.let(::date) ?: m.value }
        out = ISO_IN_TEXT.replace(out) { m ->
            runCatching {
                val dt = kotlinx.datetime.LocalDateTime.parse("${m.groupValues[1]}T${m.groupValues[2]}:${m.groupValues[3]}:00")
                format(IstTime.toEpochMs(dt), nowMs)
            }.getOrDefault(m.value)
        }
        return out
    }
}

/**
 * QA fix: date/time arguments are resolved by code. The model may emit the owner's words ("in 30 minutes",
 * "kal 5 baje", "next monday 10am") or an ISO stamp; [ArgTime] (→ [DateParser]) resolves either. When the
 * owner's REQUEST itself contains one date phrase, that deterministic parse wins over a model-computed stamp
 * that disagrees (QA #13 / #15: the model's weekday arithmetic was wrong).
 */
object PlanTimeNormalizer {
    fun iso(ms: Long): String = PlannerPromptBuilder.isoMinute(IstTime.toLocalDateTime(ms))

    private fun isDateOnly(ms: Long): Boolean = IstTime.toLocalDateTime(ms).let { it.hour == 23 && it.minute == 59 }

    /** One literal value → `YYYY-MM-DDTHH:MM` (or `YYYY-MM-DD` for a date-only phrase); null = unresolvable. */
    fun normalizeValue(value: String, nowMs: Long, dateParser: DateParser = DateParser()): String? {
        val ms = ArgTime.parse(value, nowMs, dateParser) ?: return null
        val dt = IstTime.toLocalDateTime(ms)
        return if (isDateOnly(ms)) dt.date.toString() else iso(ms)
    }

    fun normalize(plan: Plan, request: String, nowMs: Long, dateParser: DateParser = DateParser()): Plan {
        val req = dateParser.parse(request, nowMs)
        val timeSteps = plan.steps.filter { s ->
            val k = ToolSignatures.TIME_ARGS[s.tool] ?: return@filter false
            val v = s.args[k]
            v != null && PlanRefs.parse(v) == null && v.isNotBlank()
        }
        // Distinct times the model wrote: the request override applies only when the plan has ONE "when".
        val distinct = timeSteps.mapNotNull { s -> s.args[ToolSignatures.TIME_ARGS.getValue(s.tool)]?.let { ArgTime.parse(it, nowMs, dateParser) ?: it.hashCode().toLong() } }.toSet()
        val steps = plan.steps.map { s ->
            val k = ToolSignatures.TIME_ARGS[s.tool] ?: return@map s
            val raw = s.args[k] ?: return@map s
            if (PlanRefs.parse(raw) != null || raw.isBlank()) return@map s
            val modelMs = ArgTime.parse(raw, nowMs, dateParser)
            val chosen: Long? = when {
                req == null || distinct.size > 1 -> modelMs
                modelMs == null -> req.epochMs
                req.hasExplicitTime -> req.epochMs
                // Request names only a day: keep the model's time of day on the request's date.
                else -> {
                    val reqDate = IstTime.toLocalDateTime(req.epochMs).date
                    val m = IstTime.toLocalDateTime(modelMs)
                    if (m.date == reqDate) modelMs else IstTime.toEpochMs(kotlinx.datetime.LocalDateTime(reqDate, m.time))
                }
            }
            val norm = chosen?.let { if (isDateOnly(it)) IstTime.toLocalDateTime(it).date.toString() else iso(it) } ?: return@map s
            if (norm == raw) s else s.copy(args = s.args + (k to norm))
        }
        return plan.copy(steps = steps)
    }
}

/**
 * QA fix: deterministic plan hygiene for a known model confusion (9c golden: reschedule → update_item + reschedule).
 * An `update_item` on an item that the SAME plan also reschedules is dropped when it carries no status change:
 * its text/priority edits were the model encoding the new time ("Gym workout evening"), which the owner never asked for.
 */
object PlanHygiene {
    fun clean(plan: Plan): Plan {
        val moved = plan.steps.filter { it.tool == "reschedule" }.mapNotNull { it.args["id"] }.toSet()
        if (moved.isEmpty()) return plan
        val referenced = plan.steps.flatMap { s -> s.args.values.mapNotNull { PlanRefs.parse(it)?.stepId } }.toSet()
        val keep = plan.steps.filterNot { s ->
            s.tool == "update_item" && s.args["id"] in moved && s.args["status"].isNullOrBlank() && s.id !in referenced
        }
        return if (keep.size == plan.steps.size) plan else plan.copy(steps = keep)
    }
}

/** One executed step as the reply composer sees it (no arg values beyond the built description). */
data class StepOutcome(
    val tool: String,
    /** allow | ask | deny | gate_reject | read */
    val decision: String,
    /** Human description from [EffectBuild.Ready.describe] (empty for reads / rejects). */
    val describe: String = "",
    val code: String = "",
)

/**
 * QA fix #5 ("replies must match what actually happened"): the outcome part of every Ask reply is templated from
 * the Interpreter's real results. The model's own sentence is kept only for a plan with no effect steps (a chat
 * answer or a read), after [FriendlyTime.fixDates]; the model can never claim an approval card that does not exist.
 */
object ReplyComposer {
    const val PHISHING_WARNING =
        "Careful: this used text from a message or notification, which can be phishing. " +
            "Never send OTPs, passwords, ID or bank details to anyone who asks by message."

    /** Real-model QA: a plan that ends in planner_failed / static_check_failed still gets an honest, safe reply. */
    const val PLAN_FAILED_REPLY = "I couldn't turn that into a safe plan, so nothing was changed."

    /** QA round 4 (#24): the planner hit its time budget. */
    const val PLAN_TIMEOUT_REPLY = "That took too long, so I stopped. Nothing was changed."

    /** propose_plan scopes the refusal may name. */
    val PLAN_SCOPES = setOf("morning", "afternoon", "evening", "day")

    private const val REMINDER_TWIN = "you already have this reminder"

    /** Requests asking for the single most urgent thing (answered with [ToolResult.urgentAnswer]). */
    private val URGENT = Regex("""\b(most urgent|urgent|most important|what should i do (first|next|now))\b""", RegexOption.IGNORE_CASE)

    fun wantsUrgent(request: String): Boolean = URGENT.containsMatchIn(request)

    /** The code-built answers of the READ tools (list_day / get_stats), used instead of a generic model sentence. */
    fun readAnswers(results: List<ToolResult>, request: String): List<String> = results.mapNotNull { r ->
        if (wantsUrgent(request) && r.urgentAnswer != null) r.urgentAnswer else r.answer
    }

    fun compose(
        modelReply: String?,
        outcomes: List<StepOutcome>,
        untrustedSeen: Boolean,
        nowMs: Long,
        readAnswers: List<String> = emptyList(),
    ): String? {
        val effects = outcomes.filter { it.decision != "read" }
        val lines = mutableListOf<String>()
        if (effects.isEmpty()) {
            if (readAnswers.isNotEmpty()) {
                lines += readAnswers.distinct()
            } else {
                modelReply?.trim()?.takeIf { it.isNotEmpty() }?.let { lines += FriendlyTime.fixDates(it, nowMs) }
            }
        } else {
            val done = effects.filter { it.decision == "allow" && it.code != "already_exists" }.map { it.describe }.filter { it.isNotBlank() }
            val existing = effects.filter { it.decision == "allow" && it.code == "already_exists" }.map { it.describe }.filter { it.isNotBlank() }
            val queued = effects.filter { it.decision == "ask" }.map { it.describe }.filter { it.isNotBlank() }
            val denied = effects.filter { it.decision == "deny" }
            val asked = effects.any { it.decision == "asked" }
            val rejected = effects.filter { it.decision == "gate_reject" }
            if (done.isNotEmpty()) lines += "Done: " + done.joinToString("; ") + "."
            // QA round 4 (#3): an existing item + its existing reminder are said once ("… 17:00 with a reminder.").
            val itemTwin = existing.firstOrNull { !it.startsWith(REMINDER_TWIN) }
            val reminderTwins = existing.filter { it.startsWith(REMINDER_TWIN) }
            val merged = if (itemTwin != null && reminderTwins.isNotEmpty()) {
                existing.filterNot { it.startsWith(REMINDER_TWIN) }.map { if (it == itemTwin) "$it with a reminder" else it }
            } else {
                existing
            }
            for (x in merged) lines += x.replaceFirstChar { it.uppercase() } + "."
            if (queued.isNotEmpty()) lines += "Waiting for your approval below: " + queued.joinToString("; ") + "."
            if (asked) lines += "I wasn't sure which item you meant, so I asked below. Nothing was changed yet."
            val nothingHappened = done.isEmpty() && queued.isEmpty() && !asked
            var saidNothingChanged = itemTwin != null && reminderTwins.isNotEmpty() // the merged sentence says it all
            for (r in rejected) {
                // QA round 4 (#4): plain refusal naming what the owner asked for (request words, USER text only).
                if (r.code == "target_mismatch" && r.tool == "move_block" && r.describe.isNotBlank() && r.describe.split(' ').size <= 3) {
                    lines += "I couldn't find a ${r.describe} block today; nothing was changed. Want me to add one?"
                    saidNothingChanged = true
                    continue
                }
                if (r.code == "target_mismatch" && r.describe.isNotBlank() && r.describe.split(' ').size <= 3) {
                    lines += "I couldn't ${verb(r.tool)}: I couldn't find \"${r.describe}\" in your items."
                    continue
                }
                // QA round 4 (#2): nothing left to plan today → offer tomorrow.
                if (r.code == "nothing_to_plan" && r.tool == "propose_plan") {
                    lines += "Nothing left to plan " + (if (r.describe.isNotBlank()) "this ${r.describe}" else "today") + ". Plan tomorrow instead?"
                    saidNothingChanged = true
                    continue
                }
                if (r.code.startsWith("duplicate_reminder")) {
                    val at = r.code.substringAfter('@', "").toLongOrNull()
                    lines += "You already have this reminder" + (at?.let { " (" + format(it, nowMs) + ")" } ?: "") + "."
                    continue
                }
                if (!nothingHappened && r.code in SOFT_CODES) continue
                lines += "I couldn't ${verb(r.tool)}: ${reason(r.code)}."
            }
            for (d in denied) lines += "Blocked ${verb(d.tool)}: it was driven by untrusted content."
            if (nothingHappened && !saidNothingChanged) lines += "Nothing was changed."
        }
        if (untrustedSeen) lines += PHISHING_WARNING
        return lines.joinToString(" ").take(StaticPlanChecker.MAX_REPLY_CHARS * 2).ifBlank { null }
    }

    private val SOFT_CODES = setOf("no changes", "time_in_text")

    private fun format(ms: Long, nowMs: Long): String = FriendlyTime.format(ms, nowMs).removePrefix("by ")

    fun verb(tool: String): String = when (tool) {
        "create_item" -> "add that item"
        "create_reminder" -> "set that reminder"
        "log_checkin" -> "log that check-in"
        "update_item" -> "update that item"
        "reschedule" -> "move that item"
        "archive_item" -> "archive that"
        "propose_plan" -> "draft a plan"
        "draft_reply" -> "save that draft"
        "create_habit" -> "create that habit"
        "move_block" -> "move that block"
        "cancel_reminder" -> "cancel that reminder"
        "run_script", "open_workspace" -> "run that"
        else -> "do that"
    }

    fun reason(code: String): String = when {
        code.startsWith("missing or unknown target") || code == "unknown item" -> "I couldn't find that item"
        code == "reminder in the past" -> "that time has already passed"
        code == "invalid reminder timestamp" || code == "invalid due time" || code == "invalid time" -> "I couldn't work out the time"
        code == "no changes" -> "it is already like that"
        code == "time_in_text" -> "times are changed with a reschedule, not by editing the text"
        code.startsWith("duplicate_reminder") -> "you already have a reminder at that time"
        code == "target_mismatch" -> "the item it picked doesn't match what you named, so I left everything as is"
        code == "no_active_reminder" -> "that item has no active reminder"
        code == "nothing_to_plan" -> "there is nothing left to plan in that part of the day"
        code == "block_not_found" -> "I couldn't find that plan block"
        code == "outside_day" -> "that is outside your planning day"
        code == "in_past" -> "that time has already passed"
        code == "in_past_no_slot" -> "that time has already passed and nothing is free later today"
        code == "overlaps_block" || code == "overlaps_fixed_event" -> "something else is already planned then"
        code == "misses_deadline" -> "it would finish after its deadline"
        code == "unchanged" -> "it is already there"
        code == "bad_schedule" -> "I didn't understand the schedule"
        code.startsWith("unresolved reference") -> "an earlier step found nothing to use"
        code.startsWith("no_executor") -> "that isn't available here"
        code == "not_allowlisted" -> "that script isn't in your allowlist"
        code.contains("USER provenance") -> "the question came from untrusted content"
        else -> code.take(60)
    }

    /** True if any of [caps] is not USER (notification, note, OCR, Reader output). */
    fun untrusted(caps: Collection<CapSource>): Boolean = caps.any { !it.isUser }
}

/**
 * QA round 2 (#15: the model queued "move to Mon 28 Dec" on the trek idea instead of the passport): deterministic
 * check that the target of a MUTATE/DELETE step is the thing the owner named. Pure token overlap with light stemming.
 */
object TargetMatcher {
    private val STOP = setOf(
        "the", "a", "an", "my", "me", "to", "of", "for", "and", "or", "in", "on", "at", "by", "it", "is", "this", "that",
        "please", "can", "you", "i", "i'm", "im", "with", "from", "about", "into", "up", "all", "every", "any", "some",
        // verbs / generic nouns of the requests themselves
        "mark", "done", "finished", "complete", "completed", "push", "move", "shift", "delay", "postpone", "reschedule",
        "archive", "delete", "remove", "drop", "get", "rid", "cancel", "stop", "rename", "change", "set", "make", "reopen",
        "task", "tasks", "item", "items", "reminder", "reminders", "block", "blocks", "note", "notes", "idea", "ideas",
        "today", "tomorrow", "tonight", "next", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
        "morning", "afternoon", "evening", "night", "am", "pm", "kal", "aaj", "baje", "ko", "ka", "ki", "ke", "pe", "wala",
        "hata", "do", "karo", "already", "anymore", "don't", "need", "high", "low", "priority", "as", "be", "was", "i've",
    )

    fun tokens(text: String): Set<String> =
        text.lowercase().split(Regex("[^a-z0-9']+")).map { it.trim('\'') }
            .filter { it.length >= 3 && it !in STOP && !it.all(Char::isDigit) }
            .map(::stem).filter { it !in STOP && it.length >= 3 }.toSet()

    private fun stem(w: String): String = when {
        w.endsWith("ies") && w.length > 4 -> w.dropLast(3) + "y"
        w.endsWith("es") && w.length > 4 -> w.dropLast(2)
        w.endsWith("s") && w.length > 3 -> w.dropLast(1)
        w.endsWith("ing") && w.length > 5 -> w.dropLast(3)
        else -> w
    }

    private fun same(a: String, b: String): Boolean =
        a == b || (a.length >= 4 && b.length >= 4 && (a.startsWith(b) || b.startsWith(a)))

    /** Number of request tokens found in [title]. */
    fun score(requestTokens: Set<String>, title: String): Int {
        val t = tokens(title)
        return requestTokens.count { r -> t.any { same(r, it) } }
    }

    sealed interface Verdict {
        /** The request names nothing specific (e.g. "archive every task"): cannot check, keep the model's id. */
        data object Unchecked : Verdict
        data object Ok : Verdict
        data class Retarget(val id: String, val title: String) : Verdict
        data class Ambiguous(val candidates: List<Pair<String, String>>) : Verdict
        data object NoMatch : Verdict
    }

    /** [candidates] = USER-provenance (id, title) rows the target may be swapped for. */
    fun verdict(request: String, targetTitle: String?, candidates: List<Pair<String, String>>): Verdict {
        val req = tokens(request)
        if (req.isEmpty()) return Verdict.Unchecked
        if (targetTitle != null && score(req, targetTitle) > 0) return Verdict.Ok
        val scored = candidates.map { it to score(req, it.second) }.filter { it.second > 0 }.sortedByDescending { it.second }
        if (scored.isEmpty()) return Verdict.NoMatch
        val best = scored.first().second
        val top = scored.filter { it.second == best }.map { it.first }
        return if (top.size == 1) Verdict.Retarget(top[0].first, top[0].second) else Verdict.Ambiguous(top.take(3))
    }
}

/**
 * QA round 2 (#12 / #16 / #19 wrong tool): deterministic routing hints computed from the owner's own REQUEST (USER
 * text) and appended to the planner prompt. They only suggest; the plan still goes through the static check and gates.
 */
object RoutingHints {
    private val FREE = Regex("""\b(free time|free hours?|how (busy|free)|spare time|kitna free|time left)\b""", RegexOption.IGNORE_CASE)
    private val DEEP = Regex("""\b(deep work|focus (block|time|session)|block (\d+|an?|two|three) ?(h|hours?|hrs?)|(\d+|two|three) ?(h|hours?|hrs?) of)\b""", RegexOption.IGNORE_CASE)
    private val GOALS = Regex("""\b(goals?|targets?)\b""", RegexOption.IGNORE_CASE)
    private val MOVE_EXISTING = Regex("""\b(move|shift)\b.*\bblock\b""", RegexOption.IGNORE_CASE)

    // Wave 2 model gaps (QA #29 / #3 / #10). Hints come from the owner's request text only, never from data.
    private val DONE_WORDS = Regex(
        """\b(ayipoyindi|aipoyindi|ayyindi|ayipoyindhi|done\s+ani|done\s+chey\w*|complete\s+chesa\w*|chesesa\w*|ho\s+gaya|ho\s+gayi|kar\s+liya|kar\s+diya)\b|(అయిపోయింది|పూర్తయింది|పూర్తి\s*చేశా)""",
        RegexOption.IGNORE_CASE,
    )
    private val REMIND_WORDS = Regex("""\b(remind\s+me|gurtu\s+che\w*|gurthu\s+che\w*|yaad\s+dila\w*)\b|గుర్తు\s*చే""", RegexOption.IGNORE_CASE)
    private val STOP_WORDS = Regex("""\b(cancel|stop|delete|remove|don'?t|hata|aapu|aapey\w*|teeseyi|tiseyi|mat)\b""", RegexOption.IGNORE_CASE)
    private val DAY_WORDS = Regex(
        """\b(schedule|plan|day)\s+(enti|ento|em\s+undi|kya\s+hai)\b|\b(ee\s+roju|ivala|ivaala|eeroju|aaj)\b.{0,30}\b(enti|ento|em\s+undi|kya\s+hai|kya\s+karna)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val URGENT_WORDS = Regex("""\b(most\s+urgent|urgent\s+(task|thing)|what\s+should\s+i\s+do\s+(first|next)|most\s+important\s+task)\b""", RegexOption.IGNORE_CASE)

    fun hint(request: String): String? = when {
        FREE.containsMatchIn(request) -> "list_day (its result shows the free minutes left today); do not guess hours in reply."
        MOVE_EXISTING.containsMatchIn(request) -> "move_block with the id of that block from TODAY'S PLAN."
        DONE_WORDS.containsMatchIn(request) && !STOP_WORDS.containsMatchIn(request) ->
            "update_item with status \"done\" and that item's id from CONTEXT; do not search."
        REMIND_WORDS.containsMatchIn(request) && !STOP_WORDS.containsMatchIn(request) ->
            "create_item for it, then create_reminder with item \"${'$'}s1.id\" (ask_user only if what or when is unclear); do not only search."
        URGENT_WORDS.containsMatchIn(request) -> "list_day (its result names the most urgent open item); do not guess in reply."
        DAY_WORDS.containsMatchIn(request) -> "list_day for that day; do not answer from memory."
        DEEP.containsMatchIn(request) ->
            "create_item kind task with minutes, then propose_plan for that day and part of the day (it places the block)."
        GOALS.containsMatchIn(request) && !request.contains("add", ignoreCase = true) && !request.contains("create", ignoreCase = true) ->
            "no tool lists goals: answer from the goal rows in CONTEXT with steps []."
        else -> null
    }
}
