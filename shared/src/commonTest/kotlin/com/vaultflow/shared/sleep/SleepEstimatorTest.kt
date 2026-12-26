package com.vaultflow.shared.sleep

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure estimator tests. Synthetic nights only (IST, no DST). */
class SleepEstimatorTest {
    private val day26 = LocalDate(2026, 12, 26).toEpochDays()
    private val min = 60_000L

    private fun ist(d: Int, h: Int, m: Int) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m))

    /** Screen on stretches ("used the phone"), as intervals; everything else is screen off. */
    private fun on(from: Long, to: Long, unlocked: Boolean = true) = ScreenInterval(from, to, unlocked)

    /** A usual evening + morning: phone used 19:00–[bed], then from [wake] for 40 min. */
    private fun night(bed: Long, wake: Long, extra: List<ScreenInterval> = emptyList()): List<ScreenInterval> =
        (listOf(on(bed - 4 * 60 * min, bed), on(wake, wake + 40 * min)) + extra).sortedBy { it.onAt }

    private fun est(intervals: List<ScreenInterval>, now: Long = ist(26, 9, 0), sessions: List<SleepSession> = emptyList(), day: Long = day26) =
        SleepEstimator.estimate(day, intervals, now - 48 * 3_600_000L, now, sessions)

    @Test
    fun typicalNight() {
        val e = assertNotNull(est(night(ist(25, 23, 40), ist(26, 6, 52))))
        assertEquals(ist(25, 23, 40), e.bedMs)
        assertEquals(ist(26, 6, 52), e.wakeMs)
        assertEquals(432, e.asleepMin)
        assertEquals(0, e.interruptions)
        assertEquals(SleepConfidence.HIGH, e.confidence)
        assertEquals(SleepSource.SCREEN, e.source)
    }

    @Test
    fun checkingTheTimeIsAWakeUpNotTheEnd() {
        val e = assertNotNull(est(night(ist(25, 23, 40), ist(26, 6, 52), listOf(on(ist(26, 3, 10), ist(26, 3, 13))))))
        assertEquals(ist(25, 23, 40), e.bedMs)
        assertEquals(ist(26, 6, 52), e.wakeMs)
        assertEquals(1, e.interruptions)
        assertEquals(429, e.asleepMin)
        assertEquals(3, e.awakeMin)
    }

    @Test
    fun aNotificationLightingTheScreenIsNotCountedAsAWakeUp() {
        val e = assertNotNull(est(night(ist(25, 23, 0), ist(26, 7, 0), listOf(on(ist(26, 2, 0), ist(26, 2, 0) + 20_000L, unlocked = false)))))
        assertEquals(0, e.interruptions)
        assertEquals(ist(26, 7, 0), e.wakeMs)
    }

    @Test
    fun aLongWakeSplitsTheNightAndTheLongerPartWins() {
        // 23:00–01:00 asleep, 30 min on the phone, back to sleep 01:30–07:00.
        val e = assertNotNull(est(night(ist(25, 23, 0), ist(26, 7, 0), listOf(on(ist(26, 1, 0), ist(26, 1, 30))))))
        assertEquals(ist(26, 1, 30), e.bedMs)
        assertEquals(ist(26, 7, 0), e.wakeMs)
    }

    @Test
    fun aFifteenMinuteWakeInTheNightIsOneWakeUp() {
        val e = assertNotNull(est(night(ist(25, 23, 0), ist(26, 7, 0), listOf(on(ist(26, 1, 0), ist(26, 1, 15))))))
        assertEquals(ist(25, 23, 0), e.bedMs)
        assertEquals(ist(26, 7, 0), e.wakeMs)
        assertEquals(1, e.interruptions)
        assertEquals(15, e.awakeMin)
    }

    /** Pattern seen on a real phone (synthetic times): notifications light the screen all night, never unlocked. */
    @Test
    fun notificationGlowsAllNightAreNotWakeUpsAndDoNotSplitSleep() {
        val r = Random(7)
        val bed = ist(25, 23, 30)
        val wake = ist(26, 7, 0)
        val glows = (0 until 40).map { i ->
            val at = bed + 5 * min + i * 11 * min + r.nextLong(0, 60_000L)
            on(at, at + r.nextLong(3_000L, 110_000L), unlocked = false)
        }
        val e = assertNotNull(est(night(bed, wake, glows)))
        assertEquals(bed, e.bedMs)
        assertEquals(wake, e.wakeMs)
        assertEquals(0, e.interruptions)
        assertEquals(450, e.asleepMin)
        assertEquals(SleepConfidence.HIGH, e.confidence)
    }

    @Test
    fun aScreenOnWithoutUnlockForMinutesIsAWakeUp() {
        val e = assertNotNull(est(night(ist(25, 23, 0), ist(26, 7, 0), listOf(on(ist(26, 3, 0), ist(26, 3, 4), unlocked = false)))))
        assertEquals(1, e.interruptions)
        assertEquals(4, e.awakeMin)
    }

    @Test
    fun checkingThePhoneSeveralTimesInAMinuteIsOneWakeUp() {
        val t = ist(26, 3, 0)
        val burst = listOf(on(t, t + 10_000L), on(t + 50_000L, t + 110_000L), on(t + 4 * min, t + 4 * min + 30_000L))
        val e = assertNotNull(est(night(ist(25, 23, 0), ist(26, 7, 0), burst)))
        assertEquals(1, e.interruptions)
        assertEquals(ist(25, 23, 0), e.bedMs)
        assertEquals(ist(26, 7, 0), e.wakeMs)
    }

    /**
     * Pattern seen on a real phone (synthetic times): phone put down, picked up again for a few minutes before
     * falling asleep; after waking, many short bursts of use with the screen off a few minutes between them. The
     * night is only the long stretch: the doze before and the morning bursts are not sleep and not wake-ups.
     */
    @Test
    fun morningBurstsAndAShortDozeBeforeSleepAreNotPartOfTheNight() {
        val bed = ist(26, 0, 42)
        val wake = ist(26, 7, 21)
        val evening = listOf(on(ist(25, 21, 0), ist(25, 23, 59)), on(ist(26, 0, 13), ist(26, 0, 13) + 2_000L, unlocked = false), on(ist(26, 0, 35), bed))
        var t = wake
        val r = Random(3)
        val morning = mutableListOf<ScreenInterval>()
        while (t < ist(26, 10, 30)) {
            val len = r.nextLong(1, 11) * min
            morning += on(t, t + len)
            t += len + r.nextLong(1, 9) * min
        }
        val e = assertNotNull(est(evening + morning, now = ist(26, 11, 0)))
        assertEquals(bed, e.bedMs)
        assertEquals(wake, e.wakeMs)
        assertEquals(0, e.interruptions)
        assertEquals(399, e.asleepMin)
    }

    @Test
    fun aRestlessNightWithAShortStretchInTheMiddleIsStillOneNight() {
        // 23:00–01:00 asleep, 2 min check, 28 min off, 2 min check, asleep until 07:00.
        val checks = listOf(on(ist(26, 1, 0), ist(26, 1, 2)), on(ist(26, 1, 30), ist(26, 1, 32)))
        val e = assertNotNull(est(night(ist(25, 23, 0), ist(26, 7, 0), checks)))
        assertEquals(ist(25, 23, 0), e.bedMs)
        assertEquals(ist(26, 7, 0), e.wakeMs)
        assertEquals(2, e.interruptions)
    }

    @Test
    fun goingBackToSleepAfterAFirstWakeExtendsTheNight() {
        // Up at 06:30 for 8 min, back to sleep until 08:15.
        val e = assertNotNull(est(night(ist(25, 23, 30), ist(26, 8, 15), listOf(on(ist(26, 6, 30), ist(26, 6, 38)))), now = ist(26, 10, 0)))
        assertEquals(ist(26, 8, 15), e.wakeMs)
        assertEquals(1, e.interruptions)
    }

    @Test
    fun overElevenHoursIsARoughGuess() {
        val e = assertNotNull(est(night(ist(25, 21, 0), ist(26, 8, 30)), now = ist(26, 11, 0)))
        assertEquals(690, e.asleepMin)
        assertEquals(SleepConfidence.LOW, e.confidence)
    }

    @Test
    fun lateNightAndLateMorning() {
        val e = assertNotNull(est(night(ist(26, 2, 30), ist(26, 10, 15)), now = ist(26, 12, 0)))
        assertEquals(ist(26, 2, 30), e.bedMs)
        assertEquals(465, e.asleepMin)
    }

    @Test
    fun sleepingIntoTheAfternoonIsStillLastNightButLessSure() {
        val e = assertNotNull(est(night(ist(26, 4, 0), ist(26, 13, 0)), now = ist(26, 15, 0)))
        assertEquals(540, e.asleepMin)
        assertEquals(SleepConfidence.MEDIUM, e.confidence)
    }

    @Test
    fun anAfternoonNapIsNotANight() {
        // Awake all night (phone on), nap 14:00–16:30.
        val intervals = listOf(on(ist(25, 18, 0), ist(26, 14, 0)), on(ist(26, 16, 30), ist(26, 17, 0)))
        assertNull(est(intervals, now = ist(26, 18, 0)))
    }

    @Test
    fun stillAsleepMeansNoNightYet() {
        val intervals = listOf(on(ist(25, 20, 0), ist(25, 23, 40)))
        assertNull(est(intervals, now = ist(26, 5, 0)))
    }

    @Test
    fun underThreeHoursIsNotANight() {
        val intervals = listOf(on(ist(25, 20, 0), ist(26, 4, 0)), on(ist(26, 6, 30), ist(26, 7, 0)))
        assertNull(est(intervals))
    }

    @Test
    fun bedtimeBeforeTheDataStartsIsUnknown() {
        val now = ist(26, 9, 0)
        // Data starts at 02:00 with the screen already off; first screen-on at 06:52 (a 4h52m block, bedtime unknown).
        val e = SleepEstimator.estimate(day26, listOf(on(ist(26, 6, 52), ist(26, 7, 30))), ist(26, 2, 0), now)
        assertNull(e)
    }

    @Test
    fun manyWakeUpsLowerTheConfidence() {
        val checks = (1..6).map { h -> on(ist(26, h, 0), ist(26, h, 2)) }
        val e = assertNotNull(est(night(ist(25, 23, 0), ist(26, 7, 0), checks)))
        assertEquals(6, e.interruptions)
        assertEquals(480 - 12, e.asleepMin)
        assertTrue(e.score < 0.75, "score ${e.score}")
    }

    @Test
    fun healthConnectSessionWinsAndScreenCountsTheWakeUps() {
        val screen = night(ist(25, 23, 40), ist(26, 6, 52), listOf(on(ist(26, 3, 10), ist(26, 3, 13))))
        val e = assertNotNull(est(screen, sessions = listOf(SleepSession(ist(25, 23, 15), ist(26, 6, 30)))))
        assertEquals(SleepSource.HEALTH_CONNECT, e.source)
        assertEquals(ist(25, 23, 15), e.bedMs)
        assertEquals(ist(26, 6, 30), e.wakeMs)
        assertEquals(1, e.interruptions)
        assertEquals(435 - 3, e.asleepMin)
    }

    @Test
    fun splitHealthConnectSessionsJoinAndShortOnesAreIgnored() {
        val joined = est(emptyList(), sessions = listOf(SleepSession(ist(25, 23, 0), ist(26, 2, 0)), SleepSession(ist(26, 2, 30), ist(26, 6, 30))))
        assertEquals(ist(25, 23, 0), joined?.bedMs)
        assertEquals(ist(26, 6, 30), joined?.wakeMs)
        val shortOnly = est(night(ist(25, 23, 40), ist(26, 6, 52)), sessions = listOf(SleepSession(ist(26, 14, 0), ist(26, 15, 0))))
        assertEquals(SleepSource.SCREEN, shortOnly?.source)
    }

    @Test
    fun twoNightsFromOneLookback() {
        val intervals = listOf(
            on(ist(24, 20, 0), ist(24, 23, 0)), on(ist(25, 7, 0), ist(25, 23, 30)), on(ist(26, 6, 45), ist(26, 7, 30)),
        )
        val now = ist(26, 8, 0)
        val from = ist(24, 8, 0)
        val y = assertNotNull(SleepEstimator.estimate(day26 - 1, intervals, from, now))
        val t = assertNotNull(SleepEstimator.estimate(day26, intervals, from, now))
        assertEquals(ist(24, 23, 0) to ist(25, 7, 0), y.bedMs to y.wakeMs)
        assertEquals(ist(25, 23, 30) to ist(26, 6, 45), t.bedMs to t.wakeMs)
    }

    @Test
    fun timelineFromRawMoments() {
        val from = ist(25, 20, 0)
        val to = ist(26, 9, 0)
        val events = listOf(
            ScreenEvent(ist(25, 20, 30), ScreenEvent.Kind.OFF), // screen was on since `from`
            ScreenEvent(ist(25, 22, 0), ScreenEvent.Kind.UNLOCK), // ON missed: unlock opens it
            ScreenEvent(ist(25, 23, 40), ScreenEvent.Kind.OFF),
            ScreenEvent(ist(26, 3, 10), ScreenEvent.Kind.ON),
            ScreenEvent(ist(26, 3, 10) + 30_000L, ScreenEvent.Kind.OFF),
            ScreenEvent(ist(26, 6, 52), ScreenEvent.Kind.ON),
            ScreenEvent(ist(26, 6, 52) + 2_000L, ScreenEvent.Kind.UNLOCK), // still on at `to`
        )
        val iv = ScreenTimeline.intervals(events, from, to)
        assertEquals(
            listOf(on(from, ist(25, 20, 30), false), on(ist(25, 22, 0), ist(25, 23, 40), true), on(ist(26, 3, 10), ist(26, 3, 10) + 30_000L, false), on(ist(26, 6, 52), to, true)),
            iv,
        )
        val e = assertNotNull(SleepEstimator.estimate(day26, iv, from, to))
        assertEquals(ist(25, 23, 40), e.bedMs)
        assertEquals(ist(26, 6, 52), e.wakeMs)
        assertEquals(0, e.interruptions) // the 30 s light-up had no unlock
    }

    /** 300 random synthetic nights: bed 21:00–02:30, 5–9.5 h, 0–3 short checks; times and minutes come out exact. */
    @Test
    fun manyRandomNights() {
        val r = Random(26)
        repeat(300) {
            val bed = ist(25, 21, 0) + r.nextLong(0, 330) * min
            val length = r.nextLong(300, 570) * min
            val wake = bed + length
            val checks = (0 until r.nextInt(0, 4)).map { i ->
                val at = bed + (length / 5) * (i + 1)
                on(at, at + r.nextLong(1, 9) * min)
            }
            val now = wake + 2 * 3_600_000L
            val e = assertNotNull(est(night(bed, wake, checks), now = now, day = SleepEstimator.istDay(wake)), "night $it")
            assertEquals(bed, e.bedMs, "bed $it")
            assertEquals(wake, e.wakeMs, "wake $it")
            assertEquals(checks.size, e.interruptions, "wakes $it")
            assertEquals(((length - checks.sumOf { c -> c.lengthMs }) / min).toInt(), e.asleepMin, "asleep $it")
        }
    }

    @Test
    fun istHelpers() {
        assertEquals(day26, SleepEstimator.istDay(ist(26, 0, 0)))
        assertEquals(day26 - 1, SleepEstimator.istDay(ist(26, 0, 0) - 1))
        assertEquals(23 * 60 + 40, SleepEstimator.istMinuteOfDay(ist(25, 23, 40)))
        assertEquals(ist(26, 0, 0), SleepEstimator.istDayStartMs(day26))
    }
}
