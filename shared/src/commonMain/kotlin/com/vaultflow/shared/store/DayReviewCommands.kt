package com.vaultflow.shared.store

import com.vaultflow.shared.events.DayReviewedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.Event
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Day review command (lane night-day-review). One entity per IST day (`day_review` / `review:<day>`);
 * `EventStore.append()` writes it like every other command (no direct DB writes).
 */
data class RecordDayReviewCommand(
    val payload: DayReviewedPayload,
    /** Derived from the owner's own plan / tasks / habits: numbers and ids only, so USER provenance. */
    val caps: List<CapSource> = listOf(CapSource.USER),
) : Command {
    val entityId: Id get() = Id(entityIdFor(payload.day))

    companion object {
        const val ENTITY_DAY_REVIEW = "day_review"

        fun entityIdFor(day: String) = "review:$day"
    }
}

/** `day_reviews` read model: pure upsert keyed by day, the review with the greatest HLC wins (any arrival order). */
internal class DayReviewProjector(private val q: DayReviewQueries) {
    fun apply(event: Event, p: DayReviewedPayload) {
        q.upsertDayReview(
            p.day,
            EventCodec.json.encodeToString(DayReviewedPayload.serializer(), p),
            p.completionPct?.toLong(),
            event.hlc.wallMs,
            event.hlc.toFixedWidth(),
            EventCodec.encodeCaps(event.caps),
        )
    }

    fun clear() {
        q.deleteAllDayReviews()
    }
}
