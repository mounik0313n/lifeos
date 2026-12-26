package com.vaultflow.desk

import com.vaultflow.shared.life.AreaMinutes
import com.vaultflow.shared.life.DashboardModel
import com.vaultflow.shared.life.ScreenUi
import com.vaultflow.shared.life.CoachCardUi
import com.vaultflow.shared.life.DoseSlotUi
import com.vaultflow.shared.life.FoodItemUi
import com.vaultflow.shared.life.FoodTodayUi
import com.vaultflow.shared.life.LifeAreas
import com.vaultflow.shared.life.LifeRow
import com.vaultflow.shared.life.LifeScreenModel
import com.vaultflow.shared.life.MedUi
import com.vaultflow.shared.life.SlotTemplateUi
import com.vaultflow.shared.ui.LifeActions
import com.vaultflow.shared.ui.LifeTab
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.vaultflow.shared.patterns.DayFeatures
import com.vaultflow.shared.patterns.PatternsEngine
import com.vaultflow.shared.patterns.PatternsUi
import com.vaultflow.shared.patterns.render
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.DashboardScreen
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.theme.VfIcons

/** Synthetic (obviously fake) Wave 2 dashboard for the UI self-test at Desk and phone size. */
internal object LifeUiPreview {
    const val DESK_DASH_ID = com.vaultflow.desk.DESK_DASH_ID
    const val PHONE_DASH_ID = com.vaultflow.shared.ui.PHONE_DASH_ID

    fun dashboard(): DashboardModel = DashboardModel(
        dayLabels = listOf("Tu", "We", "Th", "Fr", "Sa", "Su", "Mo"),
        areaWeek = listOf(
            AreaMinutes(240, 45, 30, 50, 20), AreaMinutes(200, 0, 20, 80, 10), AreaMinutes(260, 60, 0, 40, 30), AreaMinutes(180, 45, 40, 60, 15),
            AreaMinutes(30, 90, 60, 120, 40), AreaMinutes(0, 30, 45, 140, 60), AreaMinutes(150, 45, 30, 35, 10),
        ),
        sleepMin = listOf(410, 385, 440, 360, 480, 500, 420), steps = listOf(6200, 8400, 4300, 9100, 12000, 3000, 7400),
        restingHr = listOf(62, 61, 64, 63, 60, 59, 61),
        screenToday = listOf(ScreenUi("social", 48, 45), ScreenUi("video", 30, 60), ScreenUi("messaging", 22, null), ScreenUi("browser", 15, null)),
        medPctWeek = 86, medDaily = listOf(100, 100, 50, 100, 100, 50, 100),
        focusByProject = listOf("vaultflow" to 620, "site" to 240, "docs" to 120),
        skillsWeek = listOf("Kotlin" to 150, "DSA" to 75), streaks = listOf("Kotlin practice" to 5, "Gym workout" to 3),
        kcalWeek = listOf(1900, 2100, 1750, 2300, 2600, 2200, 1450), proteinWeek = listOf(70, 85, 60, 90, 55, 65, 48),
        kcalTarget = 2200, proteinTarget = 90, waterToday = 5, waterTarget = 8,
        slotsKeptWeek = 9, slotsDueWeek = 12, slotsMissedToday = listOf("Gym 07:00"),
        areas = areas(),
        tasks = 5 to 8,
    )

    fun areas(): List<LifeRow> = listOf(
        LifeRow(LifeAreas.HEALTH, "Health", "7h00 sleep · 7400 steps", listOf(6200, 8400, 4300, 9100, 12000, 3000, 7400)),
        LifeRow(LifeAreas.FITNESS, "Fitness", "45 min today · 225/150 min this week", listOf(45, 0, 60, 45, 90, 30, 45)),
        LifeRow(LifeAreas.MEDS, "Meds", "1/2 taken · 1 not marked", listOf(100, 100, 50, 100, 100, 50, 50), attention = true),
        LifeRow(LifeAreas.WORK, "Work", "150 min focus · 72% of plan · 9 switches", listOf(240, 200, 260, 180, 30, 0, 150)),
        LifeRow(LifeAreas.SKILLS, "Skills", "Kotlin 30 min", listOf(30, 20, 0, 40, 60, 45, 30)),
        LifeRow(LifeAreas.WELLBEING, "Wellbeing", "115 min screen · over: social", listOf(70, 90, 70, 75, 160, 200, 115), attention = true),
    )

    fun lifeModel(): LifeScreenModel = LifeScreenModel(
        rows = areas(),
        dueDoses = listOf(DoseSlotUi("med-1", "Amlodipine 5 mg", 0L, "21:00", false)),
        meds = listOf(MedUi("med-1", "Amlodipine 5 mg", "08:00, 21:00", 86, 24, false, true)),
        cards = listOf(CoachCardUi("c1", "weekly", "Your week", "Workouts up from 3 to 5 days. Sleep was short on 2 nights.", "info")),
        limits = mapOf("social" to 45, "video" to 60),
        food = FoodTodayUi(kcal = 1450, proteinG = 48, water = 5, kcalTarget = 2200, proteinTarget = 90, waterTarget = 8,
            items = listOf(FoodItemUi("breakfast", "idli", "3", 210, 6, "08:30"), FoodItemUi("lunch", "roti", "2", 240, 8, "13:10"))),
        templates = listOf(SlotTemplateUi("s1", "Gym", "fitness", "Mon Wed Fri", "07:00–08:00")),
        bento = bento(),
    )

