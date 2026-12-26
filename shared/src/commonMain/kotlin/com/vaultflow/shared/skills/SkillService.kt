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
import com.vaultflow.shared.events.SkillSuggestionHiddenPayload
import com.vaultflow.shared.events.SkillTargetEntry
import com.vaultflow.shared.events.SkillTargetSetPayload
import com.vaultflow.shared.events.LIFE_LOG_SKILL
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
    /** The EFFECTIVE target (dynamic: the owner's typed target + goals + current practice; skill-map-dynamic). */
    val target: SkillTargetProfile? = null,
    val targetUserOnly: Boolean = true,
    val gaps: List<SkillGap> = emptyList(),
    val readinessPct: Int = 0,
    val readiness4wAgoPct: Int = 0,
    val weekly: List<SkillProgressWeek> = emptyList(),
    val nextActions: List<String> = emptyList(),
    val draft: SkillPlanDraft? = null,
    val lastAccepted: SkillPlanDraft? = null,
    // ---- dynamic skill map (skill-map-dynamic, 2026-12-26) ----
    /** Evidence per skill: tracked skills first, then skills seen in the owner's work (not yet added). */
    val signals: List<SkillSignal> = emptyList(),
    val suggestions: List<SkillSuggestion> = emptyList(),
    val dynamicTarget: DynamicTarget? = null,
    /** The owner's own typed target (null = fully derived). */
    val customTarget: SkillTargetProfile? = null,
    val steps: List<SkillStep> = emptyList(),
    val minutes7d: Int = 0,
    val activeSkills: Int = 0,
    val streakDays: Int = 0,
    val days7: List<Int> = emptyList(),
) {
    fun signalFor(skillId: String): SkillSignal? = signals.firstOrNull { it.skillId == skillId }
}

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
        return assemble(st, signalInput(st, nowMs), nowMs)
    }

    /**
     * Practised minutes of the owner's ADDED skills per IST day (laptop work, done tasks, habits, Skills-screen
     * practice; Life quick logs excluded because Life counts them itself). Read-only. Lane skills-work-real.
     */
    fun trackedPractice(nowMs: Long = clockNowMs()): SkillSignalsResult {
        val st = state()
        if (st.skills.isEmpty()) return SkillSignalsResult(emptyList(), emptyList(), 0, 0, 0, emptyList())
        return SkillSignals.compute(signalInput(st, nowMs), nowMs)
    }

    /** Adds a skill the engine suggested (owner tap "Add"): ordinary `skill.created`, level = what the evidence shows. */
    suspend fun addSuggested(key: String, nowMs: Long = clockNowMs()): SkillResult {
        val sug = view(nowMs).suggestions.firstOrNull { it.key == key } ?: return SkillResult.Invalid("no such suggestion")
        val entry = SkillCatalog.ENTRIES.firstOrNull { SkillEngine.key(it.name) == key }
        val kw = (entry?.aliases?.filter { ' ' !in it && it.length >= 2 }.orEmpty() + SkillEngine.defaultKeywords(sug.name)).distinct().take(MAX_KEYWORDS)
        return addSkill(sug.name, sug.area, sug.suggestedLevel, kw)
    }

    /** "Hide" on a suggestion: remembered as an undoable `skill.suggestion.hidden` event. */
    suspend fun hideSuggestion(key: String, name: String): SkillResult {
        val k = SkillEngine.key(key)
        if (k.isEmpty()) return SkillResult.Invalid("missing key")
        if (k in state().hidden) return SkillResult.Invalid("already hidden")
        return append(SkillCommand(SkillCommand.ENTITY_HIDDEN, SkillCommand.hiddenId(k), SkillSuggestionHiddenPayload(k, name.trim().take(MAX_NAME))))
    }

    /**
     * The owner types their own target ("Senior Android engineer"). Skills come from a matching template when one
     * fits (optional), plus the skills they already track; blank = back to the fully derived target.
     */
    suspend fun setCustomTarget(name: String): SkillResult {
        val n = name.trim().take(MAX_NAME)
        if (n.isEmpty()) return setTarget(null)
        val words = SkillSignals.terms(n)
        val template = SkillEngine.PRESETS.maxByOrNull { p -> SkillSignals.terms(p.name).count { it in words && ' ' !in it } }
            ?.takeIf { p -> SkillSignals.terms(p.name).any { it in words && ' ' !in it && it !in GENERIC_ROLE_WORDS } }
        val st = state()
        val own = st.skills.map { SkillTargetEntry(it.name, (it.level + 1).coerceAtMost(SkillFold.MAX_LEVEL)) }
        val targets = (template?.targets.orEmpty() + own).distinctBy { SkillEngine.key(it.skill) }
        val weekly = st.target?.weeklyMinutes ?: SkillSignals.DEFAULT_WEEKLY_MIN
        return setTarget(SkillTargetProfile(n, targets, weekly))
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

    /** Reads the engine inputs from the read models. Titles only from USER-provenance rows. */
    fun signalInput(st: SkillState, nowMs: Long): SkillSignalInput {
        val work = database.workQueries.selectSignalsBetween(SignalRecordedPayload.KIND_WORK_ACTIVITY, 0L, nowMs + 1, nowMs).executeAsList()
            .mapNotNull { row ->
                runCatching { EventCodec.json.decodeFromString(WorkActivityData.serializer(), row.data_) }.getOrNull()?.let { d ->
                    // Private-list apps arrive with title = null (hashed); only the app name / repo are read then.
                    SignalWork(row.id, row.at, d.app, d.title, d.repo, if (d.minutes > 0.0) d.minutes else d.seconds / 60.0)
                }
            }
        val goals = database.goalsQueries
        val user: (String) -> Boolean = { CapSource.isTrustedOnly(EventCodec.decodeCaps(it)) }
        val habits = goals.selectVisibleHabits().executeAsList().filter { it.status == STATUS_ACTIVE && user(it.caps) }
            .map { h -> SignalHabit(h.id, h.title, h.duration_min.toInt(), goals.selectDoneHabitDays(h.id).executeAsList()) }
        val goalRows = goals.selectVisibleGoals().executeAsList().filter { it.status == STATUS_ACTIVE && user(it.caps) }
            .map { SignalTitle(it.id, it.title, it.area) }
        val projects = goals.selectVisibleProjects().executeAsList().filter { it.status == STATUS_ACTIVE && user(it.caps) }
            .map { SignalTitle(it.id, it.title, it.area) }
        val tasks = database.skillsQueries.selectSkillSourceTasks().executeAsList().filter { user(it.caps) }
            .map { SignalTask(it.id, it.title, it.area, it.project_id, it.status == "done", it.estimate_min?.toInt(), it.updated_at) }
        val logs = database.lifeQueries.selectLiveLogsBetween(LIFE_LOG_SKILL, 0L, nowMs + 1).executeAsList()
            .map { SignalLog(it.id, it.log_key, it.minutes.toInt(), it.at) }
        return SkillSignalInput(st.skills, st.practice, st.hidden, tasks, work, logs, habits, goalRows, projects)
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
        /** Pure: fold state + engine inputs → everything the screen shows (also used by the UI selftest preview). */
        fun assemble(st: SkillState, input: SkillSignalInput, nowMs: Long): SkillsView {
            val sig = SkillSignals.compute(input, nowMs)
            val dyn = SkillSignals.dynamicTarget(st, sig, input.goals, input.projects)
            val ev = evidence(st, sig)
            val withTarget = st.copy(target = dyn?.profile)
            val gaps = SkillEngine.gaps(withTarget, ev, nowMs)
            val steps = SkillEngine.nextSteps(withTarget, gaps, hasTarget = dyn != null, suggestions = sig.suggestions)
            return SkillsView(
                skills = st.skills,
                evidence = ev,
                target = dyn?.profile,
                targetUserOnly = st.targetUserOnly,
                gaps = gaps,
                readinessPct = SkillEngine.readinessPct(gaps),
                readiness4wAgoPct = SkillEngine.readinessAt(withTarget, nowMs - 28L * DAY_MS),
                weekly = SkillEngine.weeklyProgress(st.practice, nowMs),
                nextActions = steps.map(SkillEngine::stepText),
                draft = st.latestDraft,
                lastAccepted = st.plans.lastOrNull { it.status == SkillPlanStatusPayload.ACCEPTED },
                signals = sig.signals,
                suggestions = sig.suggestions,
                dynamicTarget = dyn,
                customTarget = st.target,
                steps = steps,
                minutes7d = sig.minutes7d,
                activeSkills = sig.activeSkills,
                streakDays = sig.streakDays,
                days7 = sig.days7,
            )
        }

        const val AREA_SKILLS = "skills"
        const val MAX_NAME = 60
        const val MAX_TITLE = 120
        const val MAX_KEYWORDS = 8
        const val MAX_TARGETS = 16
        const val MAX_PRACTICE_MIN = 600
        private val GENERIC_ROLE_WORDS = setOf("senior", "engineer", "developer", "junior", "lead", "staff")
        private const val DAY_MS = 24L * 60L * 60L * 1000L
    }
}

