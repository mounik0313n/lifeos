package com.vaultflow.shared.rules

import com.vaultflow.shared.brain.CapabilityPolicy
import com.vaultflow.shared.brain.EffectBuild
import com.vaultflow.shared.brain.Effect
import com.vaultflow.shared.brain.PolicyDecision
import com.vaultflow.shared.brain.TaggedValue
import com.vaultflow.shared.brain.ToolCommandBuilder
import com.vaultflow.shared.brain.ToolRegistry
import com.vaultflow.shared.connectors.RecordedSignal
import com.vaultflow.shared.connectors.SignalBus
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.LedgerEntryRecordedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsProjector
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** Content-free result of one rule evaluation (safe to log / show). */
data class RuleFiring(
    val ruleId: String,
    val outcome: String,
    val nudgeId: String? = null,
    val eventIds: List<String> = emptyList(),
    val actionId: String? = null,
)

data class RuleView(
    val id: String,
    val title: String,
    val muted: Boolean,
    val lastFiredAt: Long?,
    val fires: Long,
    /** Owner rules (2026-12-26): made on the Rules screen (false = shipped default / coach rule). */
    val isUser: Boolean = false,
    val enabled: Boolean = true,
    val spec: com.vaultflow.shared.events.RuleSpec? = null,
    /** Firings on this device in the last 7 days. */
    val firesThisWeek: Long = 0,
    /** False when [spec] runs on the other device (it is evaluated there, not here). */
    val runsHere: Boolean = true,
)

/** What a rule would do right now (Rules → "Test"): reads only, writes nothing. */
data class RuleDryRun(
    val conditionMet: Boolean,
    /** (context key, current value or null when there is no data yet), in the rule's order. */
    val facts: List<Pair<String, String?>>,
    val title: String,
    val text: String,
    val action: String,
    /** Why it would NOT act now: disabled, other_device, muted, cooldown, quiet_hours, budget_full, not_matching. */
    val blockers: List<String>,
) {
    val wouldAct: Boolean get() = blockers.isEmpty()
}

/**
 * ARCHITECTURE §10 rules engine (Slice 10). Rules are "just another actor" (`rule:<id>`):
 * - condition: pure [Expr] over a [RuleContext] built here (signal fields + a few read-model facts);
 * - tool effect → the brain's gates: [ToolCommandBuilder] (schema/semantic) → [CapabilityPolicy] →
 *   Allow = `EventStore.append` | Ask = `action_queue` (48 h) | Deny = `action.rejected`. Context values
 *   from a signal carry that signal's caps (e.g. `NOTIF:<pkg>`), so they can never auto-commit where the
 *   policy says Ask;
 * - nudge → global budget ([NudgePolicy.maxPerDay] per IST day, counted in device-local `local_nudges`
 *   together with the Desk drift nudge), quiet hours, per-rule "stop suggesting this" (`local_nudge_mutes`
 *   key `rule:<id>`), cooldown (`local_rule_state`). Nudges and mutes are device-local UX state, not events.
 */
