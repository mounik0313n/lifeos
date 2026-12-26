package com.vaultflow.shared.guide

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.IstFormatter

/**
 * NEXT-BEST-ACTION (docs/plans/guide-agentic.md §1). Pure and deterministic: same [GuideSnapshot] → same ranking.
 * Every candidate gets an integer score from a fixed table plus small, named adjustments; ties break by key.
 * The "why" is built from the same facts that set the score, so the explanation can never disagree with the rank.
 *
 * Base scores (higher = do first):
 *   in a meeting 98 · med overdue ≤2h 96 · shutdown passed (protect evening) 94 · med due ≤30m 90 ·
 *   meeting starts ≤10m (prep) 92 · no break ≥ breakEvery 88 · current plan block 86 (+3 started) ·
 *   task overdue 80 · task due ≤3h 76 · next block ≤15m 74 · weekend + ≥2h worked 72 · time-slot now 70 ·
 *   shutdown in ≤30m 68 · screen over target 66 · task due later today 62 · approvals 50 · high-priority undated 45 ·
 *   habit 40 · skill 34 · other undated task 30.
 * Task adjustments: +2×priority · fits the free slot +5 / does not fit −8 · low energy & deep task −12 ·
 *   peak hours & deep task +3 · after shutdown with protect-evening −50.
 */
object NextBestAction {
    const val MAX_ALTERNATIVES = 2
    private const val MIN = 60_000L

