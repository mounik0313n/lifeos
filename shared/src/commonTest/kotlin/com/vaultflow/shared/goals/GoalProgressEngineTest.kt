package com.vaultflow.shared.goals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure goal-progress engine: source picking, parsing, per-source maths and the week-over-week delta. Synthetic data only. */
class GoalProgressEngineTest {
    private fun days(n: Int, f: (Int) -> GoalDay) = (0 until n).map(f)

    @Test
    fun picksOneSourceFromTheGoalWords() {
        fun src(title: String, area: String = "", metric: String = "", target: String = "", total: Int = 0) =
            GoalProgressEngine.sourceOf(GoalInput(title, area, metric, target, totalTasks = total))
        assertEquals(GoalSource.SLEEP, src("Sleep 7 hours"))
        assertEquals(GoalSource.STEPS, src("Walk 10k steps"))
        assertEquals(GoalSource.WATER, src("Drink 8 glasses of water"))
        assertEquals(GoalSource.FOCUS, src("Deep work 2h a day", "work"))
        assertEquals(GoalSource.FITNESS, src("Gym 150 min a week"))
        assertEquals(GoalSource.SKILL, src("Practice Kotlin 30 min"))
        assertEquals(GoalSource.TASKS, src("Ship the beta", "work", total = 10))
        // Activity words with projects but no time target follow the tasks.
        assertEquals(GoalSource.TASKS, src("Run a half marathon", "health", "km per week", "30", total = 9))
        assertEquals(GoalSource.FOCUS, src("Get promoted", "work"))
        assertEquals(GoalSource.HABITS, src("Be calmer", "home"))
        assertEquals(GoalSource.SLEEP, src("రోజూ 7 గంటల నిద్ర"))
    }

    @Test
    fun parsesDurationsAndCounts() {
        assertEquals(420.0, GoalProgressEngine.minutesTarget("sleep 7 hours"))
        assertEquals(150.0, GoalProgressEngine.minutesTarget("2h 30m deep work"))
        assertEquals(90.0, GoalProgressEngine.minutesTarget("90 min a day"))
        assertEquals(120.0, GoalProgressEngine.minutesTarget("2 घंटे"))
        assertNull(GoalProgressEngine.minutesTarget("ship the beta"))
        assertEquals(10_000.0, GoalProgressEngine.countTarget("10k steps", listOf("steps")))
        assertEquals(12_000.0, GoalProgressEngine.countTarget("12,000 steps", listOf("steps")))
        assertTrue(GoalProgressEngine.isWeekly("150 min a week"))
        assertTrue(!GoalProgressEngine.isWeekly("30 min a day"))
        assertEquals("6h 40m", GoalProgressEngine.hm(400.0))
        assertEquals("45m", GoalProgressEngine.hm(45.0))
        assertEquals("2h", GoalProgressEngine.hm(120.0))
    }

    @Test
    fun sleepAveragesNightsWithDataAndReportsTheDelta() {
        // Last week 6h a night, this week 7h a night (one night missing = not counted as zero).
        val d = days(14) { i -> GoalDay(sleepMin = if (i < 7) 360 else if (i == 10) null else 420) }
        val p = GoalProgressEngine.compute(GoalInput("Sleep 7 hours"), d)
        assertEquals(GoalSource.SLEEP, p.source)
        assertEquals(100, p.percent)
        assertEquals("7h", p.value)
        assertEquals("7h", p.goal)
        assertEquals(GoalPer.NIGHT_AVG, p.per)
        assertEquals(14, p.deltaPts) // 86% → 100%
        assertEquals(7, p.week.size)
        assertNull(p.week[3])
    }

    @Test
    fun noDataMeansEmptyValueNotZero() {
        val p = GoalProgressEngine.compute(GoalInput("Sleep 7 hours"), days(14) { GoalDay() })
        assertNull(p.fraction)
        assertEquals("", p.value)
        assertNull(p.deltaPts)
    }

    @Test
    fun focusDailyAverageCountsEveryDay() {
        val d = days(7) { i -> GoalDay(focusMin = if (i % 2 == 0) 120 else 0) } // 4 × 120 / 7 = 68.6 min a day
        val p = GoalProgressEngine.compute(GoalInput("Deep work 2h a day", "work"), d)
        assertEquals(GoalSource.FOCUS, p.source)
        assertEquals(57, p.percent)
        assertEquals("1h 9m", p.value)
        assertEquals(GoalPer.DAY_AVG, p.per)
        assertNull(p.deltaPts, "no previous week yet")
    }

    @Test
    fun skillUsesTheNamedSkillWhenLogged() {
        val d = days(7) { GoalDay(skillMin = 60, skillMinBySkill = mapOf("kotlin" to 15, "dsa" to 45)) }
        val kotlin = GoalProgressEngine.compute(GoalInput("Practice Kotlin 30 min"), d)
        assertEquals(50, kotlin.percent)
        val any = GoalProgressEngine.compute(GoalInput("Study 30 min a day", "skills"), d)
        assertEquals(100, any.percent)
    }

    @Test
    fun fitnessWeeklySumAndStepsAndWater() {
        val fit = GoalProgressEngine.compute(GoalInput("Gym 150 min a week"), days(7) { i -> GoalDay(workoutMin = if (i < 2) 45 else 0) })
        assertEquals(60, fit.percent)
        assertEquals("1h 30m", fit.value)
        assertEquals(GoalPer.WEEK_SUM, fit.per)
        val steps = GoalProgressEngine.compute(GoalInput("Walk 10k steps"), days(7) { GoalDay(steps = 5000) })
        assertEquals(50, steps.percent)
        assertEquals("5,000", steps.value)
        assertEquals("10,000", steps.goal)
        val water = GoalProgressEngine.compute(GoalInput("8 glasses of water"), days(7) { GoalDay(water = 6) })
        assertEquals(75, water.percent)
    }

    @Test
    fun tasksAndLinkedHabitsAndUnmeasurable() {
        val t = GoalProgressEngine.compute(GoalInput("Ship the beta", "work", doneTasks = 3, totalTasks = 4), emptyList())
        assertEquals(GoalSource.TASKS, t.source)
        assertEquals(75, t.percent)
        assertEquals("3/4", t.value)
        val sched = List(14) { true }
        val done = List(14) { it >= 7 && it % 2 == 0 } // this week 3 of 7, last week 0
        val h = GoalProgressEngine.compute(GoalInput("Meditate more", "home"), emptyList(), listOf(GoalHabit("Meditate 10 min", sched, done)))
        assertEquals(GoalSource.HABITS, h.source)
        assertEquals("3/7", h.value)
        assertEquals(43, h.deltaPts)
        val none = GoalProgressEngine.compute(GoalInput("Be calmer", "home"), emptyList(), listOf(GoalHabit("Read", sched, done)))
        assertEquals(GoalSource.NONE, none.source)
        assertNull(none.fraction)
    }
}
