package com.vaultflow.shared.guardian

import com.vaultflow.shared.store.VaultFlowDatabase
import org.kotlincrypto.hash.sha2.SHA256

/**
 * H2 Guardian (ARCHITECTURE §14) data model. Everything Guardian records is device-local
 * (`local_health`, `local_incidents`, `local_warnings`) and carries IDs / codes / counts only, never content.
 */
enum class ComponentId(val label: String) {
    EVENT_STORE("Event store"),
    PROJECTIONS("Projections + search index"),
    CAPTURE_QUEUE("Capture queue"),
    APPROVALS("Approval queue"),
    REMINDERS("Reminders"),
    DESK_SCHEDULER("Desk reminder timers"),
    WORK_SENSOR("Work sensor"),
    CHAT_MODEL("Local chat model"),
    EMBEDDER("Embedder"),
    SYNC("Sync"),
    PROBES("Sandbox probes"),
}

/** ARCHITECTURE §21 `guardian:` + H2 SLAs. All durations in ms. */
data class GuardianConfig(
    val loopMs: Long = 5L * MINUTE,
    val probeEveryMs: Long = 60L * MINUTE,
    val deepEveryMs: Long = 7L * DAY,
    val chainTailN: Int = 200,
    val quarantineMaxAgeMs: Long = DAY,
    val hlcAheadToleranceMs: Long = DAY,
    val safeModeAfterFailedStarts: Int = 2,
    /** A component whose last OK heartbeat is older than this is "suspect" (stale light). */
    val slaMs: Map<ComponentId, Long> = mapOf(
        ComponentId.EVENT_STORE to 15L * MINUTE,
        ComponentId.PROJECTIONS to 15L * MINUTE,
        ComponentId.CAPTURE_QUEUE to 15L * MINUTE,
        ComponentId.APPROVALS to 15L * MINUTE,
        ComponentId.REMINDERS to 15L * MINUTE,
        ComponentId.DESK_SCHEDULER to 15L * MINUTE,
        ComponentId.WORK_SENSOR to 3L * MINUTE,
        ComponentId.CHAT_MODEL to 15L * MINUTE,
        ComponentId.EMBEDDER to 15L * MINUTE,
        ComponentId.SYNC to DAY,
        ComponentId.PROBES to 2L * 60L * MINUTE,
    ),
    /** Component dependency graph: a failure is reported against its root cause, not every symptom. */
    val dependsOn: Map<ComponentId, Set<ComponentId>> = mapOf(
        ComponentId.PROJECTIONS to setOf(ComponentId.EVENT_STORE),
        ComponentId.CAPTURE_QUEUE to setOf(ComponentId.EVENT_STORE),
        ComponentId.APPROVALS to setOf(ComponentId.EVENT_STORE),
        ComponentId.REMINDERS to setOf(ComponentId.EVENT_STORE, ComponentId.PROJECTIONS),
        ComponentId.DESK_SCHEDULER to setOf(ComponentId.REMINDERS),
        ComponentId.WORK_SENSOR to setOf(ComponentId.EVENT_STORE),
        ComponentId.SYNC to setOf(ComponentId.EVENT_STORE),
    ),
) {
    /** Every transitive dependency of [c]. */
    fun ancestors(c: ComponentId): Set<ComponentId> {
        val out = mutableSetOf<ComponentId>()
        val stack = ArrayDeque(dependsOn[c].orEmpty())
        while (stack.isNotEmpty()) {
            val d = stack.removeLast()
            if (out.add(d)) stack.addAll(dependsOn[d].orEmpty())
        }
        return out
    }

    /** Dependencies first (stable: enum order among peers). */
    fun topoOrder(ids: Collection<ComponentId>): List<ComponentId> =
        ids.sortedWith(compareBy<ComponentId> { ancestors(it).size }.thenBy { it.ordinal })

    companion object {
        const val MINUTE: Long = 60_000L
        const val DAY: Long = 24L * 60L * MINUTE
    }
}

sealed interface CheckResult {
    data class Ok(val metrics: Map<String, String> = emptyMap()) : CheckResult

    /** [errClass] is a short code (`fts_count_mismatch`); [topFrame] the failing check / throw site. */
    data class Fail(val errClass: String, val topFrame: String = "", val metrics: Map<String, String> = emptyMap()) : CheckResult

