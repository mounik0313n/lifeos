package com.vaultflow.shared

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlanUndoTest {
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, h, m))

    private suspend fun runtimeWithOneBlock(): Pair<VaultFlowRuntime, String> {
        val runtime = VaultFlowRuntime(
            nodeId = "n_undo01",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { ist(8, 0) },
            openDatabase = { createTestDatabase() },
        )
        runtime.start()
        runtime.awaitReady().eventStore.append(
            listOf(Command.CreateItem(Id("u1"), ItemSnapshot(kind = "task", title = "undo me", estimateMin = 30, energy = 2))),
            Actor.USER,
        )
        runtime.replanToday()
        return runtime to runtime.uiState.value.plan.blocks.single().id
    }

    @Test
    fun undoMoveRestoresPositionAndUnlocks() = runBlockingTest {
        val (runtime, blockId) = runtimeWithOneBlock()
        val original = runtime.uiState.value.plan.blocks.single()
        val move = runtime.movePlanBlock(blockId, ist(19, 0)) as PlanEditResult.Applied
        assertTrue(runtime.uiState.value.plan.blocks.single().locked)

        assertTrue(runtime.undoPlanChange(move.eventId) is PlanEditResult.Applied)
        val restored = runtime.uiState.value.plan.blocks.single()
        assertEquals(original.startAt, restored.startAt)
        assertEquals(original.endAt, restored.endAt)
        assertFalse(restored.locked)
        assertEquals(null, runtime.uiState.value.plan.undo)
    }

    @Test
    fun undoOfStaleMoveIsRefusedWithLocalWarning() = runBlockingTest {
        val (runtime, blockId) = runtimeWithOneBlock()
        val first = runtime.movePlanBlock(blockId, ist(18, 0)) as PlanEditResult.Applied
        assertTrue(runtime.movePlanBlock(blockId, ist(20, 0)) is PlanEditResult.Applied)

        assertEquals(PlanEditResult.Rejected("undo_conflict"), runtime.undoPlanChange(first.eventId))
        assertEquals(ist(20, 0), runtime.uiState.value.plan.blocks.single().startAt, "Conflicting undo must not change state")
        val warnings = runtime.awaitReady().database.vaultFlowQueries.selectActiveWarnings().executeAsList()
        assertTrue(warnings.any { it.kind == EventStore.WARN_UNDO_CONFLICT })
    }

    @Test
    fun undoLockAndUndoFixedEvent() = runBlockingTest {
        val (runtime, blockId) = runtimeWithOneBlock()
        val lock = runtime.setPlanBlockLocked(blockId, true) as PlanEditResult.Applied
        assertTrue(runtime.uiState.value.plan.blocks.single().locked)
        runtime.undoPlanChange(lock.eventId)
        assertFalse(runtime.uiState.value.plan.blocks.single().locked)

        val add = runtime.addFixedEvent("Gym", 18 * 60, 19 * 60) as PlanEditResult.Applied
        assertEquals(1, runtime.uiState.value.plan.fixedEvents.size)
        runtime.undoPlanChange(add.eventId)
        assertEquals(0, runtime.uiState.value.plan.fixedEvents.size)
    }
}
