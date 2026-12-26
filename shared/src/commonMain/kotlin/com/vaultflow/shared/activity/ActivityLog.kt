package com.vaultflow.shared.activity

import com.vaultflow.shared.events.ActionDecidedPayload
import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.EventPayload
import com.vaultflow.shared.events.HabitCheckinSetPayload
import com.vaultflow.shared.events.HabitCreatedPayload
import com.vaultflow.shared.events.GoalCreatedPayload
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemDeletedPayload
import com.vaultflow.shared.events.ItemUpdatedPayload
import com.vaultflow.shared.events.PlanBlockProgressPayload
import com.vaultflow.shared.events.PlanDraftStatusPayload
import com.vaultflow.shared.events.PlanProposedPayload
import com.vaultflow.shared.events.ReminderFiredPayload
import com.vaultflow.shared.events.ReminderScheduledPayload
import com.vaultflow.shared.events.RuleCreatedPayload
import com.vaultflow.shared.events.RuleDeletedPayload
import com.vaultflow.shared.events.RuleEnabledSetPayload
import com.vaultflow.shared.events.RuleUpdatedPayload
import com.vaultflow.shared.events.SkillPracticeLoggedPayload
import com.vaultflow.shared.events.UndoablePayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.HumanFormat
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings
import kotlinx.datetime.daysUntil
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Activity log (owner decision 2026-12-26, docs/plans/rules-and-activity.md): a human-readable timeline of the event
 * log plus device-local happenings (rule firings, Guardian problems, overnight runs). Pure formatting: no payload
 * JSON, no ids, no debug words; titles only when their provenance is entirely USER (otherwise a neutral phrase).
 */
enum class ActivityActor { YOU, SAATHI, RULE, OTHER_DEVICE, SYSTEM }

enum class ActivityCategory { TASKS, PLAN, RULES, SYNC, SYSTEM, LIFE }

enum class ActivityFilter(val label: S) {
    ALL(S.ACT_F_ALL), TASKS(S.ACT_F_TASKS), PLAN(S.ACT_F_PLAN), RULES(S.ACT_F_RULES), SYNC(S.ACT_F_SYNC), SYSTEM(S.ACT_F_SYSTEM);

    fun matches(c: ActivityCategory): Boolean = when (this) {
        ALL -> true
        TASKS -> c == ActivityCategory.TASKS
        PLAN -> c == ActivityCategory.PLAN
        RULES -> c == ActivityCategory.RULES
        SYNC -> c == ActivityCategory.SYNC
        SYSTEM -> c == ActivityCategory.SYSTEM
    }
}

/** One decoded event as the formatter sees it ([payload] null = unknown / undecodable type: shown as a neutral change). */
data class LogEvent(
    val id: String,
    val wallMs: Long,
    val node: String,
    val type: String,
    val entity: String,
    val entityId: String,
    val payload: EventPayload?,
    val actor: String,
    val caps: List<CapSource>,
    val undoOf: String? = null,
    val sagaId: String? = null,
)

data class ActivityRow(
    val key: String,
    val at: Long,
    val actor: ActivityActor,
    val who: String,
    val category: ActivityCategory,
    val text: String,
    val detail: String? = null,
    val count: Int = 1,
    /** Undoable event ids (newest first); empty = no Undo button. */
    val undoIds: List<String> = emptyList(),
    val undone: Boolean = false,
    val attention: Boolean = false,
    /** Rows with the same non-null key that happen close together collapse into one ("Re-planned 3 blocks"). */
    val groupKey: String? = null,
    /** Text for a collapsed group; `{n}` = count. */
    val manyText: String? = null,
)

data class ActivityDay(val day: String, val label: String, val rows: List<ActivityRow>)

enum class HealthState { OK, ATTENTION, NONE }

data class HealthLine(val key: String, val title: String, val detail: String, val state: HealthState)

data class ActivityView(
    val days: List<ActivityDay> = emptyList(),
    val health: List<HealthLine> = emptyList(),
    val counts: Map<ActivityFilter, Int> = emptyMap(),
    val totalRows: Int = 0,
)

