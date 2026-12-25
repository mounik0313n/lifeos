package com.vaultflow.shared

import com.vaultflow.shared.health.HealthController
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Capture box → health quick log: an implausible reading ("bp 310/85") is neither stored as a vital nor silently
 * filed as a task. The text goes back into the box with a choice; Add again saves it as a task. Synthetic data.
 */
class UnusualReadingCaptureTest {
    private val now = IstTime.toEpochMs(LocalDateTime(2026, 12, 26, 9, 0))

    @Test
    fun unusualReadingAsksFirstThenSavesAsTaskOnSecondAdd() = runBlockingTest {
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "n_unusual", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { db })
        runtime.start()
        runtime.awaitReady()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val health = HealthController(runtime, scope, { now }, "desk")
        val handler = VaultFlowIntentHandler(runtime = runtime, scope = scope, nanoTime = { 0L }, healthQuickLog = health::quickLogFromCapture)
        fun items() = db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList().size
        fun events() = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().size

        // A normal reading is still a vital log (no task).
        handler.handle(VaultFlowIntent.CaptureInputChanged("bp 130/85"))
        handler.handle(VaultFlowIntent.SubmitCapture(source = "app"))?.join()
        assertNotNull(runtime.uiState.value.plan.undo, "plausible BP → vital logged with Undo")
        assertEquals(0, items())

        // Typo: nothing stored, text back in the box, plain-language choice.
        val eventsBefore = events()
        handler.handle(VaultFlowIntent.CaptureInputChanged("bp 310/85"))
        handler.handle(VaultFlowIntent.SubmitCapture(source = "app"))?.join()
        assertEquals(eventsBefore, events(), "no vital, no capture, no task")
        assertEquals("bp 310/85", runtime.uiState.value.captureInput)
        val prompt = assertNotNull(runtime.uiState.value.undoPrompt)
        assertTrue("looks unusual" in prompt.label && "Add again" in prompt.label, prompt.label)
        assertTrue(prompt.lifeLog && prompt.lifeEventIds.isEmpty(), "message only: no Undo action")

        // Add again with the same text → saved as a task (the owner chose it).
        handler.handle(VaultFlowIntent.SubmitCapture(source = "app"))?.join()
        assertEquals(1, items())
        assertEquals("", runtime.uiState.value.captureInput)

        // The choice is one-shot: the same typo later asks again.
        handler.handle(VaultFlowIntent.CaptureInputChanged("bp 310/85"))
        handler.handle(VaultFlowIntent.SubmitCapture(source = "app"))?.join()
        assertEquals(1, items())
        assertEquals("bp 310/85", runtime.uiState.value.captureInput)
    }
}
