package com.vaultflow.shared.engines

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.VaultFlowDatabase

data class DriftConfig(
    /** Distraction keys: equal to an app name, or contained in a browser window title. */
    val distractionKeys: Set<String> = setOf("youtube", "reddit", "x.com"),
    val browserApps: Set<String> = setOf("chrome", "msedge", "firefox", "brave", "opera", "vivaldi"),
    val thresholdMin: Int = 10,
    /** Trailing window inspected for distraction time. */
    val windowMin: Int = 15,
    val maxNudgesPerDay: Int = 3,
    /** Quiet hours as IST minute-of-day; may wrap midnight (default 22:30–06:30). */
    val quietStartMin: Int = DEFAULT_QUIET_START,
    val quietEndMin: Int = DEFAULT_QUIET_END,
) {
    companion object {
        const val DEFAULT_QUIET_START = 22 * 60 + 30
        const val DEFAULT_QUIET_END = 6 * 60 + 30
    }
}

/** The plan block covering "now", with its task's project (if any). */
data class CurrentBlock(
    val blockId: String,
    val itemId: String?,
    val title: String,
    val startAtMs: Long,
    val endAtMs: Long,
    val projectId: String?,
)

data class DriftDecision(
    val shouldNudge: Boolean,
    val reason: String,
    val nudgeKey: String? = null,
    val distractionSeconds: Int = 0,
    val nudgesUsedToday: Int = 0,
    val block: CurrentBlock? = null,
)

/** Pure categorisation of one activity. */
object DistractionClassifier {
    /** The distraction key this activity matches, or null. Private (hashed) titles match by app only. */
    fun match(activity: WorkActivity, config: DriftConfig): String? {
        val app = WorkBucketing.normalizeApp(activity.app)
        config.distractionKeys.firstOrNull { it == app }?.let { return it }
        if (app !in config.browserApps) return null
        val title = activity.title?.lowercase() ?: return null
        return config.distractionKeys.sorted().firstOrNull { title.contains(it) }
    }
}

/**
 * Pure drift rule (ARCHITECTURE §17 "drift detection" + §10 nudge budget):
 * nudge iff there is a current plan block whose task has a project (or the owner started focus on
 * it), we are outside quiet hours, the daily budget is not spent, and within the trailing window
 * (never before the block start or the last nudge) one un-muted distraction key reached the
 * threshold.
 */
object DriftRule {
    fun decide(
        nowMs: Long,
        block: CurrentBlock?,
        focusActiveOnBlock: Boolean,
        activities: List<WorkActivity>,
        mutedKeys: Set<String>,
        nudgesUsedToday: Int,
        lastNudgeAtMs: Long?,
        config: DriftConfig,
        bucketMs: Long,
        /**
         * Work-plan-sync (owner decision 2026-12-26): learned, block-aware off-plan check (returns the app key) used
         * instead of the fixed [DistractionClassifier] lists. With it, any task block counts (no project needed).
         */
        classify: ((WorkActivity) -> String?)? = null,
    ): DriftDecision {
        if (block == null) return DriftDecision(false, REASON_NO_BLOCK, nudgesUsedToday = nudgesUsedToday)
        val needsProject = if (classify != null) block.itemId == null else block.projectId == null
        if (needsProject && !focusActiveOnBlock) {
            return DriftDecision(false, REASON_NO_PROJECT, nudgesUsedToday = nudgesUsedToday, block = block)
        }
        if (isQuietHours(nowMs, config)) return DriftDecision(false, REASON_QUIET, nudgesUsedToday = nudgesUsedToday, block = block)
        if (nudgesUsedToday >= config.maxNudgesPerDay) {
            return DriftDecision(false, REASON_BUDGET, nudgesUsedToday = nudgesUsedToday, block = block)
        }
        val windowStart = maxOf(block.startAtMs, nowMs - config.windowMin * 60_000L, lastNudgeAtMs ?: Long.MIN_VALUE)
        val byKey = mutableMapOf<String, Int>()
        for (a in activities) {
            val key = (if (classify != null) classify(a) else DistractionClassifier.match(a, config)) ?: continue
            if (key in mutedKeys) continue
            // Not clipped at `now`: a sample taken at t stands for the interval it closes.
            val overlapMs = (a.bucketStartMs + bucketMs) - maxOf(a.bucketStartMs, windowStart)
            if (overlapMs <= 0) continue
            byKey[key] = (byKey[key] ?: 0) + minOf(a.seconds.toLong(), overlapMs / 1000).toInt()
        }
        val top = byKey.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).firstOrNull()
        val thresholdSec = config.thresholdMin * 60
        return if (top != null && top.value >= thresholdSec) {
            DriftDecision(true, "distraction:${top.key}", top.key, top.value, nudgesUsedToday, block)
        } else {
            DriftDecision(false, REASON_BELOW, top?.key, top?.value ?: 0, nudgesUsedToday, block)
        }
    }

    fun isQuietHours(nowMs: Long, config: DriftConfig): Boolean {
        val t = IstTime.toLocalDateTime(nowMs)
        val m = t.hour * 60 + t.minute
        val s = config.quietStartMin
        val e = config.quietEndMin
        return if (s <= e) m in s until e else (m >= s || m < e)
    }

    const val REASON_NO_BLOCK = "no_current_block"
    const val REASON_NO_PROJECT = "block_task_has_no_project"
    const val REASON_QUIET = "quiet_hours"
    const val REASON_BUDGET = "nudge_budget_exhausted"
    const val REASON_BELOW = "below_threshold"
}

