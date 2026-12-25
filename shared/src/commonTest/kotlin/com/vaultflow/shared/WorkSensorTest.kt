package com.vaultflow.shared

import com.vaultflow.shared.engines.WindowSample
import com.vaultflow.shared.engines.WorkBucketing
import com.vaultflow.shared.engines.WorkSensor
import com.vaultflow.shared.engines.WorkSensorConfig
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RecordSignalCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure bucketing + the stateful sensor writing `signal.recorded` through the real EventStore. */
class WorkSensorTest {
    private val t0 = 1_798_000_200_000L - (1_798_000_200_000L % 300_000L) // bucket-aligned

    @Test fun privateAppTitleIsHashedAndRepoDropped() {
        val cfg = WorkSensorConfig(privateApps = setOf("KeePass.exe", "bankapp"))
        val acts = WorkBucketing.aggregate(
            listOf(
                WindowSample(t0, "keepass", "Synthetic Vault Title", repo = "lifeos"),
                WindowSample(t0 + 30_000, "KEEPASS.EXE", "Synthetic Vault Title"),
            ),
            cfg,
        )
        val a = acts.single()
        assertNull(a.title, "private title must never be kept in plaintext")
        assertNull(a.repo, "repo is derived from the title, so private apps never carry it")
        val hash = assertNotNull(a.titleHash)
        assertEquals(64, hash.length)
        assertEquals(WorkBucketing.sha256Hex("Synthetic Vault Title"), hash)
        assertEquals(60, a.seconds)
    }

    @Test fun defaultConfigHasEmptyPrivateListAndFiveMinuteBuckets() {
        val cfg = WorkSensorConfig()
        assertTrue(cfg.privateApps.isEmpty())
        assertEquals(30, cfg.sampleIntervalSec)
        assertEquals(300_000L, cfg.bucketMs)
        assertEquals(120, cfg.idleThresholdSec)
    }

    @Test fun samplesAggregateIntoFiveMinuteBucketsPerAppTitleRepo() {
        val samples = (0 until 10).map { i -> WindowSample(t0 + i * 30_000L, "idea64.exe", "lifeos - Main.kt", repo = "lifeos", branch = "main") } +
            (0 until 4).map { i -> WindowSample(t0 + 300_000L + i * 30_000L, "chrome", "Docs") }
        val acts = WorkBucketing.aggregate(samples, WorkSensorConfig())
        assertEquals(2, acts.size)
        assertEquals(listOf(t0, t0 + 300_000L), acts.map { it.bucketStartMs })
        assertEquals("idea64", acts[0].app)
        assertEquals(300, acts[0].seconds)
        assertEquals("lifeos" to "main", acts[0].repo to acts[0].branch)
        assertEquals(120, acts[1].seconds)
    }

    @Test fun idleSamplesCountAsNoActivity() {
        val acts = WorkBucketing.aggregate(
            listOf(
                WindowSample(t0, "code", "x", idleSec = 119),
                WindowSample(t0 + 30_000, "code", "x", idleSec = 120),
                WindowSample(t0 + 60_000, "code", "x", idleSec = 900),
            ),
            WorkSensorConfig(),
        )
        assertEquals(30, acts.single().seconds)
        assertTrue(WorkBucketing.aggregate(listOf(WindowSample(t0, "code", "x", idleSec = 600)), WorkSensorConfig()).isEmpty())
    }

    @Test fun normalizeAppStripsPathAndExe() {
        assertEquals("chrome", WorkBucketing.normalizeApp("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"))
        assertEquals("code", WorkBucketing.normalizeApp("Code.EXE"))
        assertEquals("firefox", WorkBucketing.normalizeApp("/usr/bin/firefox"))
        assertEquals(t0, WorkBucketing.bucketStart(t0 + 299_999, 300_000))
        assertEquals(-300_000L, WorkBucketing.bucketStart(-1, 300_000))
    }

    @Test fun sensorRecordsOneEventPerActivityWhenBucketCloses() = runBlockingTest {
        val db = createTestDatabase()
        var now = t0
        val store = EventStore(db, node = "desk01", clockNowMs = { now })
        val sensor = WorkSensor(store, WorkSensorConfig(privateApps = setOf("vfprivate")))
        for (i in 0 until 10) {
            now = t0 + i * 30_000L
            val app = if (i % 2 == 0) "code" else "vfprivate"
            assertTrue(sensor.onSample(WindowSample(now, app, "title $app")).isEmpty(), "same bucket → nothing recorded yet")
        }
        assertEquals(2, sensor.openActivities().size)
        assertEquals(0, store.readAllRawEvents().size)
        now = t0 + 300_000L
        val flushed = sensor.onSample(WindowSample(now, "code", "next bucket"))
        assertEquals(2, flushed.size)
        val events = store.readAllRawEvents()
        assertEquals(2, events.size)
        assertTrue(events.all { it.type == SignalRecordedPayload.TYPE_NAME && it.actor == "system" })
        assertTrue(events.all { it.caps == EventCodec.encodeCaps(listOf(RecordSignalCommand.SENSOR_DESK_WORK)) }, "signals are never USER provenance")
        assertFalse(events.any { it.payloadBytes.decodeToString().contains("title vfprivate") })
        val rows = db.workQueries.selectAllSignals().executeAsList()
        assertEquals(2, rows.size)
        val data = rows.map { EventCodec.json.decodeFromString(WorkActivityData.serializer(), it.data_) }.sortedBy { it.app }
        assertEquals(listOf("code", "vfprivate"), data.map { it.app })
        assertEquals(150, data[0].seconds)
        assertEquals(2.5, data[0].minutes)
        assertTrue(rows.all { it.ttl_until == t0 + 300_000L + 14L * 86_400_000L })

        // Stale close without a sample, then flush of an empty bucket appends nothing.
        assertEquals(1, sensor.closeIfStale(t0 + 600_000L).size)
        assertTrue(sensor.flush().isEmpty())
        assertEquals(3, store.readAllRawEvents().size)
    }
}
