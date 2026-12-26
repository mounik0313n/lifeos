package com.vaultflow.shared

import com.vaultflow.shared.engines.MatchSource
import com.vaultflow.shared.engines.MatchStatus
import com.vaultflow.shared.engines.WorkActivity
import com.vaultflow.shared.engines.WorkAlignmentService
import com.vaultflow.shared.engines.WorkBucketing
import com.vaultflow.shared.engines.WorkContext
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.goals.GoalSource
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.skills.SkillResult
import com.vaultflow.shared.skills.SkillService
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.GoalsService
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Lane skills-work-real: realistic, SYNTHETIC laptop buckets (exactly what the WorkSensor writes on a Windows laptop
 * with no repo roots configured: Android Studio / VS Code on `.kt` files, Git Bash, Kotlin docs in Chrome, a
 * private-list app with a hashed title, a chat app) → EventStore → Projector → signals →
 * skill map suggestions + Life bento → owner taps Add → practised minutes in Life / the "Practice a skill" goal;
 * and the Work screen matches IDE-in-repo time to the right task on day 1 and asks one question about the rest.
 */
class SkillsWorkRealE2ETest {
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 26, h, m))
    private val bucketMs = 5 * 60_000L

    /** One 5-minute WorkSensor slice per bucket in [from, to), all active (300 s). */
    private fun slices(app: String, title: String?, from: Long, to: Long, hash: String? = null): List<WorkActivity> =
        (from until to step bucketMs).map { WorkActivity(it, app, title, hash, null, null, 300) }

    @Test
    fun realShapedLaptopWorkBecomesSkillsPracticeAndDayOneMatches() = runBlockingTest {
        val db = createTestDatabase()
        val clock = longArrayOf(ist(14, 0))
        val store = EventStore(db, node = "desk01", clockNowMs = { clock[0] }, ioDispatcher = Dispatchers.Unconfined)
        store.append(
            listOf(
                GoalsCommand.CreateGoal(Id("g-skill"), GoalSnapshot("Practice a skill 20 minutes a day", area = "skills")),
                GoalsCommand.CreateProject(Id("p-app"), ProjectSnapshot(title = "lifeos app", area = "work")),
                Command.CreateItem(Id("t-card"), ItemSnapshot(kind = "task", title = "Polish the Life skills card", projectId = "p-app", estimateMin = 90)),
                Command.CreateItem(Id("t-copy"), ItemSnapshot(kind = "task", title = "Write onboarding copy", estimateMin = 45)),
                Command.ProposePlan(
                    "2026-12-26", "manual",
                    listOf(PlanBlockSnapshot("plan:2026-12-26:copy", "2026-12-26", ist(13, 0), ist(13, 45), "t-copy", "task", "Write onboarding copy")),
                    emptyList(), emptyList(),
                ),
            ),
            Actor.USER,
        )
        val private = WorkBucketing.sha256Hex("Vault - passwords")
        val acts = slices("studio64", "lifeos \u2013 SkillSignals.kt [lifeos.shared.commonMain]", ist(10, 0), ist(11, 30)) + // 90 min
            slices("code", "LifeBento.kt - lifeos - Visual Studio Code", ist(11, 30), ist(12, 0)) + // 30 min
            slices("mintty", "MINGW64:/c/Dev/lifeos", ist(12, 0), ist(12, 30)) + // 30 min, Git Bash
            slices("chrome", "Flow | Kotlin Documentation - Google Chrome", ist(12, 30), ist(12, 45)) + // 15 min docs
            slices("keepass", null, ist(12, 45), ist(13, 0), hash = private) + // private-list app: hashed title
            slices("claude", "Claude", ist(13, 0), ist(13, 40)) // 40 min, no skill or task words
        store.append(acts.map { WorkBucketing.recordCommand(it, bucketMs, 14 * 86_400_000L) }, Actor.SYSTEM)

        // Title parsing the sensor data relies on (no repo roots configured on the owner's laptop).
        assertEquals("lifeos", WorkContext.projectOf("studio64", "lifeos \u2013 SkillSignals.kt [lifeos.shared.commonMain]"))
        assertEquals("lifeos", WorkContext.projectOf("code", "LifeBento.kt - lifeos - Visual Studio Code"))
        assertEquals("lifeos", WorkContext.projectOf("mintty", "MINGW64:/c/Dev/lifeos"))
        assertNull(WorkContext.projectOf("keepass", null))

        // 1. Skill map: suggestions from the IDE, file types, terminal and docs; nothing from the private title.
        val skills = SkillService(db, store, { clock[0] })
        val v = skills.view()
        val names = v.suggestions.map { it.name }
        assertTrue("Kotlin" in names && "Android" in names, names.toString())
        val kotlin = v.signals.single { it.name == "Kotlin" }
        assertEquals(135, kotlin.minutes7d, "90 Android Studio + 30 VS Code on .kt + 15 Kotlin docs; the private app never counts")
        assertEquals(listOf("lifeos"), kotlin.contexts, "project inferred from the IDE title")
        assertEquals(30, v.signals.single { it.name == "Linux & shell" }.minutes7d)

        // Life hub bento: nothing practised yet, so the Skills tile shows what was seen (not a dead "log practice").
        val hub = LifeHub(db, store, { clock[0] }, "desk")
        val before = assertNotNull(hub.dashboard.build().bento).skills
        assertEquals(0, before.weekMin)
        assertTrue("Kotlin" in before.suggested, before.suggested.toString())
        val goals = GoalsService(db, store, { clock[0] })
        val g0 = assertNotNull(goals.view().goals.single { it.id == "g-skill" }.progress)
        assertEquals(GoalSource.SKILL, g0.source)
        assertEquals(0f, g0.fraction ?: 0f)

        // 2. Owner taps Add on Kotlin → its laptop minutes count as practice in Life and the goal.
        assertIs<SkillResult.Done>(skills.addSuggested("kotlin"))
        val day = hub.coach.dayOf("2026-12-26")
        assertEquals(135, day.skillMin)
        assertEquals(135, day.skillMinBySkill["kotlin"])
        val after = assertNotNull(hub.dashboard.build().bento).skills
        assertEquals(135, after.weekMin)
        assertEquals("Kotlin", after.top.first().first)
        val g1 = assertNotNull(goals.view().goals.single { it.id == "g-skill" }.progress)
        assertTrue((g1.fraction ?: 0f) > 0f, "Practice a skill goal moves: $g1")

        // 3. Work screen, day 1 (no labels, nothing learned): IDE-in-repo time goes to the task of that project.
        val work = WorkAlignmentService(db, store, { clock[0] }, cacheMs = 0)
        val a = work.today()
        val studio = a.sessions.first { it.app == "studio64" }
        assertEquals(MatchStatus.MATCHED, studio.match.status)
        assertEquals("t-card", studio.match.itemId)
        assertEquals(MatchSource.SIMILAR, studio.match.source)
        assertEquals("t-card", a.sessions.first { it.app == "code" }.match.itemId)
        assertEquals(MatchStatus.UNRELATED, a.sessions.first { it.app == "claude" }.match.status)
        assertTrue(a.sessions.filter { it.app == "keepass" }.all { it.title == null }, "private titles never surface")

        // One-tap question about the biggest unmatched block: the chat during the onboarding block.
        val ask = assertNotNull(a.ask)
        assertEquals("claude", ask.session.app)
        assertEquals("t-copy", ask.itemId)
        assertEquals("Write onboarding copy", ask.taskTitle)
        work.label(ask.session, ask.itemId)
        val b = work.today()
        val chat = b.sessions.first { it.app == "claude" }
        assertEquals(MatchSource.LABEL, chat.match.source)
        assertEquals("t-copy", chat.match.itemId)
        assertTrue(b.ask?.session?.app != "claude", "an answered block is not asked again")
        assertEquals(100, b.alignedPct)
    }

    @Test
    fun appHintsAndFileTypesAreDeterministicAndPrivateTitlesStayOut() {
        val keys = com.vaultflow.shared.skills.SkillSignals.workKeys("WindowsTerminal", "git rebase -i main", null)
        assertTrue("linux & shell" in keys && "git" in keys, keys.toString())
        assertTrue("gradle & build" in com.vaultflow.shared.skills.SkillSignals.workKeys("code", "build.gradle.kts - lifeos - Visual Studio Code", null))
        assertTrue("android" in com.vaultflow.shared.skills.SkillSignals.workKeys("studio64", null, null), "the app name alone (private title) still says Android")
        assertTrue(com.vaultflow.shared.skills.SkillSignals.workKeys("keepass", null, null).isEmpty())
    }
}
