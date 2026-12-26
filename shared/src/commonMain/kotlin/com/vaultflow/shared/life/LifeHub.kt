package com.vaultflow.shared.life

import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase

/**
 * Composition-root bundle for the life areas (Desk now; phone later through the same class):
 * write side ([service]), coach ([coach]) and the read-only screen model ([dashboard]).
 */
class LifeHub(
    /** Exposed read-only for the Dashboard feeds of the other lanes ([CompanionDashboardFeeds]). */
    val database: VaultFlowDatabase,
    val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    deviceAffinity: String,
    onReminderScheduled: (reminderId: String, fireAtMs: Long) -> Unit = { _, _ -> },
    onReminderCancelled: (reminderId: String) -> Unit = {},
) : LifeCaptureRoute {
    val service = LifeService(database, eventStore, clockNowMs, deviceAffinity, onReminderScheduled, onReminderCancelled)
    val coach = CoachEngine(database, eventStore, clockNowMs)
    val dashboard = LifeDashboard(database, coach, clockNowMs, LifeBentoBuilder(database, eventStore, clockNowMs))

    /** Personal patterns (owner decision 2026-12-26): deterministic, on device, shown on the Dashboard. */
    val patterns = com.vaultflow.shared.patterns.PatternsService(database, eventStore, coach, clockNowMs, service)
    private var lastTickAt = 0L

    /** The hub clock (UTC ms), for read-only feeds. */
    fun now(): Long = clockNowMs()

    /**
     * Quick log ("took my BP tablet", "gym 45 min", "Kotlin chadivanu 30 min"). Returns a short confirmation,
     * or null when the text is not a life log (callers then treat it as a normal capture).
     */
    suspend fun handleCapture(text: String): String? = when (val i = LifeCapture.parse(text)) {
        null -> FoodCapture.parse(text)?.let { f -> (service.logFood(f) as? LifeResult.Ok)?.let { foodMessage(f) } ?: "Not recorded." }
        is LifeCaptureIntent.Dose -> when (val r = service.recordTakenByName(i.query)) {
            is LifeResult.Ok -> "Marked taken."
            is LifeResult.Rejected -> when (r.reason) {
                "no_medication_match" -> "Which medication? Mark it on the Life screen."
                "nothing_due" -> "No dose is due now."
                else -> "Not recorded (${r.reason})."
            }
        }
        is LifeCaptureIntent.Workout -> if (service.logWorkout(i.type, i.minutes) is LifeResult.Ok) "Logged ${i.minutes} min ${i.type}." else "Not recorded."
        is LifeCaptureIntent.Skill -> if (service.logSkill(i.skill, i.minutes) is LifeResult.Ok) "Logged ${i.minutes} min ${LifeCapture.display(LifeCapture.slug(i.skill))}." else "Not recorded."
    }

    /**
     * Main capture box route: records the log and returns the confirmation ONLY when [text] is an
     * unambiguous life log that was recorded. Anything else (no match, nothing due, not a log) → null
     * and the caller captures it as usual (Flow A unchanged).
     */
    override suspend fun tryLog(text: String): LifeLogged? {
        val r = when (val i = LifeCapture.parse(text)) {
            null -> return FoodCapture.parse(text)?.let { f -> service.logFood(f).okOrNull()?.let { LifeLogged(foodMessage(f), it.eventIds) } }
            is LifeCaptureIntent.Dose -> service.recordTakenByName(i.query).okOrNull()?.let { LifeLogged("Marked taken.", emptyList()) }
            is LifeCaptureIntent.Workout -> service.logWorkout(i.type, i.minutes).okOrNull()?.let { LifeLogged("Logged ${i.minutes} min ${i.type}.", it.eventIds) }
            is LifeCaptureIntent.Skill -> service.logSkill(i.skill, i.minutes).okOrNull()?.let {
                LifeLogged("Logged ${i.minutes} min ${LifeCapture.display(LifeCapture.slug(i.skill))}.", it.eventIds)
            }
        }
        return r
    }

    override suspend fun undo(eventIds: List<String>): Boolean = eventIds.isNotEmpty() && service.undoAll(eventIds) is LifeResult.Ok

    /** "Logged lunch: 2 roti, dal (~380 kcal, 15 g protein, estimate)." / "Logged 2 glasses of water." */
    fun foodMessage(f: FoodCaptureIntent): String = when (f) {
        is FoodCaptureIntent.Water -> "Logged ${f.glasses} glass${if (f.glasses == 1) "" else "es"} of water."
        is FoodCaptureIntent.Meal -> {
            val meal = f.meal.ifEmpty { FoodCapture.mealAt(clockNowMs()) }
            val items = f.items.joinToString(", ") { (if (it.qty == 1.0) "" else fmtQty(it.qty) + " ") + it.name }
            "Logged $meal: $items (~${f.items.sumOf { it.kcal }} kcal, ${f.items.sumOf { it.proteinG }.toInt()} g protein, estimate)."
        }
    }

    private fun fmtQty(q: Double): String = if (q == kotlin.math.floor(q)) q.toInt().toString() else q.toString()

    private fun LifeResult.okOrNull(): LifeResult.Ok? = this as? LifeResult.Ok

    /** Coach tick, throttled to once per [minIntervalMs] (thermal: the Desk loop runs every 30 s). */
    suspend fun tick(rules: RulesEngine?, minIntervalMs: Long = 5 * 60_000L): CoachTick? {
        val now = clockNowMs()
        if (now - lastTickAt < minIntervalMs) return null
        lastTickAt = now
        service.reconcileReminders(now)
        return coach.tick(rules, now)
    }
}

/** A recorded life log: confirmation text + the events an Undo reverts (empty when not undoable). */
data class LifeLogged(val message: String, val eventIds: List<String>)

/** How the main capture box reaches the life parser (VaultFlowIntentHandler); null route = Flow A only. */
interface LifeCaptureRoute {
    suspend fun tryLog(text: String): LifeLogged?
    suspend fun undo(eventIds: List<String>): Boolean
}
