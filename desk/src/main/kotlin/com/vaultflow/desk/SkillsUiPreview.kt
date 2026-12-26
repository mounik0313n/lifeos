package com.vaultflow.desk

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.skills.PracticeRow
import com.vaultflow.shared.skills.SignalHabit
import com.vaultflow.shared.skills.SignalLog
import com.vaultflow.shared.skills.SignalTask
import com.vaultflow.shared.skills.SignalTitle
import com.vaultflow.shared.skills.SignalWork
import com.vaultflow.shared.skills.SkillEngine
import com.vaultflow.shared.skills.SkillRow
import com.vaultflow.shared.skills.SkillService
import com.vaultflow.shared.skills.SkillSignalInput
import com.vaultflow.shared.skills.SkillState
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.SKILLS_DESTINATION_ID
import com.vaultflow.shared.ui.SkillsUiState
import com.vaultflow.shared.ui.skillsPreviewDestination

/**
 * Synthetic (obviously fake) skill-map inputs for the UI self-test. The view is computed by the REAL engine
 * ([SkillService.assemble] → SkillSignals → dynamic target → gaps → steps), only the inputs are made up.
 */
internal object SkillsUiPreview {
    const val EMPTY_ID = "skills-empty"
    private const val DAY = 86_400_000L
    private const val MIN = 60_000L

    private fun row(id: String, name: String, level: Int) =
        SkillRow(id, name, "", level, SkillEngine.defaultKeywords(name), setOf(CapSource.USER), 0L, listOf(0L to level))

    fun state(nowMs: Long): SkillsUiState {
        val skills = listOf(row("s-kotlin", "Kotlin", 3), row("s-compose", "Jetpack Compose", 2), row("s-sd", "System design", 1), row("s-guitar", "Guitar", 1))
        val st = SkillState(skills, practice = listOf(PracticeRow("p1", "s-sd", 45, nowMs - 2 * DAY), PracticeRow("p2", "s-sd", 30, nowMs - 20 * DAY)), target = null, plans = emptyList())
        val work = mutableListOf<SignalWork>()
        // Real-shaped Windows samples with NO repo roots configured (skills-work-real): the project comes from the
        // IDE / terminal title, the skill from the app, the file type and the words.
        val titles = listOf(
            "studio64" to "demo-app \u2013 PlannerEngine.kt [demo-app.shared.commonMain]",
            "code" to "Composable previews - demo-app - Visual Studio Code",
            "code" to "build.gradle.kts - demo-app - Visual Studio Code",
            "studio64" to "demo-app \u2013 Items.sq [demo-app.shared]",
            "windowsterminal" to "MINGW64:/c/Dev/demo-app",
            "studio64" to "demo-app \u2013 PlannerTest.kt [demo-app.shared.desktopTest]",
        )
        for (d in 0 until 56) {
            val at = nowMs - d * DAY - 3 * 60 * MIN
            if (d % 7 == 5) continue // a rest day each week
            val n = if (d < 14) 5 else 3
            for (k in 0 until n) {
                val (app, t) = titles[(d + k) % titles.size]
                work += SignalWork("w$d-$k", at + k * 20 * MIN, app, t, null, if (t.startsWith("Composable")) 25.0 else 35.0)
            }
        }
        val logs = (0 until 10).map { SignalLog("lg$it", "guitar", 20, nowMs - (it * 3 + 1) * DAY) } +
            listOf(SignalLog("sp1", "spanish", 25, nowMs - DAY), SignalLog("sp2", "spanish", 25, nowMs - 3 * DAY), SignalLog("sp3", "spanish", 20, nowMs - 5 * DAY))
        val tasks = listOf(
            SignalTask("t1", "Read a system design chapter", null, null, done = true, estimateMin = 40, at = nowMs - 4 * DAY),
            SignalTask("t2", "Sketch the sync architecture", null, null, done = false, estimateMin = null, at = nowMs),
            SignalTask("t3", "Docker compose for the test server", null, null, done = true, estimateMin = 60, at = nowMs - 6 * DAY),
        )
        val goals = listOf(SignalTitle("g1", "Practice a skill 20 minutes a day", "skills"), SignalTitle("g2", "Get better at system design", "work"))
        val habits = listOf(SignalHabit("h1", "Practice guitar", 15, emptyList()))
        val view = SkillService.assemble(st, SkillSignalInput(st.skills, st.practice, emptySet(), tasks, work, logs, habits, goals, emptyList()), nowMs)
        return SkillsUiState(loading = false, view = view, nowMs = nowMs)
    }

    fun empty(nowMs: Long): SkillsUiState = SkillsUiState(
        loading = false,
        view = SkillService.assemble(SkillState(emptyList(), emptyList(), null, emptyList()), SkillSignalInput(), nowMs),
        nowMs = nowMs,
    )

    fun destinations(nowMs: Long, group: String? = "Library"): List<ExtraDestination> = listOf(
        skillsPreviewDestination(state(nowMs), SKILLS_DESTINATION_ID, group),
        skillsPreviewDestination(empty(nowMs), EMPTY_ID, group),
    )
}
