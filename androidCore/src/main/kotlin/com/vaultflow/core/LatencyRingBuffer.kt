package com.vaultflow.core

data class LatencySample(
    val kind: String,
    val source: String,
    val itemId: String,
    val ms: Double,
    val mode: String = "",
)

/**
 * Thread-safe bounded ring buffer for capture latency samples (`SUBMIT_TO_ROW`, `TAP_TO_INPUT`).
 * Prevents lost metrics when Android logcat drops burst log lines.
 */
class LatencyRingBuffer(
    private val capacity: Int = 256,
) {
    private val lock = Any()
    private val buffer = ArrayDeque<LatencySample>(capacity)

    fun record(sample: LatencySample) {
        synchronized(lock) {
            if (buffer.size >= capacity) {
                buffer.removeFirst()
            }
            buffer.addLast(sample)
        }
    }

    fun snapshot(): List<LatencySample> = synchronized(lock) { buffer.toList() }

    fun clear() = synchronized(lock) { buffer.clear() }
}
