package com.vaultflow.shared.guardian

import com.vaultflow.shared.brain.embed.EmbedderControl
import com.vaultflow.shared.brain.embed.EmbedderStatus
import com.vaultflow.shared.brain.llm.BrainControl
import com.vaultflow.shared.brain.llm.BrainStatus
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether Guardian should expect a local model server to be up. A server the owner never started (or
 * stopped on purpose) is "off", not broken. It becomes "wanted" once it has been seen healthy this session
 * or the owner pressed Start, and stops being wanted when the owner presses Stop.
 */
class ServiceWatch(
    /** Called when the owner starts the server by hand: leave any degraded mode at once. */
    private val onOwnerStart: () -> Unit = {},
) {
    private var everHealthy = false
    private var ownerStopped = false

    val wanted: Boolean get() = !ownerStopped && everHealthy

    fun sawHealthy() {
        if (!ownerStopped) everHealthy = true
    }

    fun ownerStarted() {
        ownerStopped = false
        everHealthy = true
        onOwnerStart()
    }

    fun ownerStopped() {
        ownerStopped = true
        everHealthy = false
    }

    /** Guardian check for a loopback server: healthy → Ok; unhealthy and wanted → Fail; else off. */
    suspend fun check(health: suspend () -> Boolean): CheckResult = if (health()) {
        sawHealthy()
        CheckResult.Ok(mapOf("health" to "ok"))
    } else if (wanted) {
        CheckResult.Fail("server_unreachable", "health_127.0.0.1")
    } else {
        CheckResult.Skipped("off")
    }
}

/** Decorator the composition root hands to the runtime so owner Start/Stop reach the [watch]. */
class WatchedBrainControl(private val inner: BrainControl, val watch: ServiceWatch) : BrainControl {
    override val status: StateFlow<BrainStatus> get() = inner.status

    override suspend fun start(): BrainStatus {
        watch.ownerStarted()
        return inner.start()
    }

    override suspend fun stop(): BrainStatus {
        watch.ownerStopped()
        return inner.stop()
    }

    override suspend fun refresh(): BrainStatus = inner.refresh()
}

/** Same as [WatchedBrainControl] for the embedding server. */
class WatchedEmbedderControl(private val inner: EmbedderControl, val watch: ServiceWatch) : EmbedderControl {
    override val status: StateFlow<EmbedderStatus> get() = inner.status

    override suspend fun start(): EmbedderStatus {
        watch.ownerStarted()
        return inner.start()
    }

    override suspend fun stop(): EmbedderStatus {
        watch.ownerStopped()
        return inner.stop()
    }
}