class RulesEngine(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val sink: NudgeSink,
    val rules: List<Rule> = DefaultRules.ALL,
    private val policy: NudgePolicy = NudgePolicy(),
    private val deviceAffinity: String = "phone",
    private val onStateChanged: suspend () -> Unit = {},
    /** Platform facts a condition may use (Desk: live focus minutes); merged over [derivedContext]. */
    private val extraContext: () -> Map<String, RuleValue> = { emptyMap() },
    /** Owner rules from `rule.*` events (owner decision 2026-12-26); false only in tests of the shipped set. */
    private val includeUserRules: Boolean = true,
) {
    private val vf = database.vaultFlowQueries
    private val work = database.workQueries
    private val conn = database.connectorsQueries
    private val goals = database.goalsQueries
    private val activity = database.activityQueries
    private val builder = ToolCommandBuilder(vf, deviceAffinity)
    private val mutex = Mutex()

    /** Owner rules folded from the log (all devices), newest state. */
    fun userRules(): List<UserRule> = if (includeUserRules) runCatching { UserRuleFold.read(database) }.getOrDefault(emptyList()) else emptyList()

    /** Shipped rules + this device's enabled owner rules (re-read each pass, so a new or edited rule applies at once). */
    fun activeRules(): List<Rule> = rules + userRules()
        .filter { it.enabled && it.spec.runsOn == deviceAffinity }
        .mapNotNull { UserRuleCompiler.compile(it) }

    suspend fun onSignal(rs: RecordedSignal): List<RuleFiring> = mutex.withLock {
        val now = clockNowMs()
        val matching = activeRules().filter { (it.trigger as? RuleTrigger.OnSignal)?.kind == rs.signal.kind }
        if (matching.isEmpty()) return@withLock emptyList()
        val ctx = signalContext(rs).with(derivedContext(now))
        matching.map { fire(it, ctx, rs.caps, now) }
    }.also { if (it.any { f -> f.eventIds.isNotEmpty() || f.actionId != null }) onStateChanged() }

    /** Call every few minutes (and on app start): evaluates [RuleTrigger.AtTime] rules once per IST day. */
    suspend fun onTimeTick(now: Long = clockNowMs()): List<RuleFiring> = mutex.withLock {
        val t = IstTime.toLocalDateTime(now)
        val minute = t.hour * 60 + t.minute
        val today = t.date.toString()
        val out = mutableListOf<RuleFiring>()
        val ctx by lazy { RuleContext(derivedContext(now)) }
        for (r in activeRules()) {
            when (val trig = r.trigger) {
                is RuleTrigger.AtTime -> {
                    if (minute < trig.minuteOfDayIst || minute > trig.minuteOfDayIst + trig.graceMin) continue
                    val last = conn.selectRuleState(r.id).executeAsOneOrNull()?.last_fired_at
                    if (last != null && IstTime.toLocalDateTime(last).date.toString() == today) continue
                    out += fire(r, ctx, listOf(CapSource.USER), now)
                }
                // Owner rules over read-model facts: the condition decides, cooldown limits how often.
                RuleTrigger.OnTick -> out += fire(r, ctx, listOf(CapSource.USER), now)
                else -> Unit
            }
        }
        out
    }.also { if (it.any { f -> f.eventIds.isNotEmpty() || f.actionId != null }) onStateChanged() }

    /**
     * Owner decision (2026-12-26): time rules fire on time. The next moment (UTC ms, strictly after [now]) at which an
     * active [RuleTrigger.AtTime] rule of this device is due: today's time when it is still ahead and the rule has not
     * fired today, else tomorrow's. Null = no time rule. The phone arms one wake-up at this moment and re-arms after
     * every evaluation, rule change and boot; the 15-min tick still covers the grace window. Reads only.
     */
    fun nextTimeTriggerAt(now: Long = clockNowMs()): Long? {
        val t = IstTime.toLocalDateTime(now)
        val dayStart = IstTime.toEpochMs(LocalDateTime(t.date, LocalTime(0, 0)))
        return activeRules().mapNotNull { r ->
            val trig = r.trigger as? RuleTrigger.AtTime ?: return@mapNotNull null
            val today = dayStart + trig.minuteOfDayIst * MINUTE_MS
            val last = conn.selectRuleState(r.id).executeAsOneOrNull()?.last_fired_at
            val firedToday = last != null && IstTime.toLocalDateTime(last).date == t.date
            if (today > now && !firedToday) today else today + DAY_MS
        }.minOrNull()
    }

    /** Place triggers have no producer yet (no location connector in Slice 10); kept for the §10 contract. */
    suspend fun onPlace(placeId: String, now: Long = clockNowMs()): List<RuleFiring> = mutex.withLock {
        activeRules().filter { (it.trigger as? RuleTrigger.AtPlace)?.placeId == placeId }
            .map { fire(it, RuleContext(derivedContext(now)), listOf(CapSource.USER), now) }
    }

    fun mute(ruleId: String, now: Long = clockNowMs()) = work.muteNudgeKey(muteKey(ruleId), now)

    fun unmute(ruleId: String) = work.unmuteNudgeKey(muteKey(ruleId))

    fun isMuted(ruleId: String): Boolean = work.selectNudgeMutes().executeAsList().any { it.nudge_key == muteKey(ruleId) }

    fun nudgesToday(now: Long = clockNowMs()): Int = work.countNudgesForDay(DayPlanService.istDay(now)).executeAsOne().toInt()

    fun views(now: Long = clockNowMs()): List<RuleView> {
        val muted = work.selectNudgeMutes().executeAsList().map { it.nudge_key }.toSet()
        val week = activity.countRuleFiresSince(now - WEEK_MS).executeAsList().associate { it.rule_id to it.n }
        val builtIn = rules.map { r ->
            val st = conn.selectRuleState(r.id).executeAsOneOrNull()
            RuleView(r.id, r.title, muteKey(r.id) in muted, st?.last_fired_at, st?.fires ?: 0, firesThisWeek = week[r.id] ?: 0)
        }
        val owner = userRules().sortedByDescending { it.createdAt }.map { u ->
            val st = conn.selectRuleState(u.id).executeAsOneOrNull()
            RuleView(
                u.id, u.spec.title, muteKey(u.id) in muted, st?.last_fired_at, st?.fires ?: 0,
                isUser = true, enabled = u.enabled, spec = u.spec, firesThisWeek = week[u.id] ?: 0, runsHere = u.spec.runsOn == deviceAffinity,
            )
        }
        return owner + builtIn
    }

    /**
     * Rules → "Test": what [ruleId] would do right now with the current data. Reads only (no event, no nudge, no
     * cooldown change), so it can be pressed any number of times.
     */
    fun dryRun(ruleId: String, now: Long = clockNowMs()): RuleDryRun? {
        val user = userRules().firstOrNull { it.id == ruleId }
        val rule = user?.let { UserRuleCompiler.compile(it) } ?: rules.firstOrNull { it.id == ruleId } ?: return null
        return dryRunOf(rule, user, now)
    }

    /** Builder "Test" before saving: the unsaved [spec] against today's data (nothing is written). */
    fun dryRunSpec(spec: com.vaultflow.shared.events.RuleSpec, now: Long = clockNowMs()): RuleDryRun? {
        val draft = UserRule(DRAFT_ID, UserRuleService.normalize(spec), enabled = true, createdAt = now, updatedAt = now, userOnly = true)
        val rule = UserRuleCompiler.compile(draft) ?: return null
        return dryRunOf(rule, draft, now)
    }

    private fun dryRunOf(rule: Rule, user: UserRule?, now: Long): RuleDryRun {
        val ruleId = rule.id
        val ctx = RuleContext(derivedContext(now))
        val keys = conditionKeys(rule.condition).distinct()
        val met = Expr.eval(rule.condition, ctx)
        val blockers = mutableListOf<String>()
        if (user != null && !user.enabled) blockers += "disabled"
        if (user != null && user.spec.runsOn != deviceAffinity) blockers += "other_device"
        if (isMuted(rule.id)) blockers += "muted"
        val st = if (ruleId == DRAFT_ID) null else conn.selectRuleState(rule.id).executeAsOneOrNull()
        if (st != null && now - st.last_fired_at < rule.cooldownMs) blockers += "cooldown"
        val spec = rule.action.nudge
        if (spec != null && !spec.quiet && rule.action.tool == null) {
            if (isQuietHours(now)) blockers += "quiet_hours"
            if (nudgesToday(now) >= policy.maxPerDay) blockers += "budget_full"
        }
        if (!met) blockers += "not_matching"
        return RuleDryRun(
            conditionMet = met,
            facts = keys.filter { it != UserRuleCompiler.KEY_WEEKDAY && it != UserRuleCompiler.KEY_MINUTE }.map { it to ctx.display(it) },
            title = spec?.let { render(it.title, ctx) } ?: rule.title,
            text = spec?.let { render(it.text, ctx) } ?: "",
            action = user?.spec?.action ?: if (rule.action.tool != null) RuleActions.TASK else RuleActions.REMIND,
            blockers = blockers,
        )
    }

    private fun conditionKeys(e: Expr): List<String> = when (e) {
        Expr.Always -> emptyList()
        is Expr.Cmp -> listOf(e.key)
        is Expr.AllOf -> e.of.flatMap { conditionKeys(it) }
        is Expr.AnyOf -> e.of.flatMap { conditionKeys(it) }
        is Expr.Not -> conditionKeys(e.e)
    }

    /** Today's (IST) undismissed nudge cards, newest first. */
    fun cards(now: Long = clockNowMs()): List<RuleNudge> =
        conn.selectOpenRuleNudgesSince(IstTime.toEpochMs(LocalDateTime(IstTime.toLocalDateTime(now).date, LocalTime(0, 0)))).executeAsList()
            .map { RuleNudge(it.id, it.rule_id, it.title, it.body) }

    fun dismissCard(nudgeId: String, now: Long = clockNowMs()) = conn.dismissRuleNudge(now, nudgeId)

    /** Wires the engine to the [SignalBus] (§10: SignalBus → rules engine in real time). */
    fun attach(bus: SignalBus, scope: CoroutineScope, onFirings: (List<RuleFiring>) -> Unit = {}): Job =
        scope.launch {
            bus.signals.collect { rs ->
                val firings = try {
                    onSignal(rs)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                onFirings(firings)
            }
        }

    fun isQuietHours(now: Long): Boolean {
        val t = IstTime.toLocalDateTime(now)
        val m = t.hour * 60 + t.minute
        val s = policy.quietStartMin
        val e = policy.quietEndMin
        return if (s <= e) m in s until e else (m >= s || m < e)
    }

    private suspend fun fire(rule: Rule, ctx: RuleContext, sourceCaps: List<CapSource>, now: Long): RuleFiring {
        if (!Expr.eval(rule.condition, ctx)) return RuleFiring(rule.id, "no_match")
        if (isMuted(rule.id)) return RuleFiring(rule.id, "muted")
        val state = conn.selectRuleState(rule.id).executeAsOneOrNull()
        if (state != null && now - state.last_fired_at < rule.cooldownMs) return RuleFiring(rule.id, "cooldown")

        val parts = mutableListOf<String>()
        var eventIds = emptyList<String>()
        var actionId: String? = null
        rule.action.tool?.let { call ->
            val r = runTool(rule, call, ctx, sourceCaps, now)
            parts += r.outcome
            eventIds = r.eventIds
            actionId = r.actionId
        }
        var nudgeId: String? = null
        rule.action.nudge?.let { spec ->
            val (outcome, id) = tryNudge(rule, spec, ctx, now)
            parts += outcome
            nudgeId = id
        }
        val acted = nudgeId != null || eventIds.isNotEmpty() || actionId != null
        if (acted) conn.upsertRuleState(rule.id, now, (state?.fires ?: 0) + 1)
        // Activity log + "fired 3× this week": a tool-only (or budget-suppressed) firing still leaves a closed record.
        if (acted && nudgeId == null) {
            val title = rule.action.nudge?.let { render(it.title, ctx) } ?: rule.title
            val body = rule.action.nudge?.let { render(it.text, ctx) } ?: ""
            activity.insertRuleFiringRecord(Id.uuidv7(now).value, rule.id, title, body, now, now)
        }
        return RuleFiring(rule.id, parts.joinToString("+").ifEmpty { "noop" }, nudgeId, eventIds, actionId)
    }

    private fun tryNudge(rule: Rule, spec: NudgeSpec, ctx: RuleContext, now: Long): Pair<String, String?> {
        if (spec.quiet) { // owner rules: a card on Rules / Activity, no notification, outside the budget
            val id = Id.uuidv7(now).value
            conn.insertRuleNudge(id, rule.id, render(spec.title, ctx), render(spec.text, ctx), now)
            return "card" to id
        }
        if (isQuietHours(now)) return "suppressed:quiet" to null
        if (nudgesToday(now) >= policy.maxPerDay) return "suppressed:budget" to null
        val id = Id.uuidv7(now).value
        work.insertNudge(id, DayPlanService.istDay(now), KIND_RULE, muteKey(rule.id), null, now)
        val nudge = RuleNudge(id, rule.id, render(spec.title, ctx), render(spec.text, ctx))
        conn.insertRuleNudge(id, rule.id, nudge.title, nudge.text, now) // device-local card
        sink.post(nudge)
        return "nudged" to id
    }

    private class ToolRun(val outcome: String, val eventIds: List<String> = emptyList(), val actionId: String? = null)

    private suspend fun runTool(rule: Rule, call: RuleToolCall, ctx: RuleContext, sourceCaps: List<CapSource>, now: Long): ToolRun {
        val spec = ToolRegistry.TOOLS[call.tool] ?: return ToolRun("tool:unknown")
        if (spec.effect == Effect.READ) return ToolRun("tool:read_only")
        val tagged = call.args.mapValues { (_, a) ->
            when (a) {
                is RuleArg.Const -> TaggedValue(a.value, setOf(CapSource.USER))
                is RuleArg.FromContext -> TaggedValue(ctx.display(a.key).orEmpty(), sourceCaps.toSet().ifEmpty { setOf(CapSource.USER) })
            }
        }
        val merged = tagged.values.flatMap { it.caps }.toSet().ifEmpty { setOf(CapSource.USER) }.sorted()
        val plain = tagged.mapValues { it.value.value }
        val build = builder.build(call.tool, plain, merged, now)
        val decision = if (call.askFirst) PolicyDecision.Ask("owner rule: suggest, then ask") else CapabilityPolicy.evaluate(spec, tagged)
        val actor = Actor.rule(rule.id)
        // Same gate order as the Interpreter: EXTERNAL-local Deny wins before any lookup; otherwise schema/semantic
        // reject first (except "no executor", which still meets the policy).
        val externalDeny = spec.effect == Effect.EXTERNAL_LOCAL && decision is PolicyDecision.Deny
        if (!externalDeny && build is EffectBuild.Invalid && !build.code.startsWith("no_executor")) return ToolRun("tool:invalid")
        return when (val d = decision) {
            PolicyDecision.Allow -> {
                if (build !is EffectBuild.Ready) return ToolRun("tool:no_executor")
                val outs = eventStore.append(build.commands, actor)
                ToolRun("tool:allow", outs.mapNotNull { (it as? AppendOutcome.Applied)?.event?.id?.value })
            }
            is PolicyDecision.Ask -> {
                val aid = Id.uuidv7(now)
                val diff = "${call.tool}(${plain.entries.joinToString(",") { "${it.key}=${it.value}" }})"
                eventStore.append(
                    listOf(
                        Command.QueueAction(
                            aid, "rule:${rule.id}:${aid.value}", "rule", call.tool,
                            EventCodec.json.encodeToString(plain), diff,
                            if (merged.any { !it.isUser }) "MEDIUM" else "LOW", now + APPROVAL_EXPIRY_MS, merged,
                        ),
                    ),
                    actor,
                )
                ToolRun("tool:ask", actionId = aid.value)
            }
            is PolicyDecision.Deny -> {
                eventStore.append(listOf(Command.RecordActionRejected(Id.uuidv7(now), "${call.tool}: ${d.reason}", merged)), actor)
                ToolRun("tool:deny")
            }
        }
    }

    /** Signal fields (scalars only) + `amount_rupees`. */
    private fun signalContext(rs: RecordedSignal): RuleContext {
        val m = mutableMapOf<String, RuleValue>()
        for ((k, v) in rs.signal.data) {
            val p = v as? JsonPrimitive ?: continue
            m[k] = when {
                p.isString -> RuleValue.Text(p.content)
                p.booleanOrNull != null -> RuleValue.Bool(p.booleanOrNull == true)
                p.doubleOrNull != null -> RuleValue.Num(p.doubleOrNull ?: 0.0)
                else -> continue
            }
        }
        (m["amount_paise"] as? RuleValue.Num)?.let { m["amount_rupees"] = RuleValue.Text(rupees(it.v.toLong())) }
        if ((m["counterparty"] as? RuleValue.Text)?.v.isNullOrBlank() && "counterparty" in m) m["counterparty"] = RuleValue.Text("someone")
        return RuleContext(m)
    }

    /** Read-model facts a condition may use. Computed here (I/O); [Expr] itself never does I/O. */
    private fun derivedContext(now: Long): Map<String, RuleValue> {
        val m = mutableMapOf<String, RuleValue>()
        val t = IstTime.toLocalDateTime(now)
        m["now.minute_of_day"] = RuleValue.Num((t.hour * 60 + t.minute).toDouble())
        val dayStart = IstTime.toEpochMs(LocalDateTime(t.date, LocalTime(0, 0)))
        val sum = conn.sumLedgerBetween(LedgerEntryRecordedPayload.DEBIT, dayStart, dayStart + 86_400_000L).executeAsOne()
        m["ledger.today_debit_count"] = RuleValue.Num(sum.n.toDouble())
        m["ledger.today_debit_paise"] = RuleValue.Num((sum.total ?: 0L).toDouble())
        val next = vf.selectActivePlanBlocksForDay(DayPlanService.istDay(now)).executeAsList().firstOrNull { b ->
            b.start_at >= now && (b.kind == DayPlanService.KIND_TASK || b.kind == DayPlanService.KIND_HABIT) &&
                (goals.selectBlockProgress(b.id).executeAsOneOrNull()?.status ?: GoalsProjector.STATUS_PLANNED) == GoalsProjector.STATUS_PLANNED
        }
        ownerRuleFacts(now, t, m)
        if (next != null) {
            m["plan.next_block_in_min"] = RuleValue.Num(((next.start_at - now) / 60_000L).toDouble())
            val s = IstTime.toLocalDateTime(next.start_at)
            m["plan.next_block_start"] = RuleValue.Text("${s.hour.toString().padStart(2, '0')}:${s.minute.toString().padStart(2, '0')}")
        }
        m.putAll(runCatching { extraContext() }.getOrDefault(emptyMap()))
        return m
    }

    /** Owner rule signals (docs/plans/rules-and-activity.md): counts and numbers only, from read models. */
    private fun ownerRuleFacts(now: Long, t: LocalDateTime, m: MutableMap<String, RuleValue>) {
        m[UserRuleCompiler.KEY_WEEKDAY] = RuleValue.Num(t.dayOfWeek.ordinal + 1.0) // ISO: Monday = 1
        runCatching { m[RuleSignal.TASK_OVERDUE.key] = RuleValue.Num(activity.countOverdueTasks(now).executeAsOne().toDouble()) }
        runCatching {
            val yesterday = t.date.minus(1, DateTimeUnit.DAY)
            val done = goals.selectHabitIdsDoneOnDay(yesterday.toString()).executeAsList().toSet()
            val missed = goals.selectVisibleHabits().executeAsList().count { h ->
                h.status == "active" && h.id !in done && com.vaultflow.shared.engines.HabitSchedule.matches(h.schedule, yesterday) &&
                    h.created_at < IstTime.toEpochMs(LocalDateTime(yesterday, LocalTime(23, 59)))
            }
            m[RuleSignal.HABIT_MISSED.key] = RuleValue.Num(missed.toDouble())
        }
        runCatching {
            val dayStart = IstTime.toEpochMs(LocalDateTime(t.date, LocalTime(0, 0)))
            activity.selectLatestStartedBlock(dayStart).executeAsOneOrNull()?.started_at?.let { started ->
                if (started <= now) m.getOrPut(RuleSignal.FOCUS_LONG.key) { RuleValue.Num(((now - started) / 60_000L).toDouble()) }
            }
        }
        runCatching {
            com.vaultflow.shared.connectors.HealthDailyReader(database).day(t.date, now)?.sleepMin?.takeIf { it > 0 }?.let { min ->
                m[RuleSignal.SLEEP_SHORT.key] = RuleValue.Num(kotlin.math.round(min / 6.0) / 10.0) // hours, 1 decimal
            }
        }
        runCatching {
            vf.selectLatestCheckinBetween(com.vaultflow.shared.events.CheckinRecordedPayload.KIND_ENERGY, now - 3 * 3_600_000L, now + 1).executeAsOneOrNull()?.let {
                m[RuleSignal.LOW_ENERGY.key] = RuleValue.Num(it.value_.toDouble())
            }
        }
        runCatching {
            val usage = com.vaultflow.shared.connectors.UsageDailyReader(database).today(now)
            if (usage.totalMin > 0) m[RuleSignal.SCREEN_TIME.key] = RuleValue.Num(usage.totalMin.toDouble())
        }
    }

    companion object {
        const val WEEK_MS = 7L * 86_400_000L
        private const val DAY_MS = 86_400_000L
        private const val MINUTE_MS = 60_000L
        private const val DRAFT_ID = "draft"

        const val KIND_RULE = "rule"
        const val APPROVAL_EXPIRY_MS = 48L * 3_600_000L
        private val PLACEHOLDER = Regex("""\{([A-Za-z0-9_.]+)\}""")

        fun muteKey(ruleId: String) = "rule:$ruleId"

        /** `{key}` → context display value (missing → empty), result ≤ 120 chars. */
        fun render(template: String, ctx: RuleContext): String =
            PLACEHOLDER.replace(template) { ctx.display(it.groupValues[1]).orEmpty() }.take(120)

        /** 250000 → "2,500"; 250050 → "2,500.50" (Indian grouping is not needed for a nudge). */
        fun rupees(paise: Long): String {
            val r = paise / 100
            val p = paise % 100
            val grouped = r.toString().reversed().chunked(3).joinToString(",").reversed()
            return if (p == 0L) grouped else "$grouped.${p.toString().padStart(2, '0')}"
        }
    }
}
