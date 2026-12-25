package com.vaultflow.shared

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.PlanTimelineMath
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.VaultFlowTab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Every intent the apps forward maps to the right runtime call (shared by androidCore + desk). */
class VaultFlowIntentHandlerTest {
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, h, m))

    @Test
    fun captureAndPlanIntentsDriveRuntime() = runBlockingTest {
        val runtime = VaultFlowRuntime(
            nodeId = "n_intent1",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { ist(8, 0) },
            openDatabase = { createTestDatabase() },
        )
        runtime.start()
        runtime.awaitReady()
        var latencyCalls = 0
        val handler = VaultFlowIntentHandler(
            runtime = runtime,
            scope = CoroutineScope(Dispatchers.Unconfined),
            nanoTime = { 0L },
            onCaptureLatency = { _, _, _ -> latencyCalls++ },
        )

        handler.handle(VaultFlowIntent.CaptureInputChanged("plan intent test"))
        handler.handle(VaultFlowIntent.SubmitCapture(source = "app"))?.join()
        assertEquals("", runtime.uiState.value.captureInput)
        assertNotNull(runtime.uiState.value.undoPrompt)
        assertEquals(1, latencyCalls)

        // Opening the Plan tab plans the day once.
        handler.handle(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN))?.join()
        assertEquals(VaultFlowTab.PLAN, runtime.uiState.value.selectedTab)
        assertTrue(runtime.uiState.value.plan.hasPlan)
        val block = runtime.uiState.value.plan.blocks.single()

        handler.handle(VaultFlowIntent.NudgeBlock(block.id, 15))?.join()
        val nudged = runtime.uiState.value.plan.blocks.single()
        assertEquals(block.startAt + 15 * 60_000L, nudged.startAt)
        assertTrue(nudged.locked)

        handler.handle(VaultFlowIntent.SetBlockLocked(block.id, false))?.join()
        assertTrue(!runtime.uiState.value.plan.blocks.single().locked)

        handler.handle(VaultFlowIntent.AddFixedEvent("Call", "25:00", "26:00"))
        assertNotNull(runtime.uiState.value.plan.message, "Bad time → plain-language message")
        handler.handle(VaultFlowIntent.DismissPlanMessage)
        assertNull(runtime.uiState.value.plan.message)

        handler.handle(VaultFlowIntent.AddFixedEvent("Call", "17:00", "17:30"))?.join()
        val fixed = runtime.uiState.value.plan.fixedEvents.single()
        handler.handle(VaultFlowIntent.DeleteFixedEvent(fixed.id))?.join()
        assertTrue(runtime.uiState.value.plan.fixedEvents.isEmpty())

        handler.handle(VaultFlowIntent.LogEnergy(4))?.join()
        assertEquals(4, runtime.uiState.value.plan.latestEnergy)

        handler.handle(VaultFlowIntent.SetBlockLocked(block.id, true))?.join()
        val undo = assertNotNull(runtime.uiState.value.plan.undo)
        handler.handle(VaultFlowIntent.UndoPlanChange(undo))?.join()
        assertTrue(!runtime.uiState.value.plan.blocks.single().locked)

        handler.handle(VaultFlowIntent.RequestReplan)?.join()
        handler.handle(VaultFlowIntent.DismissPlanUndo)
        assertNull(runtime.uiState.value.plan.undo)
    }

    @Test
    fun timelineSnappingAndTimeParsing() {
        assertEquals(15, PlanTimelineMath.snappedMinutes(dragPx = 20f, pxPerMin = 1.5f))   // 13.3 min → 15
        assertEquals(0, PlanTimelineMath.snappedMinutes(dragPx = 10f, pxPerMin = 1.5f))    // 6.7 min → 0
        assertEquals(-30, PlanTimelineMath.snappedMinutes(dragPx = -40f, pxPerMin = 1.5f)) // -26.7 → -30
        assertEquals(0, PlanTimelineMath.snappedMinutes(dragPx = 100f, pxPerMin = 0f))
        assertEquals(ist(9, 45), PlanTimelineMath.draggedStartMs(ist(9, 0), dragPx = 66f, pxPerMin = 1.5f))

        assertEquals(14 * 60 + 30, IstFormatter.parseHhMm("14:30"))
        assertEquals(9 * 60 + 5, IstFormatter.parseHhMm(" 9:05 "))
        assertNull(IstFormatter.parseHhMm("24:00"))
        assertNull(IstFormatter.parseHhMm("9:5"))
        assertNull(IstFormatter.parseHhMm("noon"))
        assertEquals("09:45", IstFormatter.formatTime(ist(9, 45)))
    }
}
