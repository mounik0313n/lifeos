package com.vaultflow.shared.engines

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RecordSignalCommand
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.jsonObject
import org.kotlincrypto.hash.sha2.SHA256

/**
 * OS boundary for the Desk work sensor (ARCHITECTURE §17). The Windows implementation lives in
 * `desk` (JNA: GetForegroundWindow / GetWindowText / process image name / GetLastInputInfo);
 * tests use a fake. Returns null when no foreground window can be read (locked screen, no window).
 */
interface ForegroundWindowProbe {
    fun sample(): ForegroundSample?
}

/** One raw OS reading. [app] = process image name without `.exe`, lower-case (e.g. `chrome`). */
data class ForegroundSample(
    val app: String,
    val title: String,
    val idleMs: Long,
)

data class WorkSensorConfig(
    val sampleIntervalSec: Int = 30,
    val bucketMinutes: Int = 5,
    val idleThresholdSec: Int = 120,
    /** Apps whose window titles are SHA-256 hashed before storage. Owner default: empty. */
    val privateApps: Set<String> = emptySet(),
    val ttlDays: Int = 14,
) {
    val bucketMs: Long get() = bucketMinutes * 60_000L
}

/** One sensor reading after repo matching; [repo]/[branch] come from the configured repo roots. */
data class WindowSample(
    val atMs: Long,
    val app: String,
    val windowTitle: String,
    val idleSec: Int = 0,
    val repo: String? = null,
    val branch: String? = null,
)

/**
 * One (app, title-or-hash, repo) slice of one bucket. Exactly one of [title] / [titleHash] is set.
 * Built either from live samples (not yet recorded) or from a projected `signals` row.
 */
data class WorkActivity(
    val bucketStartMs: Long,
    val app: String,
    val title: String?,
    val titleHash: String?,
    val repo: String?,
    val branch: String?,
    val seconds: Int,
) {
    val isPrivate: Boolean get() = titleHash != null

    fun toData(): WorkActivityData = WorkActivityData(
        app = app,
        title = title,
        titleHash = titleHash,
        repo = repo,
        branch = branch,
        seconds = seconds,
        minutes = seconds / 60.0,
    )

    companion object {
        fun fromData(bucketStartMs: Long, d: WorkActivityData): WorkActivity =
            WorkActivity(bucketStartMs, d.app, d.title, d.titleHash, d.repo, d.branch, d.seconds)
    }
}

/** Pure bucketing helpers (no clock, no I/O). */
object WorkBucketing {
    /** The `signal.recorded` command for one closed bucket slice (the WorkSensor's only write; also used by Desk selftests). */
    fun recordCommand(a: WorkActivity, bucketMs: Long, ttlMs: Long): RecordSignalCommand = RecordSignalCommand(
        signalId = Id.uuidv7(a.bucketStartMs),
        source = SignalRecordedPayload.SOURCE_DESK_WORK_SENSOR,
        kind = SignalRecordedPayload.KIND_WORK_ACTIVITY,
        at = a.bucketStartMs,
        data = EventCodec.json.encodeToJsonElement(WorkActivityData.serializer(), a.toData()).jsonObject,
        ttlUntil = a.bucketStartMs + bucketMs + ttlMs,
    )

    fun normalizeApp(raw: String): String =
        raw.trim().substringAfterLast('\\').substringAfterLast('/').lowercase().removeSuffix(".exe")

    fun bucketStart(atMs: Long, bucketMs: Long): Long = atMs - atMs.mod(bucketMs)

    fun isPrivate(app: String, privateApps: Set<String>): Boolean {
        val a = normalizeApp(app)
        return privateApps.any { normalizeApp(it) == a }
    }

    /** `title` for normal apps, `(null, sha256(title))` for private apps. */
    fun sanitize(app: String, title: String, privateApps: Set<String>): Pair<String?, String?> =
        if (isPrivate(app, privateApps)) null to sha256Hex(title) else title to null