/** Lookups the formatter needs (all USER-provenance-filtered by the caller). */
class ActivityLookups(
    val lang: UiLang,
    val localNode: String,
    /** "phone" or "desk": the device this log is shown on (the other device is "Your laptop" / "Your phone"). */
    val localDevice: String,
    val nowMs: Long,
    /** entity ("item", "habit", "goal", "reminder") + id → title, ONLY when its provenance is entirely USER. */
    val userTitle: (entity: String, id: String) -> String? = { _, _ -> null },
    val ruleTitle: (ruleId: String) -> String? = { null },
    /** Event ids that a later event undid. */
    val undone: Set<String> = emptySet(),
)

object ActivityFormatter {
    private const val UNDO_WINDOW_MS = 30L * 86_400_000L
    private const val GROUP_GAP_MS = 15L * 60_000L

    private fun t(l: ActivityLookups, key: S, vararg args: Any?) = VfStrings.get(key, l.lang, *args)

    fun otherDeviceWho(l: ActivityLookups): String = t(l, if (l.localDevice == "desk") S.ACT_WHO_PHONE else S.ACT_WHO_LAPTOP)

    /** The other device as a plain noun for sentences ("phone" / "laptop", lower-case in English). */
    fun otherDeviceNoun(l: ActivityLookups): String {
        val w = t(l, if (l.localDevice == "desk") S.RULE_DEV_PHONE else S.RULE_DEV_DESK)
        return if (l.lang == UiLang.EN) w.lowercase() else w
    }

    private fun actorOf(e: LogEvent, l: ActivityLookups): Pair<ActivityActor, String> = when {
        e.node != l.localNode -> ActivityActor.OTHER_DEVICE to otherDeviceWho(l)
        e.actor == "user" -> ActivityActor.YOU to t(l, S.ACT_WHO_YOU)
        e.actor.startsWith("rule:") -> ActivityActor.RULE to (l.ruleTitle(e.actor.removePrefix("rule:"))?.let { "${t(l, S.ACT_WHO_RULE)} · $it" } ?: t(l, S.ACT_WHO_RULE))
        else -> ActivityActor.SAATHI to "Saathi"
    }

    /** Title in quotes only for USER provenance; otherwise a neutral noun. */
    private fun title(e: LogEvent, l: ActivityLookups, snapshotTitle: String? = null): String? {
        // The event itself must be USER-only, and so must the row it names (checked by the lookup).
        if (!CapSource.isTrustedOnly(e.caps)) return null
        val fromSnapshot = snapshotTitle?.takeIf { it.isNotBlank() }
        return (fromSnapshot ?: l.userTitle(e.entity, e.entityId))?.take(60)
    }