    fun rank(s: GuideSnapshot): GuideRanking {
        val now = s.nowMs
        val out = mutableListOf<GuideAction>()
        val afterShutdown = now >= s.shutdownMs
        val protect = s.settings.protectEvening && afterShutdown && !s.eveningForced
        val w = s.wellbeing
        val onBreak = w.onBreakUntilMs != null && w.onBreakUntilMs > now
        val lowEnergy = (w.energy != null && w.energy <= 2) || (w.sleepMin != null && w.sleepMin < 360)
        val hour = IstTime.toLocalDateTime(now).hour
        val inMeeting = s.meetings.firstOrNull { now >= it.startAtMs && now < it.endAtMs }
        val free = freeMinutes(s)

        // Meetings.
        inMeeting?.let { out += GuideAction("meeting:${it.id}", GuideKind.MEETING_NOW, it.label, "In this meeting until ${t(it.endAtMs)}", 98, refId = it.id, buttons = listOf(GuideButton.OPEN_PLAN)) }
        for (m in s.meetings) {
            val lead = m.startAtMs - now
            if (lead in 1..(10 * MIN)) {
                out += GuideAction("prep:${m.id}", GuideKind.MEETING_PREP, "Prepare: ${m.label}", "Starts ${t(m.startAtMs)} · 10-min prep", 92, refId = m.id, buttons = listOf(GuideButton.SNOOZE))
            }
        }
        // Meds.
        for (d in s.meds) {
            if (d.taken) continue
            val late = now - d.dueAtMs
            val clash = s.meetings.firstOrNull { d.dueAtMs >= it.startAtMs && d.dueAtMs < it.endAtMs }?.let { " · during ${it.label}" }.orEmpty()
            when {
                late in 0..(120 * MIN) -> out += GuideAction("med:${d.id}", GuideKind.MED, "Take ${d.label}", "Was due ${t(d.dueAtMs)}$clash", 96, refId = d.id, buttons = listOf(GuideButton.TAKEN, GuideButton.SNOOZE))
                -late in 1..(30 * MIN) -> out += GuideAction("med:${d.id}", GuideKind.MED, "Take ${d.label}", "Due ${t(d.dueAtMs)}$clash", 90, refId = d.id, buttons = listOf(GuideButton.TAKEN, GuideButton.SNOOZE))
            }
        }
        // Work-life.
        if (!onBreak && !protect && inMeeting == null) {
            w.minutesSinceBreak?.takeIf { it >= s.settings.breakEveryMin }?.let { m ->
                out += GuideAction("break", GuideKind.BREAK, "Take a short break", "No break in ${GuideText.dur(m.toLong())}", 88, buttons = listOf(GuideButton.BREAK, GuideButton.SNOOZE))
            }
        }
        val openWork = s.blocks.any { it.status == "planned" || it.status == "started" } || s.tasks.isNotEmpty()
        if (afterShutdown && (openWork || (w.afterHoursWorkMin ?: 0) > 0)) {
            val worked = w.afterHoursWorkMin?.takeIf { it > 0 }?.let { " · ${GuideText.dur(it.toLong())} after hours" }.orEmpty()
            out += GuideAction(
                "shutdown", GuideKind.SHUTDOWN, "Wrap up and switch off",
                "Past your ${t(s.shutdownMs)} shutdown$worked" + if (protect) " · evening protected" else "",
                if (protect) 94 else 60, buttons = listOf(GuideButton.CLOSE_OUT, GuideButton.WORK_ANYWAY),
            )
        } else if (s.shutdownMs - now in 1..(30 * MIN)) {
            out += GuideAction("shutdown", GuideKind.SHUTDOWN, "Start wrapping up", "Shutdown at ${t(s.shutdownMs)}", 68, buttons = listOf(GuideButton.CLOSE_OUT, GuideButton.SNOOZE))
        }
        if (w.isWeekend && (w.workMin ?: 0) >= 120 && !protect) {
            out += GuideAction("rest", GuideKind.REST, "It's the weekend: take time off", "${GuideText.dur((w.workMin ?: 0).toLong())} worked today", 72, buttons = listOf(GuideButton.BREAK, GuideButton.SNOOZE))
        }
        w.screenMin?.takeIf { it > s.settings.screenTargetMin }?.let { m ->
            out += GuideAction("screen", GuideKind.SCREEN, "Put the phone down for a bit", "Screen time ${GuideText.dur(m)} (target ${GuideText.dur(s.settings.screenTargetMin.toLong())})", 66, buttons = listOf(GuideButton.BREAK, GuideButton.SNOOZE))
        }

        // Plan blocks.
        val blockItems = mutableSetOf<String>()
        for (b in s.blocks.sortedBy { it.startAtMs }) {
            if (b.status != "planned" && b.status != "started") continue
            val current = now >= b.startAtMs && now < b.endAtMs
            val soon = b.startAtMs - now in 1..(15 * MIN)
            if (!current && !soon) continue
            b.itemId?.let { blockItems += it }
            val buttons = when {
                b.status == "started" -> listOf(GuideButton.DONE, GuideButton.BREAK)
                b.kind == "task" -> listOf(GuideButton.START, GuideButton.DONE, GuideButton.SNOOZE)
                else -> listOf(GuideButton.START, GuideButton.DONE)
            }
            val score = if (current) 86 + (if (b.status == "started") 3 else 0) else 74
            val why = if (current) "Planned now until ${t(b.endAtMs)}" else "Planned at ${t(b.startAtMs)}"
            out += GuideAction("block:${b.id}", GuideKind.BLOCK, b.label, why + protectNote(protect), if (protect) score - 50 else score, itemId = b.itemId, blockId = b.id, buttons = buttons)
        }

        // Tasks.
        val dayEnd = IstTime.toLocalDateTime(now).date
        for (task in s.tasks) {
            if (task.id in blockItems) continue
            val due = task.dueAtMs
            val dueToday = due != null && IstTime.toLocalDateTime(due).date == dayEnd
            val why = mutableListOf<String>()
            var score = when {
                due != null && due <= now -> 80.also { why += "Overdue since ${HumanTime.whenShort(due, now)}" }
                due != null && dueToday && due - now <= 180 * MIN -> 76.also { why += "Due ${t(due)}" }
                due != null && dueToday -> 62.also { why += "Due ${t(due)}" }
                due != null -> if (task.priority >= 3 && due - now <= 48 * 60 * MIN) 40.also { why += "Due ${HumanTime.whenShort(due, now)}" } else continue
                task.priority >= 2 -> 45
                else -> 30
            }
            score += task.priority * 2
            if (task.pinned) {
                score += 15; why.add(0, "Pinned in Close the day")
            }
            if (task.priority > 0) why += "P${task.priority}"
            val est = task.estimateMin ?: 30
            if (free != null) {
                if (est <= free) {
                    score += 5; why += if (free <= 120) "fits your ${free}-min free slot" else "fits your free time"
                } else if (due == null || due > now) {
                    score -= 8; why += "needs ${est}m, ${free}m free"
                }
            }
            val deep = (task.energyNeed ?: 3) >= 4
            if (deep && lowEnergy) {
                score -= 12; why += "low energy: lighter work first"
            } else if (deep && hour in 9..11) {
                score += 3; why += "your peak hours"
            }
            if (protect) {
                score -= 50; why += "after shutdown"
            }
            out += GuideAction("task:${task.id}", GuideKind.TASK, task.label, why.take(3).joinToString(" · "), score, itemId = task.id, buttons = listOf(GuideButton.DONE, GuideButton.SNOOZE, GuideButton.MOVE_TOMORROW))
        }

        // Habits, time slots, skills, approvals.
        for (h in s.habits) {
            if (h.doneToday || h.plannedToday) continue
            out += GuideAction("habit:${h.id}", GuideKind.HABIT, h.label, "Habit · ${h.durationMin} min" + protectNote(protect), if (protect) 40 - 30 else 40, refId = h.id, buttons = listOf(GuideButton.DONE, GuideButton.SNOOZE))
        }
        for (sl in s.slots) {
            if (now < sl.startAtMs || now >= sl.endAtMs) continue
            out += GuideAction("slot:${sl.id}", GuideKind.SLOT, sl.label, "Your ${t(sl.startAtMs)}-${t(sl.endAtMs)} ${sl.area} slot", 70, refId = sl.id, buttons = listOf(GuideButton.SNOOZE))
        }
        for (sk in s.skills) {
            if (sk.doneMin >= sk.targetMin) continue
            val left = sk.targetMin - sk.doneMin
            val bonus = if (free != null && free >= left && !protect && hour >= 17) 12 else 0
            out += GuideAction("skill:${sk.id}", GuideKind.SKILL, "Practise ${sk.label}", "${sk.doneMin} of ${sk.targetMin} min today", 34 + bonus - (if (protect) 20 else 0), refId = sk.id, buttons = listOf(GuideButton.SNOOZE))
        }
        if (s.pendingApprovals > 0) {
            out += GuideAction("approvals", GuideKind.APPROVALS, "Review ${s.pendingApprovals} waiting action" + (if (s.pendingApprovals == 1) "" else "s"), "Nothing changes until you approve", 50, buttons = listOf(GuideButton.OPEN_APPROVALS))
        }

        val ranked = out.filter { it.key !in s.snoozed }
            .distinctBy { it.key }
            .sortedWith(compareByDescending<GuideAction> { it.score }.thenBy { it.key })
        if (ranked.isEmpty()) {
            val clear = GuideAction("clear", GuideKind.CLEAR, if (protect) "You're done for today" else "You're clear for now", if (protect) "Evening protected" else "Nothing urgent. Capture something or open Plan.", 0, buttons = listOf(GuideButton.OPEN_PLAN))
            return GuideRanking(clear, emptyList(), listOf(clear))
        }
        val primary = withPatternWhy(ranked.first(), s.patternHint)
        return GuideRanking(primary, ranked.drop(1).take(MAX_ALTERNATIVES), listOf(primary) + ranked.drop(1))
    }

