package com.vaultflow.shared.datatools

import com.vaultflow.shared.events.CaptureReceivedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.Items
import com.vaultflow.shared.store.Plan_blocks
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** What "Remove test data" would remove: count + the first titles (shown before Confirm). */
data class TestDataScan(val count: Int, val firstTitles: List<String>, val itemIds: List<String>)

/** One removal: [sagaId] undoes all of it in one step ([DataToolsService.undoRemoval]). */
data class DataRemoval(val sagaId: String?, val items: Int, val reminders: Int, val blocks: Int, val undone: Int = 0, val tooOld: Int = 0) {
    val total: Int get() = items + reminders + blocks + undone
}

sealed interface StarterAdd {
    data class Added(val sagaId: String, val counts: StarterPack.Counts) : StarterAdd
    data object AlreadyAdded : StarterAdd
}

data class DataUndo(val undone: Int, val conflicts: Int, val refused: Int)

/**
 * Settings → Data (owner decision 2026-12-26). Every change is EXISTING commands through [EventStore.append]
 * in ONE batch with its own saga id, so it is atomic, syncs like any other write and is undone in one step:
 * - [removeTestData]: `item.deleted` (tombstone) for each [TestDataDetector] match, `reminder.cancelled` for
 *   their active reminders, `plan.block.updated{deleted 0→1}` for their live blocks;
 * - [addStarter] / [removeStarter]: the [StarterPack] saga, and its removal = the pure `inverse()` (Undo) of
 *   every still-live STARTER event (undo of an undo = redo) + tombstones for planner blocks of starter tasks.
 */
