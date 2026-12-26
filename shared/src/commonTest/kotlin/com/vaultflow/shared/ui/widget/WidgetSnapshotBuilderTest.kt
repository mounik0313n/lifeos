package com.vaultflow.shared.ui.widget

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.GoalsUiState
import com.vaultflow.shared.ui.HabitUiModel
import com.vaultflow.shared.ui.ItemUiModel
import com.vaultflow.shared.ui.PlanBlockUiModel
import com.vaultflow.shared.ui.PlanUiState
import com.vaultflow.shared.ui.VaultFlowUiState
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** WidgetSnapshotBuilder: the one pure mapping behind every widget + the Desk Today strip (synthetic data). */
class WidgetSnapshotBuilderTest {
    private val day = LocalDate(2026, 12, 26) // Saturday
    private fun at(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(day, LocalTime(h, m)))
    private val now = at(10, 30)
    private val min = 60_000L

    private fun item(id: String, status: String = "open") = ItemUiModel(id, "task", "Task $id", "", null, 0L, listOf(CapSource.USER), status = status)
    private fun habit(id: String, today: Boolean = true, done: Boolean = false, streak: Int = 0, archived: Boolean = false) =
        HabitUiModel(id, "Habit $id", "daily", "", 15, archived, today, done, streak)

    @Test
    fun emptyDayIsCalmAndHasNoLifeLines() {
        val w = WidgetSnapshotBuilder.build(VaultFlowUiState(), null, now)
        assertEquals("Sat 26 Dec", w.dateLabel)
        assertEquals("Free for the rest of today", w.headline)
        assertNull(w.headlineDetail)
        assertEquals(0 to 0, w.doneToday to w.totalToday)
        assertNull(w.meds); assertNull(w.water); assertNull(w.steps); assertNull(w.screen); assertNull(w.focusMin)
        assertTrue(w.habits.isEmpty()); assertNull(w.topHabit); assertNull(w.energy)
        // Life ready but nothing logged: water 0, no meds line, no screen line.
        val ready = WidgetSnapshotBuilder.build(VaultFlowUiState(), WidgetLife(), now)
        assertEquals(WaterLine(0, null), ready.water)
        assertNull(ready.meds)
        assertNull(ready.screen)
        assertEquals(0, ready.focusMin)
    }

    @Test
    fun busyDayShowsCurrentBlockProgressHabitsAndLimits() {
        val blocks = listOf(
            PlanBlockUiModel("b1", "i1", "Deep work", at(10), at(11, 30), locked = false),
            PlanBlockUiModel("b2", "i2", "Gym", at(14), at(15), locked = false, kind = "habit"),
        )
        val state = VaultFlowUiState(
            nowItems = listOf(item("a", "done"), item("b", "done"), item("c"), item("d")),
            plan = PlanUiState(dayStartMs = at(6, 30), dayEndMs = at(22, 30), blocks = blocks, latestEnergy = 4),
            goals = GoalsUiState(habits = listOf(habit("x", today = false), habit("y", done = true, streak = 5), habit("z", streak = 2), habit("old", archived = true), habit("w"))),
        )
        val life = WidgetLife(
            waterGlasses = 4, waterTarget = 8, steps = 4_200, focusMin = 95,
            screenMinByCategory = mapOf("social" to 50, "video" to 20, "work" to 60), screenLimits = mapOf("social" to 45, "video" to 60),
        )
        val w = WidgetSnapshotBuilder.build(state, life, now)
        assertEquals("Now · Deep work", w.headline)
        assertEquals("until 11:30", w.headlineDetail)
        assertEquals(0.5f, w.progress)
        assertEquals("4/8", w.water?.label)
        assertEquals(4_200, w.steps)
        assertEquals(95, w.focusMin)
        assertEquals(4, w.energy)
        val screen = w.screen!!
        assertEquals("2h 10m", screen.label)
        assertEquals("social", screen.category, "the category closest to / over its limit")
        assertTrue(screen.over)
        assertEquals("social 50/45m", screen.limitLabel)
        // Today's habits first (Goals order kept), archived dropped, at most 3; top habit = first due and not done.
        assertEquals(listOf("y", "z", "w"), w.habits.map { it.id })
        assertEquals("z", w.topHabit?.id)
        assertEquals(5, w.habits.first().streak)
        // Between blocks: "Free until 14:00 · then Gym".
        val later = WidgetSnapshotBuilder.build(state, life, at(12))
        assertEquals("Free until 14:00", later.headline)
        assertEquals("then Gym", later.headlineDetail)
    }

    @Test
    fun overdueMedIsDueAndLateWithoutTheMedicineName() {
        val doses = listOf(
            WidgetDose("m1", at(8), marked = false), // 2.5 h late
            WidgetDose("m1", at(21), marked = false),
            WidgetDose("m2", at(9), marked = true),
            WidgetDose("m1", at(8) - 24 * 60 * min, marked = true), // yesterday: not counted in today's totals
        )
        val meds = WidgetSnapshotBuilder.meds(doses, now)!!
        assertEquals("m1" to at(8), meds.dueMedId to meds.dueSlotAt)
        assertEquals("Due 08:00", meds.label)
        assertTrue(meds.late)
        assertEquals(1 to 3, meds.takenToday to meds.scheduledToday)
        // Marked → next upcoming, not tappable.
        val after = WidgetSnapshotBuilder.meds(doses.map { if (it.slotAt == at(8)) it.copy(marked = true) else it }, now)!!
        assertNull(after.dueMedId)
        assertEquals("Next 21:00", after.label)
        assertFalse(after.late)
        // A dose up to 60 min ahead is already "due" (LifeService accepts an early "taken").
        assertEquals("Due 11:15", WidgetSnapshotBuilder.meds(listOf(WidgetDose("m3", at(11, 15), false)), now)!!.label)
        assertEquals("All taken", WidgetSnapshotBuilder.meds(listOf(WidgetDose("m3", at(9), true)), now)!!.label)
        assertNull(WidgetSnapshotBuilder.meds(emptyList(), now))
    }

    @Test
    fun noHealthConnectMeansNoStepsButEverythingElseStillShows() {
        val w = WidgetSnapshotBuilder.build(VaultFlowUiState(), WidgetLife(waterGlasses = 2, steps = null), now)
        assertNull(w.steps)
        assertEquals("2", w.water?.label)
        assertNull(w.screen, "no usage data either")
    }

    @Test
    fun keyFollowsLifeChanges() {
        val a = WidgetSnapshotBuilder.build(VaultFlowUiState(), WidgetLife(waterGlasses = 1), now)
        val b = WidgetSnapshotBuilder.build(VaultFlowUiState(), WidgetLife(waterGlasses = 2), now)
        val c = WidgetSnapshotBuilder.build(VaultFlowUiState(captureInput = "typing"), WidgetLife(waterGlasses = 1), now)
        assertNotEquals(a.key, b.key)
        assertEquals(a.key, c.key)
    }
}
