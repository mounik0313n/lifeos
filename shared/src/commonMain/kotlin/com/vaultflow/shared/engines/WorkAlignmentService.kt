package com.vaultflow.shared.engines

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RecordSignalCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.json.jsonObject

/** Bottom-lane colour of the Work timeline. */
enum class LaneKind { ON_PLAN, OTHER_WORK, OFF_PLAN }

/** A run of buckets with the same lane kind + label (label = task title for work, app name otherwise). */
data class ActivitySegment(val startMs: Long, val endMs: Long, val kind: LaneKind, val label: String, val seconds: Int)

/** One plan block (top lane) with how much of the recorded time during it belonged to its task. */
data class BlockLane(
    val blockId: String,
    val itemId: String?,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val activeSeconds: Int,
    val alignedSeconds: Int,
    val done: Boolean,
)

/** "Where time went": seconds matched to a task (or a project when [itemId] is null) vs planned seconds. */
data class TaskTime(val itemId: String?, val projectId: String?, val title: String, val seconds: Int, val plannedSeconds: Int)

data class AppTime(val app: String, val seconds: Int)

/**
 * One labelable row: consecutive buckets of the same app + window (+ repo). [title] is null for private apps
 * (never shown); the UI hides normal titles by default too.
 */
data class WorkSession(
    val key: String,
    val startMs: Long,
    val endMs: Long,
    val app: String,
    val repo: String?,
    val title: String?,
    val titleHash: String?,
    val seconds: Int,
    val match: BucketMatch,
    val matchedTitle: String?,
    val labeled: Boolean,
) {
    val isPrivate: Boolean get() = titleHash != null
}

enum class NowKind { IDLE, NO_BLOCK, IN_SYNC, OTHER_TASK, DRIFTING }

/** Live status: "In sync with X", "Drifting: 14 min in brave during X", … */
data class NowStatus(val kind: NowKind, val blockTitle: String? = null, val app: String? = null, val minutes: Int = 0, val otherTitle: String? = null)

/** Everything the Work screen and the overnight review need for one IST day. */
data class DayAlignment(
    val day: String,
    /** Share of recorded time inside plan blocks that belonged to the block's task (null = nothing recorded then). */
    val alignedPct: Int?,
    val plannedActiveSeconds: Int,
    val alignedSeconds: Int,
    /** Time matched to any task / project. */
    val focusSeconds: Int,
    /** Recorded time not matched to any task (unrelated or "not work"). */
    val offPlanSeconds: Int,
    val activeSeconds: Int,
    val perTask: List<TaskTime>,
    val topOffPlanApps: List<AppTime>,
    val blocks: List<BlockLane>,
    val segments: List<ActivitySegment>,
    val sessions: List<WorkSession>,
    val now: NowStatus,
    /** Label chips: today's planned tasks first, then other open tasks. */
    val tasks: List<AlignTask>,
    val learnedExamples: Int,
    val labelCount: Int,
    /** The one-tap question for the biggest unmatched session ("Was this for X? Yes / Not work"), or null. */
    val ask: WorkAsk? = null,
) {
    val hasData: Boolean get() = activeSeconds > 0 || blocks.isNotEmpty()

    companion object {
        fun empty(day: String) = DayAlignment(day, null, 0, 0, 0, 0, 0, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), NowStatus(NowKind.IDLE), emptyList(), 0, 0)
    }
}

/**
 * One-tap cold-start question (lane skills-work-real): the biggest unlabeled, unmatched session of the day and the
 * task it most likely was (best score under the match threshold, else the plan block it ran in). The answer is the
 * ordinary `work.label` event, so it teaches the model like any other label. Shown on the screen only, never as a
 * notification (no nudge budget used).
 */
data class WorkAsk(val session: WorkSession, val itemId: String, val taskTitle: String)

/** Read-only contract for other lanes (overnight review): one day's plan-vs-laptop alignment. */
fun interface DayAlignmentSource {
    fun forDay(day: String): DayAlignment
}

/** Pure day computation (no clock, no I/O). */
object DayAlignmentCalc {
    const val NOW_WINDOW_MIN = 15
    const val DRIFT_MIN_SEC = 5 * 60
    const val ASK_MIN_SEC = 10 * 60