class DataToolsService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
) {
    private val q = database.vaultFlowQueries
    private val dt = database.dataToolsQueries

    // ---- test data ----

    fun scanTestData(): TestDataScan {
        val rows = database.retrievalQueries.selectEventsOfTypes(listOf(CaptureReceivedPayload.TYPE_NAME, ItemCreatedPayload.TYPE_NAME)).executeAsList()
        val captures = rows.filter { it.type == CaptureReceivedPayload.TYPE_NAME }.mapNotNull { e ->
            val o = runCatching { EventCodec.decodePayloadObject(e.payload) }.getOrNull() ?: return@mapNotNull null
            TestDataDetector.Capture(e.id, e.node, e.seq, e.saga_id, o["raw"]?.jsonPrimitive?.contentOrNull.orEmpty(), o["source"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }
        val creates = rows.filter { it.type == ItemCreatedPayload.TYPE_NAME && it.undo_of == null }
            .map { TestDataDetector.ItemCreate(it.entity_id, it.node, it.seq, it.saga_id) }
        val items = q.selectActiveItems().executeAsList().map { TestDataDetector.Item(it.id, it.title, it.body, it.deleted != 0L) }
        val matches = TestDataDetector.detect(captures, creates, items)
        return TestDataScan(matches.size, matches.take(PREVIEW).map { it.title }, matches.map { it.itemId })
    }

    suspend fun removeTestData(): DataRemoval {
        val scan = scanTestData()
        if (scan.count == 0) return DataRemoval(null, 0, 0, 0)
        val ids = scan.itemIds.toSet()
        val cmds = mutableListOf<Command>()
        for (id in scan.itemIds) {
            val row = q.selectItemById(id).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: continue
            cmds += Command.DeleteItem(Id(id), row.snapshot(), listOf(CapSource.USER))
        }
        val items = cmds.size
        val rems = q.selectActiveReminders().executeAsList().filter { it.item_id in ids }
        for (r in rems) cmds += Command.CancelReminder(Id(r.id), ReminderSnapshot(r.item_id, r.fire_at, r.rrule, r.channel, r.device_affinity, r.last_fired), listOf(CapSource.USER))
        val blocks = dt.selectActivePlanBlocksForItems(ids).executeAsList()
        for (b in blocks) cmds += tombstone(b, listOf(CapSource.USER))
        val saga = Id.uuidv7(clockNowMs())
        val out = eventStore.append(cmds, Actor.USER, saga)
        return DataRemoval(saga.value, items = out.take(items).count { it is AppendOutcome.Applied }, reminders = rems.size, blocks = blocks.size)
    }

    /** Undo one removal (test or starter): the inverse of every not-yet-undone event of [sagaId], newest first. */
    suspend fun undoRemoval(sagaId: String): DataUndo {
        val targets = q.selectEventsBySaga(sagaId).executeAsList().reversed()
            .filter { it.type != SignalRecordedPayload.TYPE_NAME && dt.countUndoOf(it.id).executeAsOne() == 0L }
        if (targets.isEmpty()) return DataUndo(0, 0, 0)
        val out = eventStore.append(targets.map { Command.Undo(Id(it.id)) }, Actor.USER, Id.uuidv7(clockNowMs()))
        return DataUndo(out.count { it is AppendOutcome.Applied }, out.count { it is AppendOutcome.Conflict }, out.count { it is AppendOutcome.Refused })
    }

    // ---- starter pack ----

    fun starterActive(): Boolean = starterLive(database)

    suspend fun addStarter(): StarterAdd {
        if (starterActive()) return StarterAdd.AlreadyAdded // idempotent: adding twice never duplicates
        val now = clockNowMs()
        val pack = StarterPack.commands(IstTime.toLocalDateTime(now).date, now.toString(36), now)
        val saga = Id.uuidv7(now)
        eventStore.append(pack.commands, Actor.USER, saga)
        return StarterAdd.Added(saga.value, pack.counts)
    }

    suspend fun removeStarter(): DataRemoval {
        val rows = dt.selectEventsWithCapsLike("%\"${StarterPack.CAP_TAG}\"%").executeAsList()
        val undoneBy = rows.filter { it.undo_of != null }.associateBy({ it.undo_of!! }, { it.id })
        val tips = mutableListOf<Pair<String, String>>() // (hlc of root, tip id) for still-live roots
        for (r in rows) {
            if (r.undo_of != null || r.type == SignalRecordedPayload.TYPE_NAME) continue
            var tip = r.id
            var links = 0
            while (true) { tip = undoneBy[tip]?.also { links++ } ?: break }
            if (links % 2 == 0) tips += r.hlc to tip // even chain = currently applied
        }
        val cmds = mutableListOf<Command>()
        tips.sortedByDescending { it.first }.forEach { cmds += Command.Undo(Id(it.second)) }
        val undoCount = cmds.size
        val blocks = dt.selectActivePlanBlocksForStarter().executeAsList()
        for (b in blocks) cmds += tombstone(b, StarterPack.CAPS)
        if (cmds.isEmpty()) return DataRemoval(null, 0, 0, 0)
        val saga = Id.uuidv7(clockNowMs())
        val out = eventStore.append(cmds, Actor.USER, saga)
        val undos = out.take(undoCount)
        return DataRemoval(saga.value, 0, 0, blocks.size, undone = undos.count { it is AppendOutcome.Applied }, tooOld = undos.count { it is AppendOutcome.Refused })
    }

    private fun tombstone(b: Plan_blocks, caps: List<CapSource>) =
        Command.UpdatePlanBlock(b.id, mapOf("deleted" to FieldChange(JsonPrimitive(0L), JsonPrimitive(1L))), caps)

    private fun Items.snapshot() = ItemSnapshot(
        kind = kind, title = title, body = body, area = area, projectId = project_id, status = status,
        priority = priority.toInt(), energy = energy?.toInt(), estimateMin = estimate_min?.toInt(),
        dueAt = due_at, scheduledAt = scheduled_at, sensitivity = sensitivity,
    )

    companion object {
        const val PREVIEW = 10

        fun starterLive(database: VaultFlowDatabase): Boolean =
            runCatching { database.dataToolsQueries.countLiveStarter().executeAsOne() > 0L }.getOrDefault(false)
    }
}

/**
 * Read-side gate for starter `health.daily` signals (Irreversible, so they cannot be tombstoned): a signal with
 * source [StarterPack.SOURCE] is visible only while some starter row is live. Synced read models → same answer
 * on every device. Never writes.
 */
object StarterGate {
    fun hidesStarterSignals(database: VaultFlowDatabase): Boolean =
        runCatching { database.dataToolsQueries.countLiveStarter().executeAsOne() == 0L }.getOrDefault(true)

    fun visible(source: String, hideStarter: Boolean): Boolean = !(hideStarter && source == StarterPack.SOURCE)
}
