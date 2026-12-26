package com.vaultflow.shared

import com.vaultflow.shared.life.FoodCaptureIntent
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.life.MedicationInput
import com.vaultflow.shared.life.WidgetLifeReader
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.widget.WidgetSnapshotBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Widgets end to end (synthetic data): the Tracker / Habits widget taps call the same services the app uses
 * (LifeService water + dose, runtime habit check-in + energy) → EventStore → projectors → read models →
 * WidgetLifeReader + WidgetSnapshotBuilder → what the widget shows next.
 */
class WidgetFlowE2ETest {
    private val day = LocalDate(2027, 1, 4)
    private fun at(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(day, LocalTime(h, m)))

    @Test
    fun trackerTapsAreRealEventsAndTheSnapshotFollows() = runBlockingTest {
        var now = at(8, 20)
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "phone_widget", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { db })
        runtime.start()
        val ready = runtime.awaitReady()
        val hub = LifeHub(db, ready.eventStore, { now }, "phone")
        suspend fun snap() = runtime.refreshStateAwait().let { WidgetSnapshotBuilder.build(runtime.uiState.value, WidgetLifeReader.read(hub, now), now) }

        assertIs<LifeResult.Ok>(hub.service.addMedication(MedicationInput("Synthetic med", "5 mg", "8:00, 21:00")))
        runtime.addHabit("Stretch", "daily", "", "10")
        val first = snap()
        assertEquals("Due 08:00", first.meds?.label)
        assertEquals(0, first.water?.glasses)
        assertNull(first.steps, "no Health Connect data in the test")
        val habit = assertNotNull(first.topHabit)
        assertEquals("Stretch", habit.title)

        // "+1 water"
        now += 60_000
        assertIs<LifeResult.Ok>(hub.service.logFood(FoodCaptureIntent.Water(1)))
        // "Med taken": the due dose from the snapshot, through LifeService.recordDose.
        val meds = assertNotNull(first.meds)
        assertIs<LifeResult.Ok>(hub.service.recordDose(assertNotNull(meds.dueMedId), assertNotNull(meds.dueSlotAt), taken = true))
        // Habit check + energy 4.
        runtime.setHabitDoneToday(habit.id, true)
        runtime.logEnergy(4)

        val after = snap()
        assertEquals(1, after.water?.glasses)
        assertEquals("Next 21:00", after.meds?.label)
        assertEquals(1 to 2, after.meds?.takenToday to after.meds?.scheduledToday)
        assertTrue(after.habits.single().done)
        assertNull(after.topHabit, "nothing left to check today")
        assertEquals(4, after.energy)
        assertTrue(after.key != first.key)
        // Every tap was an event in the log (no direct read-model writes).
        val types = db.nightQueries.countEvents().executeAsOne()
        assertTrue(types >= 5, "events=$types")
    }
}
