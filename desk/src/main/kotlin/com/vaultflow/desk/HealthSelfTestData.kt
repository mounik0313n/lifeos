package com.vaultflow.desk

import com.vaultflow.shared.health.HealthFields
import com.vaultflow.shared.health.HealthMath
import com.vaultflow.shared.health.HealthRoutines
import com.vaultflow.shared.health.HealthService
import com.vaultflow.shared.health.HealthUiState
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import kotlinx.coroutines.runBlocking

/**
 * SYNTHETIC health data for the `ui` selftest renders (Desk + phone size). Built through the real
 * HealthService on an in-memory DB, so the screen renders exactly what the read models produce.
 */
internal object SyntheticHealth {
    fun state(nowMs: Long): HealthUiState = runBlocking {
        val db = DesktopDbFactory().createInMemoryDatabase()
        var clock = nowMs - 6 * 86_400_000L
        val store = EventStore(db, node = "uihealth", clockNowMs = { clock })
        val svc = HealthService(db, store, { clock }, deviceAffinity = "desk")
        svc.setProfileValues(
            mapOf(
                HealthFields.HEIGHT_CM to 172.0, HealthFields.BIRTH_YEAR to 1993,
                HealthFields.SEX to "male", HealthFields.ACTIVITY to "light",
                HealthFields.BLOOD_GROUP to "B+", HealthFields.EMERGENCY_NAME to "Asha",
                HealthFields.EMERGENCY_RELATION to "sister",
            ),
        )
        svc.addCondition("hypertension", "High blood pressure")
        svc.addAllergy("Penicillin")
        svc.setRoutine("bp_evening", true)
        val bp = listOf(132 to 86, 138 to 88, 129 to 84, 141 to 91, 134 to 85, 128 to 82, 150 to 95)
        for ((i, r) in bp.withIndex()) {
            clock = nowMs - (6 - i) * 86_400_000L - 2 * 3_600_000L
            svc.quickLog("bp ${r.first}/${r.second}")
            svc.quickLog("weight ${HealthMath.fmt(78.4 - i * 0.3)}")
            svc.checkIn(HealthRoutines.CHECKIN_MORNING, a = 3 + i % 2, b = 3)
        }
        // Life logs through the real LifeService (walks, water, one medication with a dose due).
        val life = com.vaultflow.shared.life.LifeService(db, store, { clock }, "desk")
        clock = nowMs - 30 * 86_400_000L
        life.addMedication(com.vaultflow.shared.life.MedicationInput(name = "Amlodipine", dose = "5 mg", times = "8:00, 21:00"))
        for (back in 0..6) {
            clock = nowMs - back * 86_400_000L - 3 * 3_600_000L
            life.logWorkout("walk", 15 + (back * 7) % 25)
            life.logFood(com.vaultflow.shared.life.FoodCaptureIntent.Water(4 + back % 3))
        }
        clock = nowMs - 90 * 60_000L
        life.logWorkout("walk", 20)
        clock = nowMs
        val out = svc.quickLog("sugar 104 fasting")
        val view = svc.view(nowMs)
        // Synthetic Health Connect numbers (selftest only): 30 days of steps / sleep / resting HR.
        val days = view.dash.days.mapIndexed { i, d ->
            d.copy(steps = 5200L + (i * 1373L) % 6100, sleepMin = 380L + (i * 37L) % 110, restingHr = 60L + i % 5, activeMin = 25L + (i * 11L) % 40)
        }
        HealthUiState(view = view.copy(dash = view.dash.copy(days = days, hasSensor = true, stepGoal = 8000, sleepGoalH = 7.5, waterGoal = 8)), message = out.message, undo = out.eventIds)
    }
}