    fun compute(
        day: String,
        nowMs: Long,
        bucketMs: Long,
        blocks: List<CurrentBlock>,
        doneBlockIds: Set<String>,
        tasks: List<AlignTask>,
        activities: List<WorkActivity>,
        model: AlignmentModel,
        labels: List<WorkLabel>,
    ): DayAlignment {
        val idf = AlignmentClassifier.idf(tasks)
        val skills = AlignmentClassifier.taskSkills(tasks)
        val byId = tasks.associateBy { it.id }
        val plannedIds = blocks.mapNotNull { it.itemId }.toSet()
        fun blockAt(ms: Long) = blocks.firstOrNull { ms >= it.startAtMs && ms < it.endAtMs }
        val acts = activities.sortedWith(compareBy({ it.bucketStartMs }, { it.app }, { it.title ?: it.titleHash ?: "" }))
        val matches = acts.map { a -> a to AlignmentClassifier.classify(a, tasks, model, labels, idf, blockAt(a.bucketStartMs + bucketMs / 2), skills) }
        fun titleOf(m: BucketMatch): String? = m.itemId?.let { byId[it]?.title }
            ?: m.projectId?.let { p -> tasks.firstOrNull { it.projectId == p }?.projectTitle }

        // Plan lanes.
        val lanes = blocks.sortedBy { it.startAtMs }.map { b ->
            var active = 0
            var aligned = 0
            for ((a, m) in matches) {
                val s = overlapSeconds(a, bucketMs, b.startAtMs, b.endAtMs)
                if (s <= 0) continue
                active += s
                if (m.alignedWith(b)) aligned += s
            }
            BlockLane(b.blockId, b.itemId, b.title, b.startAtMs, b.endAtMs, active, aligned, b.blockId in doneBlockIds)
        }
        val plannedActive = lanes.sumOf { it.activeSeconds }
        val alignedSec = lanes.sumOf { it.alignedSeconds }
        val active = acts.sumOf { it.seconds }
        val focus = matches.filter { it.second.isWork }.sumOf { it.first.seconds }

        // Where time went.
        val perKey = LinkedHashMap<String, Int>()
        for ((a, m) in matches) if (m.isWork) {
            val k = m.itemId?.let { "i:$it" } ?: "p:${m.projectId}"
            perKey[k] = (perKey[k] ?: 0) + a.seconds
        }
        val plannedByItem = blocks.filter { it.itemId != null }.groupBy { it.itemId!! }
            .mapValues { (_, bs) -> bs.sumOf { ((it.endAtMs - it.startAtMs) / 1000).toInt() } }
        for (id in plannedByItem.keys) perKey.getOrPut("i:$id") { 0 }
        val perTask = perKey.map { (k, secs) ->
            if (k.startsWith("i:")) {
                val id = k.removePrefix("i:")
                val t = byId[id]
                TaskTime(id, t?.projectId, t?.title ?: blocks.firstOrNull { it.itemId == id }?.title ?: "Task", secs, plannedByItem[id] ?: 0)
            } else {
                val p = k.removePrefix("p:").takeIf { it != "null" }
                TaskTime(null, p, tasks.firstOrNull { it.projectId == p }?.projectTitle ?: "Other work", secs, 0)
            }
        }.sortedWith(compareByDescending<TaskTime> { it.seconds }.thenByDescending { it.plannedSeconds }.thenBy { it.title })

        val offApps = matches.filter { !it.second.isWork }.groupBy { WorkBucketing.normalizeApp(it.first.app) }
            .map { (app, v) -> AppTime(app, v.sumOf { it.first.seconds }) }
            .sortedWith(compareByDescending<AppTime> { it.seconds }.thenBy { it.app })
        val sessions = sessions(matches, bucketMs, labels, ::titleOf)
        val ask = askFor(sessions, acts, tasks, model, idf, skills, bucketMs, ::blockAt)

        return DayAlignment(
            day = day,
            alignedPct = if (plannedActive > 0) ((alignedSec * 100.0) / plannedActive + 0.5).toInt().coerceIn(0, 100) else null,
            plannedActiveSeconds = plannedActive,
            alignedSeconds = alignedSec,
            focusSeconds = focus,
            offPlanSeconds = active - focus,
            activeSeconds = active,
            perTask = perTask,
            topOffPlanApps = offApps.take(3),
            blocks = lanes,
            segments = segments(matches, bucketMs, plannedIds, ::blockAt, ::titleOf),
            sessions = sessions,
            now = nowStatus(nowMs, bucketMs, blockAt(nowMs), matches, ::titleOf),
            tasks = tasks,
            learnedExamples = model.examples,
            labelCount = model.labels,
            ask = ask,
        )
    }