    fun row(e: LogEvent, l: ActivityLookups): ActivityRow? {
        val (actor, who) = actorOf(e, l)
        val p = e.payload
        val undoable = p is UndoablePayload && e.undoOf == null && e.id !in l.undone && l.nowMs - e.wallMs <= UNDO_WINDOW_MS
        val undoIds = if (undoable) listOf(e.id) else emptyList()
        val anyTask = t(l, S.ACT_A_TASK)
        fun r(cat: ActivityCategory, text: String, detail: String? = null, group: String? = null, many: String? = null, attention: Boolean = false) = ActivityRow(
            // Quotes mark the owner's own words only: an unknown title reads "Renamed a task", not "Renamed “a task”".
            key = e.id, at = e.wallMs, actor = actor, who = who, category = cat, text = text.replace("“$anyTask”", anyTask), detail = detail,
            undoIds = undoIds, undone = e.id in l.undone, attention = attention,
            groupKey = group?.let { "$it|${e.actor}|${e.node}" }, manyText = many,
        )
        val many = t(l, S.ACT_CHANGES, "{n}")
        return when (p) {
            is ItemCreatedPayload -> {
                val ttl = title(e, l, p.snapshot.title)
                r(ActivityCategory.TASKS, if (ttl != null) t(l, if (e.undoOf != null) S.ACT_ITEM_RESTORED else S.ACT_ITEM_ADDED, ttl) else t(l, S.ACT_ITEM_ADDED_ANON), group = "item.created", many = many)
            }
            is ItemDeletedPayload -> r(ActivityCategory.TASKS, t(l, S.ACT_ITEM_REMOVED, title(e, l, p.snapshot.title) ?: anyTask), group = "item.deleted", many = many)
            is ItemUpdatedPayload -> {
                val ttl = title(e, l) ?: anyTask
                val status = (p.changes["status"]?.after as? JsonPrimitive)?.contentOrNull
                val key = when {
                    status == "done" -> S.ACT_ITEM_DONE
                    status != null && (p.changes["status"]?.before as? JsonPrimitive)?.contentOrNull == "done" -> S.ACT_ITEM_REOPENED
                    "due_at" in p.changes || "dueAt" in p.changes || "scheduled_at" in p.changes || "scheduledAt" in p.changes -> S.ACT_ITEM_MOVED
                    p.changes.keys == setOf("title") -> S.ACT_ITEM_RENAMED
                    else -> S.ACT_ITEM_EDITED
                }
                r(ActivityCategory.TASKS, t(l, key, ttl), group = "item.updated", many = many)
            }
            is ReminderScheduledPayload -> r(ActivityCategory.TASKS, t(l, S.ACT_REM_SET, HumanFormat.friendly(p.snapshot.fireAt, l.nowMs, l.lang)), detail = p.snapshot.itemId?.let { l.userTitle("item", it) })
            is com.vaultflow.shared.events.ReminderCancelledPayload -> r(ActivityCategory.TASKS, t(l, S.ACT_REM_CANCEL), group = "reminder.cancelled", many = many)
            is ReminderFiredPayload -> r(ActivityCategory.TASKS, t(l, S.ACT_REM_FIRED, IstFormatter.formatTime(p.firedAt)), detail = l.userTitle("reminder", p.reminderId))
            is PlanProposedPayload -> r(ActivityCategory.PLAN, t(l, S.ACT_PLAN_MADE, p.blocks.size))
            is com.vaultflow.shared.events.PlanBlockUpdatedPayload -> r(ActivityCategory.PLAN, t(l, S.ACT_BLOCK_MOVED), group = "plan.block", many = t(l, S.ACT_PLAN_MOVED, "{n}"))
            is PlanBlockProgressPayload -> {
                val st = (p.changes["status"]?.after as? JsonPrimitive)?.contentOrNull
                r(ActivityCategory.PLAN, t(l, when (st) { "done" -> S.ACT_BLOCK_DONE; "skipped" -> S.ACT_BLOCK_SKIPPED; else -> S.ACT_BLOCK_STARTED }))
            }
            is com.vaultflow.shared.events.PlanDraftProposedPayload -> r(ActivityCategory.PLAN, t(l, S.ACT_DRAFT_PROPOSED))
            is PlanDraftStatusPayload -> r(ActivityCategory.PLAN, t(l, if (p.after == "accepted") S.ACT_DRAFT_ACCEPTED else S.ACT_DRAFT_REJECTED))
            is com.vaultflow.shared.events.PlanDraftWithdrawnPayload -> null
            is com.vaultflow.shared.events.FixedEventCreatedPayload -> r(ActivityCategory.PLAN, t(l, S.ACT_FIXED_ADDED), group = "fixed", many = many)
            is com.vaultflow.shared.events.FixedEventDeletedPayload -> r(ActivityCategory.PLAN, t(l, S.ACT_FIXED_REMOVED), group = "fixed", many = many)
            is com.vaultflow.shared.events.SlotTemplateAddedPayload, is com.vaultflow.shared.events.SlotTemplateRemovedPayload -> r(ActivityCategory.PLAN, t(l, S.ACT_SLOT), group = "slot", many = many)
            is com.vaultflow.shared.events.ActionQueuedPayload -> r(ActivityCategory.SYSTEM, t(l, S.ACT_APPROVAL_ASKED), group = "action.queued", many = many)
            is ActionDecidedPayload -> r(
                ActivityCategory.SYSTEM,
                t(l, when (p.status) { "approved" -> S.ACT_APPROVED; "expired" -> S.ACT_EXPIRED; else -> S.ACT_DECLINED }),
            )
            is com.vaultflow.shared.events.ActionRejectedPayload -> r(ActivityCategory.SYSTEM, t(l, S.ACT_BLOCKED), attention = true)
            is RuleCreatedPayload -> r(ActivityCategory.RULES, t(l, if (e.undoOf != null) S.ACT_ITEM_RESTORED else S.ACT_RULE_CREATED, p.spec.title))
            is RuleUpdatedPayload -> r(ActivityCategory.RULES, t(l, S.ACT_RULE_CHANGED, p.after.title))
            is RuleEnabledSetPayload -> r(ActivityCategory.RULES, t(l, if (p.after) S.ACT_RULE_ON else S.ACT_RULE_OFF, l.ruleTitle(e.entityId) ?: ""))
            is RuleDeletedPayload -> r(ActivityCategory.RULES, t(l, S.ACT_RULE_DELETED, p.spec.title))
            is com.vaultflow.shared.events.SyncAckedPayload -> r(ActivityCategory.SYNC, t(l, S.ACT_SYNCED, otherDeviceNoun(l)), group = "sync.acked", many = t(l, S.ACT_SYNCED, otherDeviceNoun(l)))
            is HabitCreatedPayload -> r(ActivityCategory.LIFE, t(l, S.ACT_HABIT_ADDED, title(e, l, p.snapshot.title) ?: "…"))
            is HabitCheckinSetPayload -> r(ActivityCategory.LIFE, t(l, if (p.after) S.ACT_HABIT_DONE else S.ACT_HABIT_UNDONE, l.userTitle("habit", p.habitId) ?: "…"))
            is GoalCreatedPayload -> r(ActivityCategory.LIFE, t(l, S.ACT_GOAL_ADDED, title(e, l, p.snapshot.title) ?: "…"))
            is com.vaultflow.shared.events.GoalDeletedPayload, is com.vaultflow.shared.events.GoalUpdatedPayload,
            is com.vaultflow.shared.events.ProjectCreatedPayload, is com.vaultflow.shared.events.ProjectDeletedPayload, is com.vaultflow.shared.events.ProjectUpdatedPayload,
            is com.vaultflow.shared.events.HabitDeletedPayload, is com.vaultflow.shared.events.HabitUpdatedPayload,
            -> r(ActivityCategory.LIFE, t(l, S.ACT_GOALS_CHANGED), group = "goals", many = many)
            // Device pass 2026-12-26: only energy is "N of 5"; a 10-min break read as "energy 10 of 5".
            is CheckinRecordedPayload -> when {
                p.kind == CheckinRecordedPayload.KIND_ENERGY -> r(ActivityCategory.LIFE, t(l, S.ACT_CHECKIN, p.value))
                p.kind == com.vaultflow.shared.guide.GuideSnapshotReader.KIND_BREAK -> r(ActivityCategory.LIFE, t(l, S.ACT_BREAK, p.value), group = "break", many = t(l, S.ACT_BREAKS, "{n}"))
                p.kind.startsWith(com.vaultflow.shared.guide.GuideSnapshotReader.PIN_PREFIX) -> r(ActivityCategory.PLAN, t(l, S.ACT_PINNED), group = "pin", many = many)
                else -> r(ActivityCategory.LIFE, t(l, S.ACT_CHECKIN_OTHER), group = "checkin", many = many)
            }
            is SkillPracticeLoggedPayload -> r(ActivityCategory.LIFE, t(l, S.ACT_SKILL_PRACTICE, p.minutes))
            is com.vaultflow.shared.events.SkillPayload -> r(ActivityCategory.LIFE, t(l, S.ACT_SKILL), group = "skill", many = many)
            is com.vaultflow.shared.events.FoodLoggedPayload, is com.vaultflow.shared.events.FoodRemovedPayload -> r(ActivityCategory.LIFE, t(l, S.ACT_FOOD), group = "food", many = many)
            is com.vaultflow.shared.events.MedicationAddedPayload, is com.vaultflow.shared.events.MedicationRemovedPayload,
            is com.vaultflow.shared.events.MedicationUpdatedPayload, is com.vaultflow.shared.events.MedicationStoppedPayload,
            is com.vaultflow.shared.events.DoseTakenPayload, is com.vaultflow.shared.events.DoseSkippedPayload,
            -> r(ActivityCategory.LIFE, t(l, S.ACT_MED), group = "med", many = many)
            is com.vaultflow.shared.events.HealthEventPayload -> r(ActivityCategory.LIFE, t(l, S.ACT_HEALTH_LOG), group = "health", many = many)
            is com.vaultflow.shared.events.LifeLogAddedPayload, is com.vaultflow.shared.events.LifeLogRemovedPayload,
            is com.vaultflow.shared.events.WellbeingLimitSetPayload,
            -> r(ActivityCategory.LIFE, t(l, S.ACT_LIFE), group = "life", many = many)
            is com.vaultflow.shared.events.CoachCardIssuedPayload -> r(ActivityCategory.LIFE, t(l, S.ACT_COACH), group = "coach", many = many)
            is com.vaultflow.shared.events.CoachCardDismissedPayload -> r(ActivityCategory.LIFE, t(l, S.ACT_COACH_DISMISSED))
            is com.vaultflow.shared.events.ProfileSetPayload -> r(ActivityCategory.SYSTEM, t(l, S.ACT_PROFILE), group = "profile", many = t(l, S.ACT_PROFILE))
            is com.vaultflow.shared.events.EpisodeRecordedPayload, is com.vaultflow.shared.events.FactAssertedPayload,
            is com.vaultflow.shared.events.FactReinforcedPayload, is com.vaultflow.shared.events.FactSupersededPayload,
            is com.vaultflow.shared.events.MemoryArchiveSetPayload,
            -> r(ActivityCategory.SYSTEM, t(l, S.ACT_MEMORY), group = "memory", many = t(l, S.ACT_MEMORY))
            is com.vaultflow.shared.events.BrainVersionProposedPayload, is com.vaultflow.shared.events.BrainStageChangedPayload,
            is com.vaultflow.shared.events.BrainApprovalDecidedPayload,
            -> r(ActivityCategory.SYSTEM, t(l, S.ACT_BRAIN), group = "brain", many = t(l, S.ACT_BRAIN))
            is com.vaultflow.shared.events.ClarifyRequestedPayload -> r(ActivityCategory.TASKS, t(l, S.ACT_QUESTION))
            is com.vaultflow.shared.events.ClarifyResolvedPayload -> r(ActivityCategory.TASKS, t(l, S.ACT_ANSWERED))
            is com.vaultflow.shared.events.AskRequestedPayload -> r(ActivityCategory.SYNC, t(l, S.ACT_ASKED))
            is com.vaultflow.shared.events.AskAnsweredPayload -> r(ActivityCategory.SYNC, t(l, S.ACT_ASK_ANSWERED))
            is com.vaultflow.shared.events.ExternalRunRecordedPayload -> r(ActivityCategory.SYSTEM, t(l, S.ACT_SCRIPT))
            is com.vaultflow.shared.events.PersonCreatedPayload, is com.vaultflow.shared.events.PersonDeletedPayload -> r(ActivityCategory.LIFE, t(l, S.ACT_PERSON), group = "person", many = many)
            // Never shown: hot-tier signals, raw captures, money (removed from the UI), agent run traces.
            is com.vaultflow.shared.events.SignalRecordedPayload, is com.vaultflow.shared.events.CaptureReceivedPayload,
            is com.vaultflow.shared.events.LedgerEntryRecordedPayload, is com.vaultflow.shared.events.LedgerCategorizedPayload,
            is com.vaultflow.shared.events.MoneySettingSetPayload, is com.vaultflow.shared.events.AgentRunRecordedPayload,
            -> null
            else -> r(ActivityCategory.SYSTEM, t(l, S.ACT_OTHER), group = "other", many = many)
        }
    }

