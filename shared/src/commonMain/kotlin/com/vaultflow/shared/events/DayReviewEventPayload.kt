package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One planned task that did not get done ("What slipped"). Ids only: titles are joined from `items` at display time. */
@Serializable
data class SlipEntry(
    val itemId: String,
    /** `skipped` (block skipped) | `not_started` (block never started) | `started` (begun, not finished) | `overdue` (due, unplanned). */
    val reason: String,
) {
    companion object {
        const val SKIPPED = "skipped"
        const val NOT_STARTED = "not_started"
        const val STARTED = "started"
        const val OVERDUE = "overdue"
    }
}

/**
 * Day review (lane night-day-review, 2026-12-26; ARCHITECTURE §11 owner decision). The deterministic
 * `DayReviewEngine` result for one IST [day]: numbers and item ids only (never titles or other text, so nothing
 * untrusted is copied into the log). **Irreversible**: a review is a fact about a past day; reviewing again
 * appends a newer review that wins by HLC in `day_reviews`.
 */
@Serializable
@SerialName("day.reviewed")
data class DayReviewedPayload(
    val day: String,
    /** Distinct tasks that had a plan block on [day]. */
    val tasksPlanned: Int,
    /** Planned tasks done on [day]. */
    val tasksDone: Int,
    /** Tasks done on [day] that were not in the plan. */
    val unplannedDone: Int = 0,
    /** tasksDone * 100 / tasksPlanned; null when nothing was planned. */
    val completionPct: Int? = null,
    val blocksTotal: Int = 0,
    val blocksDone: Int = 0,
    val blocksSkipped: Int = 0,
    /** Blocks the owner moved to another time on [day]. */
    val blocksMoved: Int = 0,
    /** Planned-not-done and overdue tasks still open when the day was reviewed (carry-overs, most urgent first). */
    val carried: List<String> = emptyList(),
    val slipped: List<SlipEntry> = emptyList(),
    val overdueOpen: Int = 0,
    val habitsDue: Int = 0,
    val habitsDone: Int = 0,
    /** Minutes spent on started/done task blocks. */
    val focusMin: Int = 0,
    /** Desk work-sensor minutes (null = no work sensor on that day). */
    val workMin: Int? = null,
    /** Sleep the night before [day] (null = no sleep source). */
    val sleepMin: Int? = null,
    /** Plan / usage alignment 0..100 (null = no alignment source). */
    val alignmentPct: Int? = null,
    /** Average energy check-in ×10 (e.g. 34 = 3.4/5); null = none. */
    val energyAvg10: Int? = null,
    val energyCount: Int = 0,
    /** Completion % for day-6 .. day (7 entries, oldest first; null = no plan / no review that day). */
    val trend: List<Int?> = emptyList(),
    /** Learned capacity: tasks to plan for the next day (null = not enough history: no cap). */
    val capacityNext: Int? = null,
    /** UTC ms the review ran. */
    val reviewedAt: Long = 0,
    /** goodnight | window | catch_up | selftest. */
    val trigger: String = "",
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "day.reviewed"
    }
}