    /** Personal patterns: the top insight joins the primary's why only when it is about this kind of action (never re-ranks). */
    fun withPatternWhy(a: GuideAction, hint: GuidePatternHint?): GuideAction =
        if (hint == null || a.kind !in hint.kinds || hint.why.isBlank()) a else a.copy(why = a.why + " · " + hint.why)

    /**
     * Minutes from now until the next commitment (meeting or a block that is not the current one),
     * capped at shutdown. Null when now is inside a meeting or past shutdown.
     */
    fun freeMinutes(s: GuideSnapshot): Int? {
        val now = s.nowMs
        if (now >= s.shutdownMs) return null
        if (s.meetings.any { now >= it.startAtMs && now < it.endAtMs }) return null
        val next = (s.meetings.map { it.startAtMs } + s.blocks.filter { it.status == "planned" }.map { it.startAtMs })
            .filter { it > now }
            .minOrNull()
        val until = minOf(next ?: s.shutdownMs, s.shutdownMs)
        return ((until - maxOf(now, s.dayStartMs)) / MIN).toInt().coerceAtLeast(0)
    }

    private fun protectNote(protect: Boolean) = if (protect) " · after shutdown" else ""

    private fun t(ms: Long) = IstFormatter.formatTime(ms)
}

/** Short IST "when" phrases for the why-line. */
internal object HumanTime {
    fun whenShort(ms: Long, nowMs: Long): String {
        val d = IstTime.toLocalDateTime(ms).date
        val today = IstTime.toLocalDateTime(nowMs).date
        val hhmm = IstFormatter.formatTime(ms)
        return when {
            d == today -> hhmm
            d.toEpochDays() == today.toEpochDays() - 1 -> "yesterday $hhmm"
            d.toEpochDays() == today.toEpochDays() + 1 -> "tomorrow $hhmm"
            else -> "${d.day} ${d.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} $hhmm"
        }
    }
}
