package com.vaultflow.shared.engines

import org.kotlincrypto.hash.sha2.SHA256

data class WorkSensorConfig(
    val sampleIntervalSec: Int = 30,
    val bucketMinutes: Int = 5,
    val idleThresholdSec: Int = 120,
    val driftThresholdMin: Int = 10,
    val maxNudgesPerDay: Int = 3,
    val hotkey: String = "Ctrl+Alt+Space",
    val privateApps: Set<String> = emptySet(), // owner default: empty, configurable
    val distractionApps: Set<String> = setOf("youtube", "twitter", "reddit", "instagram"),
)

data class WindowSample(
    val atMs: Long,
    val app: String,
    val windowTitle: String,
    val idleSec: Int = 0,
    val repo: String? = null,
)

data class WorkBucket(
    val bucketStartMs: Long,
    val app: String,
    val titleDisplay: String?,   // null if app is on privateApps list
    val titleHash: String?,      // SHA-256 hex if app is on privateApps list
    val repo: String?,
    val minutes: Int,
    val isIdle: Boolean,
    val isDistraction: Boolean,
)

data class DriftDecision(
    val shouldNudge: Boolean,
    val reason: String,
    val nudgesUsedToday: Int,
)

/**
 * Pure Desk WorkSensor aggregator (ARCHITECTURE §17).
 * - Hashes window titles with SHA-256 for any app on `privateApps` BEFORE storage.
 * - Aggregates 30 s samples into 5-min buckets.
 * - Drift detection respects the global `maxNudgesPerDay = 3` budget.
 */
class WorkSensor(
    val config: WorkSensorConfig = WorkSensorConfig(),
) {
    fun sanitizeSample(sample: WindowSample): Pair<String?, String?> {
        val isPrivate = config.privateApps.any { sample.app.equals(it, ignoreCase = true) }
        return if (isPrivate) {
            null to sha256Hex(sample.windowTitle)
        } else {
            sample.windowTitle to null
        }
    }

    fun aggregate(samples: List<WindowSample>): List<WorkBucket> {
        if (samples.isEmpty()) return emptyList()
        val bucketMs = config.bucketMinutes * 60_000L
        return samples
            .groupBy { (it.atMs / bucketMs) * bucketMs to it.app.lowercase() }
            .map { (key, group) ->
                val (startMs, _) = key
                val rep = group.first()
                val (titleDisplay, titleHash) = sanitizeSample(rep)
                val activeCount = group.count { it.idleSec < config.idleThresholdSec }
                val isIdle = activeCount == 0
                val isDistraction = !isIdle && config.distractionApps.any { rep.app.lowercase().contains(it) }
                val minutes = ((group.size * config.sampleIntervalSec) / 60).coerceAtLeast(1)
                WorkBucket(
                    bucketStartMs = startMs,
                    app = rep.app,
                    titleDisplay = titleDisplay,
                    titleHash = titleHash,
                    repo = group.firstNotNullOfOrNull { it.repo },
                    minutes = minutes,
                    isIdle = isIdle,
                    isDistraction = isDistraction,
                )
            }
            .sortedBy { it.bucketStartMs }
    }

    fun evaluateDrift(
        recentBuckets: List<WorkBucket>,
        hasActiveFocusBlock: Boolean,
        nudgesUsedToday: Int,
    ): DriftDecision {
        if (!hasActiveFocusBlock) return DriftDecision(false, "no_focus_block", nudgesUsedToday)
        if (nudgesUsedToday >= config.maxNudgesPerDay) {
            return DriftDecision(false, "nudge_budget_exhausted", nudgesUsedToday)
        }
        val distractionMin = recentBuckets.filter { it.isDistraction }.sumOf { it.minutes }
        return if (distractionMin >= config.driftThresholdMin) {
            DriftDecision(true, "distraction_${distractionMin}m", nudgesUsedToday + 1)
        } else {
            DriftDecision(false, "below_threshold", nudgesUsedToday)
        }
    }

    private fun sha256Hex(text: String): String {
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
