package com.vaultflow.shared.activity

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.rules.RuleView
import com.vaultflow.shared.rules.UserRuleFold
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.ui.HumanFormat
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings

/**
 * Activity log read side: the last [days] days of the event log + device-local rule firings, Guardian problems and
 * overnight runs, formatted by [ActivityFormatter]. Reads only; the one write is Undo (`Command.Undo`, USER).
 */
class ActivityService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    /** "phone" or "desk". */
    private val localDevice: String,
    /** Built-in rule titles (shipped rules are not events); owner rules come from the log. */
    private val builtInRules: () -> List<RuleView> = { emptyList() },
) {
    private val act = database.activityQueries
    private val vf = database.vaultFlowQueries

    fun view(lang: UiLang = UiLang.EN, filter: ActivityFilter = ActivityFilter.ALL, query: String = "", days: Int = 7, limit: Long = 600): ActivityView {
        val now = clockNowMs()
        val since = now - days * DAY_MS
        val sinceHlc = since.coerceAtLeast(0).toString().padStart(15, '0')
        val undone = act.selectUndoneTargetsSince(sinceHlc).executeAsList().filterNotNull().toSet()
        val userRules = runCatching { UserRuleFold.read(database) }.getOrDefault(emptyList()).associateBy { it.id }
        val builtIn = runCatching { builtInRules() }.getOrDefault(emptyList()).associate { it.id to it.title }
        val ruleTitle: (String) -> String? = { id -> userRules[id]?.spec?.title ?: builtIn[id] }
        val l = ActivityLookups(lang, eventStore.localNode, localDevice, now, ::userTitle, ruleTitle, undone)

        val eventRows = act.selectLogEventsSince(sinceHlc, limit).executeAsList().mapNotNull { row ->
            val payload = runCatching { EventCodec.decodePayload(row.payload) }.getOrNull()
            val e = LogEvent(
                id = row.id, wallMs = row.hlc.substringBefore('-').toLongOrNull() ?: 0L, node = row.node, type = row.type,
                entity = row.entity, entityId = row.entity_id, payload = payload, actor = row.actor,
                caps = EventCodec.decodeCaps(row.caps), undoOf = row.undo_of, sagaId = row.saga_id,
            )
            runCatching { ActivityFormatter.row(e, l) }.getOrNull()
        }
        val local = ruleFiringRows(since, l, userRules.keys) + incidentRows(since, l) + nightRows(since, l)
        val all = ActivityFormatter.group((eventRows + local).sortedByDescending { it.at }, l)
        val counts = ActivityFilter.entries.associateWith { f -> all.count { f.matches(it.category) } }
        val shown = all.filter { filter.matches(it.category) && ActivityFormatter.matchesQuery(it, query) }
        return ActivityView(ActivityFormatter.days(shown, l), health(l), counts, shown.size)
    }

    /** Undo from the log: newest first, each through `Command.Undo` (refused / conflict = not counted). */
    suspend fun undo(eventIds: List<String>): Int {
        var n = 0
        for (id in eventIds) {
            val out = eventStore.append(listOf(Command.Undo(Id(id))), Actor.USER)
            if (out.any { it is AppendOutcome.Applied }) n++
        }
        return n
    }

    /** Titles only for rows whose provenance is entirely USER. */
    private fun userTitle(entity: String, id: String): String? = runCatching {
        when (entity) {
            "item" -> act.selectItemTitleCaps(id).executeAsOneOrNull()?.takeIf { trusted(it.caps) }?.title
            "habit" -> act.selectHabitTitleCaps(id).executeAsOneOrNull()?.takeIf { trusted(it.caps) }?.title
            "goal" -> act.selectGoalTitleCaps(id).executeAsOneOrNull()?.takeIf { trusted(it.caps) }?.title
            "reminder" -> vf.selectReminderById(id).executeAsOneOrNull()?.item_id?.let { userTitle("item", it) }
            else -> null
        }?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun trusted(caps: String?): Boolean = CapSource.isTrustedOnly(EventCodec.decodeCaps(caps))

    private fun ruleFiringRows(since: Long, l: ActivityLookups, userRuleIds: Set<String>): List<ActivityRow> =
        act.selectRuleFiresSince(since, 300).executeAsList().map { f ->
            val title = l.ruleTitle(f.rule_id) ?: f.title
            ActivityRow(
                key = "fire:${f.id}", at = f.at, actor = ActivityActor.RULE,
                who = "${VfStrings.get(S.ACT_WHO_RULE, l.lang)} · $title", category = com.vaultflow.shared.activity.ActivityCategory.RULES,
                text = VfStrings.get(S.ACT_RULE_FIRED, l.lang, title),
                // Owner rules say the owner's own words; shipped rules may carry signal content, so no detail.
                detail = if (f.rule_id in userRuleIds) f.body.takeIf { it.isNotBlank() } else null,
            )
        }

    private fun incidentRows(since: Long, l: ActivityLookups): List<ActivityRow> = runCatching {
        act.selectIncidentsForLog(since).executeAsList().flatMap { i ->
            val name = ActivityFormatter.componentName(i.component, l)
            val who = VfStrings.get(S.ACT_WHO_SYSTEM, l.lang)
            listOfNotNull(
                ActivityRow("inc:${i.id}", i.opened, ActivityActor.SYSTEM, who, ActivityCategory.SYSTEM, VfStrings.get(S.ACT_INCIDENT_OPEN, l.lang, name), attention = i.closed == null),
                i.closed?.let { ActivityRow("incx:${i.id}", it, ActivityActor.SYSTEM, who, ActivityCategory.SYSTEM, VfStrings.get(S.ACT_INCIDENT_FIXED, l.lang, name)) },
            )
        }
    }.getOrDefault(emptyList())

    private fun nightRows(since: Long, l: ActivityLookups): List<ActivityRow> = runCatching {
        act.selectNightRunsForLog(since).executeAsList().map { r ->
            val key = nightKey(r.status)
            ActivityRow(
                "night:${r.id}", r.finished_at ?: r.started_at, ActivityActor.SAATHI, "Saathi", ActivityCategory.SYSTEM,
                VfStrings.get(key, l.lang), attention = r.status == "failed" || r.status == "partial",
            )
        }
    }.getOrDefault(emptyList())

    private fun nightKey(status: String): S = when (status) {
        "ok" -> S.ACT_NIGHT_OK
        "partial" -> S.ACT_NIGHT_PARTIAL
        "failed" -> S.ACT_NIGHT_FAILED
        else -> S.ACT_NIGHT_RUNNING
    }

    /** System health: Guardian problems, sync freshness, last overnight run, each OK / needs a look / none yet. */
    private fun health(l: ActivityLookups): List<HealthLine> {
        val lang = l.lang
        val open = runCatching { database.guardianQueries.selectOpenIncidents().executeAsList().size }.getOrDefault(0)
        val checks = HealthLine(
            "checks", VfStrings.get(S.ACT_H_CHECKS, lang),
            if (open == 0) VfStrings.get(S.ACT_H_CHECKS_OK, lang) else VfStrings.get(S.ACT_H_CHECKS_BAD, lang, open),
            if (open == 0) HealthState.OK else HealthState.ATTENTION,
        )
        val lastSeen = runCatching { act.selectSyncPeersForLog().executeAsList().maxOfOrNull { it.last_seen } }.getOrNull()
        val sync = when {
            lastSeen == null || lastSeen <= 0L -> HealthLine("sync", VfStrings.get(S.ACT_H_SYNC, lang), VfStrings.get(S.ACT_H_SYNC_NONE, lang), HealthState.NONE)
            l.nowMs - lastSeen > DAY_MS -> HealthLine("sync", VfStrings.get(S.ACT_H_SYNC, lang), VfStrings.get(S.ACT_H_SYNC_OLD, lang, HumanFormat.friendlyInline(lastSeen, l.nowMs, lang)), HealthState.ATTENTION)
            else -> HealthLine("sync", VfStrings.get(S.ACT_H_SYNC, lang), VfStrings.get(S.ACT_H_SYNC_LAST, lang, HumanFormat.friendlyInline(lastSeen, l.nowMs, lang)), HealthState.OK)
        }
        val run = runCatching { database.nightQueries.selectLatestNightRun().executeAsOneOrNull() }.getOrNull()
        val night = if (run == null) {
            HealthLine("night", VfStrings.get(S.ACT_H_NIGHT, lang), VfStrings.get(S.ACT_H_NIGHT_NONE, lang), HealthState.NONE)
        } else {
            HealthLine(
                "night", VfStrings.get(S.ACT_H_NIGHT, lang),
                "${VfStrings.get(nightKey(run.status), lang)} · ${HumanFormat.friendly(run.finished_at ?: run.started_at, l.nowMs, lang)}",
                if (run.status == "ok" || run.status == "running") HealthState.OK else HealthState.ATTENTION,
            )
        }
        return listOf(checks, sync, night)
    }

    companion object {
        const val DAY_MS = 86_400_000L
    }
}
