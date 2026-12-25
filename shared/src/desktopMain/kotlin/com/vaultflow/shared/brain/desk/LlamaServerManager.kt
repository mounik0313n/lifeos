package com.vaultflow.shared.brain.desk

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

sealed interface ServerStart {
    /** We launched llama-server and it reports healthy. */
    data class Started(val pid: Long, val loadMs: Long) : ServerStart

    /** A healthy server was already listening on our loopback port; we did not launch it. */
    data object Attached : ServerStart

    data class Failed(val code: String) : ServerStart
}

/**
 * Launches / attaches to / stops the local `llama-server` child process (Desk only).
 * Always binds `--host 127.0.0.1`. Only a process WE started is ever stopped (by its handle).
 * The child's stdout/stderr are discarded so no prompt text can land in a log file.
 */
class LlamaServerManager(
    private val settings: BrainSettings,
    private val health: suspend () -> Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val launcher: (List<String>) -> Process = { cmd ->
        ProcessBuilder(cmd)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    },
) {
    @Volatile
    private var process: Process? = null

    val ownedPid: Long? get() = process?.takeIf { it.isAlive }?.pid()

    val isOwnedAlive: Boolean get() = process?.isAlive == true

    fun command(): List<String> = listOf(
        settings.llamaServerPath,
        "--host", "127.0.0.1",
        "--port", settings.port.toString(),
        "-m", settings.modelPath,
        "-ngl", settings.gpuLayers.toString(),
        "-c", settings.contextSize.toString(),
        "-np", "1",
    ) + settings.extraArgs

    suspend fun start(): ServerStart {
        if (health()) return if (isOwnedAlive) ServerStart.Started(ownedPid ?: -1L, 0L) else ServerStart.Attached
        if (!File(settings.llamaServerPath).isFile) return ServerStart.Failed("server_exe_missing")
        if (!File(settings.modelPath).isFile) return ServerStart.Failed("model_file_missing")
        val t0 = nowMs()
        val p = try {
            launcher(command())
        } catch (e: Exception) {
            return ServerStart.Failed("launch_failed:${e::class.simpleName}")
        }
        process = p
        val deadline = t0 + settings.startupTimeoutSec * 1000L
        while (nowMs() < deadline) {
            if (!p.isAlive) {
                process = null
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
        if (!p.isAlive) return true
        p.destroy()
        if (!p.waitFor(5, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            p.waitFor(5, TimeUnit.SECONDS)
        }
        return true
    }

    companion object {
        const val POLL_MS = 500L
    }
}
