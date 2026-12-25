package com.vaultflow.shared

import com.vaultflow.shared.events.ChainVerificationResult
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.UpcasterRegistry
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EventCoreUnitTest {

    @Test
    fun uuidv7IsFormattedAndTimeOrdered() {
        val a = Id.uuidv7(1_798_000_000_000L).value
        val b = Id.uuidv7(1_798_000_000_500L).value
        assertEquals(36, a.length)
        assertEquals('7', a[14])
        assertTrue(a < b, "Expected time-ordered UUIDv7: $a < $b")
    }

    @Test
    fun upcasterTransformsOldPayloadOnReadWithoutRewritingBytes() {
        val registry = UpcasterRegistry()
        registry.register(
            type = ItemCreatedPayload.TYPE_NAME,
            fromVersion = 1,
            toVersion = 2,
        ) { obj ->
            val snap = obj["snapshot"]!!.jsonObject
            val upgradedSnap = JsonObject(snap + ("title" to JsonPrimitive("[v2] ${snap["title"]!!.jsonPrimitive.content}")))
            JsonObject(obj + ("snapshot" to upgradedSnap))
        }

        val raw = """{"type":"item.created","snapshot":{"kind":"task","title":"Old"}}""".encodeToByteArray()
        val before = raw.copyOf()
        val (newVersion, payload) = registry.upcastToLatest(ItemCreatedPayload.TYPE_NAME, 1, raw)
        assertEquals(2, newVersion)
        assertIs<ItemCreatedPayload>(payload)
        assertEquals("[v2] Old", payload.snapshot.title)
        assertTrue(raw.contentEquals(before), "Stored raw bytes must never be rewritten")
    }

    @Test
    fun concurrentAppendsProduceGaplessSeqAndValidChain() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })

        coroutineScope {
            (0 until 50).map { i ->
                async {
                    store.append(
                        listOf(Command.RecordCapture(Id("cap-$i"), "synthetic-$i", "test")),
                        Actor.USER,
                    )
                }
            }.awaitAll()
        }

        val seqs = db.vaultFlowQueries.selectEventsByNodeOrderedBySeq("phone01").executeAsList().map { it.seq }
        assertEquals((0L until 50L).toList(), seqs)
        assertIs<ChainVerificationResult.Valid>(store.verifyHashChain())
    }

    @Test
    fun placeholderRowExcludedFromQueriesAndFtsWhenCreateNeverArrives() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
        val orphanId = Id("orphan-item")

        // Only an update arrives; create NEVER arrives.
        store.append(
            listOf(
                Command.UpdateItem(
                    itemId = orphanId,
                    changes = mapOf("title" to FieldChange(null, JsonPrimitive("Ghost Title"))),
                    caps = listOf(CapSource.USER),
                ),
            ),
            Actor.USER,
        )

        // Raw row exists as placeholder (kind == '') to satisfy NOT NULL and keep LWW state
        val raw = db.vaultFlowQueries.selectItemByIdRaw(orphanId.value).executeAsOne()
        assertEquals("", raw.kind)

        // Excluded from all normal item queries and never indexed in items_fts
        assertNull(db.vaultFlowQueries.selectItemById(orphanId.value).executeAsOneOrNull())
        assertTrue(db.vaultFlowQueries.selectActiveItems().executeAsList().isEmpty())
        assertTrue(db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList().isEmpty())
        assertTrue(db.vaultFlowQueries.searchItemsFts("Ghost").executeAsList().isEmpty())
    }

    @Test
    fun rebuildProjectionsRebuildsFtsAndPreservesLocalTables() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
        val queries = db.vaultFlowQueries

        // Populate a local_* table row and a local warning
        queries.upsertLocalAlarm("rem-1", os_registered = 1L, request_code = 42L, armed_at = clock)
        queries.insertWarningIfAbsent("warn-1", "exact_alarm_fallback", "alarm", "warn", "fallback", clock)
        queries.dismissCardLocal("card-1", clock)

        // Create an item and verify FTS5 finds it
        store.append(
            listOf(
                Command.CreateItem(
                    itemId = Id("item-fts"),
                    snapshot = ItemSnapshot(kind = "task", title = "RebuildFtsCheck", body = "searchable token"),
                    caps = listOf(CapSource.USER),
                ),
            ),
            Actor.USER,
        )
        assertEquals(1, queries.searchItemsFts("RebuildFtsCheck").executeAsList().size)

        // Wipe items_fts externally to simulate corruption/drift
        queries.deleteAllItemsFts()
        assertEquals(0, queries.searchItemsFts("RebuildFtsCheck").executeAsList().size)

        // rebuildProjections() must restore items_fts AND preserve all local_* rows
        store.rebuildProjections()
        assertEquals(1, queries.searchItemsFts("RebuildFtsCheck").executeAsList().size)
        assertEquals(1L, queries.selectLocalAlarmById("rem-1").executeAsOne().os_registered)
        assertEquals(1, queries.selectActiveWarnings().executeAsList().size)
        assertEquals(listOf("card-1"), queries.selectDismissedCardIds().executeAsList())
    }

    @Test
    fun itemsCapsIsConservativeUnionAcrossContributingEvents() = runBlockingTest {
        var clock = 1_798_000_000_000L
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { ++clock })
        val itemId = Id("cap-union")

        store.append(
            listOf(
                Command.CreateItem(
                    itemId = itemId,
                    snapshot = ItemSnapshot(kind = "task", title = "Trusted start"),
                    caps = listOf(CapSource.USER),
                ),
                Command.UpdateItem(
                    itemId = itemId,
                    changes = mapOf("title" to FieldChange(JsonPrimitive("Trusted start"), JsonPrimitive("Touched by note"))),
                    caps = listOf(CapSource.note("n-99")),
                ),
                Command.UpdateItem(
                    itemId = itemId,
                    changes = mapOf("priority" to FieldChange(JsonPrimitive(0), JsonPrimitive(2))),
                    caps = listOf(CapSource.USER),
                ),
            ),
            Actor.USER,
        )

        val row = db.vaultFlowQueries.selectItemById(itemId.value).executeAsOne()
        assertEquals("[\"NOTE:n-99\",\"USER\"]", row.caps)
    }
}
