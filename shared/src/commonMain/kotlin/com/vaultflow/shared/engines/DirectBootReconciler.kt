package com.vaultflow.shared.engines

data class PendingDirectBootFire(
    val reminderId: String,
    val firedAtMs: Long,
)

data class PendingDirectBootAction(
    val reminderId: String,
    val action: String, // "done" | "snooze_10m"
    val atMs: Long,
)

data class DirectBootReconcileResult(
    val firesApplied: Int,
    val actionsApplied: Int,
)

/**
 * Reconciles fires and Done/Snooze actions that occurred during direct boot (while locked,
 * before the SQLCipher DB was readable).
 *
 * Idempotent: skips any fire whose `last_fired >= firedAtMs` so recurring series never advance twice.
 */
object DirectBootReconciler {
    const val ACTION_DONE = "done"
    const val ACTION_SNOOZE_10M = "snooze_10m"

    suspend fun reconcile(
        engine: ReminderEngine,
        lastFiredLookup: (reminderId: String) -> Long?,
        fires: List<PendingDirectBootFire>,
        actions: List<PendingDirectBootAction>,
    ): DirectBootReconcileResult {
        var firesApplied = 0
        val processedIds = mutableSetOf<String>()
        for (fire in fires) {
            val dedupKey = "${fire.reminderId}:${fire.firedAtMs}"
            if (!processedIds.add(dedupKey)) continue
            val existingLastFired = lastFiredLookup(fire.reminderId)
            if (existingLastFired != null && existingLastFired >= fire.firedAtMs) {
                continue
            }
            engine.onFired(fire.reminderId, fire.firedAtMs)
            firesApplied++
        }

        var actionsApplied = 0
        for (act in actions) {
            when (act.action) {
                ACTION_DONE -> {
                    engine.markDone(act.reminderId)
                    actionsApplied++
                }
                ACTION_SNOOZE_10M -> {
                    engine.snooze10m(act.reminderId, act.atMs)
                    actionsApplied++
                }
            }
        }
        return DirectBootReconcileResult(firesApplied = firesApplied, actionsApplied = actionsApplied)
    }
}
