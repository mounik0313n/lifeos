package com.vaultflow.shared

import com.vaultflow.shared.engines.WindowSample
import com.vaultflow.shared.engines.WorkSensor
import com.vaultflow.shared.engines.WorkSensorConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkSensorTest {
    @Test fun privateAppTitleIsHashedAndNeverStoredPlain() {
        val sensor = WorkSensor(WorkSensorConfig(privateApps = setOf("keepass", "bankapp")))
        val buckets = sensor.aggregate(
            listOf(
                WindowSample(0L, "KeePass", "Master Password Vault", idleSec = 0),
                WindowSample(30_000L, "KeePass", "Master Password Vault", idleSec = 0),
            ),
        )
        val b = buckets.single()
        assertNull(b.titleDisplay, "Private app window title must NEVER be stored in plaintext")
        val hash = assertNotNull(b.titleHash)
        assertEquals(64, hash.length)
        assertFalse(hash.contains("Master"))
    }

    @Test fun defaultConfigHasEmptyPrivateListAndCtrlAltSpaceHotkey() {
        val cfg = WorkSensorConfig()
        assertTrue(cfg.privateApps.isEmpty())
        assertEquals("Ctrl+Alt+Space", cfg.hotkey)
        assertEquals(3, cfg.maxNudgesPerDay)
    }

    @Test fun aggregatesSamplesIntoFiveMinBucketsAndTracksIdle() {
        val sensor = WorkSensor()
        val samples = (0 until 10).map { i ->
            WindowSample(atMs = i * 30_000L, app = "intellij", windowTitle = "lifeos", idleSec = 0, repo = "lifeos")
        }
        val buckets = sensor.aggregate(samples)
        assertEquals(1, buckets.size)
        assertEquals(5, buckets.single().minutes)
        assertEquals("lifeos", buckets.single().repo)
        assertFalse(buckets.single().isIdle)
    }

    @Test fun driftNudgeRespectsThreePerDayBudget() {
        val sensor = WorkSensor()
        val distraction = sensor.aggregate(
            (0 until 20).map { i -> WindowSample(i * 30_000L, "youtube", "Video", idleSec = 0) },
        )
        val d1 = sensor.evaluateDrift(distraction, hasActiveFocusBlock = true, nudgesUsedToday = 0)
        assertTrue(d1.shouldNudge)
        assertEquals(1, d1.nudgesUsedToday)

        val dMax = sensor.evaluateDrift(distraction, hasActiveFocusBlock = true, nudgesUsedToday = 3)
        assertFalse(dMax.shouldNudge)
        assertEquals("nudge_budget_exhausted", dMax.reason)
    }
}