    /** The biggest unlabeled unmatched session (≥ [ASK_MIN_SEC]) and its most likely task, or null. */
    private fun askFor(
        sessions: List<WorkSession>,
        acts: List<WorkActivity>,
        tasks: List<AlignTask>,
        model: AlignmentModel,
        idf: Map<String, Double>,
        skills: Map<String, Set<String>>,
        bucketMs: Long,
        blockAt: (Long) -> CurrentBlock?,
    ): WorkAsk? {
        if (tasks.isEmpty()) return null
        val s = sessions.filter { !it.labeled && it.match.status == MatchStatus.UNRELATED && it.seconds >= ASK_MIN_SEC }
            .sortedWith(compareByDescending<WorkSession> { it.seconds }.thenByDescending { it.startMs }.thenBy { it.key })
            .firstOrNull() ?: return null
        val key = AlignmentFeatures.titleKey(s.title, s.titleHash)
        val rep = acts.filter {
            WorkBucketing.normalizeApp(it.app) == s.app && it.repo == s.repo && AlignmentFeatures.titleKey(it.title, it.titleHash) == key &&
                it.bucketStartMs >= s.startMs && it.bucketStartMs < s.endMs
        }.maxWithOrNull(compareBy<WorkActivity> { it.seconds }.thenBy { -it.bucketStartMs }) ?: return null
        val block = blockAt(rep.bucketStartMs + bucketMs / 2)
        val (best, score, _) = AlignmentClassifier.rank(rep, tasks, model, idf, block, skills)
        val pick = best?.takeIf { score > 0.0 } ?: block?.itemId?.let { id -> tasks.firstOrNull { it.id == id } } ?: return null
        return WorkAsk(s, pick.id, pick.title)
    }

    /** Seconds of [a] inside [from, to), assuming its seconds are spread over its bucket. */
    fun overlapSeconds(a: WorkActivity, bucketMs: Long, from: Long, to: Long): Int {
        val o = minOf(a.bucketStartMs + bucketMs, to) - maxOf(a.bucketStartMs, from)
        return if (o <= 0) 0 else (a.seconds * o / bucketMs).toInt()
    }

    private fun segments(
        matches: List<Pair<WorkActivity, BucketMatch>>,
        bucketMs: Long,
        plannedIds: Set<String>,
        blockAt: (Long) -> CurrentBlock?,
        titleOf: (BucketMatch) -> String?,
    ): List<ActivitySegment> {
        data class Pick(val kind: LaneKind, val label: String, val seconds: Int)
        val perBucket = matches.groupBy { it.first.bucketStartMs }.entries.sortedBy { it.key }.map { (start, list) ->
            val block = blockAt(start + bucketMs / 2)
            val byKind = list.groupBy { (a, m) ->
                val kind = when {
                    !m.isWork -> LaneKind.OFF_PLAN
                    block != null -> if (m.alignedWith(block)) LaneKind.ON_PLAN else LaneKind.OTHER_WORK
                    m.itemId != null && m.itemId in plannedIds -> LaneKind.ON_PLAN
                    else -> LaneKind.OTHER_WORK
                }
                kind to (if (m.isWork) titleOf(m) ?: WorkBucketing.normalizeApp(a.app) else WorkBucketing.normalizeApp(a.app))
            }.map { (k, v) -> Pick(k.first, k.second, v.sumOf { it.first.seconds }) }
            start to byKind.sortedWith(compareByDescending<Pick> { it.seconds }.thenBy { it.kind.ordinal }.thenBy { it.label }).first().let { p ->
                Pick(p.kind, p.label, list.sumOf { it.first.seconds })
            }
        }
        val out = mutableListOf<ActivitySegment>()
        for ((start, p) in perBucket) {
            val last = out.lastOrNull()
            if (last != null && last.endMs == start && last.kind == p.kind && last.label == p.label) {
                out[out.lastIndex] = last.copy(endMs = start + bucketMs, seconds = last.seconds + p.seconds)
            } else {
                out += ActivitySegment(start, start + bucketMs, p.kind, p.label, p.seconds)
            }
        }
        return out
    }

