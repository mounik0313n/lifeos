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

data class RuleView(val id: String, val title: String, val muted: Boolean, val lastFiredAt: Long?, val fires: Long)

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
    deviceAffinity: String = "phone",
    private val onStateChanged: suspend () -> Unit = {},
) {
    private val vf = database.vaultFlowQueries
    private val work = database.workQueries
    private val conn = database.connectorsQueries
    private val goals = database.goalsQueries
    private val builder = ToolCommandBuilder(vf, deviceAffinity)
    private val mutex = Mutex()

    suspend fun onSignal(rs: RecordedSignal): List<RuleFiring> = mutex.withLock {
        val now = clockNowMs()
        val matching = rules.filter { (it.trigger as? RuleTrigger.OnSignal)?.kind == rs.signal.kind }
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
        for (r in rules) {
            val trig = r.trigger as? RuleTrigger.AtTime ?: continue
            if (minute < trig.minuteOfDayIst || minute > trig.minuteOfDayIst + trig.graceMin) continue
            val last = conn.selectRuleState(r.id).executeAsOneOrNull()?.last_fired_at
            if (last != null && IstTime.toLocalDateTime(last).date.toString() == today) continue
            out += fire(r, RuleContext(derivedContext(now)), listOf(CapSource.USER), now)
        }
        out
    }.also { if (it.any { f -> f.eventIds.isNotEmpty() || f.actionId != null }) onStateChanged() }

    /** Place triggers have no producer yet (no location connector in Slice 10); kept for the §10 contract. */
    suspend fun onPlace(placeId: String, now: Long = clockNowMs()): List<RuleFiring> = mutex.withLock {
        rules.filter { (it.trigger as? RuleTrigger.AtPlace)?.placeId == placeId }
            .map { fire(it, RuleContext(derivedContext(now)), listOf(CapSource.USER), now) }
    }

    fun mute(ruleId: String, now: Long = clockNowMs()) = work.muteNudgeKey(muteKey(ruleId), now)

    fun unmute(ruleId: String) = work.unmuteNudgeKey(muteKey(ruleId))

    fun isMuted(ruleId: String): Boolean = work.selectNudgeMutes().executeAsList().any { it.nudge_key == muteKey(ruleId) }

    fun nudgesToday(now: Long = clockNowMs()): Int = work.countNudgesForDay(DayPlanService.istDay(now)).executeAsOne().toInt()

    fun views(): List<RuleView> {
        val muted = work.selectNudgeMutes().executeAsList().map { it.nudge_key }.toSet()
        return rules.map { r ->
            val st = conn.selectRuleState(r.id).executeAsOneOrNull()
            RuleView(r.id, r.title, muteKey(r.id) in muted, st?.last_fired_at, st?.fires ?: 0)
        }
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
        return RuleFiring(rule.id, parts.joinToString("+").ifEmpty { "noop" }, nudgeId, eventIds, actionId)
    }

    private fun tryNudge(rule: Rule, spec: NudgeSpec, ctx: RuleContext, now: Long): Pair<String, String?> {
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
        val decision = CapabilityPolicy.evaluate(spec, tagged)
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
        if (next != null) {
            m["plan.next_block_in_min"] = RuleValue.Num(((next.start_at - now) / 60_000L).toDouble())
            val s = IstTime.toLocalDateTime(next.start_at)
            m["plan.next_block_start"] = RuleValue.Text("${s.hour.toString().padStart(2, '0')}:${s.minute.toString().padStart(2, '0')}")
        }
        return m
    }

    companion object {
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
