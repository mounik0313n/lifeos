package com.vaultflow.shared.ui

/** Plain-language text for planner reason and rejection codes shown in the Plan tab. */
object PlanMessages {
    fun describe(code: String): String? = when (code) {
        "unchanged" -> null
        "block_not_found" -> "That block no longer exists. Re-plan to refresh."
        "outside_day" -> "That's outside your planning day."
        "in_past" -> "That time has already passed."
        "overlaps_block" -> "That overlaps another block."
        "overlaps_fixed_event" -> "That overlaps a fixed event."
        "misses_deadline" -> "That would miss the task's deadline."
        "title_required" -> "Give the fixed event a title."
        "end_before_start" -> "The end time must be after the start time."
        "bad_time" -> "Use 24-hour times like 14:30."
        "fixed_event_not_found" -> "That fixed event no longer exists."
        "energy_out_of_range" -> "Energy must be 1 to 5."
        "undo_conflict" -> "Can't undo: that block was changed again since."
        "undo_refused" -> "That change can't be undone."
        else -> "Couldn't do that ($code)."
    }

    fun notTodayReason(reason: String): String = when (reason) {
        "no_capacity" -> "no free time left today"
        "energy_mismatch" -> "needs more energy than you have in the free slots"
        "deadline_missed" -> "can't finish before its deadline"
        else -> reason
    }
}
