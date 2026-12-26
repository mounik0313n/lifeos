package com.vaultflow.shared.brain.desk

import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

sealed interface ServerStart {
    /** We launched llama-server (pinned binaries, per-launch API key) and it reports healthy. */
    data class Started(val pid: Long, val loadMs: Long) : ServerStart

    data class Failed(val code: String) : ServerStart
}

/**
 * The OS / filesystem boundary of [LlamaServerManager] (faked in tests, real in production):
 * - [launcher] starts the child with argv + EXTRA environment (the API key travels in the environment,
 *   never in argv, so it does not show up in process listings / command-line logs);
 * - [portInUse] is a loopback TCP connect probe;
 * - [verifyBinaries] is the T21 SHA-256 pin check of `llama-server.exe` and its DLLs.
 */
class LlamaLaunchEnv(
    val launcher: (List<String>, Map<String, String>) -> Process = ::launchDiscardingOutput,
    val portInUse: (Int) -> Boolean = ::loopbackPortInUse,
    val verifyBinaries: (File) -> LlamaBinaryStatus = { LlamaBinaryVerifier.shared.verify(it) },
) {
    companion object {
        fun launchDiscardingOutput(cmd: List<String>, env: Map<String, String>): Process {
            val pb = ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
            pb.environment().putAll(env)
            return pb.start()
        }

        /** True when something already accepts TCP on 127.0.0.1:[port] (a squatter or a stale server). */
        fun loopbackPortInUse(port: Int): Boolean = try {
            Socket().use { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 300) }
            true
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * Launches / stops the local `llama-server` child process (Desk only). Always binds `--host 127.0.0.1`.
 *
 * Hardening (THREAT_MODEL T19/T20/T21):
 * - **Never attaches** to a server it did not start: if the port already accepts connections before launch,
 *   start fails with `port_in_use_by_foreign_server` (the owner frees the port or changes it in settings).
 * - Every launch gets a fresh random 32-byte hex API key (`LLAMA_API_KEY` env, in memory only); clients send
 *   it as `Authorization: Bearer` and get [apiKey] only while OUR process is alive. `/slots` and the web UI
 *   are disabled.
 * - The binaries are SHA-256-verified against the pinned manifest before every launch; a mismatch refuses
 *   with `llama_binary_untrusted:<state>` and nothing is executed.
 * Only a process WE started is ever stopped (by its handle). The child's stdout/stderr are discarded.
 */
class LlamaServerManager(
    private val settings: BrainSettings,
    private val health: suspend () -> Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val env: LlamaLaunchEnv = LlamaLaunchEnv(),
    private val random: SecureRandom = SecureRandom(),
) {
    @Volatile
    private var process: Process? = null

    @Volatile
    private var key: String? = null

    /** Last binary check (null = not checked yet); content-free, for status lines / selftest. */
    @Volatile
    var binaryStatus: LlamaBinaryStatus? = null
        private set

    val ownedPid: Long? get() = process?.takeIf { it.isAlive }?.pid()

    val isOwnedAlive: Boolean get() = process?.isAlive == true

    /** The per-launch API key, only while the process we launched is alive (null otherwise: clients refuse). */
    fun apiKey(): String? = key?.takeIf { isOwnedAlive }

    /** argv (no secrets: the key is passed in [launchEnvironment]). */
    fun command(): List<String> = listOf(
        settings.llamaServerPath,
        "--host", "127.0.0.1",
        "--port", settings.port.toString(),
        "-m", settings.modelPath,
        "-ngl", settings.gpuLayers.toString(),
        "-c", settings.contextSize.toString(),
        "-np", "1",
        "-t", settings.threads.coerceIn(1, MAX_THREADS).toString(),
        "--no-slots",
        "--no-webui",
    ) + kvCacheArgs() + sanitizeExtraArgs(settings.extraArgs)

    /** Wave 2: quantized KV cache (pinned build b13368 supports `-ctk`/`-ctv`; V quantization needs flash attention). */
    private fun kvCacheArgs(): List<String> {
        val t = settings.kvCacheType.trim()
        if (t.isEmpty() || t !in KV_CACHE_TYPES) return emptyList()
        return listOf("-ctk", t, "-ctv", t, "-fa", "on")
    }

    fun launchEnvironment(apiKey: String): Map<String, String> = mapOf(API_KEY_ENV to apiKey)

    suspend fun start(): ServerStart {
        if (isOwnedAlive && health()) return ServerStart.Started(ownedPid ?: -1L, 0L)
        val bins = env.verifyBinaries(File(settings.llamaServerPath))
        binaryStatus = bins
        if (!bins.ok) return ServerStart.Failed(bins.code)
        if (!File(settings.modelPath).isFile) return ServerStart.Failed("model_file_missing")
        if (env.portInUse(settings.port)) return ServerStart.Failed(PORT_IN_USE)
        val t0 = nowMs()
        val newKey = newApiKey()
        val p = try {
            env.launcher(command(), launchEnvironment(newKey))
        } catch (e: Exception) {
            return ServerStart.Failed("launch_failed:${e::class.simpleName}")
        }
        process = p
        key = newKey
        val deadline = t0 + settings.startupTimeoutSec * 1000L
        while (nowMs() < deadline) {
            if (!p.isAlive) {
                process = null
                key = null
                return ServerStart.Failed("process_exited:${p.exitValue()}")
            }
            if (health()) return ServerStart.Started(p.pid(), nowMs() - t0)
            delay(POLL_MS)
        }
        stop()
        return ServerStart.Failed("startup_timeout")
    }

    /** Stops the process we launched (graceful, then forced). Returns false if we own none. */
    fun stop(): Boolean {
        val p = process ?: return false
        process = null
        key = null
        if (!p.isAlive) return true
        p.destroy()
        if (!p.waitFor(5, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            p.waitFor(5, TimeUnit.SECONDS)
        }
        return true
    }

    private fun newApiKey(): String {
        val b = ByteArray(32).also(random::nextBytes)
        return b.joinToString("") { "%02x".format(it) }.also { b.fill(0) }
    }

    companion object {
        /**
         * Audit #13: settings may never override the bind address, port, API key, web UI or slot endpoints
         * (llama.cpp takes the LAST value of a repeated flag, so an `--host 0.0.0.0` in `brain.json` would
         * expose the server on the LAN). Denied flags are dropped together with their value (`--host x` or
         * `--host=x`); everything else passes through unchanged.
         */
        internal val DENIED_EXTRA_FLAGS_WITH_VALUE = setOf("--host", "--port", "--api-key", "--api-key-file", "--path", "--ssl-key-file", "--ssl-cert-file")
        internal val DENIED_EXTRA_FLAGS = setOf("--webui", "--slots", "--metrics", "--props", "--no-api-key")

        fun sanitizeExtraArgs(extra: List<String>): List<String> {
            val out = ArrayList<String>(extra.size)
            var i = 0
            while (i < extra.size) {
                val a = extra[i]
                val flag = a.substringBefore('=').trim().lowercase()
                when {
                    flag in DENIED_EXTRA_FLAGS_WITH_VALUE || flag.startsWith("--api-key") -> {
                        // `--flag value` also drops the value; `--flag=value` is one token.
                        i += if ('=' !in a && i + 1 < extra.size && !extra[i + 1].startsWith("-")) 2 else 1
                        continue
                    }
                    flag in DENIED_EXTRA_FLAGS -> {
                        i++
                        continue
                    }
                    else -> out.add(a)
                }
                i++
            }
            return out
        }

        /** Wave 2 (heat): never more CPU threads than this, whatever brain.json says. */
        const val MAX_THREADS = 6
        val KV_CACHE_TYPES = setOf("f16", "q8_0", "q4_0")
        const val POLL_MS = 500L
        const val API_KEY_ENV = "LLAMA_API_KEY"
        const val PORT_IN_USE = "port_in_use_by_foreign_server"

        /** `"<code>: <user text>"`: machine-readable prefix for tests/Guardian, readable text for the status line. */
        fun describe(code: String): String = "$code: ${messageFor(code)}"

        /** User-facing text for a start failure code (no content). */
        fun messageFor(code: String): String = when {
            code.startsWith("llama_binary_untrusted") ->
                "llama-server binaries do not match the pinned SHA-256 (${code.substringAfter(':')}); refusing to start."
            code == PORT_IN_USE -> "Another program is already listening on the llama-server port; ${com.vaultflow.shared.AppBrand.NAME} will not use it."
            code == "model_file_missing" -> "Model file missing."
            else -> "llama-server failed to start ($code)."
        }
    }
}
