package com.vaultflow.desk

import com.vaultflow.shared.activity.ActivityFilter
import com.vaultflow.shared.activity.ActivityFormatter
import com.vaultflow.shared.activity.ActivityLookups
import com.vaultflow.shared.activity.ActivityRow
import com.vaultflow.shared.activity.ActivityActor
import com.vaultflow.shared.activity.ActivityCategory
import com.vaultflow.shared.activity.ActivityView
import com.vaultflow.shared.activity.HealthLine
import com.vaultflow.shared.activity.HealthState
import com.vaultflow.shared.activity.LogEvent
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderFiredPayload
import com.vaultflow.shared.events.RuleCreatedPayload
import com.vaultflow.shared.events.RuleSpec
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.rules.RuleDevices
import com.vaultflow.shared.rules.RuleDryRun
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.rules.RuleSignal
import com.vaultflow.shared.rules.RuleTemplates
import com.vaultflow.shared.rules.RuleView
import com.vaultflow.shared.ui.ActivityScreen
import com.vaultflow.shared.ui.ActivityUiState
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.RuleDraft
import com.vaultflow.shared.ui.RulesScreen
import com.vaultflow.shared.ui.RulesUiState
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.theme.VfIcons

/**
 * UI selftest only: Rules + Activity rendered from SYNTHETIC states (no DB). The Activity rows go through the real
 * [ActivityFormatter] (sentences, grouping, provenance) so the shot shows what the live log would say.
 */
internal object RulesActivityPreview {
    const val RULES_BUILDER_ID = "rules-builder"
    private const val MIN = 60_000L
    private const val HOUR = 3_600_000L

    /** Field-change payloads from their stored JSON (Desk has no direct JSON dependency). */
    private fun dec(json: String): com.vaultflow.shared.events.EventPayload = com.vaultflow.shared.events.EventCodec.decodePayload(json.encodeToByteArray())

    private fun rule(id: String, tpl: String, device: String, fired: Int, lastAgo: Long?, enabled: Boolean = true, runsHere: Boolean = true): RuleView {
        val spec = RuleTemplates.of(tpl)!!.spec(device)
        val now = SyntheticUi.NOW_MS
        return RuleView(id, spec.title, false, lastAgo?.let { now - it }, 0, isUser = true, enabled = enabled, spec = spec, firesThisWeek = fired.toLong(), runsHere = runsHere)
    }

    fun rulesState(device: String, builder: Boolean = false): RulesUiState {
        val now = SyntheticUi.NOW_MS
        val rules = listOf(
            rule("r1", "evening_walk", device, fired = 3, lastAgo = 20 * HOUR),
            rule("r2", "overdue_sweep", device, fired = 5, lastAgo = 3 * HOUR),
            rule("r3", "back_to_plan", RuleDevices.DESK, fired = 2, lastAgo = 26 * HOUR, runsHere = device == RuleDevices.DESK),
            rule("r4", "short_sleep", device, fired = 0, lastAgo = null, enabled = false),
            RuleView("coach_evening_review", "Evening review", false, now - 22 * HOUR, 0, firesThisWeek = 4),
            RuleView("upi_large_debit", "Big payments", true, null, 0),
        )
        val test = RuleDryRun(
            conditionMet = true,
            facts = listOf(RuleSignal.TASK_OVERDUE.key to "2"),
            title = "Overdue sweep", text = "2 tasks are past due. Pick one, or move them.", action = "nudge", blockers = emptyList(),
        )
        val draft = if (builder) {
            RuleDraft(
                RuleSpec("Screen time cap", RuleSignal.SCREEN_TIME.id, threshold = 180, fromMin = 17 * 60, toMin = 22 * 60, action = "remind", text = "3 hours on the phone today. Time to put it down.", cooldownMin = 24 * 60, runsOn = RuleDevices.PHONE),
                test = RuleDryRun(false, listOf(RuleSignal.SCREEN_TIME.key to "95"), "Screen time cap", "3 hours on the phone today.", "remind", listOf("not_matching")),
            )
        } else null
        return RulesUiState(
            loading = false, rules = rules,
            cards = if (builder) emptyList() else listOf(RuleNudge("n1", "r2", "Overdue sweep", "2 tasks are past due. Pick one, or move them.")),
            nudgesToday = 1, maxPerDay = 3, device = device, draft = draft,
            tests = if (builder) emptyMap() else mapOf("r2" to test), nowMs = now,
        )
    }

