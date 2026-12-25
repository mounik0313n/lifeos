package com.vaultflow.shared

import com.vaultflow.shared.capture.LaunchIntentSanitizer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CaptureWidgetContractTest {
    @Test
    fun widgetLaunchExtrasUseFreshTimestampAndCarryNoText() {
        var tick = 1_000_000L
        val e1 = LaunchIntentSanitizer.buildOpenCaptureExtras("widget") {
            tick += 500_000L
            tick
        }
        val e2 = LaunchIntentSanitizer.buildOpenCaptureExtras("widget") {
            tick += 750_000L
            tick
        }

        assertEquals(true, e1[LaunchIntentSanitizer.EXTRA_OPEN_CAPTURE])
        assertEquals("widget", e1[LaunchIntentSanitizer.EXTRA_SOURCE])
        assertNotEquals(
            e1[LaunchIntentSanitizer.EXTRA_TAP_START_NS],
            e2[LaunchIntentSanitizer.EXTRA_TAP_START_NS],
            "Each widget tap must produce a fresh timestamp",
        )
        assertEquals(
            setOf(
                LaunchIntentSanitizer.EXTRA_OPEN_CAPTURE,
                LaunchIntentSanitizer.EXTRA_SOURCE,
                LaunchIntentSanitizer.EXTRA_TAP_START_NS,
            ),
            e1.keys,
            "Widget extras must NEVER include capture text",
        )
        assertFalse(e1.keys.any { it.contains("TEXT", ignoreCase = true) })
        assertTrue((e2[LaunchIntentSanitizer.EXTRA_TAP_START_NS] as Long) > (e1[LaunchIntentSanitizer.EXTRA_TAP_START_NS] as Long))
    }
}