    /** Collapses neighbours (newest first) with the same group key within 15 minutes; other-device bursts become one sync row. */
    fun group(rows: List<ActivityRow>, l: ActivityLookups): List<ActivityRow> {
        val out = mutableListOf<ActivityRow>()
        for (row in rows) {
            val last = out.lastOrNull()
            val sameDay = last != null && IstTime.toLocalDateTime(last.at).date == IstTime.toLocalDateTime(row.at).date
            val deviceBurst = last != null && last.actor == ActivityActor.OTHER_DEVICE && row.actor == ActivityActor.OTHER_DEVICE
            val sameGroup = last != null && last.groupKey != null && last.groupKey == row.groupKey
            if (last != null && sameDay && (sameGroup || deviceBurst) && last.at - row.at <= GROUP_GAP_MS) {
                val n = last.count + 1
                val text = when {
                    deviceBurst -> t(l, S.ACT_FROM_DEVICE, n, otherDeviceNoun(l))
                    else -> last.manyText?.replace("{n}", n.toString()) ?: last.text
                }
                out[out.lastIndex] = last.copy(
                    count = n,
                    text = text,
                    category = if (deviceBurst) ActivityCategory.SYNC else last.category,
                    detail = if (n > 1) null else last.detail,
                    // A group is undoable only when every member is (undo all, newest first).
                    undoIds = if (last.undoIds.isNotEmpty() && row.undoIds.isNotEmpty()) last.undoIds + row.undoIds else emptyList(),
                    undone = last.undone && row.undone,
                    attention = last.attention || row.attention,
                    groupKey = if (deviceBurst) "device-burst" else last.groupKey,
                    manyText = if (deviceBurst) null else last.manyText,
                )
            } else {
                out += row
            }
        }
        // A burst that ended with mixed members keeps the device sentence.
        return out.map { if (it.groupKey == "device-burst") it.copy(text = t(l, S.ACT_FROM_DEVICE, it.count, otherDeviceNoun(l))) else it }
    }

