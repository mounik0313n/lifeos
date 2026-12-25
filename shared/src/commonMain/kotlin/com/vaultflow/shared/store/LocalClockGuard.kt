package com.vaultflow.shared.store

/**
 * Audit #9 (local clock-skew HLC poisoning). If this device's wall clock jumps far ahead (e.g. +3 days)
 * and later returns, every event appended during the jump would carry a future HLC: it would win
 * field-level LWW against real edits for days, and peers would quarantine it (> now + 24 h).
 *
 * **Exact rule** (applied in `EventStore` before `Hlc.next`, under the single-writer mutex):
 * - `estimate = anchorWall + (monotonic() - anchorMono)`.
 * - The anchor is set on first use to `(max(wall, lastPersistedHlcWall), monotonic())` and moved to
 *   `(wall, monotonic())` on every ACCEPTED reading (so normal drift / NTP steps never accumulate).
 * - A reading is accepted when `wall <= estimate + maxForwardJumpMs` (default 1 h). Otherwise it is an
 *   absurd forward jump: the HLC uses `estimate` instead of the wall clock (clamped) and a
 *   `local_clock_jump` warning is raised. Capture never fails because of this.
 * - The warning resolves itself as soon as the wall clock is back within the tolerance, or when the
 *   owner taps "Trust clock" ([trustWallClock]), which re-anchors to the wall clock at the next append.
 * - Backward jumps are already safe: `Hlc.next` keeps the HLC monotonic by bumping the counter.
 *
 * Known limit: a jump that happens while the app is NOT running is indistinguishable from a long gap
 * (the anchor starts at the jumped wall clock). Guardian's `hlc_ahead_of_clock` invariant reports it
 * once the clock returns, and peers still quarantine > 24 h. [monotonicMs] must keep counting while the
 * device sleeps (Desk: `GetTickCount64`; Android: `SystemClock.elapsedRealtime`), otherwise a long
 * sleep looks like a forward jump.
 */
class LocalClockGuard(
    private val monotonicMs: () -> Long,
    val maxForwardJumpMs: Long = DEFAULT_MAX_FORWARD_JUMP_MS,
) {
    data class Reading(val effectiveMs: Long, val clamped: Boolean, val aheadByMs: Long)

    private var anchorWall: Long? = null
    private var anchorMono: Long = 0L
    private var trustNext = false

    fun read(wallMs: Long, persistedMaxWallMs: Long?): Reading {
        val mono = monotonicMs()
        val aw = anchorWall
        if (aw == null || trustNext) {
            trustNext = false
            anchorWall = if (aw == null) maxOf(wallMs, persistedMaxWallMs ?: Long.MIN_VALUE) else wallMs
            anchorMono = mono
            return Reading(wallMs, clamped = false, aheadByMs = 0L)
        }
        val estimate = aw + (mono - anchorMono)
        val ahead = wallMs - estimate
        if (ahead > maxForwardJumpMs) return Reading(estimate, clamped = true, aheadByMs = ahead)
        anchorWall = wallMs
        anchorMono = mono
        return Reading(wallMs, clamped = false, aheadByMs = maxOf(0L, ahead))
    }

    /** Owner confirmed the wall clock is right (e.g. it was wrong before): re-anchor at the next append. */
    fun trustWallClock() {
        trustNext = true
    }

    companion object {
        const val DEFAULT_MAX_FORWARD_JUMP_MS: Long = 60L * 60L * 1000L
    }
}
