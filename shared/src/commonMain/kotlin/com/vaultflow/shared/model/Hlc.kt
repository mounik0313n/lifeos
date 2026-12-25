package com.vaultflow.shared.model

import kotlinx.serialization.Serializable

@Serializable
data class Hlc(
    val wallMs: Long,
    val counter: Int,
    val node: String,
) : Comparable<Hlc> {

    init {
        require(wallMs in 0L..MAX_WALL_MS) { "wallMs out of 15-digit range: $wallMs" }
        require(counter in 0..MAX_COUNTER) { "counter out of 5-digit range: $counter" }
        require(NODE_REGEX.matches(node)) {
            "node must match [a-zA-Z0-9_]+ (no hyphens): '$node'"
        }
    }

    override fun compareTo(other: Hlc): Int =
        compareValuesBy(this, other, Hlc::wallMs, Hlc::counter, Hlc::node)

    /** Fixed-width format so lexical string sort equals [compareTo]. */
    fun toFixedWidth(): String =
        "${wallMs.toString().padStart(WALL_WIDTH, '0')}-${counter.toString().padStart(COUNTER_WIDTH, '0')}-$node"

    fun isSkewed(nowMs: Long, maxSkewMs: Long = MAX_CLOCK_SKEW_MS): Boolean =
        wallMs > nowMs + maxSkewMs

    override fun toString(): String = toFixedWidth()

    companion object {
        const val WALL_WIDTH = 15
        const val COUNTER_WIDTH = 5
        const val MAX_WALL_MS = 999_999_999_999_999L
        const val MAX_COUNTER = 99_999
        const val MAX_CLOCK_SKEW_MS = 24L * 60L * 60L * 1000L

        private val NODE_REGEX = Regex("^[a-zA-Z0-9_]+$")

        fun parse(text: String): Hlc {
            val firstDash = text.indexOf('-')
            val secondDash = if (firstDash >= 0) text.indexOf('-', firstDash + 1) else -1
            require(firstDash == WALL_WIDTH && secondDash == WALL_WIDTH + 1 + COUNTER_WIDTH) {
                "Invalid fixed-width HLC: '$text'"
            }
            val wallStr = text.substring(0, WALL_WIDTH)
            val counterStr = text.substring(WALL_WIDTH + 1, secondDash)
            val node = text.substring(secondDash + 1)
            require(wallStr.all { it in '0'..'9' } && counterStr.all { it in '0'..'9' }) {
                "Invalid numeric segment in HLC: '$text'"
            }
            return Hlc(wallStr.toLong(), counterStr.toInt(), node)
        }

        fun next(prev: Hlc?, nowMs: Long, node: String): Hlc {
            val clampedNow = nowMs.coerceAtLeast(0L)
            if (prev == null || clampedNow > prev.wallMs) {
                return Hlc(clampedNow, 0, node)
            }
            return bump(prev.wallMs, prev.counter, node)
        }

        fun recv(local: Hlc?, remote: Hlc, nowMs: Long, node: String): Hlc {
            val clampedNow = nowMs.coerceAtLeast(0L)
            val localWall = local?.wallMs ?: -1L
            val localCounter = local?.counter ?: 0
            val maxWall = maxOf(localWall, remote.wallMs, clampedNow)
            return when {
                local != null && maxWall == local.wallMs && maxWall == remote.wallMs ->
                    bump(maxWall, maxOf(localCounter, remote.counter), node)
                local != null && maxWall == local.wallMs ->
                    bump(maxWall, localCounter, node)
                maxWall == remote.wallMs ->
                    bump(maxWall, remote.counter, node)
                else -> Hlc(maxWall, 0, node)
            }
        }

        private fun bump(wallMs: Long, currentCounter: Int, node: String): Hlc =
            if (currentCounter >= MAX_COUNTER) {
                Hlc(wallMs + 1L, 0, node)
            } else {
                Hlc(wallMs, currentCounter + 1, node)
            }
    }
}
