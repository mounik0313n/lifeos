package com.vaultflow.shared

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.capture.LaunchIntentSanitizer
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CaptureHandlerTest {
    private val ist = IstTime.OFFSET
    private val fixedNow = LocalDateTime(2026, 12, 24, 14, 0, 0).toInstant(ist).toEpochMilliseconds()

    private fun newStore(): Pair<VaultFlowDatabase, EventStore> {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_test01", clockNowMs = { fixedNow })
        return db to store
    }

    @Test
    fun captureAppendsCaptureReceivedAndItemCreatedWithUserCaps() = runBlockingTest {
        val (db, store) = newStore()
        val handler = CaptureHandler(store, clockNowMs = { fixedNow })
        val itemId = Id("item-cap-1")

        val result = handler.capture(
            raw = "Submit report tomorrow at 6pm",
            source = "widget",
            itemId = itemId,
            caps = listOf(CapSource.USER),
        )

        assertEquals(itemId, result.itemId)
        assertNotNull(result.createdEventId)
        assertNotNull(result.dueAt)

        val item = assertNotNull(db.vaultFlowQueries.selectItemById(itemId.value).executeAsOneOrNull())
        assertEquals("Submit report", item.title)
        assertEquals("task", item.kind)
        assertTrue(item.caps.contains("USER"))
        assertEquals(2, store.readAllRawEvents().size)
    }

    @Test
    fun undoCaptureDeletesItemViaEventStoreAppend() = runBlockingTest {
        val (db, store) = newStore()
        val handler = CaptureHandler(store, clockNowMs = { fixedNow })
        val result = handler.capture(raw = "Buy coffee", source = "app")

        val activeBefore = db.vaultFlowQueries.selectActiveItems().executeAsList()
        assertEquals(1, activeBefore.size)

        val outcomes = store.append(
            commands = listOf(Command.Undo(result.createdEventId)),
            actor = com.vaultflow.shared.model.Actor.USER,
        )
        assertTrue(outcomes.single() is AppendOutcome.Applied)

        val activeAfter = db.vaultFlowQueries.selectActiveItems().executeAsList()
        assertEquals(0, activeAfter.size)
        // Event log is append-only (CaptureReceived, ItemCreated, ItemDeleted)
        assertEquals(3, store.readAllRawEvents().size)
    }

    @Test
    fun spoofedIntentExtrasAreIgnored() {
        assertFalse(
            LaunchIntentSanitizer.shouldOpenCapture(
                action = "android.intent.action.SEND",
                openCaptureFlag = false,
                hasTextExtra = true,
            ),
        )
        assertFalse(
            LaunchIntentSanitizer.shouldOpenCapture(
                action = "android.intent.action.MAIN",
                openCaptureFlag = false,
                hasTextExtra = true,
            ),
        )
        assertTrue(
            LaunchIntentSanitizer.shouldOpenCapture(
                action = "android.intent.action.MAIN",
                openCaptureFlag = true,
                hasTextExtra = true, // flag opens input, text extra is ignored
            ),
        )
    }
}
