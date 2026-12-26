package com.vaultflow.shared.guardian

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.GuardianQueries
import com.vaultflow.shared.store.Local_incidents
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.ui.ComponentHealthUi
import com.vaultflow.shared.ui.GuardianUiState
import com.vaultflow.shared.ui.IncidentUi
import com.vaultflow.shared.ui.ProbeUi
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * H2 Guardian loop (ARCHITECTURE §14): every [GuardianConfig.loopMs] and on start —
 * 1. heartbeats: components whose last OK in `local_health` is older than their SLA are flagged suspect;
 * 2. checks + invariants (each component's cheap check);
 * 3. probes when due (sandbox only, via the [ComponentId.PROBES] component) and the weekly deep check;
 * 4. diagnose: dependency graph → a failure whose dependency also fails is a symptom of that root cause;
 * 5. heal: the root's explicit playbook from `incident.step` (retry → restart → rebuild → degrade → restore),
 *    re-checking after every rung; 6. record the incident; unhealed → escalate with a `guardian` warning card
 *    ("X broken, tried A, B, C. [Fix]"). An incident closes (and its card resolves) when the check passes.
 * One cycle at a time ([mutex]). Writes only device-local tables (`local_health`, `local_incidents`,
 * `local_warnings`, `local_guardian_state`) plus whatever the rungs do through their own safe paths.
 */
class GuardianEngine(
    private val database: suspend () -> VaultFlowDatabase,
    components: List<GuardedComponent>,
    private val clockNowMs: () -> Long,
    private val config: GuardianConfig = GuardianConfig(),
    private val probes: ProbeRunner? = null,
    private val watchdog: PeerWatchdog = NoPeerWatchdog,
    val safeMode: Boolean = false,
    private val onState: (GuardianUiState) -> Unit = {},
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(GuardianUiState(available = true, safeMode = safeMode, probesWired = probes != null))
    val state: StateFlow<GuardianUiState> = _state.asStateFlow()

    private var cycle = 0L
    private var lastProbes: List<ProbeOutcome> = emptyList()
    private val all: List<GuardedComponent> = components + listOfNotNull(probes?.let(::probesComponent))
    private val byId = all.associateBy { it.id }

    /** Runs one full cycle. [deep] / [probesNow] null = when due (weekly / hourly). */
    suspend fun runCycle(trigger: String, deep: Boolean? = null, probesNow: Boolean? = null): GuardianReport = mutex.withLock {
        val t0 = TimeSource.Monotonic.markNow()
        val now = clockNowMs()
        _state.update { it.copy(running = true) }
        publish()
        val db = database()
        val g = db.guardianQueries
        val deepDue = deep ?: dueSince(g, KEY_LAST_DEEP, now, config.deepEveryMs)
        val probesDue = probesNow ?: dueSince(g, KEY_LAST_PROBES, now, config.probeEveryMs)
        val ctx = CheckContext(now, cycle++, deep = deepDue, probes = probesDue)

        // 1. heartbeats
        val health = g.selectAllHealth().executeAsList().associateBy { it.component }
        val suspect = all.associate { c ->
            val sla = config.slaMs[c.id] ?: Long.MAX_VALUE
            val row = health[c.id.name]
            c.id to (row != null && (row.last_ok == null || now - row.last_ok > sla))
        }

        // 2. checks, dependencies first
        val order = config.topoOrder(byId.keys)
        val results = mutableMapOf<ComponentId, CheckResult>()
        for (id in order) results[id] = safeCheck(byId.getValue(id), ctx)

        // 3-6. diagnose + heal + record
        val rootCause = mutableMapOf<ComponentId, ComponentId>()
        val healedBy = mutableMapOf<ComponentId, String>()
        for (id in order) {
            val comp = byId.getValue(id)
            var r = results.getValue(id)
            if (r is CheckResult.Fail) {
                val failingDep = config.ancestors(id).filter { results[it] is CheckResult.Fail }.minByOrNull { order.indexOf(it) }
                if (failingDep != null) {
                    rootCause[id] = rootCause[failingDep] ?: failingDep
                    continue // symptom: no incident of its own
                }
                if (config.ancestors(id).any { it in healedBy }) {
                    r = safeCheck(comp, ctx)
                    results[id] = r
                }
            }
            when (r) {
                is CheckResult.Fail -> {
                    val (after, by) = heal(db, comp, r, ctx)
                    results[id] = after
                    if (by != null) healedBy[id] = by
                }
                is CheckResult.Ok, is CheckResult.Skipped -> closeIfOpen(db, comp, now, "recovered")
            }
        }
        for (id in order) writeHeartbeat(db, id, results.getValue(id), now)
        if (deepDue) g.putGuardianState(KEY_LAST_DEEP, "$now", now)
        if (probesDue) g.putGuardianState(KEY_LAST_PROBES, "$now", now)

        val reports = order.map { id ->
            val r = results.getValue(id)
            ComponentReport(id, r, lightOf(r, suspect[id] == true, id in rootCause), suspect[id] == true, rootCause[id], healedBy[id])
        }
        val open = g.selectOpenIncidents().executeAsList()
        val ms = t0.elapsedNow().inWholeMilliseconds
        val peer = watchdog.lastPeerHeartbeatMs()
        _state.update { s ->
            s.copy(
                running = false,
                lastRunAtMs = now,
                lastDurationMs = ms,
                lastTrigger = trigger,
                lastDeepAtMs = g.selectGuardianState(KEY_LAST_DEEP).executeAsOneOrNull()?.value_?.toLongOrNull(),
                components = reports.map { it.toUi() },
                incidents = open.map { it.toUi() },
                probes = lastProbes.map { ProbeUi(it.name, it.status.name, it.code, it.ms) },
                peerWatchdog = if (peer == null) "not wired (needs sync) — PARTIAL" else "last peer heartbeat ${(now - peer) / 60_000L} min ago",
                message = null,
            )
        }
        publish()
        GuardianReport(trigger, now, ms, reports, lastProbes, open.size, deepDue)
    }

    /** Repair button / "[Fix]" on a card: restart that incident's ladder from the first rung, now. */
    suspend fun repair(incidentId: String): GuardianReport {
        val db = database()
        val inc = db.guardianQueries.selectIncidentById(incidentId).executeAsOneOrNull()
        if (inc != null && inc.closed == null) {
            db.guardianQueries.updateIncidentProgress(step = 0, tried = inc.tried, status = STATUS_OPEN, severity = inc.severity, id = inc.id)
        }
        return runCycle("repair", deep = inc?.component == ComponentId.PROJECTIONS.name, probesNow = inc?.component == ComponentId.PROBES.name)
    }

    /** On start + every [GuardianConfig.loopMs]. A failing cycle never kills the loop. */
    fun start(scope: CoroutineScope, delayMs: suspend (Long) -> Unit = { delay(it) }): Job = scope.launch {
        safeCycle("start", probesNow = true)
        while (isActive) {
            delayMs(config.loopMs)
            safeCycle("loop", probesNow = null)
        }
    }

    fun note(message: String?) {
        _state.update { it.copy(message = message) }
        publish()
    }

    private suspend fun safeCycle(trigger: String, probesNow: Boolean?) {
        try {
            runCycle(trigger, probesNow = probesNow)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            _state.update { it.copy(running = false, message = "guardian_cycle_failed:${t::class.simpleName}") }
            publish()
        }
    }

    private fun publish() = onState(_state.value)

    private suspend fun safeCheck(c: GuardedComponent, ctx: CheckContext): CheckResult = try {
        c.check(ctx)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        CheckResult.Fail("threw:${t::class.simpleName}", Fingerprint.topFrame(t))
    }

    /** Runs the ladder from `incident.step`; returns the final check result and the rung that healed it. */
    private suspend fun heal(db: VaultFlowDatabase, c: GuardedComponent, fail: CheckResult.Fail, ctx: CheckContext): Pair<CheckResult, String?> {
        val g = db.guardianQueries
        val inc = g.selectOpenIncidentForComponent(c.id.name).executeAsOneOrNull() ?: run {
            val id = Id.uuidv7(ctx.nowMs).value
            g.insertIncident(id, Fingerprint.of(c.id, fail.errClass, fail.topFrame), c.id.name, severityOf(c.id), ctx.nowMs)
            checkNotNull(g.selectIncidentById(id).executeAsOneOrNull())
        }
        if (inc.status == STATUS_ESCALATED) return fail to null // waits for the check to pass or for [Fix]
        val tried = decodeTried(inc.tried).toMutableList()
        var status = inc.status
        var current: CheckResult = fail
        for (i in inc.step.toInt() until c.playbook.size) {
            val rung = c.playbook[i]
            val outcome = try {
                rung.action(current as? CheckResult.Fail ?: fail)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                RungOutcome.Failed("threw:${t::class.simpleName}")
            }
            tried += when (outcome) {
                RungOutcome.Done -> rung.label
                is RungOutcome.Failed -> "${rung.label}(failed:${outcome.code})"
                is RungOutcome.NotAvailable -> "${rung.label}(n/a:${outcome.code})"
            }
            if (rung.kind == RungKind.DEGRADE && outcome == RungOutcome.Done) status = STATUS_DEGRADED
            g.updateIncidentProgress(step = (i + 1).toLong(), tried = encodeTried(tried), status = status, severity = inc.severity, id = inc.id)
            if (outcome == RungOutcome.Done) {
                current = safeCheck(c, ctx)
                if (current !is CheckResult.Fail) {
                    close(db, c, inc.id, ctx.nowMs)
                    return current to rung.label
                }
            }
        }
        tried += "escalate"
        g.updateIncidentProgress(step = c.playbook.size.toLong(), tried = encodeTried(tried), status = STATUS_ESCALATED, severity = inc.severity, id = inc.id)
        db.vaultFlowQueries.insertWarningIfAbsent(
            id = Id.uuidv7(ctx.nowMs).value,
            kind = WARN_GUARDIAN,
            scope = c.id.name,
            severity = inc.severity,
            message_code = "guardian_escalated:${(current as? CheckResult.Fail)?.errClass ?: fail.errClass}",
            created_at = ctx.nowMs,
        )
        return current to null
    }

    private suspend fun closeIfOpen(db: VaultFlowDatabase, c: GuardedComponent, now: Long, reason: String) {
        val inc = db.guardianQueries.selectOpenIncidentForComponent(c.id.name).executeAsOneOrNull() ?: return
        val tried = decodeTried(inc.tried) + reason
        db.guardianQueries.updateIncidentProgress(step = inc.step, tried = encodeTried(tried), status = inc.status, severity = inc.severity, id = inc.id)
        close(db, c, inc.id, now)
    }

    private suspend fun close(db: VaultFlowDatabase, c: GuardedComponent, incidentId: String, now: Long) {
        db.guardianQueries.closeIncident(closed = now, id = incidentId)
        db.vaultFlowQueries.resolveWarningByKindAndScope(now, WARN_GUARDIAN, c.id.name)
        try {
            c.onRecovered?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Leaving degraded mode is best effort; the next cycle re-checks.
        }
    }

    private fun writeHeartbeat(db: VaultFlowDatabase, id: ComponentId, r: CheckResult, now: Long) {
        val g = db.guardianQueries
        when (r) {
            is CheckResult.Ok -> g.upsertHealthOk(id.name, now, metricsJson(r.metrics))
            is CheckResult.Skipped -> g.upsertHealthOk(id.name, now, metricsJson(mapOf("skipped" to r.reason)))
            is CheckResult.Fail -> g.upsertHealthErr(id.name, r.errClass, metricsJson(r.metrics), now)
        }
    }

    private fun dueSince(g: GuardianQueries, key: String, now: Long, every: Long): Boolean {
        val last = g.selectGuardianState(key).executeAsOneOrNull()?.value_?.toLongOrNull() ?: return true
        return now - last >= every
    }

    /** Sandbox journeys as a component: failures heal by re-running in a fresh sandbox, then escalate. */
    private fun probesComponent(runner: ProbeRunner): GuardedComponent = GuardedComponent(
        id = ComponentId.PROBES,
        check = { ctx ->
            if (ctx.probes || lastProbes.isEmpty()) lastProbes = runner.runJourneys()
            val failed = lastProbes.firstOrNull { it.status == ProbeStatus.FAIL }
            if (failed == null) CheckResult.Ok(lastProbes.associate { it.name to it.status.name })
            else CheckResult.Fail("probe_failed:${failed.name}", failed.code)
        },
        playbook = listOf(
            Rung(RungKind.RETRY, "rerun_probes_fresh_sandbox") {
                lastProbes = runner.runJourneys()
                RungOutcome.Done
            },
        ),
    )

    private fun lightOf(r: CheckResult, suspect: Boolean, symptom: Boolean): HealthLight = when {
        r is CheckResult.Fail && symptom -> HealthLight.YELLOW
        r is CheckResult.Fail -> HealthLight.RED
        r is CheckResult.Skipped -> HealthLight.GREY
        suspect -> HealthLight.YELLOW
        else -> HealthLight.GREEN
    }

    private fun ComponentReport.toUi(): ComponentHealthUi = ComponentHealthUi(
        id = id.name,
        label = id.label,
        light = light.name,
        detail = when (val r = result) {
            is CheckResult.Ok -> if (healedBy != null) "healed by $healedBy" else r.metrics.entries.joinToString(" ") { "${it.key}=${it.value}" }.ifEmpty { "ok" }
            is CheckResult.Fail -> r.errClass + r.metrics.entries.joinToString("") { " ${it.key}=${it.value}" }
            is CheckResult.Skipped -> "off: ${r.reason}"
        },
        suspect = suspect,
        rootCause = rootCause?.label,
    )

    private fun Local_incidents.toUi(): IncidentUi = IncidentUi(
        id = id,
        componentId = component,
        component = runCatching { ComponentId.valueOf(component).label }.getOrDefault(component),
        status = status,
        tried = decodeTried(tried),
        openedAtMs = opened,
        fingerprint = fingerprint,
    )

    companion object {
        const val WARN_GUARDIAN = "guardian"
        const val STATUS_OPEN = "open"
        const val STATUS_DEGRADED = "degraded"
        const val STATUS_ESCALATED = "escalated"
        private const val KEY_LAST_DEEP = "last_deep_at"
        private const val KEY_LAST_PROBES = "last_probes_at"

        private val triedSerializer = ListSerializer(String.serializer())

        fun decodeTried(text: String?): List<String> =
            if (text.isNullOrBlank()) emptyList() else runCatching { EventCodec.json.decodeFromString(triedSerializer, text) }.getOrDefault(emptyList())

        fun encodeTried(list: List<String>): String = EventCodec.json.encodeToString(triedSerializer, list)

        fun metricsJson(m: Map<String, String>): String = JsonObject(m.mapValues { JsonPrimitive(it.value) }).toString()

        private fun severityOf(id: ComponentId): String = when (id) {
            ComponentId.EVENT_STORE, ComponentId.PROJECTIONS, ComponentId.REMINDERS, ComponentId.CAPTURE_QUEUE -> "error"
            else -> "warn"
        }
    }
}
