package com.vaultflow.shared

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.capture.LaunchIntentSanitizer
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptureHandlerTest {
    // Thursday, 2026-12-24 14:00 IST
    private val fixedNow = IstTime.toEpochMs(LocalDateTime(2026, 12, 24, 14, 0, 0))

    private fun newStore(): Pair<VaultFlowDatabase, EventStore> {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_test01", clockNowMs = { fixedNow })
        return db to store
    }

    @Test
    fun captureWithExplicitTimeCreatesItemAndArmableReminderAtomically() = runBlockingTest {
        val (db, store) = newStore()
        val handler = CaptureHandler(store, clockNowMs = { fixedNow }, deviceAffinity = "phone")

        val result = handler.capture(
            raw = "call back kal 5 baje",
            source = "widget",
            caps = listOf(CapSource.USER),
        )

        val expectedFireAt = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 17, 0, 0))
        assertEquals(expectedFireAt, result.dueAt)
        assertTrue(result.hasExplicitTime)
        val remId = assertNotNull(result.scheduledReminderId, "Explicit future time must create a reminder")
        assertEquals(expectedFireAt, result.scheduledFireAt)

        val item = assertNotNull(db.vaultFlowQueries.selectItemById(result.itemId.value).executeAsOneOrNull())
        assertEquals("call back", item.title)
        assertTrue(item.caps.contains("USER"))

        val armable = db.vaultFlowQueries.selectArmableReminders("phone", fixedNow).executeAsList()
        assertEquals(1, armable.size)
        assertEquals(remId.value, armable.single().id)
        assertEquals(result.itemId.value, armable.single().item_id)
        assertEquals(expectedFireAt, armable.single().fire_at)
        // CaptureReceived + ItemCreated + ScheduleReminder in one atomic batch
        assertEquals(3, store.readAllRawEvents().size)
    }

    @Test
    fun dateOnlyCaptureCreatesNoReminderByDefault() = runBlockingTest {
        val (db, store) = newStore()
        val handler = CaptureHandler(store, clockNowMs = { fixedNow }, deviceAffinity = "phone")

        val result = handler.capture(raw = "Submit report tomorrow", source = "app")
        assertNotNull(result.dueAt)
        assertFalse(result.hasExplicitTime)
        assertNull(result.scheduledReminderId)
        assertEquals(0, db.vaultFlowQueries.selectArmableReminders("phone", fixedNow).executeAsList().size)
        assertEquals(2, store.readAllRawEvents().size)
    }

    @Test
    fun undoCaptureDeletesItemViaEventStoreAppend() = runBlockingTest {
        val (db, store) = newStore()
        val handler = CaptureHandler(store, clockNowMs = { fixedNow })
        val result = handler.capture(raw = "Buy coffee", source = "app")

        assertEquals(1, db.vaultFlowQueries.selectActiveItems().executeAsList().size)
        val outcomes = store.append(listOf(Command.Undo(result.createdEventId)), Actor.USER)
        assertTrue(outcomes.single() is AppendOutcome.Applied)
        assertEquals(0, db.vaultFlowQueries.selectActiveItems().executeAsList().size)
        assertEquals(3, store.readAllRawEvents().size)
    }

    @Test
    fun spoofedIntentExtrasAreIgnored() {
        assertFalse(LaunchIntentSanitizer.shouldOpenCapture("android.intent.action.SEND", openCaptureFlag = false))
        assertFalse(LaunchIntentSanitizer.shouldOpenCapture("android.intent.action.SEND", openCaptureFlag = true))
        assertFalse(LaunchIntentSanitizer.shouldOpenCapture("android.intent.action.MAIN", openCaptureFlag = false))
        assertTrue(LaunchIntentSanitizer.shouldOpenCapture("android.intent.action.MAIN", openCaptureFlag = true))
    }
}
