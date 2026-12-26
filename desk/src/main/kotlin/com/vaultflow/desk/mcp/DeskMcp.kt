package com.vaultflow.desk.mcp

import com.vaultflow.desk.DESK_AFFINITY
import com.vaultflow.desk.DESK_DB_FILE
import com.vaultflow.desk.DeskProfile
import com.vaultflow.desk.security.DeskSecurity
import com.vaultflow.shared.brain.PlanInterpreter
import com.vaultflow.shared.mcp.McpAudit
import com.vaultflow.shared.mcp.McpBackend
import com.vaultflow.shared.mcp.McpCallResult
import com.vaultflow.shared.mcp.McpCodec
import com.vaultflow.shared.mcp.McpRateLimiter
import com.vaultflow.shared.mcp.McpServer
import com.vaultflow.shared.mcp.McpToolService
import com.vaultflow.shared.retrieval.HybridRetriever
import com.vaultflow.shared.retrieval.VectorIndex
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.PlanDraftService
import com.vaultflow.shared.store.ProfileLock
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintStream
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** `<profile>/mcp.json`: the Local MCP switch (OFF by default; only the owner turns it on, in Desk → Local MCP). */
internal data class McpSettings(val enabled: Boolean = false)

internal class McpSettingsStore(profileDir: File) {
    val file = File(profileDir, FILE)

    fun load(): McpSettings = McpSettings(McpCodec.decodeEnabled(runCatching { file.readText(Charsets.UTF_8) }.getOrNull()))

    fun save(s: McpSettings) {
        val tmp = File(file.parentFile, "$FILE.tmp")
        tmp.writeText(McpCodec.encodeEnabled(s.enabled), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        const val FILE = "mcp.json"
    }
}

/** `<profile>/mcp-log.txt`: one line per message, ids and codes only (never arguments or results). */
internal class McpFileAudit(profileDir: File) : McpAudit {
    private val file = File(profileDir, "mcp-log.txt")

    @Synchronized
    override fun record(client: String, method: String, tool: String?, status: String, ids: List<String>) {
        runCatching {
            if (file.length() > MAX_BYTES) file.renameTo(File(file.parentFile, "mcp-log.1.txt"))
            file.appendText("${Instant.now()} client=$client method=$method tool=${tool ?: "-"} status=$status ${ids.joinToString(" ")}\n", Charsets.UTF_8)
        }
    }

    private companion object {
        const val MAX_BYTES = 512L * 1024L
    }
}

/**
 * `VaultFlow.exe --mcp --profile <dir>`: Local MCP server over stdio (JSON-RPC 2.0, one message per line). No socket
 * of any kind. Refused unless the owner enabled Local MCP for this profile.
 *
 * DB access is per call and exclusive: the call takes the same OS profile lock the Desk app holds ([ProfileLock]),
 * opens the SQLCipher vault with the DPAPI-wrapped key, runs the tool and closes everything again. When the Desk app
 * is running (lock held), the call goes through the Desk's file relay instead ([McpRelay]: DPAPI-protected request /
 * response files in the profile, the same drop-a-file pattern as the single-instance focus request); the running
 * Desk executes it on its own EventStore. If neither path is possible the call fails with a clear message.
 */
internal object DeskMcp {
    const val FLAG = "--mcp"
    const val OFF_MESSAGE = "Saathi Local MCP is OFF for this profile. Turn it on in Saathi on the laptop -> Local MCP."

    fun run(args: Array<String>, profileDir: File): Int {
        val protocolOut = System.out
        // Stdout is the protocol channel: anything else that prints (security / brain status lines) goes to stderr.
        System.setOut(PrintStream(System.err, true, Charsets.UTF_8))
        if (!McpSettingsStore(profileDir).load().enabled) {
            System.err.println(OFF_MESSAGE)
            return EXIT_DISABLED
        }
        val audit = McpFileAudit(profileDir)
        val server = McpServer(DeskMcpBackend(profileDir), audit, McpRateLimiter(clockNowMs = System::currentTimeMillis))
        val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        val writer = OutputStreamWriter(protocolOut, Charsets.UTF_8)
        runBlocking {
            while (true) {
                val line = reader.readLine() ?: break
                val response = server.handle(line) ?: continue
                writer.write(response)
                writer.write("\n")
                writer.flush()
            }
        }
        return 0
    }

    /** Builds the tool service on an opened vault (shared by the direct path, the Desk relay and selftests). */
    fun service(db: VaultFlowDatabase, store: EventStore, clock: () -> Long): McpToolService {
        val dayPlan = DayPlanService(db, store, clock)
        val drafts = PlanDraftService(db, store, clock, dayPlan)
        val retriever = HybridRetriever(db, VectorIndex(db.retrievalQueries)) { null }
        val interpreter = PlanInterpreter(db, store, clock, DESK_AFFINITY, retriever = retriever, planDrafts = drafts)
        return McpToolService(db, interpreter, clock, retriever)
    }

    const val EXIT_DISABLED = 3
    const val BUSY_MESSAGE = "Saathi is running with this profile but did not answer. Keep Saathi open (Local MCP on) or close it, then retry."
}

/** Direct (lock held by us) or relayed (Desk running) execution of one call. */
internal class DeskMcpBackend(private val profileDir: File, private val clock: () -> Long = System::currentTimeMillis) : McpBackend {
    override suspend fun call(client: String, tool: String, args: Map<String, String>): McpCallResult {
        if (!File(profileDir, DESK_DB_FILE).isFile) return McpCallResult("No vault in this profile yet: start Saathi on the laptop once first.", isError = true, status = "no_vault")
        val lock = ProfileLock.tryAcquire(profileDir)
            ?: return McpRelay.Client(profileDir).call(client, tool, args) ?: McpCallResult(DeskMcp.BUSY_MESSAGE, isError = true, status = "busy")
        try {
            val security = DeskSecurity(profileDir, noLockFlag = true, prompt = DeskSecurity.NoPrompt)
            val driver = DesktopDbFactory(baseDir = profileDir).createDriver(DESK_DB_FILE, security.databaseKey())
            try {
                val db = VaultFlowDatabase(driver)
                val nodeId = DeskProfile.loadOrCreateNodeId(profileDir)
                val store = EventStore(db, node = nodeId, clockNowMs = clock, ioDispatcher = Dispatchers.IO)
                return DeskMcp.service(db, store, clock).call(client, tool, args)
            } finally {
                runCatching { driver.close() }
            }
        } finally {
            lock.close()
        }
    }
}
