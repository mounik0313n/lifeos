package com.vaultflow.shared

import com.vaultflow.shared.brain.desk.BrainSettings
import com.vaultflow.shared.brain.desk.LlamaBinaryState
import com.vaultflow.shared.brain.desk.LlamaBinaryStatus
import com.vaultflow.shared.brain.desk.LlamaCppExecutor
import com.vaultflow.shared.brain.desk.LlamaLaunchEnv
import com.vaultflow.shared.brain.desk.LlamaServerManager
import com.vaultflow.shared.brain.desk.ServerStart
import com.vaultflow.shared.brain.llm.LlmError
import com.vaultflow.shared.brain.llm.LlmMessage
import com.vaultflow.shared.brain.llm.LlmRequest
import com.vaultflow.shared.brain.llm.LlmResult
import com.vaultflow.shared.brain.llm.LlmRole
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LlamaServerManagerTest {
    private fun settings(dir: File, model: Boolean = true, port: Int = 18999) = BrainSettings(
        llamaServerPath = File(dir, "llama-server.exe").also { it.writeText("x") }.path,
        modelPath = File(dir, "m.gguf").also { if (model) it.writeText("x") }.path,
        port = port,
        startupTimeoutSec = 2,
    )

    private class Recorder {
        val launches = mutableListOf<Pair<List<String>, Map<String, String>>>()
        var portBusy = false
        var bins: LlamaBinaryStatus = LlamaBinaryStatus.VERIFIED_FOR_TESTS
        var next: () -> FakeLlamaProcess = { FakeLlamaProcess() }

        fun env() = LlamaLaunchEnv(
            launcher = { cmd, env -> launches += cmd to env; next() },
            portInUse = { portBusy },
            verifyBinaries = { bins },
        )
    }

    private fun <T> withDir(block: (File) -> T): T {
        val d = createTempDirectory("vf-llama-").toFile()
        try { return block(d) } finally { d.deleteRecursively() }
    }

    @Test
    fun commandBindsLoopbackDisablesSlotsAndWebUiAndNeverCarriesTheKey() = withDir { d ->
        val cmd = LlamaServerManager(settings(d).copy(extraArgs = listOf("--api-key", "leak")), health = { false }).command()
        assertEquals("127.0.0.1", cmd[cmd.indexOf("--host") + 1])
        assertEquals("18999", cmd[cmd.indexOf("--port") + 1])
        assertEquals("99", cmd[cmd.indexOf("-ngl") + 1])
        assertEquals("16384", cmd[cmd.indexOf("-c") + 1])
        assertTrue(cmd[cmd.indexOf("-m") + 1].endsWith("m.gguf"))
        assertTrue("--no-slots" in cmd && "--no-webui" in cmd)
        assertFalse(cmd.any { it.startsWith("--api-key") }, "the key goes in the environment, never argv")
    }

    @Test
    fun settingsCanNeverOverrideHostPortKeyOrExposeWebUi() = withDir { d ->
        // Audit #13: llama.cpp takes the last value of a repeated flag, so these must never reach argv.
        val hostile = listOf(
            "--host", "0.0.0.0", "--port=8080", "--HOST=0.0.0.0", "--api-key-file", "k.txt", "--webui", "--slots",
            "--path", "/srv", "--threads", "6", "--flash-attn",
        )
        val cmd = LlamaServerManager(settings(d).copy(extraArgs = hostile), health = { false }).command()
        assertEquals(1, cmd.count { it == "--host" }, "exactly one --host")
        assertEquals("127.0.0.1", cmd[cmd.indexOf("--host") + 1])
        assertEquals(1, cmd.count { it == "--port" })
        assertEquals("18999", cmd[cmd.indexOf("--port") + 1])
        assertFalse(cmd.any { it.contains("0.0.0.0") || it.lowercase().startsWith("--host=") || it.startsWith("--port=") })
        assertFalse(cmd.any { it.startsWith("--api-key") || it == "k.txt" || it == "--webui" || it == "--slots" || it == "--path" || it == "/srv" })
        // Harmless tuning flags still pass through.
        assertEquals("6", cmd[cmd.indexOf("--threads") + 1])
        assertTrue("--flash-attn" in cmd)
    }

    @Test
    fun neverAttachesToAForeignServerOnThePort() = withDir { d ->
        val r = Recorder().apply { portBusy = true }
        // A healthy foreign server answers /health: we still refuse, launch nothing and expose no key.
        val m = LlamaServerManager(settings(d), health = { true }, env = r.env())
        assertEquals(ServerStart.Failed(LlamaServerManager.PORT_IN_USE), kotlinx.coroutines.runBlocking { m.start() })
        assertTrue(r.launches.isEmpty())
        assertNull(m.apiKey())
        assertFalse(m.stop(), "never stops a server it did not start")
        assertTrue(LlamaServerManager.describe(LlamaServerManager.PORT_IN_USE).contains("Another program"))
    }

    @Test
    fun realLoopbackProbeSeesASquatter() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { squatter ->
            assertTrue(LlamaLaunchEnv.loopbackPortInUse(squatter.localPort))
        }
        val free = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        assertFalse(LlamaLaunchEnv.loopbackPortInUse(free))
    }

    @Test
    fun eachLaunchGetsAFreshRandomKeyOnlyWhileOwnedProcessIsAlive() = withDir { d ->
        val r = Recorder()
        var polls = 0
        val m = LlamaServerManager(settings(d), health = { polls++ >= 2 }, env = r.env())
        assertIs<ServerStart.Started>(kotlinx.coroutines.runBlocking { m.start() })
        val k1 = assertNotNull(m.apiKey())
        assertEquals(64, k1.length)
        assertTrue(k1.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(k1, r.launches.single().second[LlamaServerManager.API_KEY_ENV])
        assertEquals(4242L, m.ownedPid)
        assertTrue(m.stop())
        assertNull(m.apiKey(), "key dropped on stop")
        assertNull(m.ownedPid)
        assertIs<ServerStart.Started>(kotlinx.coroutines.runBlocking { m.start() })
        assertNotEquals(k1, m.apiKey(), "new key per launch")
        // The process dies on its own: the key is no longer handed out.
        assertEquals(2, r.launches.size)
        assertTrue(m.stop())
    }

    @Test
    fun untrustedBinariesRefuseBeforeAnythingRuns() = withDir { d ->
        val r = Recorder().apply { bins = LlamaBinaryStatus(LlamaBinaryState.HASH_MISMATCH, "llama-server.exe sha256 …") }
        val m = LlamaServerManager(settings(d), health = { false }, env = r.env())
        val res = kotlinx.coroutines.runBlocking { m.start() }
        assertEquals(ServerStart.Failed("llama_binary_untrusted:hash_mismatch"), res)
        assertTrue(r.launches.isEmpty())
        assertEquals(LlamaBinaryState.HASH_MISMATCH, m.binaryStatus?.state)
        assertTrue(LlamaServerManager.describe("llama_binary_untrusted:hash_mismatch").contains("refusing to start"))
    }

    @Test
    fun missingModelEarlyExitAndTimeoutFail() = withDir { d ->
        withDir { d2 ->
            kotlinx.coroutines.runBlocking {
                assertEquals(ServerStart.Failed("model_file_missing"), LlamaServerManager(settings(d2, model = false), health = { false }, env = Recorder().env()).start())
            }
        }
        val exiting = Recorder().apply { next = { FakeLlamaProcess(exitAfterStart = true) } }
        val exited = LlamaServerManager(settings(d), health = { false }, env = exiting.env())
        kotlinx.coroutines.runBlocking { assertEquals(ServerStart.Failed("process_exited:3"), exited.start()) }
        assertNull(exited.apiKey())
        val hung = FakeLlamaProcess()
        val slow = LlamaServerManager(settings(d), health = { false }, env = Recorder().apply { next = { hung } }.env())
        kotlinx.coroutines.runBlocking { assertEquals(ServerStart.Failed("startup_timeout"), slow.start()) }
        assertTrue(hung.destroyed, "timed-out child is killed")
    }

    @Test
    fun executorSendsBearerKeyAndRefusesToTalkWhenNoOwnedServer() = kotlinx.coroutines.runBlocking {
        FakeLlamaServer(respond = { "ok" }).use { srv ->
            srv.requiredKey = "k".repeat(64)
            var key: String? = null
            val ex = LlamaCppExecutor(srv.baseUrl, "m", apiKey = { key })
            val req = LlmRequest(requestId = "r1", messages = listOf(LlmMessage(LlmRole.USER, "hi")))
            val refused = ex.generate(req)
            assertIs<LlmResult.Failure>(refused)
            assertEquals(LlmError.Unavailable(LlamaCppExecutor.SERVER_NOT_OWNED).code, refused.error.code)
            assertFalse(ex.health(), "no probe of a server we do not own")
            assertTrue(srv.authHeaders.isEmpty(), "nothing was sent")
            key = "wrong"
            val unauthorized = ex.generate(req)
            assertIs<LlmResult.Failure>(unauthorized)
            assertEquals("unauthorized", (unauthorized.error as LlmError.Unavailable).code)
            key = "k".repeat(64)
            assertIs<LlmResult.Success>(ex.generate(req))
            assertEquals("Bearer ${"k".repeat(64)}", srv.authHeaders.last())
        }
    }
}
