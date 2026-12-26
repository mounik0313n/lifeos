package com.vaultflow.shared

import com.vaultflow.shared.health.HealthService
import com.vaultflow.shared.life.CoachEngine
import com.vaultflow.shared.life.FoodCaptureIntent
import com.vaultflow.shared.life.LifeDashboard
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.life.LifeService
import com.vaultflow.shared.life.MedicationInput
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.ui.kit.Period
import com.vaultflow.shared.health.HealthDashMath
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Health / Life dashboards end to end: LifeService appends → projector → read models → HealthView.dash / DashboardModel. */
class HealthDashboardE2ETest {
    private val now = IstTime.toEpochMs(LocalDateTime(2026, 12, 26, 21, 30))

    @Test fun dashboardNumbersComeFromEventsAndUndo() = runBlockingTest {
        val db = createTestDatabase()
        var clock = now - 2 * 86_400_000L
        val store = EventStore(db, node = "dash", clockNowMs = { clock })
        val life = LifeService(db, store, { clock })
        val health = HealthService(db, store, { clock })
        assertIs<LifeResult.Ok>(life.addMedication(MedicationInput(name = "Synthmed", times = "21:00")))
        clock = now - 60 * 60_000L
        assertIs<LifeResult.Ok>(life.logWorkout("walk", 20))
        val water = life.logFood(FoodCaptureIntent.Water(2))
        assertIs<LifeResult.Ok>(water)
        clock = now

        val dash = health.view(now).dash
        assertEquals(30, dash.days.size)
        assertEquals(2, dash.days.last().water)
        assertEquals(20, dash.days.last().loggedMin)
        assertEquals(20, dash.hourlyMin[20])
        assertEquals(20.0, HealthDashMath.summarize(dash.days, Period.DAY).activeMin)
        assertTrue(dash.recent.any { it.title == "Walk" && it.detail == "20 min" })
        assertTrue(dash.recent.any { it.title == "Water" })
        val due = dash.dueDoses.single()

        // One-tap Taken (irreversible statement) clears the due dose; undo of water removes it from the tiles.
        assertIs<LifeResult.Ok>(life.recordDose(due.medId, due.slotAt, true))
        assertIs<LifeResult.Ok>(life.undoAll(water.eventIds))
        val after = health.view(now).dash
        assertTrue(after.dueDoses.isEmpty())
        assertEquals(0, after.days.last().water)

        // Dashboard overview: 30-day Month model, six area rows, tasks gauge input.
        val model = LifeDashboard(db, CoachEngine(db, store, { clock }), { clock }).insights(now, count = 30)
        assertEquals(30, model.dayLabels.size)
        assertEquals(30, model.areas.first().spark.size)
        assertEquals(6, model.areas.size)
        assertEquals(0 to 0, model.tasks)
    }
}
