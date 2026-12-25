package com.vaultflow.shared

import com.vaultflow.shared.brain.desk.BrainSettings
import com.vaultflow.shared.brain.desk.BrainSettingsStore
import com.vaultflow.shared.brain.desk.DeskBrainControl
import com.vaultflow.shared.brain.desk.LlamaServerManager
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.brain.desk.ModelManifestEntry
import com.vaultflow.shared.brain.llm.ServerStatus
import java.io.File
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Wave 2 (heat + context): llama-server args, brain.json v3 migration, idle unload and wake-on-Ask. */
class Wave2DeskTest {
    @Test
    fun launchArgsCapThreadsAndQuantizeTheKvCache() {
        val cmd = LlamaServerManager(BrainSettings(threads = 32), health = { true }).command()
        fun after(flag: String) = cmd[cmd.indexOf(flag) + 1]
        assertEquals("6", after("-t"))
        assertEquals("16384", after("-c"))
        assertEquals("q8_0", after("-ctk"))
        assertEquals("q8_0", after("-ctv"))
        assertEquals("on", after("-fa"))
        val plain = LlamaServerManager(BrainSettings(kvCacheType = ""), health = { true }).command()
        assertFalse("-ctk" in plain)
        val bogus = LlamaServerManager(BrainSettings(kvCacheType = "q1_evil --api-key x"), health = { true }).command()
        assertFalse("-ctk" in bogus)
    }

    @Test
    fun v2BrainJsonMovesTheOldDefaultContextTo16k() {
        val dir = createTempDirectory("vf-wave2-settings-").toFile()
        try {
            File(dir, BrainSettingsStore.FILE_NAME).writeText("""{"port":18097,"contextSize":8192,"settingsVersion":2}""")
            val s = BrainSettingsStore.loadOrCreate(dir)
            assertEquals(16384, s.contextSize)
            assertEquals(BrainSettings.CURRENT_VERSION, s.settingsVersion)
            assertEquals(6, s.threads)
            File(dir, BrainSettingsStore.FILE_NAME).writeText("""{"port":18097,"contextSize":4096,"settingsVersion":2}""")
            assertEquals(4096, BrainSettingsStore.loadOrCreate(dir).contextSize)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun idleServerUnloadsAndTheNextAskWakesAndWarmsIt() = runBlockingTest {
        val dir = createTempDirectory("vf-wave2-idle-").toFile()
        val bytes = ByteArray(1 shl 16) { (it % 251).toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        FakeLlamaServer(respond = { """{"steps":[],"reply":"ok"}""" }).use { srv ->
            try {
                val model = File(dir, "test.gguf").apply { writeBytes(bytes) }
                val settings = BrainSettings(
                    llamaServerPath = File(dir, "absent-llama-server.exe").path, modelPath = model.path, modelId = "test-model", port = srv.port,
                )
                val manifest = ModelManifest(listOf(ModelManifestEntry("test-model", "test.gguf", bytes.size.toLong(), sha, "v1")))
                var now = 1_767_587_400_000L
                val db = createTestDatabase()
                val control = DeskBrainControl(settings, manifest, brainQueries = { db.brainQueries }, clockNowMs = { now }, launchEnv = srv.launchEnv())
                val planner = control.wiring { now }.planner
                assertEquals(ServerStatus.READY, control.start().server)
                assertEquals(1, srv.launches)
                val warmups = srv.bodies.size
                now += 14 * 60_000L
                assertFalse(control.unloadIfIdle(), "not idle long enough")
                now += 2 * 60_000L
                assertTrue(control.unloadIfIdle())
                assertTrue(control.idleUnloaded)
                assertEquals(ServerStatus.OFFLINE, control.status.value.server)
                planner.plan("what's on today", emptyList())
                assertEquals(2, srv.launches, "the Ask relaunched the server")
                assertFalse(control.idleUnloaded)
                assertEquals(ServerStatus.READY, control.status.value.server)
                assertEquals(warmups + 2, srv.bodies.size, "wake = warm-up + the Ask")
                // An owner Stop is not an idle unload: nothing auto-wakes it.
                control.stop()
                assertFalse(control.idleUnloaded)
                control.shutdown()
            } finally {
                dir.deleteRecursively()
            }
        }
    }
}