    /** Groups rows (newest first) into IST days with "Today" / "Yesterday" / "Friday, 25 December" labels. */
    fun days(rows: List<ActivityRow>, l: ActivityLookups): List<ActivityDay> {
        val today = IstTime.toLocalDateTime(l.nowMs).date
        return rows.groupBy { IstTime.toLocalDateTime(it.at).date }.entries.sortedByDescending { it.key }.map { (d, rs) ->
            val label = when (d.daysUntil(today)) {
                0 -> t(l, S.DAY_TODAY)
                1 -> t(l, S.DAY_YESTERDAY)
                else -> HumanFormat.longDate(rs.first().at, l.lang)
            }
            ActivityDay(d.toString(), label, rs.sortedByDescending { it.at })
        }
    }

    /** Plain name for a Guardian component id (never the raw id). */
    fun componentName(component: String, l: ActivityLookups): String {
        val c = component.lowercase()
        return t(
            l,
            when {
                "remind" in c || "alarm" in c -> S.ACT_C_REMINDERS
                "sync" in c || "link" in c -> S.ACT_C_SYNC
                "plan" in c || "night" in c || "pack" in c -> S.ACT_C_PLAN
                "db" in c || "store" in c || "backup" in c || "projection" in c || "capture" in c || "fts" in c || "chain" in c -> S.ACT_C_STORAGE
                else -> S.ACT_C_OTHER
            },
        )
    }

    fun matchesQuery(r: ActivityRow, q: String): Boolean {
        val s = q.trim()
        if (s.isEmpty()) return true
        return r.text.contains(s, ignoreCase = true) || r.who.contains(s, ignoreCase = true) || (r.detail?.contains(s, ignoreCase = true) == true)
    }
}