/** Reads `work.activity` rows from the `signals` read model. */
class WorkSignalReader(database: VaultFlowDatabase) {
    private val work = database.workQueries

    fun activitiesBetween(fromMs: Long, toMs: Long, nowMs: Long): List<WorkActivity> =
        work.selectSignalsBetween(SignalRecordedPayload.KIND_WORK_ACTIVITY, fromMs, toMs, nowMs).executeAsList()
            .mapNotNull { row ->
                runCatching { EventCodec.json.decodeFromString(WorkActivityData.serializer(), row.data_) }.getOrNull()
                    ?.let { WorkActivity.fromData(row.at, it) }
            }
}

/**
 * Drift nudge engine (Slice 6): current plan block + its project → projected signals (+ live open
 * bucket) → [DriftRule] → on a nudge, one row in device-local `local_nudges` (budget counter).
 * Mutes ("stop suggesting this") live in device-local `local_nudge_mutes`. No events are written:
 * nudges and mutes are device-local UX state, not user data.
 */
class DriftNudgeEngine(
    private val database: VaultFlowDatabase,
    private val clockNowMs: () -> Long,
) {
    /** Work-plan-sync: learned off-plan check ([WorkAlignmentService]); null = the legacy fixed lists. */
    private var classifier: DriftClassifier? = null

    constructor(database: VaultFlowDatabase, clockNowMs: () -> Long, classifier: DriftClassifier?) : this(database, clockNowMs) {
        this.classifier = classifier
    }

    private val queries = database.vaultFlowQueries
    private val work = database.workQueries
    private val reader = WorkSignalReader(database)

    fun currentBlock(nowMs: Long = clockNowMs()): CurrentBlock? {
        val day = DayPlanService.istDay(nowMs)
        val row = queries.selectActivePlanBlocksForDay(day).executeAsList()
            .firstOrNull { it.start_at <= nowMs && nowMs < it.end_at } ?: return null
        val projectId = row.item_id?.let { queries.selectItemById(it).executeAsOneOrNull()?.project_id }
        return CurrentBlock(row.id, row.item_id, blockTitle(database, row.kind, row.item_id, row.title), row.start_at, row.end_at, projectId)
    }

    fun nudgesToday(nowMs: Long = clockNowMs()): Int =
        work.countNudgesForDay(DayPlanService.istDay(nowMs)).executeAsOne().toInt()

    fun mutedKeys(): Set<String> = work.selectNudgeMutes().executeAsList().map { it.nudge_key }.toSet()

    fun mute(key: String, nowMs: Long = clockNowMs()) = work.muteNudgeKey(key.trim().lowercase(), nowMs)

    fun unmute(key: String) = work.unmuteNudgeKey(key.trim().lowercase())

    /**
     * Slice 10: detection only, for the rules engine. Same [DriftRule] (block + project/focus, trailing
     * window since the last nudge, per-app mutes, threshold) but budget, quiet hours and cooldown are left
     * to [com.vaultflow.shared.rules.RulesEngine], and nothing is recorded here.
     */
    fun detect(
        config: DriftConfig,
        bucketMs: Long,
        focusBlockId: String?,
        liveActivities: List<WorkActivity>,
        nowMs: Long = clockNowMs(),
    ): DriftDecision {
        val block = currentBlock(nowMs)
        val lookbackFrom = nowMs - (config.windowMin * 60_000L) - bucketMs
        val activities = reader.activitiesBetween(lookbackFrom, nowMs + 1, nowMs) + liveActivities
        return DriftRule.decide(
            nowMs = nowMs,
            block = block,
            focusActiveOnBlock = block != null && focusBlockId == block.blockId,
            activities = activities,
            mutedKeys = mutedKeys(),
            nudgesUsedToday = 0,
            lastNudgeAtMs = work.selectLastNudge().executeAsOneOrNull()?.at,
            config = config.copy(maxNudgesPerDay = Int.MAX_VALUE, quietStartMin = 0, quietEndMin = 0),
            bucketMs = bucketMs,
            classify = classifyFor(block),
        )
    }

    /** Evaluates the rule and, if it says nudge, records the nudge (so the budget counts it). */
    fun evaluate(
        config: DriftConfig,
        bucketMs: Long,
        focusBlockId: String?,
        liveActivities: List<WorkActivity>,
        nowMs: Long = clockNowMs(),
    ): DriftDecision {
        val block = currentBlock(nowMs)
        val lookbackFrom = nowMs - (config.windowMin * 60_000L) - bucketMs
        val activities = reader.activitiesBetween(lookbackFrom, nowMs + 1, nowMs) + liveActivities
        val decision = DriftRule.decide(
            nowMs = nowMs,
            block = block,
            focusActiveOnBlock = block != null && focusBlockId == block.blockId,
            activities = activities,
            mutedKeys = mutedKeys(),
            nudgesUsedToday = nudgesToday(nowMs),
            lastNudgeAtMs = work.selectLastNudge().executeAsOneOrNull()?.at,
            config = config,
            bucketMs = bucketMs,
            classify = classifyFor(block),
        )
        if (decision.shouldNudge) {
            work.insertNudge(
                id = Id.uuidv7(nowMs).value,
                day = DayPlanService.istDay(nowMs),
                kind = KIND_DRIFT,
                nudge_key = checkNotNull(decision.nudgeKey),
                block_id = block?.blockId,
                at = nowMs,
            )
            return decision.copy(nudgesUsedToday = decision.nudgesUsedToday + 1)
        }
        return decision
    }

    private fun classifyFor(block: CurrentBlock?): ((WorkActivity) -> String?)? {
        val c = classifier ?: return null
        val b = block ?: return null
        return { a -> c.offPlanKey(a, b) }
    }

    companion object {
        const val KIND_DRIFT = "drift"
    }
}

/**
 * Display title of a plan block. Plan events carry ids only (Slice 5a provenance fix), so the title
 * is joined from `items` / `habits` by id; the legacy `plan_blocks.title` is only a fallback.
 */
internal fun blockTitle(database: VaultFlowDatabase, kind: String, itemId: String?, legacyTitle: String): String {
    val resolved = itemId?.let {
        if (kind == DayPlanService.KIND_HABIT) {
            database.goalsQueries.selectHabitById(it).executeAsOneOrNull()?.title
        } else {
            database.vaultFlowQueries.selectItemById(it).executeAsOneOrNull()?.title
        }
    }
    return resolved?.takeIf { it.isNotBlank() } ?: legacyTitle
}