    /** Not applicable right now (e.g. chat model switched off by the owner, sync not wired). Not an incident. */
    data class Skipped(val reason: String) : CheckResult
}

/** What one heal rung did. After [Done] the component is re-checked; the ladder stops once it passes. */
sealed interface RungOutcome {
    data object Done : RungOutcome

    data class Failed(val code: String) : RungOutcome

    /** The rung exists in the ladder but cannot run here (e.g. restore before 9b's backup is merged). */
    data class NotAvailable(val code: String) : RungOutcome
}

enum class RungKind { RETRY, RESTART, REBUILD, DEGRADE, RESTORE }

/** One explicit playbook step. [action] receives the failure that is being healed. */
class Rung(
    val kind: RungKind,
    val label: String,
    val action: suspend (CheckResult.Fail) -> RungOutcome,
)

/** Context of one Guardian cycle, passed to every check. */
data class CheckContext(
    val nowMs: Long,
    val cycle: Long,
    /** Weekly / manual deep check: full sandbox `rebuildProjections()` comparison. */
    val deep: Boolean,
    /** Sandbox journeys are due (or were requested). */
    val probes: Boolean,
)

/**
 * A component under Guardian: a cheap check plus an explicit playbook (no reflection). The ladder is
 * always `retry → restart → rebuild derived → degrade → restore` filtered to the rungs listed here,
 * then escalate with a card.
 */
class GuardedComponent(
    val id: ComponentId,
    val check: suspend (CheckContext) -> CheckResult,
    val playbook: List<Rung> = emptyList(),
    /** Called when an open incident closes (e.g. leave degraded mode). */
    val onRecovered: (suspend () -> Unit)? = null,
)

/** fingerprint = hash(component, errClass, topFrame) (§14 step 4). 16 hex chars, no content. */
object Fingerprint {
    fun of(component: ComponentId, errClass: String, topFrame: String): String =
        hex(SHA256().digest("${component.name}|$errClass|$topFrame".encodeToByteArray())).take(16)

    /** Top frame of a throwable as `Type@file:line`-ish code (never the message, which may carry content). */
    fun topFrame(t: Throwable): String {
        val first = t.stackTraceToString().lineSequence().map { it.trim() }.firstOrNull { it.startsWith("at ") }
        return "${t::class.simpleName ?: "Throwable"}@${first?.removePrefix("at ")?.take(120) ?: "?"}"
    }

    fun hex(b: ByteArray): String = buildString(b.size * 2) {
        for (x in b) {
            val i = x.toInt() and 0xFF
            append("0123456789abcdef"[i ushr 4]).append("0123456789abcdef"[i and 0x0F])
        }
    }
}

enum class HealthLight { GREEN, YELLOW, RED, GREY }

data class ComponentReport(
    val id: ComponentId,
    val result: CheckResult,
    val light: HealthLight,
    /** Last OK heartbeat older than the SLA before this cycle. */
    val suspect: Boolean = false,
    /** Set when this failure is a symptom of a failing dependency. */
    val rootCause: ComponentId? = null,
    val healedBy: String? = null,
)

data class GuardianReport(
    val trigger: String,
    val startedAtMs: Long,
    val durationMs: Long,
    val components: List<ComponentReport>,
    val probes: List<ProbeOutcome>,
    val openIncidents: Int,
    val deep: Boolean,
)

/** A sandbox DB that is never the live vault. [close] releases it (in-memory: freed). */
class SandboxDb(val db: VaultFlowDatabase, val close: () -> Unit)

enum class ProbeStatus { PASS, FAIL, SKIP }

data class ProbeOutcome(val name: String, val status: ProbeStatus, val code: String, val ms: Long)

/** Mutual watchdog (§14): phone ⇄ Desk heartbeat via sync. Stub only until sync runs from an app (PARTIAL). */
interface PeerWatchdog {
    /** Last heartbeat seen from the paired peer, or null when no peer / sync is not wired. */
    suspend fun lastPeerHeartbeatMs(): Long?
}

object NoPeerWatchdog : PeerWatchdog {
    override suspend fun lastPeerHeartbeatMs(): Long? = null
}

/** Pure safe-mode rule (§14 / §21 `safe_mode_after_failed_starts: 2`). */
object SafeModeRule {
    /** [failedStarts] = consecutive launches that never reached a clean start. */
    fun shouldEnterSafeMode(failedStarts: Int, threshold: Int = 2): Boolean = failedStarts >= threshold
}
