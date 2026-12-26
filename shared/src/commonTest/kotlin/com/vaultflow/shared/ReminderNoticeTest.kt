package com.vaultflow.shared

import com.vaultflow.shared.engines.ReminderNotices
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.MedicationSnapshot
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.life.MedSchedule
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.i18n.UiLang
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** P0-2: reminder notifications say what they are for (pure builder + read-model loader). */
class ReminderNoticeTest {
    private val now = 1_766_565_000_000L
    private val hour = 3_600_000L

    @Test
    fun titleIsTheTaskAndTextIsDueTimeAndProject() {
        val due = now + 3 * hour
        val n = ReminderNotices.build(UiLang.EN, "Call the plumber", due, "Kitchen", now, itemId = "item-1")
        assertEquals("Call the plumber", n.title)
        assertEquals("Due ${IstFormatter.formatTime(due)} · Kitchen", n.text)
        assertEquals("item-1", n.itemId)
        assertFalse(n.medication)
    }

    @Test
    fun emptyTitleFallsBackToReminderAndNoTimeSaysReminderDue() {
        assertEquals("Reminder", ReminderNotices.build(UiLang.EN, "   ", null, null, now).title)
        assertEquals("Reminder", ReminderNotices.build(UiLang.EN, null, null, null, now).title)
        assertEquals("Reminder due", ReminderNotices.build(UiLang.EN, null, null, null, now).text)
        assertEquals("రిమైండర్", ReminderNotices.build(UiLang.TE, "", null, null, now).title)
    }

    @Test
    fun longTitleIsTruncatedOnOneLineWithEllipsis() {
        val long = "Prepare the quarterly review\nfor the whole team " + "x".repeat(200)
        val t = ReminderNotices.build(UiLang.EN, long, null, null, now).title
        assertEquals(ReminderNotices.TITLE_MAX, t.length)
        assertTrue(t.endsWith("…"))
        assertFalse(t.contains('\n'))
        assertTrue(t.startsWith("Prepare the quarterly review for the whole team"))
    }

    @Test
    fun otherDayShowsDateAndMissedSaysWasDue() {
        val due = now + 30 * hour
        val n = ReminderNotices.build(UiLang.EN, "Pay rent", due, null, now, missed = true)
        assertEquals("Was due ${IstFormatter.formatShort(due).removeSuffix(" IST")}", n.text)
    }

    @Test
    fun medicationHasNoTaskToOpen() {
        val n = ReminderNotices.build(UiLang.EN, "Metformin 500 mg", now, null, now, medication = true, itemId = "med-1")
        assertTrue(n.medication)
        assertNull(n.itemId)
    }

    @Test
    fun loadReadsTaskProjectAndMedicationFromReadModels() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_notice", clockNowMs = { now })
        val due = now + 2 * hour
        store.append(
            listOf(
                GoalsCommand.CreateProject(Id("p1"), ProjectSnapshot("Beta launch")),
                Command.CreateItem(Id("t1"), ItemSnapshot("task", "Send the beta invite", projectId = "p1", dueAt = due), listOf(CapSource.USER)),
                Command.ScheduleReminder(Id("r1"), ReminderSnapshot(itemId = "t1", fireAt = due), listOf(CapSource.USER)),
                LifeCommand.AddMedication(Id("m1"), MedicationSnapshot("Vitamin D", "1000 IU", listOf("08:00"), startDay = "2025-12-01")),
                Command.ScheduleReminder(Id("med:m1:0800"), ReminderSnapshot(itemId = "m1", fireAt = due, channel = MedSchedule.CHANNEL), listOf(CapSource.USER)),
            ),
            Actor.USER,
        )
        val task = ReminderNotices.load(db, "r1", UiLang.EN, now)
        assertEquals("Send the beta invite", task.title)
        assertEquals("Due ${IstFormatter.formatTime(due)} · Beta launch", task.text)
        assertEquals("t1", task.itemId)

        val med = ReminderNotices.load(db, "med:m1:0800", UiLang.EN, now)
        assertEquals("Vitamin D 1000 IU", med.title)
        assertTrue(med.medication)
        assertNull(med.itemId)

        val missed = ReminderNotices.load(db, "r1", UiLang.EN, now + 5 * hour, missedAtMs = due)
        assertTrue(missed.text.startsWith("Was due "))

        val unknown = ReminderNotices.load(db, "nope", UiLang.EN, now)
        assertEquals("Reminder", unknown.title)
        assertNull(unknown.itemId)
    }
}
