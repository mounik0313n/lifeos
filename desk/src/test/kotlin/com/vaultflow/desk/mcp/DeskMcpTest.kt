package com.vaultflow.desk.mcp

import com.vaultflow.desk.DeskSelfTest
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Desk side of the Local MCP server (owner decision 2026-12-26). */
class DeskMcpTest {
    @Test
    fun offByDefaultAndSettingsRoundTrip() {
        val dir = Files.createTempDirectory("vf-mcp").toFile()
        val store = McpSettingsStore(dir)
        assertFalse(store.load().enabled, "Local MCP is OFF until the owner turns it on")
        store.save(McpSettings(enabled = true))
        assertTrue(McpSettingsStore(dir).load().enabled)
        store.file.writeText("{broken", Charsets.UTF_8)
        assertFalse(store.load().enabled, "a broken file means OFF")
    }

    @Test
    fun clientConfigIsValidJsonWithTheMcpFlag() {
        val cmd = listOf("C:\\Program Files\\VaultFlow\\VaultFlow.exe", DeskMcp.FLAG, "--profile", "C:\\Users\\x\\AppData\\Roaming\\VaultFlow")
        val cfg = mcpClientConfigJson(cmd)
        assertTrue("\"command\": \"C:\\\\Program Files\\\\VaultFlow\\\\VaultFlow.exe\"" in cfg, cfg)
        assertTrue("\"args\": [\"--mcp\", \"--profile\", \"C:\\\\Users\\\\x\\\\AppData\\\\Roaming\\\\VaultFlow\"]" in cfg, cfg)
        assertTrue(cfg.trim().startsWith("{") && cfg.trim().endsWith("}"))
    }

    @Test
    fun noVaultIsAClearToolError() = runBlocking {
        val dir = Files.createTempDirectory("vf-mcp-empty").toFile()
        val r = DeskMcpBackend(dir).call("c", "get_stats", mapOf("range" to "day"))
        assertTrue(r.isError)
        assertEquals("no_vault", r.status)
    }

    @Test
    fun mcpSelftestPhaseHasItsOwnId() {
        assertEquals(112, DeskSelfTest.resolvePhase("mcp"))
    }
}