/** Back-compat evidence per skill id (+ `key:<name>` for target skills not in the map yet), from the signals. */
private fun evidence(st: SkillState, sig: SkillSignalsResult): Map<String, SkillEvidence> {
    val out = LinkedHashMap<String, SkillEvidence>()
    for (s in sig.signals) {
        val src = s.bySource
        val all = s.minutesAll
        val logged = (src[SkillSource.PRACTICE] ?: 0) + (src[SkillSource.LOG] ?: 0)
        val work = src[SkillSource.WORK] ?: 0
        val habit = src[SkillSource.HABIT] ?: 0
        // All-time minutes keep the 30-day split; anything older counts as logged practice.
        val older = (all - logged - work - habit - (src[SkillSource.TASK] ?: 0)).coerceAtLeast(0)
        val e = SkillEvidence(
            loggedMinutes = logged + older, workMinutes = work, habitMinutes = habit, taskMinutes = src[SkillSource.TASK] ?: 0,
            minutes28d = s.minutes30d, repos = s.contexts, goals = s.mentions, habitCheckins = 0, lastPracticeAt = s.lastAt,
        )
        out[s.skillId ?: (SkillEngine.EVIDENCE_KEY_PREFIX + s.key)] = e
    }
    for (r in st.skills) if (r.id !in out) out[r.id] = SkillEvidence()
    return out
}
