package com.vaultflow.shared

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.EventHasher
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemDeletedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ItemUpdatedPayload
import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.events.ReminderCancelledPayload
import com.vaultflow.shared.events.ReminderFiredPayload
import com.vaultflow.shared.events.ReminderScheduledPayload
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.events.UndoablePayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RemoteApplyOutcome
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

class ProjectorReplayPropertyTest {
    private val genSeedArb = Arb.long(1L..100_000_000L)

    @Test
    fun replayAndShuffledReplayMatchLiveState() = runBlockingTest {
        val seed = 2026122504L
        var count = 0
        println("ProjectorReplayPropertyTest.replayAndShuffledReplayMatchLiveState seed=$seed")

        seededCheckAll(
            iterations = 1000,
            seed = seed,
            genSeedArb,
        ) { opSeed ->
            val rng = Random(opSeed)
            val nodes = listOf("phone01", "desk01", "mac02").take(rng.nextInt(2, 4))
            val opCount = rng.nextInt(5, 41)
            val baseWall = 1_798_000_000_000L
            val nodeClock = nodes.associateWith { baseWall }.toMutableMap()
            val nodeSeq = nodes.associateWith { 0L }.toMutableMap()
            val nodePrevHash = nodes.associateWith<String, String?> { null }.toMutableMap()
            val nodeHlc = nodes.associateWith<String, Hlc?> { null }.toMutableMap()

            val itemIds = listOf("it-1", "it-2", "it-3")
            val remIds = listOf("rem-1", "rem-2")
            val titles = listOf("Alpha", "Beta", "Gamma", "Delta", "Epsilon")
            val bodies = listOf("synthetic common body", "synthetic alpha note", "synthetic desk edit")
            val createdItems = mutableMapOf<String, ItemSnapshot>()
            val createdReminders = mutableMapOf<String, ReminderSnapshot>()
            val undoableHistory = mutableListOf<Pair<String, Pair<String, UndoablePayload>>>() // (id, (entity to payload))

            val records = mutableListOf<RawEventRecord>()
            val db = createTestDatabase()
            val store = EventStore(db, node = "phone01", clockNowMs = { baseWall })

            fun emit(
                node: String,
                entity: String,
                entityId: String,
                payload: com.vaultflow.shared.events.EventPayload,
                caps: List<CapSource>,
                undoOf: String? = null,
            ): RawEventRecord {
                // Mix of: equal wallMs across nodes, remote-ahead clocks, normal advance
                val nowMs = when (rng.nextInt(5)) {
                    0 -> baseWall // force EQUAL wallMs across nodes
                    1 -> (nodeClock[node] ?: baseWall) + rng.nextLong(500L, 5000L) // node ahead
                    else -> (nodeClock[node] ?: baseWall) + rng.nextLong(0L, 10L)
                }
                nodeClock[node] = nowMs
                val hlc = Hlc.next(nodeHlc[node], nowMs, node)
                nodeHlc[node] = hlc
                val seq = nodeSeq.getValue(node)
                nodeSeq[node] = seq + 1L
                val prevHash = nodePrevHash[node]
                val id = "ev-$count-$seq-$node"
                val capsJson = EventCodec.encodeCaps(caps)
                val payloadBytes = EventCodec.encodePayload(payload)
                val hlcText = hlc.toFixedWidth()
                val hash = EventHasher.compute(
                    id = id,
                    hlc = hlcText,
                    node = node,
                    seq = seq,
                    v = 1,
                    type = payload.typeName,
                    entity = entity,
                    entityId = entityId,
                    actor = "user",
                    caps = capsJson,
                    undoOf = undoOf,
                    sagaId = null,
                    prevHash = prevHash,
                    payloadBytes = payloadBytes,
                )
                nodePrevHash[node] = hash
                return RawEventRecord(
                    id = id,
                    hlc = hlcText,
                    node = node,
                    seq = seq,
                    v = 1,
                    type = payload.typeName,
                    entity = entity,
                    entityId = entityId,
                    payloadBytes = payloadBytes,
                    actor = "user",
                    caps = capsJson,
                    undoOf = undoOf,
                    sagaId = null,
                    hash = hash,
                    prevHash = prevHash,
                )
            }

            repeat(opCount) {
                val node = nodes[rng.nextInt(nodes.size)]
                val caps = if (rng.nextBoolean()) listOf(CapSource.USER) else listOf(CapSource.note("n${rng.nextInt(3)}"))
                val rec = when (rng.nextInt(7)) {
                    0 -> { // Create item
                        val itemId = itemIds[rng.nextInt(itemIds.size)]
                        val snap = ItemSnapshot(
                            kind = "task",
                            title = titles[rng.nextInt(titles.size)],
                            body = bodies[rng.nextInt(bodies.size)],
                            priority = rng.nextInt(0, 6),
                        )
                        createdItems[itemId] = snap
                        val p = ItemCreatedPayload(snap)
                        emit(node, "item", itemId, p, caps).also {
                            undoableHistory.add(it.id to ("item:$itemId" to p))
                        }
                    }
                    1 -> { // Update item (concurrent edits of same field allowed)
                        val itemId = itemIds[rng.nextInt(itemIds.size)]
                        val newTitle = titles[rng.nextInt(titles.size)]
                        val newPrio = rng.nextInt(0, 6)
                        val p = ItemUpdatedPayload(
                            mapOf(
                                "title" to FieldChange(null, JsonPrimitive(newTitle)),
                                "priority" to FieldChange(null, JsonPrimitive(newPrio)),
                            ),
                        )
                        emit(node, "item", itemId, p, caps).also {
                            undoableHistory.add(it.id to ("item:$itemId" to p))
                        }
                    }
                    2 -> { // Delete item (possibly stale snapshot)
                        val itemId = itemIds[rng.nextInt(itemIds.size)]
                        val snap = createdItems[itemId] ?: ItemSnapshot(kind = "task", title = "Stale")
                        val p = ItemDeletedPayload(snap)
                        emit(node, "item", itemId, p, caps).also {
                            undoableHistory.add(it.id to ("item:$itemId" to p))
                        }
                    }
                    3 -> { // Undo a random prior undoable event
                        if (undoableHistory.isNotEmpty()) {
                            val (targetId, pair) = undoableHistory[rng.nextInt(undoableHistory.size)]
                            val (entityKey, targetPayload) = pair
                            val entity = entityKey.substringBefore(':')
                            val entityId = entityKey.substringAfter(':')
                            emit(node, entity, entityId, targetPayload.inverse(), caps, undoOf = targetId)
                        } else {
                            val itemId = itemIds[0]
                            val snap = ItemSnapshot(kind = "task", title = "Seed", body = bodies[0])
                            emit(node, "item", itemId, ItemCreatedPayload(snap), caps)
                        }
                    }
                    4 -> { // Schedule reminder
                        val remId = remIds[rng.nextInt(remIds.size)]
                        val snap = ReminderSnapshot(
                            itemId = itemIds[rng.nextInt(itemIds.size)],
                            fireAt = baseWall + rng.nextLong(1000L, 900_000L),
                        )
                        createdReminders[remId] = snap
                        val p = ReminderScheduledPayload(snap)
                        emit(node, "reminder", remId, p, caps).also {
                            undoableHistory.add(it.id to ("reminder:$remId" to p))
                        }
                    }
                    5 -> { // Cancel reminder
                        val remId = remIds[rng.nextInt(remIds.size)]
                        val snap = createdReminders[remId] ?: ReminderSnapshot(itemId = itemIds[0], fireAt = baseWall)
                        val p = ReminderCancelledPayload(snap)
                        emit(node, "reminder", remId, p, caps).also {
                            undoableHistory.add(it.id to ("reminder:$remId" to p))
                        }
                    }
                    else -> { // Reminder fired (may arrive before scheduled)
                        val remId = remIds[rng.nextInt(remIds.size)]
                        emit(
                            node,
                            "reminder",
                            remId,
                            ReminderFiredPayload(remId, baseWall + rng.nextLong(100L, 1_000_000L)),
                            caps,
                        )
                    }
                }
                records.add(rec)
            }

            // LIVE state comes from the real ingestion path (EventStore.applyRemote on a separate observer
            // node, per-node seq order), not from replay, so the replay assertions below can actually fail.
            val observerDb = createTestDatabase()
            val observer = EventStore(observerDb, node = "observer", clockNowMs = { Long.MAX_VALUE / 4 })
            for (rec in records.sortedWith(compareBy({ it.node }, { it.seq }))) {
                val outcome = observer.applyRemote(rec)
                assertTrue(outcome is RemoteApplyOutcome.Applied, "live ingest must apply every record: $outcome (opSeed=$opSeed)")
            }
            val liveItems = observerDb.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList()
            val liveFts = observerDb.vaultFlowQueries.searchItemsFts("synthetic").executeAsList()
            val liveReminders = observerDb.vaultFlowQueries.selectAllReminders().executeAsList()

            // Canonical order: sorted by HLC then id
            val canonical = records.sortedWith(compareBy({ it.hlc }, { it.id }))

            // Replay in canonical order
            store.replayInOrder(canonical)
            assertEquals(liveItems, db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList())
            assertEquals(liveFts, db.vaultFlowQueries.searchItemsFts("synthetic").executeAsList())
            assertEquals(liveReminders, db.vaultFlowQueries.selectAllReminders().executeAsList())

            // Shuffled-order replay must match live state for items, items_fts, and reminders
            val shuffled = records.shuffled(Random(opSeed xor 0x5A5A5A5AL))
            store.replayInOrder(shuffled)
            assertEquals(liveItems, db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList())
            assertEquals(liveFts, db.vaultFlowQueries.searchItemsFts("synthetic").executeAsList())
            assertEquals(liveReminders, db.vaultFlowQueries.selectAllReminders().executeAsList())

            count++
        }
        assertEquals(1000, count)
    }
}
