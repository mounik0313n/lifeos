package com.vaultflow.shared.sync

import kotlin.random.Random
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

/** What the rest of the app (UI writes, Night Mind) uses to drive sync. */
interface SyncTrigger {
    /** A local event was appended at [nowMs]: sync with every reachable peer [SyncScheduleConfig.debounceAfterWriteSec] later. */
    fun onLocalWrite(nowMs: Long)

    /** Sync every reachable paired peer now (waits for an in-flight session instead of overlapping it). */
    suspend fun syncNow(reason: String): SyncNowReport
}

/** The peer answered BUSY: a session between us is already in flight (it will cover both directions). */
class SyncPeerBusyException : Exception("peer busy")

/**
 * A paired peer the coordinator may dial. [lanHint] = "ip:port"; empty (a phone) = it dials us.
 * [fallbacks] = tailnet hint / manual laptop address ("host:port"), tried after the LAN (owner decision
 * 2026-12-26): a peer with only fallbacks is still dialable, so the 15-min / write triggers also fire
 * when the devices are not on the same LAN.
 */
data class SyncPeerTarget(val node: String, val lanHint: String, val fallbacks: List<String> = emptyList()) {
    val dialable: Boolean get() = lanHint.isNotBlank() || fallbacks.isNotEmpty()
}

data class SyncRoundStats(val sent: Int, val received: Int, val heldByUs: Int, val heldByPeer: Int)

/** One HELLO/PUSH/ACK exchange with a peer over some transport (TCP on Desk, LINK pipe on phone later). */
interface SyncPeerConnector {
    suspend fun syncOnce(peer: SyncPeerTarget): SyncRoundStats
}

/** Result of one sync session (one or more rounds) with one peer. Counts only; never content. */
data class SyncSessionRecord(
    val peer: String,
    val reason: String,
    val startedAtMs: Long,
    val durationMs: Long,
    val rounds: Int,
    val sent: Int,
    val received: Int,
    val heldByUs: Int,
    val heldByPeer: Int,
    val ok: Boolean,
    val error: String?,
)

data class SyncNowReport(val reason: String, val sessions: List<SyncSessionRecord>, val note: String? = null) {
    val ok: Boolean get() = note == null && sessions.all { it.ok }

    companion object {
        fun disabled(reason: String) = SyncNowReport(reason, emptyList(), note = "sync_disabled")
    }
}

data class PeerSyncState(
    val node: String,
    val lastAttemptAtMs: Long? = null,
    val lastOkAtMs: Long? = null,
    val failures: Int = 0,
    val retryAtMs: Long? = null,
    val coveredWriteAtMs: Long = 0L,
    val inFlight: Boolean = false,
    val last: SyncSessionRecord? = null,
)

/**
 * Per-peer session locks shared by the dialing side ([SyncCoordinator], waits) and the serving side
 * (listener, `tryLock` and refuse when busy), so there is never more than one session per peer and
 * unpairing can wait for an in-flight session.
 */
class SyncPeerLocks {
    private val guard = Mutex()
    private val locks = HashMap<String, Mutex>()

    suspend fun forPeer(node: String): Mutex = guard.withLock { locks.getOrPut(node) { Mutex() } }
}

/** Exponential backoff after failures: 30 s, 60 s, 120 s ... capped at 15 min, plus 0-25% jitter. */
class SyncBackoff(
    private val baseMs: Long = 30_000L,
    private val maxMs: Long = 15 * 60_000L,
    private val jitter: () -> Double = { Random.nextDouble() },
) {
    fun delayMs(failures: Int): Long {
        val shift = (failures - 1).coerceIn(0, 20)
        val raw = (baseMs shl shift).coerceAtMost(maxMs)
        return raw + (raw * 0.25 * jitter().coerceIn(0.0, 1.0)).toLong()
    }
}

/**
 * Sync triggers (ARCHITECTURE §9): every [SyncScheduleConfig.intervalMinutes] (15 min) per peer, after
 * any local write (debounced [SyncScheduleConfig.debounceAfterWriteSec] = 5 s), on [syncNow] (Night Mind
 * night start, "Sync now"), with backoff after failures and at most one session per peer.
 *
 * Time-driven work happens only in [tick] (production: [launchIn] calls it every second with the real
 * clock; tests call it with a fake clock), so the trigger logic is deterministic and testable.
 */
