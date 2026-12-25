package com.vaultflow.shared.ui

import kotlin.math.roundToInt

/** Pure timeline geometry for [PlanTab] (unit-tested; no Compose types). */
object PlanTimelineMath {
    const val GRID_MIN = 15

    /** A vertical drag of [dragPx] → whole minutes, snapped to [gridMin]. */
    fun snappedMinutes(dragPx: Float, pxPerMin: Float, gridMin: Int = GRID_MIN): Int {
        if (pxPerMin <= 0f || gridMin <= 0) return 0
        val steps = (dragPx / pxPerMin / gridMin).roundToInt()
        return steps * gridMin
    }

    /** New block start after a drag (UTC ms). */
    fun draggedStartMs(startMs: Long, dragPx: Float, pxPerMin: Float, gridMin: Int = GRID_MIN): Long =
        startMs + snappedMinutes(dragPx, pxPerMin, gridMin) * 60_000L

    /** Minutes from the top of the timeline, clamped at 0. */
    fun minutesFromTop(atMs: Long, dayStartMs: Long): Int =
        ((atMs - dayStartMs) / 60_000L).toInt().coerceAtLeast(0)

    fun durationMinutes(startMs: Long, endMs: Long): Int =
        ((endMs - startMs) / 60_000L).toInt().coerceAtLeast(0)
}
