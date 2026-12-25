package com.vaultflow.shared.guide

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.IstFormatter
import kotlinx.datetime.DayOfWeek

/** One routine card (device-local; drafts it produced are referenced by id, never auto-committed). */
data class RoutineCard(val routine: GuideRoutine, val title: String, val body: String)

/**
 * Agentic routines (docs/plans/guide-agentic.md §4): WHEN each runs and WHAT its card says. Pure; the service runs the
 * draft side effects (plan drafts / queued approvals) through the gates. Windows (IST):
 * morning [dayStart, 11:00) · midday [13:00, 16:00) · shutdown [shutdown − 30 min, shutdown) · weekly Sunday [18:00, shutdown).
 * Each runs at most once per IST day (weekly: once per Sunday), only when its toggle is on and outside quiet hours.
 */
object GuideRoutines {
    fun due(nowMs: Long, dayStartMin: Int, shutdownMin: Int, settings: GuideSettings, lastRunDay: (GuideRoutine) -> String?, quiet: Boolean): List<GuideRoutine> {
        if (quiet) return emptyList()
        val t = IstTime.toLocalDateTime(nowMs)
        val m = t.hour * 60 + t.minute
        val today = t.date.toString()
        return GuideRoutine.entries.filter { r ->
            if (!settings.enabled(r) || lastRunDay(r) == today) return@filter false
            when (r) {
                GuideRoutine.MORNING -> m in dayStartMin until 11 * 60
                GuideRoutine.MIDDAY -> m in 13 * 60 until 16 * 60
                GuideRoutine.SHUTDOWN -> m in (shutdownMin - 30) until shutdownMin
                GuideRoutine.WEEKLY -> t.date.dayOfWeek == DayOfWeek.SUNDAY && m in 18 * 60 until shutdownMin
            }
        }
    }

    fun morning(s: GuideSnapshot, ranking: GuideRanking, overload: OverloadReport?, draftMade: Boolean): RoutineCard {
        val meetings = s.meetings.filter { it.endAtMs > s.nowMs }.sortedBy { it.startAtMs }
        val parts = mutableListOf("Today: ${s.tasks.size} open task" + plural(s.tasks.size) + ", ${meetings.size} meeting" + plural(meetings.size) +
            (meetings.firstOrNull()?.let { " (first ${t(it.startAtMs)})" } ?: "") + ".")
        s.wellbeing.sleepMin?.let { parts += "Slept ${GuideText.dur(it)}." }
        parts += "Start with: ${ranking.primary.label}."
        if (overload != null) parts += "${overload.headline} (${overload.summary}); a fix is waiting for your approval."
        if (draftMade) parts += "A draft plan for today is in Plan: accept it or ignore it."
        return RoutineCard(GuideRoutine.MORNING, GuideRoutine.MORNING.title, parts.joinToString(" "))
    }

    /** Behind = at least 2 blocks that already ended are not done, or fewer than half of the ended blocks are done. */
    fun isBehind(s: GuideSnapshot): Boolean {
        val ended = s.blocks.filter { it.endAtMs <= s.nowMs }
        val notDone = ended.count { it.status != "done" }
        return notDone >= 2 || (ended.isNotEmpty() && notDone * 2 > ended.size)
    }

    fun midday(s: GuideSnapshot, ranking: GuideRanking, draftMade: Boolean): RoutineCard {
        val ended = s.blocks.filter { it.endAtMs <= s.nowMs }
        val done = s.blocks.count { it.status == "done" }
        val body = buildString {
            append("$done of ${s.blocks.size} blocks done.")
            if (isBehind(s)) {
                append(" You're behind by ${ended.count { it.status != "done" }} block" + plural(ended.count { it.status != "done" }) + ".")
                if (draftMade) append(" A re-plan for the rest of today is in Plan (draft).")
            } else {
                append(" On track.")
            }
            append(" Next: ${ranking.primary.label}.")
        }
        return RoutineCard(GuideRoutine.MIDDAY, GuideRoutine.MIDDAY.title, body)
    }

    /** Close the day: leftovers get one-tap choices on the card; tomorrow's top 3 come from [tomorrowTop]. */
    fun shutdown(doneToday: Int, leftovers: List<GuideTask>, tomorrowTop: List<GuideTask>, draftMade: Boolean): RoutineCard {
        val body = buildString {
            append("$doneToday done today.")
            if (leftovers.isNotEmpty()) append(" ${leftovers.size} left: choose Tomorrow / Pick day / Someday / Done / Drop for each.")
            if (tomorrowTop.isNotEmpty()) append(" Tomorrow's top 3: " + tomorrowTop.joinToString(", ") { it.label } + ".")
            if (draftMade) append(" A draft plan for tomorrow is in Plan.")
            append(" ").append(windDown(doneToday))
        }
        return RoutineCard(GuideRoutine.SHUTDOWN, GuideRoutine.SHUTDOWN.title, body)
    }

    fun windDown(doneToday: Int): String = when {
        doneToday == 0 -> "Tomorrow is a fresh start. Screens off soon."
        doneToday < 3 -> "Good enough is good. Screens off soon."
        else -> "Strong day. Switch off and rest."
    }

    fun weekly(doneThisWeek: Int, habitDays: Int, nextWeekTop: List<GuideTask>, draftMade: Boolean): RoutineCard {
        val body = buildString {
            append("This week: $doneThisWeek task" + plural(doneThisWeek) + " done, habits kept on $habitDays day" + plural(habitDays) + ".")
            if (nextWeekTop.isNotEmpty()) append(" Next week's priorities: " + nextWeekTop.joinToString(", ") { it.label } + ".")
            if (draftMade) append(" A draft plan for Monday is in Plan.")
        }
        return RoutineCard(GuideRoutine.WEEKLY, GuideRoutine.WEEKLY.title, body)
    }

    /** Top tasks for a later day: overdue / due soonest first, then priority, then oldest. Deterministic. */
    fun topFor(tasks: List<GuideTask>, n: Int): List<GuideTask> =
        tasks.sortedWith(compareBy<GuideTask>({ it.dueAtMs ?: Long.MAX_VALUE }, { -it.priority }, { it.updatedAtMs }, { it.id })).take(n)

    private fun plural(n: Int) = if (n == 1) "" else "s"
    private fun t(ms: Long) = IstFormatter.formatTime(ms)
}
