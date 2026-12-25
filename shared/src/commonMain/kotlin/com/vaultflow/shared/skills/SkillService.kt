package com.vaultflow.shared.skills

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.SkillCreatedPayload
import com.vaultflow.shared.events.SkillDeletedPayload
import com.vaultflow.shared.events.SkillPayload
import com.vaultflow.shared.events.SkillPlanProposedPayload
import com.vaultflow.shared.events.SkillPlanStatusPayload
import com.vaultflow.shared.events.SkillPracticeLoggedPayload
import com.vaultflow.shared.events.SkillSnapshot
import com.vaultflow.shared.events.SkillTargetProfile
import com.vaultflow.shared.events.SkillTargetSetPayload
import com.vaultflow.shared.events.SkillUpdatedPayload
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.SkillCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** Everything the Skills screen shows (computed, never stored). */
data class SkillsView(
    val skills: List<SkillRow> = emptyList(),
    val evidence: Map<String, SkillEvidence> = emptyMap(),
    val target: SkillTargetProfile? = null,
    val targetUserOnly: Boolean = true,
    val gaps: List<SkillGap> = emptyList(),
    val readinessPct: Int = 0,
    val readiness4wAgoPct: Int = 0,
    val weekly: List<SkillProgressWeek> = emptyList(),
    val nextActions: List<String> = emptyList(),
    val draft: SkillPlanDraft? = null,
    val lastAccepted: SkillPlanDraft? = null,
)

sealed interface SkillResult {
    data class Done(val eventIds: List<String>, val createdIds: List<String> = emptyList()) : SkillResult
    data class Invalid(val code: String) : SkillResult
}

/**
 * Skill map service (owner decision 2026-12-26). Reads: the `skill.*` events (folded by [SkillFold]) + evidence
 * from the existing read models (WorkSensor repos, USER habits / check-ins / goals). Writes: only
 * `EventStore.append()` with actor `user`. The weekly plan is a DRAFT event; accepting it (an owner action)
 * creates ordinary undoable tasks that the day planner places.
 */
