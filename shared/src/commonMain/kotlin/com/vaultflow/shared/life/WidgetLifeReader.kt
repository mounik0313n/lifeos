package com.vaultflow.shared.life

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.ui.widget.WidgetDose
import com.vaultflow.shared.ui.widget.WidgetLife

/**
 * Reads the life read models the widgets / Desk Today strip need (no writes): today's coach day (water, Health
 * Connect steps, screen time, WorkSensor focus), the owner's limits / water target and the medication slots of
 * the last and next 24 h with their taken/skipped marks. The pure mapping is `WidgetSnapshotBuilder`.
 */
object WidgetLifeReader {
    private const val DAY_MS = 86_400_000L

    fun read(hub: LifeHub, nowMs: Long): WidgetLife {
        val day = hub.coach.day(IstTime.toLocalDateTime(nowMs).date, nowMs)
        val life = hub.database.lifeQueries
        val meds = life.selectLiveMedications().executeAsList().mapNotNull(Med::from).filter { it.active }
        val from = nowMs - DAY_MS
        val to = nowMs + DAY_MS
        val marked = if (meds.isEmpty()) emptySet() else life.selectDosesBetween(from, to + 1).executeAsList().map { it.med_id to it.slot_at }.toSet()
        val doses = meds.flatMap { m -> MedSchedule.slots(m, from, to).map { WidgetDose(m.id, it, (m.id to it) in marked) } }
        return WidgetLife(
            waterGlasses = day.waterGlasses,
            waterTarget = hub.service.targets()[LifeCommand.TARGET_WATER],
            steps = day.steps,
            screenMinByCategory = day.screenMinByCategory,
            screenLimits = hub.service.limits(),
            focusMin = day.focusMin,
            stepGoal = runCatching {
                hub.database.healthQueries.selectProfileField(com.vaultflow.shared.health.HealthFields.TARGET_STEPS).executeAsOneOrNull()?.value_json?.trim('"')?.toDoubleOrNull()?.toInt()
            }.getOrNull()?.takeIf { it > 0 },
            doses = doses,
        )
    }
}
