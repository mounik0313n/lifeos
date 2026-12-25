package com.vaultflow.desk.mcp

import com.vaultflow.desk.security.WindowsDpapi
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Idle CPU fix: the running Desk no longer lists the relay dir every 300 ms; it waits on a WatchService. A request
 * must still be answered promptly (well under the 5 s idle re-check), proving the watch wakes the server.
 */
class McpRelayWatchTest {
    @Test
    fun watchedRelayAnswersPromptlyWithoutPolling() = runBlocking {
        if (!WindowsDpapi.available) return@runBlocking // relay files are DPAPI-wrapped (Windows only)
        val dir = Files.createTempDirectory("vf-relay").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            McpRelay.Server(dir, enabled = { false }, ready = { error("not used while disabled") }, clock = { 0L }).start(scope)
            Thread.sleep(300) // let the watch register
            val t0 = System.nanoTime()
            val r = assertNotNull(McpRelay.Client(dir, timeoutMs = 10_000).call("test", "search_vault", mapOf("query" to "x")))
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertEquals("disabled", r.status)
            assertTrue(ms < 3_000, "answered in $ms ms (watch wake, not the 5 s re-check)")
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