class SkillService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
) {
    fun state(): SkillState = SkillFold.fold(readEvents())

    fun view(nowMs: Long = clockNowMs()): SkillsView {
        val st = state()
        val ev = evidence(st, nowMs)
        val gaps = SkillEngine.gaps(st, ev, nowMs)
        return SkillsView(
            skills = st.skills,
            evidence = ev,
            target = st.target,
            targetUserOnly = st.targetUserOnly,
            gaps = gaps,
            readinessPct = SkillEngine.readinessPct(gaps),
            readiness4wAgoPct = SkillEngine.readinessAt(st, nowMs - 28L * DAY_MS),
            weekly = SkillEngine.weeklyProgress(st.practice, nowMs),
            nextActions = SkillEngine.nextActions(st, gaps),
            draft = st.latestDraft,
            lastAccepted = st.plans.lastOrNull { it.status == SkillPlanStatusPayload.ACCEPTED },
        )
    }

    suspend fun addSkill(name: String, area: String, level: Int, keywords: List<String> = emptyList()): SkillResult {
        val n = name.trim().take(MAX_NAME)
        if (n.isEmpty()) return SkillResult.Invalid("missing name")
        if (state().skills.any { SkillEngine.key(it.name) == SkillEngine.key(n) }) return SkillResult.Invalid("already exists")
        val kw = keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.ifEmpty { SkillEngine.defaultKeywords(n) }.take(MAX_KEYWORDS)
        val id = Id.uuidv7(clockNowMs())
        return append(SkillCommand(SkillCommand.ENTITY_SKILL, id, SkillCreatedPayload(SkillSnapshot(n, area.trim().take(MAX_NAME), level.coerceIn(0, SkillFold.MAX_LEVEL), kw))), id.value)
    }

    suspend fun setLevel(skillId: String, level: Int): SkillResult {
        val row = state().skills.firstOrNull { it.id == skillId } ?: return SkillResult.Invalid("unknown skill")
        val lvl = level.coerceIn(0, SkillFold.MAX_LEVEL)
        if (lvl == row.level) return SkillResult.Invalid("unchanged")
        val change = mapOf(SkillFold.FIELD_LEVEL to FieldChange(JsonPrimitive(row.level), JsonPrimitive(lvl)))
        return append(SkillCommand(SkillCommand.ENTITY_SKILL, Id(skillId), SkillUpdatedPayload(change)))
    }

    suspend fun setKeywords(skillId: String, keywords: List<String>): SkillResult {
        val row = state().skills.firstOrNull { it.id == skillId } ?: return SkillResult.Invalid("unknown skill")
        val kw = keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().take(MAX_KEYWORDS)
        val change = mapOf(
            SkillFold.FIELD_KEYWORDS to FieldChange(JsonArray(row.keywords.map(::JsonPrimitive)), JsonArray(kw.map(::JsonPrimitive))),
        )
        return append(SkillCommand(SkillCommand.ENTITY_SKILL, Id(skillId), SkillUpdatedPayload(change)))
    }

    suspend fun removeSkill(skillId: String): SkillResult {
        val row = state().skills.firstOrNull { it.id == skillId } ?: return SkillResult.Invalid("unknown skill")
        return append(SkillCommand(SkillCommand.ENTITY_SKILL, Id(skillId), SkillDeletedPayload(SkillSnapshot(row.name, row.area, row.level, row.keywords))))
    }

    suspend fun logPractice(skillId: String, minutes: Int, atMs: Long = clockNowMs()): SkillResult {
        if (state().skills.none { it.id == skillId }) return SkillResult.Invalid("unknown skill")
        if (minutes !in 1..MAX_PRACTICE_MIN) return SkillResult.Invalid("minutes 1-$MAX_PRACTICE_MIN")
        val id = Id.uuidv7(clockNowMs())
        return append(SkillCommand(SkillCommand.ENTITY_PRACTICE, id, SkillPracticeLoggedPayload(skillId, minutes, atMs)), id.value)
    }

    suspend fun setTarget(profile: SkillTargetProfile?): SkillResult {
        val before = state().target
        val clean = profile?.let { p ->
            SkillTargetProfile(
                name = p.name.trim().take(MAX_NAME).ifEmpty { "My target" },
                targets = p.targets.filter { it.skill.isNotBlank() }.distinctBy { SkillEngine.key(it.skill) }
                    .map { it.copy(skill = it.skill.trim().take(MAX_NAME), level = it.level.coerceIn(0, SkillFold.MAX_LEVEL)) }.take(MAX_TARGETS),
                weeklyMinutes = p.weeklyMinutes.coerceIn(SkillEngine.BLOCK_MIN, SkillEngine.BLOCK_MIN * SkillEngine.MAX_BLOCKS),
            )
        }
        if (clean == before) return SkillResult.Invalid("unchanged")
        return append(SkillCommand(SkillCommand.ENTITY_TARGET, SkillCommand.TARGET_ID, SkillTargetSetPayload(before, clean)))
    }

    /** Proposes this week's practice blocks as a DRAFT (one event; nothing else changes). */
    suspend fun proposeWeek(nowMs: Long = clockNowMs()): SkillResult {
        val v = view(nowMs)
        val weekly = v.target?.weeklyMinutes ?: return SkillResult.Invalid("no target profile")
        if (v.draft != null) return SkillResult.Invalid("a draft is already waiting")
        val (weekStart, blocks) = SkillEngine.proposeWeek(v.gaps, weekly, nowMs)
        if (blocks.isEmpty()) return SkillResult.Invalid("no gaps")
        val id = Id.uuidv7(nowMs)
        return append(SkillCommand(SkillCommand.ENTITY_PLAN, id, SkillPlanProposedPayload(weekStart, blocks)), id.value)
    }

    /**
     * Owner accepts the draft: one saga = draft status → accepted + one ordinary task per block (kind task, area
     * `skills`, due at the block's end, estimate = block minutes). Undo of the saga takes everything back.
     */
    suspend fun acceptDraft(draftId: String): SkillResult {
        val draft = state().plans.firstOrNull { it.id == draftId && it.status == SkillPlanStatusPayload.DRAFT }
            ?: return SkillResult.Invalid("no such draft")
        val nowMs = clockNowMs()
        val tasks = draft.blocks.map { b ->
            val day = LocalDate.parse(b.day)
            val endMin = (b.startMin + b.minutes).coerceAtMost(23 * 60 + 59)
            val due = com.vaultflow.shared.model.IstTime.toEpochMs(LocalDateTime(day, LocalTime(endMin / 60, endMin % 60)))
            Command.CreateItem(
                Id.uuidv7(nowMs),
                ItemSnapshot(kind = "task", title = "Practice ${b.skill}".take(MAX_TITLE), body = b.action.replaceFirstChar { it.uppercase() }, area = AREA_SKILLS, dueAt = due, estimateMin = b.minutes),
                listOf(CapSource.USER),
            )
        }
        val status = SkillCommand(SkillCommand.ENTITY_PLAN, Id(draftId), SkillPlanStatusPayload(SkillPlanStatusPayload.DRAFT, SkillPlanStatusPayload.ACCEPTED))
        val saga = Id.uuidv7(nowMs)
        val out = eventStore.append(listOf(status) + tasks, Actor.USER, sagaId = saga)
        return SkillResult.Done(out.filterIsInstance<AppendOutcome.Applied>().map { it.event.id.value }, tasks.map { it.itemId.value })
    }

    suspend fun rejectDraft(draftId: String): SkillResult {
        state().plans.firstOrNull { it.id == draftId && it.status == SkillPlanStatusPayload.DRAFT } ?: return SkillResult.Invalid("no such draft")
        return append(SkillCommand(SkillCommand.ENTITY_PLAN, Id(draftId), SkillPlanStatusPayload(SkillPlanStatusPayload.DRAFT, SkillPlanStatusPayload.REJECTED)))
    }

    suspend fun undo(eventIds: List<String>): Int {
        var n = 0
        for (id in eventIds.reversed()) {
            val r = eventStore.append(listOf(Command.Undo(Id(id))), Actor.USER)
            if (r.any { it is AppendOutcome.Applied }) n++
        }
        return n
    }

    /**
     * Evidence per skill id: logged practice, WorkSensor minutes whose REPO (owner-configured roots; never window
     * titles) matches a keyword, USER habits whose title matches (done days × duration) and USER goal titles.
     */
    fun evidence(st: SkillState, nowMs: Long): Map<String, SkillEvidence> {
        val since28 = nowMs - 28L * DAY_MS
        val work = database.workQueries.selectSignalsBetween(SignalRecordedPayload.KIND_WORK_ACTIVITY, 0L, nowMs + 1, nowMs).executeAsList()
            .mapNotNull { row -> runCatching { row.at to EventCodec.json.decodeFromString(WorkActivityData.serializer(), row.data_) }.getOrNull() }
        val goals = database.goalsQueries
        val habits = goals.selectVisibleHabits().executeAsList()
            .filter { it.status == STATUS_ACTIVE && CapSource.isTrustedOnly(EventCodec.decodeCaps(it.caps)) }
        val goalRows = goals.selectVisibleGoals().executeAsList()
            .filter { it.status == STATUS_ACTIVE && CapSource.isTrustedOnly(EventCodec.decodeCaps(it.caps)) }
        return st.skills.associate { s ->
            val kw = s.keywords.ifEmpty { SkillEngine.defaultKeywords(s.name) }
            val logs = st.practice.filter { it.skillId == s.id }
            val w = work.filter { (_, d) -> d.repo?.let { SkillEngine.matches(kw, it) } == true }
            val habitDays = habits.filter { SkillEngine.matches(kw, it.title) }.map { h ->
                val days = goals.selectDoneHabitDays(h.id).executeAsList()
                Triple(h, days.size, days.firstOrNull())
            }
            val lastLog = logs.maxOfOrNull { it.at }
            val lastWork = w.maxOfOrNull { it.first }
            val lastHabit = habitDays.mapNotNull { it.third }.maxOrNull()?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                ?.let { com.vaultflow.shared.model.IstTime.toEpochMs(LocalDateTime(it, LocalTime(12, 0))) }
            s.id to SkillEvidence(
                loggedMinutes = logs.sumOf { it.minutes },
                workMinutes = (w.sumOf { it.second.seconds.toLong() } / 60).toInt(),
                habitMinutes = habitDays.sumOf { (h, n, _) -> h.duration_min.toInt() * n },
                minutes28d = logs.filter { it.at >= since28 }.sumOf { it.minutes } + (w.filter { it.first >= since28 }.sumOf { it.second.seconds.toLong() } / 60).toInt(),
                repos = w.mapNotNull { it.second.repo }.distinct().sorted().take(5),
                goals = goalRows.filter { SkillEngine.matches(kw, it.title) }.map { it.title }.take(5),
                habitCheckins = habitDays.sumOf { it.second },
                lastPracticeAt = listOfNotNull(lastLog, lastWork, lastHabit).maxOrNull(),
            )
        }
    }

    private fun readEvents(): List<SkillEventRecord> =
        database.skillsQueries.selectSkillEvents().executeAsList().mapNotNull { row ->
            val payload = runCatching { EventCodec.decodePayload(row.payload) }.getOrNull() as? SkillPayload ?: return@mapNotNull null
            val wall = row.hlc.substringBefore('-').toLongOrNull() ?: 0L // fixed-width HLC: 15-digit wallMs first
            SkillEventRecord(row.id, row.entity_id, wall, EventCodec.decodeCaps(row.caps), payload)
        }

    private suspend fun append(cmd: SkillCommand, createdId: String? = null): SkillResult {
        val out = eventStore.append(listOf(cmd), Actor.USER)
        val ids = out.filterIsInstance<AppendOutcome.Applied>().map { it.event.id.value }
        if (ids.isEmpty()) return SkillResult.Invalid("not applied")
        return SkillResult.Done(ids, listOfNotNull(createdId))
    }

    companion object {
        const val AREA_SKILLS = "skills"
        const val MAX_NAME = 60
        const val MAX_TITLE = 120
        const val MAX_KEYWORDS = 8
        const val MAX_TARGETS = 16
        const val MAX_PRACTICE_MIN = 600
        private const val DAY_MS = 24L * 60L * 60L * 1000L
    }
}
