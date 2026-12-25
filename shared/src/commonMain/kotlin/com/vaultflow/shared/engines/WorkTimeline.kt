package com.vaultflow.shared.engines

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/** A run of consecutive buckets with the same app + repo. */
data class WorkSpan(
    val startMs: Long,
    val endMs: Long,
    val app: String,
    val repo: String?,
    val branch: String?,
    val seconds: Int,
    /** Top titles by time; private titles appear as `#<first 8 hex of SHA-256>`. */
    val titleLabels: List<String>,
    val distractionSeconds: Int,
    val hasPrivateTitles: Boolean,
)

/** One plan block of today against what the sensor actually saw during it. */
data class PlannedVsActual(
    val blockId: String,
    val plannedTitle: String,
    val plannedProjectId: String?,
    val startMs: Long,
    val endMs: Long,
    val actualTopLabel: String?,
    val activeSeconds: Int,
    val distractionSeconds: Int,
    val verdict: String,
)

data class WorkTimelineView(
    val day: String,
    val spans: List<WorkSpan>,
    val plannedVsActual: List<PlannedVsActual>,
    val activeSeconds: Int,
    val distractionSeconds: Int,
)

/** Pure timeline math (no clock, no I/O). */
object WorkTimeline {
    fun label(a: WorkActivity): String = a.titleHash?.let { "#${it.take(8)}" } ?: (a.title ?: "").take(80)

    fun actualLabel(app: String, repo: String?, branch: String?): String =
        if (repo != null) "$repo${branch?.let { "@$it" } ?: ""} ($app)" else app

    fun spans(activities: List<WorkActivity>, bucketMs: Long, drift: DriftConfig): List<WorkSpan> {
        data class Key(val app: String, val repo: String?, val branch: String?)
        // 1. Per bucket and (app, repo): sum seconds, keep per-title seconds.
        val perBucket = activities
            .groupBy { it.bucketStartMs to Key(WorkBucketing.normalizeApp(it.app), it.repo, it.branch) }
            .entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second.app }, { it.key.second.repo ?: "" }))
        // 2. Merge a bucket into the open span of the same key if it starts where that span ended.
        val open = LinkedHashMap<Key, MutableList<Pair<Long, List<WorkActivity>>>>()
        val done = mutableListOf<List<Pair<Long, List<WorkActivity>>>>()
        for ((k, acts) in perBucket) {
            val (bucket, key) = k
            val run = open[key]
            if (run != null && run.last().first + bucketMs == bucket) {
                run += bucket to acts
            } else {
                if (run != null) done += run.toList()
                open[key] = mutableListOf(bucket to acts)
            }
        }
        done += open.values.map { it.toList() }
        return done.map { run ->
            val all = run.flatMap { it.second }
            val first = all.first()
            val titleSecs = all.groupBy { label(it) }.mapValues { (_, v) -> v.sumOf { it.seconds } }
            WorkSpan(
                startMs = run.first().first,
                endMs = run.last().first + bucketMs,
                app = WorkBucketing.normalizeApp(first.app),
                repo = first.repo,
                branch = first.branch,
                seconds = all.sumOf { it.seconds },
                titleLabels = titleSecs.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                    .map { it.key }.filter { it.isNotEmpty() }.take(3),
                distractionSeconds = all.filter { DistractionClassifier.match(it, drift) != null }.sumOf { it.seconds },
                hasPrivateTitles = all.any { it.isPrivate },
            )
        }.sortedWith(compareBy({ it.startMs }, { it.app }, { it.repo ?: "" }))
    }

    fun plannedVsActual(
        blocks: List<CurrentBlock>,
        activities: List<WorkActivity>,
        bucketMs: Long,
        drift: DriftConfig,
    ): List<PlannedVsActual> = blocks.sortedBy { it.startAtMs }.map { b ->
        // A bucket counts toward a block in proportion to how much of the bucket lies inside it.
        val inBlock = activities.mapNotNull { a ->
            val overlap = minOf(a.bucketStartMs + bucketMs, b.endAtMs) - maxOf(a.bucketStartMs, b.startAtMs)
            if (overlap <= 0) null else a to (a.seconds * overlap / bucketMs).toInt()
        }
        val active = inBlock.sumOf { it.second }
        val distraction = inBlock.filter { DistractionClassifier.match(it.first, drift) != null }.sumOf { it.second }
        val top = inBlock
            .groupBy { actualLabel(WorkBucketing.normalizeApp(it.first.app), it.first.repo, it.first.branch) }
            .mapValues { (_, v) -> v.sumOf { it.second } }
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .firstOrNull()?.key
        val verdict = when {
            active == 0 -> "no activity recorded"
            distraction * 2 >= active -> "mostly distraction"
            else -> "worked: $top"
        }
        PlannedVsActual(b.blockId, b.title, b.projectId, b.startAtMs, b.endAtMs, top, active, distraction, verdict)
    }
}

/** Builds today's work timeline from the `signals` and `plan_blocks` read models (Desk Work tab). */
class WorkTimelineService(
    private val database: VaultFlowDatabase,
    private val clockNowMs: () -> Long,
) {
    private val reader = WorkSignalReader(database)

    fun today(
        drift: DriftConfig,
        bucketMs: Long,
        liveActivities: List<WorkActivity> = emptyList(),
        nowMs: Long = clockNowMs(),
    ): WorkTimelineView {
        val date = IstTime.toLocalDateTime(nowMs).date
        val dayStart = IstTime.toEpochMs(LocalDateTime(date, LocalTime(0, 0)))
        val dayEnd = dayStart + 86_400_000L
        val acts = reader.activitiesBetween(dayStart, dayEnd, nowMs) + liveActivities.filter { it.bucketStartMs in dayStart until dayEnd }
        val q = database.vaultFlowQueries
        val blocks = q.selectActivePlanBlocksForDay(DayPlanService.istDay(nowMs)).executeAsList().map { r ->
            val projectId = r.item_id?.let { q.selectItemById(it).executeAsOneOrNull()?.project_id }
            CurrentBlock(r.id, r.item_id, blockTitle(database, r.kind, r.item_id, r.title), r.start_at, r.end_at, projectId)
        }
        return WorkTimelineView(
            day = date.toString(),
            spans = WorkTimeline.spans(acts, bucketMs, drift),
            plannedVsActual = WorkTimeline.plannedVsActual(blocks, acts, bucketMs, drift),
            activeSeconds = acts.sumOf { it.seconds },
            distractionSeconds = acts.filter { DistractionClassifier.match(it, drift) != null }.sumOf { it.seconds },
        )
    }
}