    private fun sessions(
        matches: List<Pair<WorkActivity, BucketMatch>>,
        bucketMs: Long,
        labels: List<WorkLabel>,
        titleOf: (BucketMatch) -> String?,
    ): List<WorkSession> {
        data class Open(val first: WorkActivity, var lastStart: Long, val parts: MutableList<Pair<WorkActivity, BucketMatch>>)
        val done = mutableListOf<Open>()
        val open = LinkedHashMap<String, Open>()
        for ((a, m) in matches) {
            val app = WorkBucketing.normalizeApp(a.app)
            val k = "$app|${a.repo.orEmpty()}|${AlignmentFeatures.titleKey(a.title, a.titleHash)}"
            val o = open[k]
            if (o != null && a.bucketStartMs <= o.lastStart + bucketMs) {
                o.parts += a to m
                o.lastStart = a.bucketStartMs
            } else {
                if (o != null) done += o
                open[k] = Open(a, a.bucketStartMs, mutableListOf(a to m))
            }
        }
        done += open.values
        return done.map { o ->
            val main = o.parts.maxWithOrNull(compareBy<Pair<WorkActivity, BucketMatch>> { it.first.seconds }.thenBy { -it.first.bucketStartMs })!!.second
            val a = o.first
            WorkSession(
                key = "${o.first.bucketStartMs}|${WorkBucketing.normalizeApp(a.app)}|${a.repo.orEmpty()}|${AlignmentFeatures.titleKey(a.title, a.titleHash).take(48)}",
                startMs = o.first.bucketStartMs,
                endMs = o.lastStart + bucketMs,
                app = WorkBucketing.normalizeApp(a.app),
                repo = a.repo,
                title = if (a.isPrivate) null else a.title,
                titleHash = a.titleHash,
                seconds = o.parts.sumOf { it.first.seconds },
                match = main,
                matchedTitle = if (main.isWork) titleOf(main) else null,
                labeled = o.parts.any { (p, _) -> AlignmentClassifier.labelFor(p, labels) != null },
            )
        }.sortedWith(compareByDescending<WorkSession> { it.startMs }.thenByDescending { it.seconds }.thenBy { it.key })
    }

    private fun nowStatus(
        nowMs: Long,
        bucketMs: Long,
        block: CurrentBlock?,
        matches: List<Pair<WorkActivity, BucketMatch>>,
        titleOf: (BucketMatch) -> String?,
    ): NowStatus {
        val windowStart = maxOf(nowMs - NOW_WINDOW_MIN * 60_000L, block?.startAtMs ?: Long.MIN_VALUE)
        // Not clipped at now: the open bucket's samples stand for the time they close.
        val recent = matches.mapNotNull { (a, m) ->
            if (a.bucketStartMs > nowMs) return@mapNotNull null
            val s = overlapSeconds(a, bucketMs, windowStart, Long.MAX_VALUE)
            if (s <= 0) null else Triple(a, m, s)
        }
        if (recent.isEmpty()) return NowStatus(NowKind.IDLE, block?.title)
        if (block == null) {
            val top = recent.groupBy { WorkBucketing.normalizeApp(it.first.app) }.maxByOrNull { (_, v) -> v.sumOf { it.third } }?.key
            return NowStatus(NowKind.NO_BLOCK, app = top, minutes = recent.sumOf { it.third } / 60)
        }
        val aligned = recent.filter { it.second.alignedWith(block) }.sumOf { it.third }
        val off = recent.filter { !it.second.isWork }
        val offSec = off.sumOf { it.third }
        val other = recent.filter { it.second.isWork && !it.second.alignedWith(block) }
        val otherSec = other.sumOf { it.third }
        val sinceStart = matches.filter { it.second.alignedWith(block) }.sumOf { overlapSeconds(it.first, bucketMs, block.startAtMs, block.endAtMs) }
        return when {
            offSec >= DRIFT_MIN_SEC && offSec > aligned -> {
                val app = off.groupBy { WorkBucketing.normalizeApp(it.first.app) }.entries
                    .sortedWith(compareByDescending<Map.Entry<String, List<Triple<WorkActivity, BucketMatch, Int>>>> { e -> e.value.sumOf { it.third } }.thenBy { it.key })
                    .first().key
                NowStatus(NowKind.DRIFTING, block.title, app, offSec / 60)
            }
            otherSec > aligned && otherSec >= offSec -> NowStatus(NowKind.OTHER_TASK, block.title, minutes = otherSec / 60, otherTitle = other.maxByOrNull { it.third }?.second?.let(titleOf))
            aligned > 0 -> NowStatus(NowKind.IN_SYNC, block.title, minutes = sinceStart / 60)
            else -> NowStatus(NowKind.IDLE, block.title)
        }
    }
}

