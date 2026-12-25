package com.vaultflow.shared.engines

import com.vaultflow.shared.connectors.RecordedSignal
import com.vaultflow.shared.connectors.Signal
import com.vaultflow.shared.connectors.SignalBus
import com.vaultflow.shared.connectors.SignalIds
import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.model.CapSource
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What one sensor tick did; the Desk loop turns [nudge] into a tray notification. */
data class WorkTickResult(
    val sampled: Boolean,
    val recorded: List<WorkActivity>,
    val decision: DriftDecision,
    /** Slice 10: the drift signal handed to the rules engine via the SignalBus (rules mode only). */
    val driftSignal: RecordedSignal? = null,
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
    /**
     * Slice 10 rules mode: when set, drift is only DETECTED here and published as a bus-only
     * `work.drift` signal; the rules engine owns budget, quiet hours, cooldown, mute and the nudge.
     */
    private val signalBus: SignalBus? = null,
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
        val bus = signalBus
        if (bus != null) {
            val detected = drift.detect(driftConfig(), sensor.config.bucketMs, focusBlockId(), sensor.openActivities(), nowMs)
            val signal = if (detected.shouldNudge) driftSignal(detected, nowMs) else null
            signal?.let { bus.emit(it) }
            val decision = if (signal != null) detected.copy(shouldNudge = false, reason = "to_rules:${detected.nudgeKey}") else detected
            return WorkTickResult(sampled = raw != null, recorded = recorded, decision = decision, driftSignal = signal)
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

/** Bus-only `work.drift` signal: minutes, the distraction key and the block title (the owner's own plan). */
internal fun driftSignal(d: DriftDecision, nowMs: Long): RecordedSignal {
    val block = d.block
    val data = buildJsonObject {
        put("distraction_min", d.distractionSeconds / 60)
        put("app", d.nudgeKey.orEmpty())
        put("block_id", block?.blockId.orEmpty())
        put("block_title", (block?.title ?: "your plan").take(40))
    }
    val id = SignalIds.of(SignalKinds.WORK_DRIFT, "${block?.blockId}|${d.nudgeKey}|${nowMs / 60_000L}")
    return RecordedSignal(Signal(id, "desk.work", SignalKinds.WORK_DRIFT, nowMs, data), listOf(CapSource("SENSOR:desk.work")))
}