    fun activityState(lang: com.vaultflow.shared.ui.i18n.UiLang, device: String): ActivityUiState {
        val now = SyntheticUi.NOW_MS
        val titles = mapOf("i-bill" to "Pay electricity bill", "i-call" to "Call the plumber", "i-deck" to "Draft project deck")
        val l = ActivityLookups(lang, "desk01", device, now, userTitle = { e, id -> if (e == "item" || e == "reminder") titles[id] ?: titles["i-bill"].takeIf { e == "reminder" } else null }, ruleTitle = { if (it == "r1") "Evening walk" else null })
        fun ev(id: String, ago: Long, p: com.vaultflow.shared.events.EventPayload, actor: String = "user", node: String = "desk01", entity: String = "item", eid: String = "i-bill") =
            LogEvent(id, now - ago, node, p.typeName, entity, eid, p, actor, listOf(CapSource.USER))
        val events = listOf(
            ev("e1", 8 * MIN, ItemCreatedPayload(ItemSnapshot("task", "Pay electricity bill"))),
            ev("e2", 25 * MIN, dec("""{"type":"item.updated","changes":{"status":{"before":"open","after":"done"}}}"""), eid = "i-call"),
            ev("e3", 70 * MIN, dec("""{"type":"plan.block.updated","changes":{"start_at":{"before":1,"after":2}}}"""), actor = "system", entity = "plan_block", eid = "b1"),
            ev("e4", 71 * MIN, dec("""{"type":"plan.block.updated","changes":{"start_at":{"before":1,"after":2}}}"""), actor = "system", entity = "plan_block", eid = "b2"),
            ev("e5", 72 * MIN, dec("""{"type":"plan.block.updated","changes":{"start_at":{"before":1,"after":2}}}"""), actor = "system", entity = "plan_block", eid = "b3"),
            ev("p1", 2 * HOUR, ItemCreatedPayload(ItemSnapshot("task", "a")), node = "phone01", eid = "i-x1"),
            ev("p2", 2 * HOUR + MIN, ItemCreatedPayload(ItemSnapshot("task", "b")), node = "phone01", eid = "i-x2"),
            ev("p3", 2 * HOUR + 2 * MIN, dec("""{"type":"item.updated","changes":{"title":{"before":"a","after":"b"}}}"""), node = "phone01", eid = "i-x3"),
            ev("e6", 3 * HOUR, RuleCreatedPayload(RuleSpec("Evening walk", "time", atMin = 1110, action = "remind", text = "Time for a 20 minute walk.")), entity = "rule", eid = "r1"),
            ev("e7", 20 * HOUR, ReminderFiredPayload("rem1", now - 20 * HOUR), actor = "system", entity = "reminder", eid = "i-bill"),
            ev("e8", 23 * HOUR, ItemCreatedPayload(ItemSnapshot("task", "Draft project deck")), eid = "i-deck"),
        )
        val rows = events.mapNotNull { runCatching { ActivityFormatter.row(it, l) }.getOrNull() } + listOf(
            ActivityRow("fire:1", now - 20 * HOUR - 10 * MIN, ActivityActor.RULE, "Rule · Evening walk", ActivityCategory.RULES, com.vaultflow.shared.ui.i18n.VfStrings.get(com.vaultflow.shared.ui.i18n.S.ACT_RULE_FIRED, lang, "Evening walk"), detail = "Time for a 20 minute walk."),
            ActivityRow("night:1", now - 9 * HOUR, ActivityActor.SAATHI, "Saathi", ActivityCategory.SYSTEM, com.vaultflow.shared.ui.i18n.VfStrings.get(com.vaultflow.shared.ui.i18n.S.ACT_NIGHT_OK, lang)),
        )
        val all = ActivityFormatter.group(rows.sortedByDescending { it.at }, l)
        val health = listOf(
            HealthLine("checks", com.vaultflow.shared.ui.i18n.VfStrings.get(com.vaultflow.shared.ui.i18n.S.ACT_H_CHECKS, lang), com.vaultflow.shared.ui.i18n.VfStrings.get(com.vaultflow.shared.ui.i18n.S.ACT_H_CHECKS_OK, lang), HealthState.OK),
            HealthLine("sync", com.vaultflow.shared.ui.i18n.VfStrings.get(com.vaultflow.shared.ui.i18n.S.ACT_H_SYNC, lang), com.vaultflow.shared.ui.i18n.VfStrings.get(com.vaultflow.shared.ui.i18n.S.ACT_H_SYNC_LAST, lang, com.vaultflow.shared.ui.HumanFormat.friendlyInline(now - 2 * HOUR, now, lang)), HealthState.OK),
            HealthLine("night", com.vaultflow.shared.ui.i18n.VfStrings.get(com.vaultflow.shared.ui.i18n.S.ACT_H_NIGHT, lang), com.vaultflow.shared.ui.i18n.VfStrings.get(com.vaultflow.shared.ui.i18n.S.ACT_NIGHT_PARTIAL, lang), HealthState.ATTENTION),
        )
        val counts = ActivityFilter.entries.associateWith { f -> all.count { f.matches(it.category) } }
        return ActivityUiState(loading = false, view = ActivityView(ActivityFormatter.days(all, l), health, counts, all.size), lang = lang)
    }

    fun rules(id: String, device: String, builder: Boolean = false, group: String? = "Desk"): ExtraDestination = ExtraDestination(
        nav = NavItem(id, "Rules", VfIcons.Flag, group = group),
        title = "Rules",
        subtitle = "When something happens, Saathi reminds you or suggests a step",
    ) { RulesScreen(rulesState(device, builder), null) }

    fun activity(device: String, group: String? = "Desk"): ExtraDestination = ExtraDestination(
        nav = NavItem(com.vaultflow.shared.ui.ACTIVITY_DESTINATION_ID, "Activity", VfIcons.Activity, group = group),
        title = "Activity",
        subtitle = "What happened, day by day",
    ) { ActivityScreen(activityState(LocalUiLang.current, device), null) }
}
