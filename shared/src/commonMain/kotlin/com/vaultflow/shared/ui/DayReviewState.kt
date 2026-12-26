package com.vaultflow.shared.ui

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.NotTodaySnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.night.DayReviewService
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.builtins.ListSerializer

/**
 * Day review → Night screen state (night-day-review). Reads `day_reviews` + the night draft + item / habit titles.
 * The newest review on or before today is shown (after Goodnight: today; in the morning: yesterday).
 */
internal object DayReviewState {
    data class Parts(val review: DayReviewUiModel?, val week: List<ReviewDayBar>, val tomorrow: TomorrowDraftUiModel?)

    fun build(db: VaultFlowDatabase, svc: DayReviewService, nowMs: Long): Parts {
        val today = IstTime.toLocalDateTime(nowMs).date
        val rv = svc.latestUpTo(today.toString()) ?: return Parts(null, emptyList(), null)
        val day = LocalDate.parse(rv.day)
        val q = db.vaultFlowQueries
        val slipped = rv.slipped.mapNotNull { s ->
            val row = q.selectItemByIdRaw(s.itemId).executeAsOneOrNull() ?: return@mapNotNull null
            if (row.deleted == 1L || row.status == DayPlanService.STATUS_DONE) return@mapNotNull null
            SlippedUiModel(s.itemId, row.title, s.reason, decodeCapsTags(row.caps))
        }
        val model = DayReviewUiModel(
            day = rv.day, completionPct = rv.completionPct, tasksPlanned = rv.tasksPlanned, tasksDone = rv.tasksDone,
            unplannedDone = rv.unplannedDone, focusMin = rv.focusMin, workMin = rv.workMin, habitsDue = rv.habitsDue,
            habitsDone = rv.habitsDone, sleepMin = rv.sleepMin, alignmentPct = rv.alignmentPct, energyAvg10 = rv.energyAvg10,
            blocksSkipped = rv.blocksSkipped, blocksMoved = rv.blocksMoved, carried = rv.carried.size,
            capacityNext = rv.capacityNext, slipped = slipped,
        )
        val byDay = svc.between(day.plus(DatePeriod(days = -6)).toString(), rv.day).associateBy { it.day }
        val week = (6 downTo 0).map { back ->
            val d = day.plus(DatePeriod(days = -back)).toString()
            ReviewDayBar(d, byDay[d]?.completionPct)
        }
        return Parts(model, week, tomorrow(db, day.plus(DatePeriod(days = 1)), today, rv.carried.toSet()))
    }

    private fun tomorrow(db: VaultFlowDatabase, target: LocalDate, today: LocalDate, carried: Set<String>): TomorrowDraftUiModel? {
        if (target < today) return null
        val id = DayPlanService.nightDraftId(target.toString())
        val row = db.brainToolsQueries.selectPlanDraftById(id).executeAsOneOrNull() ?: return null
        if (row.day != target.toString() || row.status == "withdrawn") return null
        val blocks = runCatching { EventCodec.json.decodeFromString(ListSerializer(PlanBlockSnapshot.serializer()), row.blocks) }.getOrDefault(emptyList())
        val notToday = runCatching { EventCodec.json.decodeFromString(ListSerializer(NotTodaySnapshot.serializer()), row.not_today) }.getOrDefault(emptyList())
        val q = db.vaultFlowQueries
        val g = db.goalsQueries
        val views = blocks.sortedBy { it.startAt }.map { b ->
            val title = when (b.kind) {
                DayPlanService.KIND_HABIT -> b.itemId?.let { g.selectHabitById(it).executeAsOneOrNull()?.title }
                else -> b.itemId?.let { q.selectItemByIdRaw(it).executeAsOneOrNull()?.title }
            } ?: b.kind
            TomorrowBlockUiModel(title, b.startAt, b.endAt, b.kind, b.itemId != null && b.itemId in carried)
        }
        return TomorrowDraftUiModel(
            draftId = id,
            day = row.day,
            status = row.status,
            blocks = views,
            tasks = blocks.count { it.kind == DayPlanService.KIND_TASK },
            carriedIn = blocks.count { it.kind == DayPlanService.KIND_TASK && it.itemId in carried },
            leftForLater = notToday.count { it.reason == DayPlanService.REASON_CAPACITY },
        )
    }
}
