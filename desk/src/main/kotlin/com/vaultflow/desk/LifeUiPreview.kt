package com.vaultflow.desk

import com.vaultflow.shared.life.AreaMinutes
import com.vaultflow.shared.life.DashboardModel
import com.vaultflow.shared.life.ScreenUi
import com.vaultflow.shared.ui.DashboardScreen
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.theme.VfIcons

/** Synthetic (obviously fake) Wave 2 dashboard for the UI self-test at Desk and phone size. */
internal object LifeUiPreview {
    const val DESK_DASH_ID = "desk-dashboard"
    const val PHONE_DASH_ID = "phone-dash"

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
    )

    fun destination(id: String, group: String?): ExtraDestination = ExtraDestination(
        nav = NavItem(id, "Dashboard", VfIcons.Activity, group = group),
        title = "Dashboard",
        subtitle = "Last 7 days across work, health, meds, skills, food and screen time",
    ) { DashboardScreen(dashboard(), lifeId = "life") }
}