    /**
     * Aggregates samples into per-bucket activities. Idle samples (idle ≥ threshold) count as no
     * activity. Each active sample contributes `sampleIntervalSec` seconds.
     * Group key = (bucket, app, title-or-hash, repo); output is sorted deterministically.
     */
    fun aggregate(samples: List<WindowSample>, config: WorkSensorConfig): List<WorkActivity> {
        val active = samples.filter { it.idleSec < config.idleThresholdSec }
        data class Key(val bucket: Long, val app: String, val title: String?, val hash: String?, val repo: String?, val branch: String?)
        val groups = LinkedHashMap<Key, Int>()
        for (s in active) {
            val app = normalizeApp(s.app)
            val (title, hash) = sanitize(app, s.windowTitle, config.privateApps)
            // Repo is derived from the title, so private apps never carry it either.
            val repo = if (hash != null) null else s.repo
            val branch = if (hash != null) null else s.branch
            val key = Key(bucketStart(s.atMs, config.bucketMs), app, title, hash, repo, branch)
            groups[key] = (groups[key] ?: 0) + config.sampleIntervalSec
        }
        return groups.map { (k, secs) -> WorkActivity(k.bucket, k.app, k.title, k.hash, k.repo, k.branch, secs) }
            .sortedWith(compareBy<WorkActivity>({ it.bucketStartMs }, { it.app }, { it.repo ?: "" }, { it.title ?: it.titleHash ?: "" }))
    }

    fun sha256Hex(text: String): String {
        val digest = SHA256().digest(text.encodeToByteArray())
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }
    }
}

/**
 * Stateful Desk work sensor (ARCHITECTURE §17): holds the open 5-minute bucket and, when a bucket
 * closes, records one `signal.recorded` (`work.activity`) event per activity via
 * [EventStore.append]. Titles of private apps are hashed before the command is even built.
 */
class WorkSensor(
    private val eventStore: EventStore,
    config: WorkSensorConfig = WorkSensorConfig(),
) {
    private val mutex = Mutex()
    private var openBucketStart: Long? = null
    private val open = mutableListOf<WindowSample>()

    var config: WorkSensorConfig = config
        private set

    suspend fun updateConfig(newConfig: WorkSensorConfig) = mutex.withLock { config = newConfig }

    /** Adds one sample; closes (records) the previous bucket first if the sample is in a new one. */
    suspend fun onSample(sample: WindowSample): List<WorkActivity> = mutex.withLock {
        val start = WorkBucketing.bucketStart(sample.atMs, config.bucketMs)
        val flushed = if (openBucketStart != null && openBucketStart != start) closeLocked() else emptyList()
        openBucketStart = start
        open += sample
        flushed
    }

    /** Records the open bucket if [nowMs] is already past it (called when no sample is available). */
    suspend fun closeIfStale(nowMs: Long): List<WorkActivity> = mutex.withLock {
        val start = openBucketStart ?: return@withLock emptyList()
        if (WorkBucketing.bucketStart(nowMs, config.bucketMs) != start) closeLocked() else emptyList()
    }

    /** Records whatever is in the open bucket (app shutdown). */
    suspend fun flush(): List<WorkActivity> = mutex.withLock { closeLocked() }

    /** Activities of the open (not yet recorded) bucket, for live timeline/drift views. */
    suspend fun openActivities(): List<WorkActivity> = mutex.withLock {
        WorkBucketing.aggregate(open.toList(), config)
    }

    private suspend fun closeLocked(): List<WorkActivity> {
        val acts = WorkBucketing.aggregate(open.toList(), config)
        open.clear()
        openBucketStart = null
        if (acts.isEmpty()) return acts
        val ttlMs = config.ttlDays * 86_400_000L
        val commands = acts.map { a -> WorkBucketing.recordCommand(a, config.bucketMs, ttlMs) }
        eventStore.append(commands, actor = Actor.SYSTEM)
        return acts
    }
}
