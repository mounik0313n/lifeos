package com.vaultflow.desk.mcp

import com.vaultflow.desk.security.WindowsDpapi
import com.vaultflow.shared.mcp.McpCallResult
import com.vaultflow.shared.mcp.McpCodec
import com.vaultflow.shared.store.DbState
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.StandardWatchEventKinds
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * File relay between a `--mcp` process and the RUNNING Desk app (which holds the profile lock and the only safe
 * EventStore writer for this node). No sockets: `<profile>/mcp-relay/<uuid>.req` → Desk → `<uuid>.resp`. Both files
 * are DPAPI-protected (CurrentUser scope), written to a `.tmp` first and renamed, and deleted as soon as they are read.
 */
internal object McpRelay {
    const val DIR = "mcp-relay"

    private fun write(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(WindowsDpapi.wrap(bytes))
        if (!tmp.renameTo(target)) {
            tmp.delete()
            error("relay rename failed")
        }
    }

    /** `--mcp` side: hands one call to the running Desk. Null = no answer in time / relay unavailable. */
    class Client(profileDir: File, private val timeoutMs: Long = 20_000L) {
        private val dir = File(profileDir, DIR)

        suspend fun call(client: String, tool: String, args: Map<String, String>): McpCallResult? {
            if (!WindowsDpapi.available) return null
            dir.mkdirs()
            val id = UUID.randomUUID().toString()
            val req = File(dir, "$id.req")
            val resp = File(dir, "$id.resp")
            runCatching { write(req, McpCodec.encodeRequest(McpCodec.RelayRequest(client, tool, args)).toByteArray(Charsets.UTF_8)) }.getOrElse { return null }
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (resp.isFile) {
                    val r = runCatching { McpCodec.decodeResponse(WindowsDpapi.unwrap(resp.readBytes()).toString(Charsets.UTF_8)) }.getOrNull()
                    resp.delete()
                    return r
                }
                delay(POLL_MS)
            }
            req.delete() // not picked up: never leave a request behind
            return null
        }
    }

    /** Desk side: polls the relay dir while the app runs; each request runs on the Desk's own EventStore. */
    class Server(
        profileDir: File,
        private val enabled: () -> Boolean,
        private val ready: suspend () -> DbState.Ready,
        private val clock: () -> Long,
        private val audit: McpFileAudit = McpFileAudit(profileDir),
        private val onHandled: () -> Unit = {},
    ) {
        private val dir = File(profileDir, DIR)

        /**
         * Idle cost: blocks on a WatchService for the relay dir (woken by a new `.req`, re-checked every
         * [IDLE_RECHECK_MS]) instead of listing the directory every 300 ms. Falls back to polling if watching fails.
         */
        fun start(scope: CoroutineScope) {
            if (!WindowsDpapi.available) return
            scope.launch(Dispatchers.IO) {
                dir.mkdirs()
                val watch = runCatching {
                    FileSystems.getDefault().newWatchService().also { dir.toPath().register(it, StandardWatchEventKinds.ENTRY_CREATE) }
                }.getOrNull()
                try {
                    while (isActive) {
                        runCatching { pollOnce() }
                        if (watch == null) {
                            delay(SERVER_POLL_MS)
                        } else {
                            runInterruptible { watch.poll(IDLE_RECHECK_MS, TimeUnit.MILLISECONDS) }?.let { key -> key.pollEvents(); key.reset() }
                        }
                    }
                } finally {
                    runCatching { watch?.close() }
                }
            }
        }

        /** Handles every pending request once (also used by the selftest). Returns how many were answered. */
        suspend fun pollOnce(): Int {
            val reqs = dir.listFiles { f -> f.isFile && f.name.endsWith(".req") }.orEmpty().sortedBy { it.lastModified() }
            var n = 0
            for (f in reqs) {
                val id = f.name.removeSuffix(".req")
                val bytes = runCatching { f.readBytes() }.getOrNull()
                f.delete()
                if (bytes == null) continue
                val req = runCatching { McpCodec.decodeRequest(WindowsDpapi.unwrap(bytes).toString(Charsets.UTF_8)) }.getOrNull() ?: continue
                val r = if (!enabled()) {
                    McpCallResult(DeskMcp.OFF_MESSAGE, isError = true, status = "disabled")
                } else {
                    val st = ready()
                    DeskMcp.service(st.database, st.eventStore, clock).call(req.client, req.tool, req.args)
                }
                audit.record(req.client, "relay", req.tool, r.status, r.ids)
                runCatching { write(File(dir, "$id.resp"), McpCodec.encodeResponse(r).toByteArray(Charsets.UTF_8)) }
                n++
            }
            // A response nobody collected (client gone) is removed after a minute.
            dir.listFiles { f -> f.isFile && f.name.endsWith(".resp") && System.currentTimeMillis() - f.lastModified() > STALE_MS }.orEmpty().forEach { it.delete() }
            if (n > 0) onHandled()
            return n
        }
    }

    private const val POLL_MS = 100L
    private const val SERVER_POLL_MS = 300L
    private const val IDLE_RECHECK_MS = 5_000L
    private const val STALE_MS = 60_000L
}
