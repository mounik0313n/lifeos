package com.vaultflow.shared.engines

/** What one sensor tick did; the Desk loop turns [nudge] into a tray notification. */
data class WorkTickResult(
    val sampled: Boolean,
    val recorded: List<WorkActivity>,
    val decision: DriftDecision,
) {
    val nudge: DriftDecision? get() = decision.takeIf { it.shouldNudge }
}

/**
 * One Desk work-sensor tick (Slice 6, ARCHITECTURE §17), run every `sampleIntervalSec` by Desk:
 * probe (OS boundary) → repo match → [WorkSensor] (closed buckets → `signal.recorded` events) →
 * [DriftNudgeEngine] (projected signals + open bucket → nudge decision, budget in `local_nudges`).
 * All dependencies are injected so tests drive the real path with a fake probe and clock.
 */
class WorkSensorRunner(
    private val probe: ForegroundWindowProbe,
    private val sensor: WorkSensor,
    private val drift: DriftNudgeEngine,
    private val clockNowMs: () -> Long,
    private val repos: () -> List<RepoHead> = { emptyList() },
    private val driftConfig: () -> DriftConfig = { DriftConfig() },
    private val focusBlockId: () -> String? = { null },
) {
    suspend fun tick(): WorkTickResult {
        val nowMs = clockNowMs()
        val raw = runCatching { probe.sample() }.getOrNull()
        val recorded = if (raw == null) {
            sensor.closeIfStale(nowMs)
        } else {
            val app = WorkBucketing.normalizeApp(raw.app)
            val isPrivate = WorkBucketing.isPrivate(app, sensor.config.privateApps)
            val repo = if (isPrivate) null else GitHead.matchRepo(raw.title, repos())
            sensor.onSample(
                WindowSample(
                    atMs = nowMs,
                    app = app,
                    windowTitle = raw.title,
                    idleSec = (raw.idleMs / 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    repo = repo?.name,
                    branch = repo?.branch,
                ),
            )
        }
        val decision = drift.evaluate(
            config = driftConfig(),
            bucketMs = sensor.config.bucketMs,
            focusBlockId = focusBlockId(),
            liveActivities = sensor.openActivities(),
            nowMs = nowMs,
        )
        return WorkTickResult(sampled = raw != null, recorded = recorded, decision = decision)
    }

    /** Records the open bucket (call on shutdown so the last minutes are not lost). */
    suspend fun flush(): List<WorkActivity> = sensor.flush()
}
