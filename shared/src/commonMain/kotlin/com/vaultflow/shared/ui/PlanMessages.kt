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
        // Slice 5a block Start / Done / Skip.
        "block_already_started" -> "That block is already started."
        "block_already_done" -> "That block is already done."
        "block_already_skipped" -> "That block is already skipped. Re-plan to place it again."
        "conflict" -> "Couldn't save: that changed on another device. Try again."
        "replanned_overrun" -> "You ran more than 50% over, so the rest of today was re-planned."
        "replanned_skipped_twice" -> "Skipped twice: moved to Not today and the rest of today was re-planned."
        // Slice 8d plan drafts.
        "draft_not_found" -> "That draft no longer exists."
        "already_accepted", "already_rejected", "already_withdrawn" -> "That draft was already decided."
        "nothing_to_undo" -> "Nothing to undo for that draft."
        else -> when {
            code.startsWith("stale_draft") -> "The plan changed since this draft was made (locked, started or past block). Ask for a new draft."
            code.startsWith("undo_partial") -> "Undid part of the draft; some blocks were changed again since."
            else -> "Couldn't do that ($code)."
        }
    }

    fun notTodayReason(reason: String): String = when (reason) {
        "no_capacity" -> "no free time left today"
        "energy_mismatch" -> "needs more energy than you have in the free slots"
        "deadline_missed" -> "can't finish before its deadline"
        "skipped_twice" -> "skipped twice today"
        else -> reason
    }
}
