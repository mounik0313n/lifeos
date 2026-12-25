package com.vaultflow.shared.health

import com.vaultflow.shared.brain.ContextRow
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.store.VaultFlowDatabase

/**
 * Health rows offered to the Planner context (ARCHITECTURE §5 [2], §12 governance).
 * - Returns NOTHING unless the owner turned on `consent.planner` in the health profile (default off).
 * - With consent: conditions, allergies, accepted targets and the latest reading per vital (numbers only).
 *   Journal check-ins (`intimate`) are never included, with or without consent.
 * - Rows keep their own caps; `PlannerContextBuilder.build` still drops anything not entirely USER.
 * The Planner context builder also drops every `items` row whose sensitivity is not `normal`
 * (health reminder notes, follow-up tasks) — see `PlanInterpreter.plannerContext`.
 */
object HealthPlannerContext {
    const val KIND = "health"
    private const val MAX_VITALS = 6

    fun consented(database: VaultFlowDatabase): Boolean =
        database.healthQueries.selectProfileField(HealthFields.CONSENT_PLANNER).executeAsOneOrNull()?.value_json == "true"

    fun rows(database: VaultFlowDatabase): List<ContextRow> {
        if (!consented(database)) return emptyList()
        val q = database.healthQueries
        val profile = HealthProfile.from(q.selectAllProfile().executeAsList().associate { it.field_key to HealthProjector.decode(it.value_json) })
        val out = mutableListOf<ContextRow>()
        for (kind in listOf(HealthService.KIND_CONDITION, HealthService.KIND_ALLERGY)) {
            for (r in q.selectVisibleHealthRecords(kind).executeAsList()) {
                out += ContextRow(r.id, "$kind: ${r.label}", EventCodec.decodeCaps(r.caps).toSet(), kind = KIND)
            }
        }
        val targets = listOfNotNull(
            profile.targetSteps?.let { "steps $it/day" },
            profile.targetWaterMl?.let { "water $it ml/day" },
            profile.targetProteinG?.let { "protein $it g/day" },
            profile.targetSleepH?.let { "sleep ${HealthMath.fmt(it)} h" },
        )
        if (targets.isNotEmpty()) {
            val caps = q.selectAllProfile().executeAsList().filter { it.field_key.startsWith("target.") }
                .flatMap { EventCodec.decodeCaps(it.caps) }.toSet()
            out += ContextRow("health:targets", "health targets: " + targets.joinToString(", "), caps, kind = KIND)
        }
        val latest = q.selectVisibleHealthRecords(HealthService.KIND_VITAL).executeAsList()
            .groupBy { it.subkind }.mapNotNull { (_, rows) -> rows.firstOrNull() }.take(MAX_VITALS)
        for (r in latest) {
            val v1 = r.v1 ?: continue
            val reading = VitalReading(r.subkind, v1, r.v2, r.v3)
            out += ContextRow(r.id, "latest ${VitalKind.label(r.subkind).lowercase()}: ${reading.display()}", EventCodec.decodeCaps(r.caps).toSet(), kind = KIND)
        }
        return out
    }
}
