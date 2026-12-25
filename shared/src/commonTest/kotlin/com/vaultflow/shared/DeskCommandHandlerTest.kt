package com.vaultflow.shared

import com.vaultflow.shared.engines.DeskCommandHandler
import com.vaultflow.shared.engines.DriftNudgeEngine
import com.vaultflow.shared.engines.FocusSession
import com.vaultflow.shared.engines.FocusTarget
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Command bar → shared runtime, through the real capture and plan paths (clock faked). */
class DeskCommandHandlerTest {
    private val start = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 10, 0))

    @Test
    fun captureReplanFocusDoneAndHonestAsk() = runBlockingTest {
        val clock = MutableStateFlow(start)
        val runtime = VaultFlowRuntime(
            nodeId = "n_cmd01",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { clock.value },
            openDatabase = { createTestDatabase() },
            deviceAffinity = "desk",
        )
        runtime.start()
        val ready = runtime.awaitReady()
        val drift = DriftNudgeEngine(ready.database) { clock.value }
        val focus = FocusSession { clock.value }
        val handler = DeskCommandHandler(
            runtime = runtime,
            currentFocusTarget = { drift.currentBlock(clock.value)?.let { FocusTarget(it.blockId, it.title, it.endAtMs) } },
            startFocus = { focus.start(it) },
            onBlockDone = { if (focus.activeBlockId == it) focus.stop() },
        )

        // No block yet → /focus explains instead of pretending.
        val noBlock = handler.execute("/focus")
        assertFalse(noBlock.ok)

        // Plain text = capture through the existing runtime path.
        val cap = handler.execute("draft desk notes")
        assertTrue(cap.ok && cap.close)
        val item = ready.database.vaultFlowQueries.selectActiveItems().executeAsList().single()
        assertEquals("draft desk notes", item.title)

        // /plan re-plans through DayPlanService → plan_blocks.
        val plan = handler.execute("/plan")
        assertTrue(plan.ok)
        assertEquals("Re-planned today", plan.message)
        val block = ready.database.vaultFlowQueries.selectActivePlanBlocksForDay("2026-12-25").executeAsList().single()
        assertEquals(item.id, block.item_id)
        clock.value = block.start_at + 60_000L

        // /focus now starts focus on the block covering 10:00.
        val f = handler.execute("/focus")
        assertTrue(f.ok, f.message)
        assertEquals(block.id, focus.activeBlockId)

        // /ask (no brain) and bad input are honest: nothing changes, nothing is sent.
        val eventsBefore = ready.eventStore.readAllRawEvents().size
        val ask = handler.execute("/ask what next?")
        assertFalse(ask.ok)
        assertTrue(ask.message.startsWith("Brain not connected yet"))
        assertFalse(handler.execute("/ask").ok)
        assertFalse(handler.execute("/bogus").ok)
        assertFalse(handler.execute("  ").ok)
        assertEquals(eventsBefore, ready.eventStore.readAllRawEvents().size)

        // /done completes the current block through the Slice 5a path: task done, block done, focus stops.
        val done = handler.execute("/done")
        assertTrue(done.ok, done.message)
        assertEquals("done", ready.database.vaultFlowQueries.selectItemById(item.id).executeAsOne().status)
        assertEquals("done", ready.database.goalsQueries.selectBlockProgress(block.id).executeAsOne().status)
        assertEquals(null, focus.activeBlockId)
        assertTrue(ready.eventStore.readAllRawEvents().size > eventsBefore)

        // With a bridge, /ask forwards the text.
        val bridged = DeskCommandHandler(runtime, { null }, { false }, askBridge = { q -> "echo:$q" })
        assertEquals("echo:hi", bridged.execute("/ask hi").message)
    }
}