    /** 14 synthetic days (oldest first) fed through the REAL goal-progress engine. */
    fun goalDays(): List<com.vaultflow.shared.goals.GoalDay> = (0 until 14).map { i ->
        com.vaultflow.shared.goals.GoalDay(
            sleepMin = listOf(380, 395, 360, 410, 372, 420, 390, 400, 430, 385, 440, 395, 450, 420)[i],
            focusMin = listOf(90, 120, 60, 150, 30, 0, 110, 140, 160, 120, 180, 40, 0, 150)[i],
            skillMin = listOf(0, 20, 30, 0, 45, 30, 0, 30, 20, 0, 40, 60, 45, 30)[i],
            skillMinBySkill = mapOf("kotlin" to listOf(0, 20, 30, 0, 45, 30, 0, 30, 20, 0, 40, 60, 45, 30)[i]),
            workoutMin = listOf(45, 0, 60, 0, 30, 0, 0, 45, 0, 60, 45, 90, 30, 45)[i],
            steps = listOf(5200, 6100, 4300, 7000, 8200, 3000, 6400, 6200, 8400, 4300, 9100, 12000, 3000, 7400)[i],
            water = listOf(5, 6, 4, 7, 6, 5, 6, 6, 7, 8, 6, 5, 7, 5)[i],
        )
    }

    private fun goal(id: String, title: String, area: String, metric: String = "", target: String = "", done: Int = 0, total: Int = 0) =
        com.vaultflow.shared.life.BentoGoal(id, title, area, com.vaultflow.shared.goals.GoalProgressEngine.compute(
            com.vaultflow.shared.goals.GoalInput(title, area, metric, target, "", done, total), goalDays()))

    fun bento(): com.vaultflow.shared.life.LifeBentoModel = com.vaultflow.shared.life.LifeBentoModel(
        goals = listOf(
            goal("g1", "Sleep 7 hours", "health"),
            goal("g2", "Ship the Saathi beta", "work", done = 6, total = 10),
            goal("g3", "Deep work 2h a day", "work"),
            goal("g4", "Practice Kotlin 30 min", "skills"),
        ),
        goalCount = 5,
        habits = listOf(
            com.vaultflow.shared.life.BentoHabit("h1", "Morning run", 12, true, listOf(2, 0, 2, 0, 2, 0, 0), 4),
            com.vaultflow.shared.life.BentoHabit("h2", "Read 20 pages", 4, false, listOf(2, 2, 2, 2, 1, 1, 1), 4),
            com.vaultflow.shared.life.BentoHabit("h3", "Weekly review", 7, false, listOf(0, 0, 0, 0, 0, 0, 1), 4),
        ),
        habitsDoneToday = 1, habitsDueToday = 2,
        health = com.vaultflow.shared.life.BentoHealth(steps = 7400, stepsTarget = 8000, water = 5, waterTarget = 8, dosesTaken = 1, dosesScheduled = 2),
        sleep = com.vaultflow.shared.life.BentoSleep(420, 419, listOf(400, 430, 385, 440, 395, 450, 420)),
        skills = com.vaultflow.shared.life.BentoSkills(225, listOf("Kotlin" to 150, "DSA" to 75), listOf(30, 20, 0, 40, 60, 45, 30)),
        work = com.vaultflow.shared.life.BentoWork(150, 5, 8, 72, listOf(240, 200, 260, 180, 30, 0, 150)),
    )

    fun lifeDestination(id: String, group: String?): ExtraDestination = ExtraDestination(
        nav = NavItem(id, "Life", VfIcons.Target, group = group),
        title = "Life",
        subtitle = "Health · Meds · Fitness · Work · Skills · Wellbeing: today and the last 7 days",
    ) { LifeTab(lifeModel(), null, LifeActions({}, { _, _, _ -> }, {}, {}, {}, { _, _ -> })) }

    /** Synthetic 21 days through the REAL engine (heavy-meeting days skip workouts, late screens cut sleep, 09–11 peak). */
    fun patterns(): PatternsUi {
        val rows = (0 until 21).map { i ->
            val wd = i % 7 + 1
            DayFeatures(
                day = "2027-01-${(4 + i).toString().padStart(2, '0')}", weekday = wd, steps = 6000 + i * 37,
                meetingMin = if (wd == 1 || wd == 3) 240 else 60, workoutMin = if (wd == 1 || wd == 3) (if (i == 14) 20 else 0) else 30,
                lateScreenMin = if (i % 3 == 0) 60 else 0, sleepMin = if (i > 0 && (i - 1) % 3 == 0) 335 + i % 2 * 10 else 455 + i % 3 * 5,
                deepWorkMin = if (wd > 5) 0 else 175, focusByHour = if (wd > 5) emptyMap() else mapOf(9 to 60, 10 to 60, 14 to 20, 16 to 20, 17 to 15),
            )
        }
        val r = PatternsEngine.analyze(rows)
        return PatternsUi(r.dataDays, PatternsEngine.MIN_DAYS, r.learning, r.findings.take(3).map { it.render(UiLang.EN) })
    }

    fun destination(id: String, group: String?): ExtraDestination = ExtraDestination(
        nav = NavItem(id, "Dashboard", VfIcons.Activity, group = group),
        title = "Dashboard",
        subtitle = "Last 7 days across work, health, meds, skills, food and screen time",
    ) {
        var period by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(com.vaultflow.shared.ui.kit.Period.WEEK) }
        DashboardScreen(dashboard(), lifeId = "life", patterns = patterns(), period = period, onPeriod = { period = it })
    }
}
