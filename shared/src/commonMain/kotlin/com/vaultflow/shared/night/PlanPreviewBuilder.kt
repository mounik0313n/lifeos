package com.vaultflow.shared.night

import com.vaultflow.shared.engines.CandidateTask
import com.vaultflow.shared.engines.DayPlanner
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.engines.FixedEvent
import com.vaultflow.shared.engines.PlanningHabit
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.Serializable

@Serializable
data class PreviewBlock(
    val startAt: Long,
    val endAt: Long,
    val title: String,
    val kind: String,
    val itemId: String?,
    val caps: List<String>,
)

@Serializable
data class PlanPreview(
    val day: String,
    val blocks: List<PreviewBlock>,
    val notTodayCount: Int,
    val deepWorkMin: Int,
)

/**
 * Step E (anticipate): tomorrow's plan as a PREVIEW. Same deterministic [DayPlanner] and the same inputs
 * as `DayPlanService` (open tasks, goal links, habits scheduled for the day, fixed events), planned as if
 * at the start of the day. Nothing is written: no `plan.proposed` event. The owner commits the real plan
 * by opening the Plan tab (`ensureTodayPlanned`), which re-plans from the read models at that moment.
 */
class PlanPreviewBuilder(
    private val database: VaultFlowDatabase,
    /** null (default) = the owner's onboarding day profile, read on every preview. */
    private val fixedProfile: DayProfile? = null,
    private val fixedPlanner: DayPlanner? = null,
) {
    fun preview(day: LocalDate): PlanPreview {
        val q = database.vaultFlowQueries
        val g = database.goalsQueries
        val profile = fixedProfile ?: com.vaultflow.shared.onboarding.UserProfileReader(database).dayProfile()
        val planner = fixedPlanner ?: DayPlanner(profile)
        val dayStart = IstTime.toEpochMs(LocalDateTime(day, LocalTime(profile.dayStartMin / 60, profile.dayStartMin % 60)))
        val dayEnd = IstTime.toEpochMs(LocalDateTime(day, LocalTime(profile.dayEndMin / 60, profile.dayEndMin % 60)))
        val linked = g.selectGoalLinkedProjectIds().executeAsList().toSet()
        val taskRows = q.selectPlannableTasks().executeAsList()
        val habitRows = g.selectVisibleHabits().executeAsList().filter { it.status == STATUS_ACTIVE }
        val tasks = taskRows.map { row ->
            CandidateTask(
                id = row.id,
                title = row.title,
                estimateMin = row.estimate_min?.toInt() ?: 0,
                priority = row.priority.toInt(),
                energyNeed = row.energy?.toInt() ?: DayPlanService.DEFAULT_ENERGY_NEED,
                dueAtMs = row.due_at,
                createdAtMs = row.created_at,
                goalLinked = row.project_id != null && row.project_id in linked,
                recentlyTouched = row.updated_at >= dayStart - DayPlanService.DAY_MS,
                area = row.area,
            )
        }
        val habits = habitRows.map { PlanningHabit(it.id, it.title, it.duration_min.toInt(), it.schedule) }
        val fixedRows = q.selectActiveFixedEventsBetween(dayStart, dayEnd).executeAsList()
        val fixed = fixedRows.map { FixedEvent(it.id, it.title, it.start_at, it.end_at) }
        val plan = planner.plan(day, dayStart, tasks, fixed, emptyList(), emptyList(), habits, templates = DayPlanService.slotTemplatesOf(database.lifeQueries))
        val taskById = taskRows.associateBy { it.id }
        val habitById = habitRows.associateBy { it.id }
        val blocks = plan.blocks.mapNotNull { b ->
            val (title, caps) = when (b.kind) {
                DayPlanService.KIND_HABIT -> habitById[b.itemId]?.let { it.title to it.caps }
                DayPlanService.KIND_TASK -> taskById[b.itemId]?.let { it.title to it.caps }
                else -> fixedRows.firstOrNull { it.id == b.itemId || it.id == b.id }?.let { it.title to it.caps }
            } ?: return@mapNotNull null
            PreviewBlock(b.startAtMs, b.endAtMs, title, b.kind, b.itemId, EventCodec.decodeCaps(caps).map { it.tag }.ifEmpty { listOf("USER") })
        }.sortedBy { it.startAt }
        return PlanPreview(day.toString(), blocks, plan.notToday.size, plan.totalDeepWorkMin)
    }
}