class SyncCoordinator(
    private val peers: suspend () -> List<SyncPeerTarget>,
    private val connector: SyncPeerConnector,
    private val locks: SyncPeerLocks,
    private val clockNowMs: () -> Long,
    private val config: SyncScheduleConfig = SyncScheduleConfig(),
    private val backoff: SyncBackoff = SyncBackoff(),
    private val onSession: (SyncSessionRecord) -> Unit = {},
) : SyncTrigger {
    private val stateMutex = Mutex()
    private val lastLocalWriteAt = MutableStateFlow(0L)
    private val _status = MutableStateFlow<Map<String, PeerSyncState>>(emptyMap())
    val status: StateFlow<Map<String, PeerSyncState>> = _status.asStateFlow()

    private val intervalMs get() = config.intervalMinutes * 60_000L
    private val debounceMs get() = config.debounceAfterWriteSec * 1_000L

    override fun onLocalWrite(nowMs: Long) {
        lastLocalWriteAt.update { maxOf(it, nowMs) }
    }

    /** Runs every due peer session (skipping peers already in a session). Returns what ran. */
    suspend fun tick(nowMs: Long = clockNowMs()): List<SyncSessionRecord> {
        val targets = dialable()
        prune(targets)
        val out = mutableListOf<SyncSessionRecord>()
        for (t in targets) {
            val reason = dueReason(t.node, nowMs) ?: continue
            out += lockedSession(t, reason, nowMs, wait = false) ?: continue
        }
        return out
    }

    override suspend fun syncNow(reason: String): SyncNowReport {
        val targets = dialable()
        prune(targets)
        if (targets.isEmpty()) return SyncNowReport(reason, emptyList(), note = "no_dialable_peers")
        val sessions = targets.map { t -> checkNotNull(lockedSession(t, reason, clockNowMs(), wait = true)) }
        return SyncNowReport(reason, sessions)
    }

    /**
     * Runs one session holding the peer lock. If the peer answers BUSY (it is in a session with us),
     * releases the lock, waits [BUSY_RETRY_MS] and retries, so the peer's own session can be served.
     * Returns null only when [wait] is false and the lock is taken.
     */
    private suspend fun lockedSession(t: SyncPeerTarget, reason: String, nowMs: Long, wait: Boolean): SyncSessionRecord? {
        val lock = locks.forPeer(t.node)
        repeat(BUSY_RETRIES) { attempt ->
            if (wait) lock.lock() else if (!lock.tryLock()) return null
            val r = try {
                runSession(t, reason, nowMs, lastTry = attempt == BUSY_RETRIES - 1)
            } finally {
                lock.unlock()
            }
            if (r != null) return r
            delay(BUSY_RETRY_MS)
        }
        error("unreachable")
    }

    fun launchIn(scope: CoroutineScope, periodMs: Long = 1_000L): Job = scope.launch {
        while (isActive) {
            try {
                tick()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A peer list / DB hiccup must never kill the trigger loop; next tick retries.
            }
            delay(periodMs)
        }
    }

    private suspend fun dialable(): List<SyncPeerTarget> = peers().filter { it.dialable }

    private suspend fun prune(targets: List<SyncPeerTarget>) = stateMutex.withLock {
        val keep = targets.map { it.node }.toSet()
        if (_status.value.keys.any { it !in keep }) _status.update { m -> m.filterKeys { it in keep } }
    }

    private suspend fun dueReason(node: String, nowMs: Long): String? = stateMutex.withLock {
        val st = _status.value[node] ?: PeerSyncState(node)
        val retryAt = st.retryAtMs
        if (st.failures > 0 && retryAt != null) {
            return@withLock if (nowMs >= retryAt) REASON_RETRY else null
        }
        val write = lastLocalWriteAt.value
        when {
            st.lastAttemptAtMs == null -> REASON_START
            write > st.coveredWriteAtMs && nowMs - write >= debounceMs -> REASON_WRITE
            nowMs - st.lastAttemptAtMs >= intervalMs -> REASON_INTERVAL
            else -> null
        }
    }

    /** [nowMs] = the trigger's time (tick / syncNow); duration is measured on [clockNowMs]. */
    private suspend fun runSession(target: SyncPeerTarget, reason: String, nowMs: Long, lastTry: Boolean): SyncSessionRecord? {
        val startedAt = nowMs
        val clockStart = clockNowMs()
        val writeSnapshot = lastLocalWriteAt.value
        setState(target.node) { it.copy(inFlight = true, lastAttemptAtMs = startedAt) }
        var rounds = 0
        var sent = 0
        var received = 0
        var heldByUs = 0
        var heldByPeer = 0
        var error: String? = null
        try {
            while (rounds < MAX_ROUNDS) {
                val s = connector.syncOnce(target)
                rounds++
                sent += s.sent
                received += s.received
                heldByUs += s.heldByUs
                heldByPeer += s.heldByPeer
                val more = s.sent >= SyncSession.MAX_BATCH_SIZE || s.received >= SyncSession.MAX_BATCH_SIZE
                if (!more) break
            }
        } catch (e: CancellationException) {
            setState(target.node) { it.copy(inFlight = false) }
            throw e
        } catch (e: SyncPeerBusyException) {
            setState(target.node) { it.copy(inFlight = false) }
            if (!lastTry) return null // not a failure: the peer is syncing with us right now
            error = safeError(e)
        } catch (e: Exception) {
            error = safeError(e)
        }
        val end = startedAt + (clockNowMs() - clockStart).coerceAtLeast(0L)
        val record = SyncSessionRecord(
            peer = target.node, reason = reason, startedAtMs = startedAt, durationMs = end - startedAt,
            rounds = rounds, sent = sent, received = received, heldByUs = heldByUs, heldByPeer = heldByPeer,
            ok = error == null, error = error,
        )
        setState(target.node) { st ->
            if (error == null) {
                st.copy(
                    inFlight = false, lastOkAtMs = end, failures = 0, retryAtMs = null,
                    coveredWriteAtMs = maxOf(st.coveredWriteAtMs, writeSnapshot), last = record,
                )
            } else {
                val failures = st.failures + 1
                st.copy(inFlight = false, failures = failures, retryAtMs = end + backoff.delayMs(failures), last = record)
            }
        }
        runCatching { onSession(record) }
        return record
    }

    private suspend fun setState(node: String, f: (PeerSyncState) -> PeerSyncState) = stateMutex.withLock {
        _status.update { m -> m + (node to f(m[node] ?: PeerSyncState(node))) }
    }

    companion object {
        const val MAX_ROUNDS = 20
        const val BUSY_RETRIES = 20
        const val BUSY_RETRY_MS = 500L
        const val REASON_START = "start"
        const val REASON_WRITE = "write"
        const val REASON_INTERVAL = "interval"
        const val REASON_RETRY = "retry"

        /** Exception class + message, truncated. Our transport messages never contain payload content. */
        fun safeError(e: Throwable): String =
            ("${e::class.simpleName}: ${e.message ?: ""}").take(160)
    }
}
