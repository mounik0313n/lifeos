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
        clock = nowMs
        val out = svc.quickLog("sugar 104 fasting")
        HealthUiState(view = svc.view(nowMs), message = out.message, undo = out.eventIds)
    }
}
