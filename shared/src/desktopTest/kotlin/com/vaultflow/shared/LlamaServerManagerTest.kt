package com.vaultflow.shared

import com.vaultflow.shared.brain.desk.BrainSettings
import com.vaultflow.shared.brain.desk.LlamaServerManager
import com.vaultflow.shared.brain.desk.ServerStart
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LlamaServerManagerTest {
    private class FakeProcess(private val exitAfterStart: Boolean = false) : Process() {
        @Volatile var alive = !exitAfterStart
        var destroyed = false
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 3
        override fun destroy() { destroyed = true; alive = false }
        override fun isAlive(): Boolean = alive
        override fun pid(): Long = 4242L
    }

    private fun settings(dir: File, exe: Boolean = true, model: Boolean = true) = BrainSettings(
        llamaServerPath = File(dir, "llama-server.exe").also { if (exe) it.writeText("x") }.path,
        modelPath = File(dir, "m.gguf").also { if (model) it.writeText("x") }.path,
        port = 18999,
        startupTimeoutSec = 2,
    )

    private fun <T> withDir(block: (File) -> T): T {
        val d = createTempDirectory("vf-llama-").toFile()
        try { return block(d) } finally { d.deleteRecursively() }
    }

    @Test
    fun commandBindsLoopbackWithModelGpuAndContext() = withDir { d ->
        val cmd = LlamaServerManager(settings(d), health = { false }).command()
        val i = cmd.indexOf("--host")
        assertEquals("127.0.0.1", cmd[i + 1])
        assertEquals("18999", cmd[cmd.indexOf("--port") + 1])
        assertEquals("99", cmd[cmd.indexOf("-ngl") + 1])
        assertEquals("8192", cmd[cmd.indexOf("-c") + 1])
        assertTrue(cmd[cmd.indexOf("-m") + 1].endsWith("m.gguf"))
    }

    @Test
    fun attachesToRunningServerWithoutLaunchingAndNeverStopsIt() = withDir { d ->
        var launched = 0
        val m = LlamaServerManager(settings(d), health = { true }, launcher = { launched++; FakeProcess() })
        kotlinx.coroutines.runBlocking { assertEquals(ServerStart.Attached, m.start()) }
        assertEquals(0, launched)
        assertFalse(m.stop(), "never stops a server it did not start")
    }

    @Test
    fun launchesWaitsForHealthAndStopsOwnProcess() = withDir { d ->
        val p = FakeProcess()
        var polls = 0
        val m = LlamaServerManager(settings(d), health = { polls++ >= 2 }, launcher = { p })
        val r = kotlinx.coroutines.runBlocking { m.start() }
        assertIs<ServerStart.Started>(r)
        assertEquals(4242L, m.ownedPid)
        assertTrue(m.stop())
        assertTrue(p.destroyed)
        assertNull(m.ownedPid)
    }

    @Test
    fun missingFilesAndEarlyExitAndTimeoutFail() = withDir { d ->
        kotlinx.coroutines.runBlocking {
            assertEquals(ServerStart.Failed("server_exe_missing"), LlamaServerManager(settings(d, exe = false), health = { false }).start())
        }
        withDir { d2 ->
            kotlinx.coroutines.runBlocking {
                assertEquals(ServerStart.Failed("model_file_missing"), LlamaServerManager(settings(d2, model = false), health = { false }).start())
            }
        }
        val exited = LlamaServerManager(settings(d), health = { false }, launcher = { FakeProcess(exitAfterStart = true) })
        kotlinx.coroutines.runBlocking { assertEquals(ServerStart.Failed("process_exited:3"), exited.start()) }
        val hung = FakeProcess()
        val slow = LlamaServerManager(settings(d), health = { false }, launcher = { hung })
        kotlinx.coroutines.runBlocking { assertEquals(ServerStart.Failed("startup_timeout"), slow.start()) }
        assertTrue(hung.destroyed, "timed-out child is killed")
    }
}