/** Block-aware drift check used by the budgeted drift nudge instead of fixed app/site lists. */
fun interface DriftClassifier {
    /** The off-plan key (normalised app name) when [activity] does not belong to [block]'s task, else null. */
    fun offPlanKey(activity: WorkActivity, block: CurrentBlock): String?
}

/**
 * Work alignment over the read models (signals, plan_blocks, plan_block_progress, items, projects). Learned weights
 * are derived (rebuilt from the log at any time, cached in memory for [cacheMs]); owner labels are events
 * (`signal.recorded`, kind `work.label`, actor + caps USER, synced). Shared by Desk (live sensor) and the phone
 * (synced data, read-only apart from labels).
 */
class WorkAlignmentService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore?,
    private val clockNowMs: () -> Long,
    private val bucketMs: Long = WorkSensorConfig().bucketMs,
    private val lookbackDays: Int = 14,
    private val cacheMs: Long = 5 * 60_000L,
) : DayAlignmentSource, DriftClassifier {
    private val reader = WorkSignalReader(database)
    private var cached: Triple<String, Long, AlignmentModel>? = null
    private var cachedLabels: Pair<Long, List<WorkLabel>>? = null
    private var cachedTasks: Triple<String, Long, Pair<List<AlignTask>, List<CurrentBlock>>>? = null

    /** The service clock (UTC ms), for read-only hosts. */
    fun now(): Long = clockNowMs()

    /** [DayAlignmentSource]: the day as it stands now (no live bucket). */
    override fun forDay(day: String): DayAlignment = forDay(day, emptyList(), clockNowMs())

    fun today(live: List<WorkActivity> = emptyList(), nowMs: Long = clockNowMs()): DayAlignment =
        forDay(DayPlanService.istDay(nowMs), live, nowMs)

    fun forDay(day: String, live: List<WorkActivity>, nowMs: Long): DayAlignment {
        val (start, end) = dayRange(day)
        val acts = reader.activitiesBetween(start, end, nowMs) + live.filter { it.bucketStartMs in start until end }
        val (tasks, blocks) = tasksAndBlocks(day, nowMs, fresh = true)
        val done = blocks.filter { isDone(it) }.map { it.blockId }.toSet()
        val labels = labels(nowMs, fresh = true)
        return DayAlignmentCalc.compute(day, nowMs, bucketMs, blocks, done, tasks, acts, model(nowMs), labels)
    }

    /** Owner labels, oldest first (projected `work.label` signals). */
    fun labels(nowMs: Long = clockNowMs(), fresh: Boolean = false): List<WorkLabel> {
        cachedLabels?.let { (at, l) -> if (!fresh && nowMs - at < cacheMs) return l }
        val l = database.workQueries.selectSignalsBetween(KIND_WORK_LABEL, 0L, Long.MAX_VALUE, nowMs).executeAsList().mapNotNull { row ->
            runCatching { EventCodec.json.decodeFromString(WorkLabelData.serializer(), row.data_) }.getOrNull()?.let { WorkLabel(row.id, row.at, it) }
        }
        cachedLabels = nowMs to l
        return l
    }

    /**
     * Records the owner's answer for [session]: [itemId] = "This was for X", [notWork] = "Not work", neither = clear.
     * One Irreversible `signal.recorded` event (USER); a later label for the same session supersedes it.
     */
    suspend fun label(session: WorkSession, itemId: String?, notWork: Boolean = false, nowMs: Long = clockNowMs()): WorkLabel {
        val store = checkNotNull(eventStore) { "read-only alignment service" }
        val projectId = itemId?.let { database.vaultFlowQueries.selectItemById(it).executeAsOneOrNull()?.project_id }
        val data = WorkLabelData(
            app = session.app,
            repo = session.repo,
            title = session.title,
            titleHash = session.titleHash,
            fromMs = session.startMs,
            toMs = session.endMs,
            target = when {
                notWork -> WorkLabelData.NOT_WORK
                itemId != null -> WorkLabelData.ITEM
                else -> WorkLabelData.CLEAR
            },
            itemId = itemId,
            projectId = projectId,
        )
        val id = Id.uuidv7(nowMs)
        store.append(
            listOf(
                RecordSignalCommand(
                    signalId = id,
                    source = SOURCE_WORK_LABEL,
                    kind = KIND_WORK_LABEL,
                    at = nowMs,
                    data = EventCodec.json.encodeToJsonElement(WorkLabelData.serializer(), data).jsonObject,
                    ttlUntil = nowMs + LABEL_TTL_MS,
                    caps = listOf(CapSource.USER),
                ),
            ),
            Actor.USER,
        )
        invalidate()
        return WorkLabel(id.value, nowMs, data)
    }

    fun invalidate() {
        cached = null
        cachedLabels = null
        cachedTasks = null
    }

    /** The learned model (labels + done-block evidence of the last [lookbackDays] days), cached for [cacheMs]. */
    fun model(nowMs: Long = clockNowMs()): AlignmentModel {
        val day = DayPlanService.istDay(nowMs)
        cached?.let { (d, at, m) -> if (d == day && nowMs - at < cacheMs) return m }
        val labels = labels(nowMs)
        val examples = trainingExamples(day, nowMs, labels)
        val m = AlignmentModel.train(examples, labelCount = latestLabels(labels).size)
        cached = Triple(day, nowMs, m)
        return m
    }

    /** [DriftClassifier]: unrelated / "not work" activity during a block → its app is the off-plan key. */
    override fun offPlanKey(activity: WorkActivity, block: CurrentBlock): String? {
        val nowMs = clockNowMs()
        val day = DayPlanService.istDay(nowMs)
        val (tasks, _) = tasksAndBlocks(day, nowMs, fresh = false)
        val m = AlignmentClassifier.classify(activity, tasks, model(nowMs), labels(nowMs), context = block)
        return if (m.isWork) null else WorkBucketing.normalizeApp(activity.app)
    }

    // ---- inputs ----

    private fun dayRange(day: String): Pair<Long, Long> {
        val date = LocalDate.parse(day)
        val start = IstTime.toEpochMs(LocalDateTime(date, LocalTime(0, 0)))
        return start to start + 86_400_000L
    }

    private fun blocksFor(day: String): List<CurrentBlock> {
        val q = database.vaultFlowQueries
        return q.selectActivePlanBlocksForDay(day).executeAsList()
            .filter { it.kind == DayPlanService.KIND_TASK && it.item_id != null }
            .map { r ->
                val projectId = r.item_id?.let { q.selectItemById(it).executeAsOneOrNull()?.project_id }
                CurrentBlock(r.id, r.item_id, blockTitle(database, r.kind, r.item_id, r.title), r.start_at, r.end_at, projectId)
            }
    }

    private fun isDone(b: CurrentBlock): Boolean {
        val progress = database.goalsQueries.selectBlockProgress(b.blockId).executeAsOneOrNull()?.status
        val item = b.itemId?.let { database.vaultFlowQueries.selectItemById(it).executeAsOneOrNull()?.status }
        return progress == DONE || item == DONE
    }

    private fun tasksAndBlocks(day: String, nowMs: Long, fresh: Boolean): Pair<List<AlignTask>, List<CurrentBlock>> {
        cachedTasks?.let { (d, at, v) -> if (!fresh && d == day && nowMs - at < 60_000L) return v }
        val q = database.vaultFlowQueries
        val blocks = blocksFor(day)
        val projectTitles = HashMap<String, String?>()
        fun projectTitle(id: String?): String? = id?.let { p ->
            projectTitles.getOrPut(p) { database.goalsQueries.selectProjectById(p).executeAsOneOrNull()?.title?.takeIf { it.isNotBlank() } }
        }
        val planned = blocks.mapNotNull { it.itemId }.distinct().mapNotNull { id ->
            q.selectItemById(id).executeAsOneOrNull()?.takeIf { it.deleted == 0L }?.let { AlignTask(it.id, it.title, it.project_id, projectTitle(it.project_id), planned = true) }
        }
        val plannedIds = planned.map { it.id }.toSet()
        val open = q.selectActiveItems().executeAsList()
            .filter { it.kind == DayPlanService.KIND_TASK && it.status != DONE && it.id !in plannedIds && it.title.isNotBlank() }
            .sortedWith(compareByDescending<com.vaultflow.shared.store.Items> { it.project_id != null }.thenByDescending { it.updated_at }.thenBy { it.id })
            .take((MAX_TASKS - planned.size).coerceAtLeast(0))
            .map { AlignTask(it.id, it.title, it.project_id, projectTitle(it.project_id)) }
        val v = (planned + open) to blocks
        cachedTasks = Triple(day, nowMs, v)
        return v
    }

    /** Newest label per (app, title, session start); `clear` labels drop the earlier answer. */
    private fun latestLabels(labels: List<WorkLabel>): List<WorkLabel> =
        labels.groupBy { Triple(WorkBucketing.normalizeApp(it.data.app), it.titleKey, it.data.fromMs) }
            .values.mapNotNull { g -> g.maxWithOrNull(compareBy<WorkLabel>({ it.atMs }, { it.id })) }
            .filter { it.data.target != WorkLabelData.CLEAR }

    private fun trainingExamples(day: String, nowMs: Long, labels: List<WorkLabel>): List<AlignmentExample> {
        val out = mutableListOf<AlignmentExample>()
        for (l in latestLabels(labels)) {
            val d = l.data
            val targets = when (d.target) {
                WorkLabelData.NOT_WORK -> listOf(AlignTargets.NOT_WORK)
                WorkLabelData.ITEM -> listOfNotNull(d.itemId?.let(AlignTargets::item), d.projectId?.let(AlignTargets::project))
                else -> listOfNotNull(d.projectId?.let(AlignTargets::project))
            }
            out += AlignmentExample(AlignmentFeatures.ofLabel(d, l.atMs), targets, LABEL_WEIGHT)
        }
        // Done-block evidence: what ran during blocks the owner then marked done.
        val today = LocalDate.parse(day)
        for (back in 0..lookbackDays) {
            val d = today.minus(DatePeriod(days = back)).toString()
            val done = blocksFor(d).filter { isDone(it) }
            if (done.isEmpty()) continue
            val (start, end) = dayRange(d)
            val acts = reader.activitiesBetween(start, end, nowMs)
            for (b in done) {
                for (a in acts) {
                    val s = DayAlignmentCalc.overlapSeconds(a, bucketMs, b.startAtMs, b.endAtMs)
                    if (s <= 0 || AlignmentClassifier.labelFor(a, labels) != null) continue
                    val targets = listOfNotNull(b.itemId?.let(AlignTargets::item), b.projectId?.let(AlignTargets::project))
                    out += AlignmentExample(AlignmentFeatures.of(a), targets, EVIDENCE_WEIGHT * s / (bucketMs / 1000.0))
                }
            }
        }
        return out
    }

    companion object {
        const val KIND_WORK_LABEL = "work.label"
        const val SOURCE_WORK_LABEL = "user.work_label"
        const val LABEL_TTL_MS = 365L * 86_400_000L
        const val LABEL_WEIGHT = 4.0
        const val EVIDENCE_WEIGHT = 0.5
        const val MAX_TASKS = 12
        private const val DONE = "done"

        /** Next IST day string after [day] (for callers iterating days). */
        fun nextDay(day: String): String = LocalDate.parse(day).plus(DatePeriod(days = 1)).toString()
    }
}
