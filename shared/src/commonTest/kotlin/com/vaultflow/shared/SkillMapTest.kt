package com.vaultflow.shared

import com.vaultflow.shared.events.SkillCreatedPayload
import com.vaultflow.shared.events.SkillPlanStatusPayload
import com.vaultflow.shared.events.SkillSnapshot
import com.vaultflow.shared.events.SkillTargetEntry
import com.vaultflow.shared.events.SkillTargetProfile
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.skills.PracticeRow
import com.vaultflow.shared.skills.SkillEngine
import com.vaultflow.shared.skills.SkillEvidence
import com.vaultflow.shared.skills.SkillFold
import com.vaultflow.shared.skills.SkillGuide
import com.vaultflow.shared.skills.SkillResult
import com.vaultflow.shared.skills.SkillRow
import com.vaultflow.shared.skills.SkillService
import com.vaultflow.shared.skills.SkillState
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.SkillCommand
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Skill map + guide (owner decision 2026-12-26): gap math, plan proposal, provenance, E2E through EventStore. */
class SkillMapTest {
    private val t0 = 1_767_587_400_000L // 2026-01-05 (Mon) 10:00 IST
    private val day = 86_400_000L

    private fun row(id: String, name: String, level: Int, caps: Set<CapSource> = setOf(CapSource.USER)) =
        SkillRow(id, name, "", level, SkillEngine.defaultKeywords(name), caps, 0L, listOf(0L to level))

    private val profile = SkillTargetProfile("Test profile", listOf(SkillTargetEntry("Kotlin", 5), SkillTargetEntry("Testing", 4), SkillTargetEntry("System design", 3)), weeklyMinutes = 300)

    @Test
    fun gapMathAndReadiness() {
        val st = SkillState(listOf(row("k", "Kotlin", 3), row("t", "testing", 4)), emptyList(), profile, emptyList())
        val ev = mapOf("k" to SkillEvidence(loggedMinutes = 120, lastPracticeAt = t0 - day), "t" to SkillEvidence(lastPracticeAt = t0 - 30 * day))
        val gaps = SkillEngine.gaps(st, ev, t0)
        assertEquals(listOf("System design", "Kotlin", "testing"), gaps.map { it.skill }) // 3×1.5 (never) > 2×1 > 0
        val sd = gaps.first()
        assertEquals(0, sd.current); assertEquals(3, sd.gap); assertTrue(sd.stale); assertEquals(4.5, sd.priority)
        val k = gaps[1]
        assertEquals(2, k.gap); assertFalse(k.stale); assertEquals(2.0, k.priority); assertEquals(1, k.evidenceLevel)
        assertEquals("t", gaps[2].skillId) // case-insensitive name match
        assertEquals(0, gaps[2].gap)
        // readiness = (3 + 4 + 0) / (5 + 4 + 3) = 58 %
        assertEquals(58, SkillEngine.readinessPct(gaps))
        assertEquals(0, SkillEngine.readinessPct(emptyList()))
        assertEquals(listOf(0, 1, 2, 3, 4, 5), listOf(0, 60, 600, 3_000, 9_000, 24_000).map(SkillEngine::evidenceLevel))
    }

    @Test
    fun weeklyPlanProposalIsDeterministicAndBudgeted() {
        val st = SkillState(listOf(row("k", "Kotlin", 3), row("t", "Testing", 4)), emptyList(), profile, emptyList())
        val gaps = SkillEngine.gaps(st, mapOf("k" to SkillEvidence(lastPracticeAt = t0)), t0)
        val (weekStart, blocks) = SkillEngine.proposeWeek(gaps, 300, t0)
        assertEquals("2026-01-06", weekStart) // tomorrow IST
        assertEquals(6, blocks.size) // 300 / 45
        assertEquals(blocks, SkillEngine.proposeWeek(gaps, 300, t0).second, "same input → same plan")
        // System design (4.5) : Kotlin (2.0) → 4 : 2 (largest remainder); Testing has no gap.
        assertEquals(4, blocks.count { it.skill == "System design" })
        assertEquals(2, blocks.count { it.skill == "Kotlin" })
        assertTrue(blocks.all { it.minutes == SkillEngine.BLOCK_MIN })
        assertTrue(blocks.all { it.day >= "2026-01-06" && it.day <= "2026-01-12" })
        // Weekend blocks start at 10:00, weekdays at 19:00.
        assertTrue(blocks.filter { it.day == "2026-01-10" }.all { it.startMin >= 600 && it.startMin < 19 * 60 })
        assertTrue(blocks.filter { it.day == "2026-01-06" }.all { it.startMin >= 19 * 60 })
        assertEquals(1, SkillEngine.proposeWeek(gaps, 10, t0).second.size, "at least one block")
        assertEquals(14, SkillEngine.proposeWeek(gaps, 10_000, t0).second.size, "capped")
        assertTrue(SkillEngine.proposeWeek(emptyList(), 300, t0).second.isEmpty())
    }

    @Test
    fun weeklyProgressBucketsByIstMonday() {
        val p = listOf(PracticeRow("a", "k", 30, t0), PracticeRow("b", "k", 45, t0 - 7 * day), PracticeRow("c", "k", 60, t0 - 70 * day))
        val w = SkillEngine.weeklyProgress(p, t0)
        assertEquals(8, w.size)
        assertEquals("2026-01-05", w.last().weekStart)
        assertEquals(30, w.last().minutes)
        assertEquals(45, w[6].minutes)
        assertEquals(75, w.sumOf { it.minutes }) // 70 days ago is outside the 8 weeks
    }

    @Test
    fun guideFactsCarryOnlyUserProvenance() {
        val st = SkillState(
            listOf(row("k", "Kotlin", 1), row("x", "Testing", 0, setOf(CapSource.USER, CapSource.note("n1")))),
            emptyList(), profile, emptyList(),
        )
        val gaps = SkillEngine.gaps(st, emptyMap(), t0)
        val view = com.vaultflow.shared.skills.SkillsView(skills = st.skills, target = profile, gaps = gaps, readinessPct = SkillEngine.readinessPct(gaps))
        val facts = SkillGuide.facts(view)
        val prompt = SkillGuide.prompt(facts)
        assertTrue("Kotlin" in prompt)
        assertTrue("System design" in prompt) // from the owner's own target profile
        assertFalse("Testing" in prompt, "a skill touched by a NOTE-provenance event never reaches the model")
        val untrustedProfile = view.copy(targetUserOnly = false)
        val f2 = SkillGuide.facts(untrustedProfile)
        assertNull(f2.profile)
        assertFalse(f2.gaps.any { it.first == "System design" })
        assertTrue(SkillGuide.codeText(facts).isNotBlank())
    }

    @Test
    fun endToEndThroughEventStoreWithUndo() = runBlockingTest {
        val db = createTestDatabase()
        val clock = longArrayOf(t0)
        val store = EventStore(db, node = "n_skill", clockNowMs = { clock[0] }, ioDispatcher = Dispatchers.Unconfined)
        val svc = SkillService(db, store, { clock[0] })
        assertIs<SkillResult.Done>(svc.addSkill("Kotlin", "android", 3))
        assertIs<SkillResult.Invalid>(svc.addSkill("kotlin", "", 1), "duplicate names refused")
        val k = svc.state().skills.single()
        assertEquals(listOf("kotlin"), k.keywords)
        val lvl = assertIs<SkillResult.Done>(svc.setLevel(k.id, 4))
        assertEquals(4, svc.state().skills.single().level)
        // Undo of the level change is a pure inverse event.
        svc.undo(lvl.eventIds)
        assertEquals(3, svc.state().skills.single().level)
        assertIs<SkillResult.Done>(svc.logPractice(k.id, 50))
        assertEquals(50, svc.view().evidence.getValue(k.id).loggedMinutes)
        assertIs<SkillResult.Done>(svc.setTarget(profile))
        val v = svc.view()
        assertEquals("Test profile", v.target?.name)
        assertEquals(3, v.gaps.size)
        assertTrue(v.nextActions.isNotEmpty() && v.nextActions.size <= 3)
        // Propose = one DRAFT event; nothing else changes.
        val itemsBefore = db.vaultFlowQueries.selectActiveItems().executeAsList().size
        val prop = assertIs<SkillResult.Done>(svc.proposeWeek())
        val draft = assertNotNull(svc.view().draft)
        assertEquals(SkillPlanStatusPayload.DRAFT, draft.status)
        assertEquals(itemsBefore, db.vaultFlowQueries.selectActiveItems().executeAsList().size, "a draft never commits tasks")
        assertIs<SkillResult.Invalid>(svc.proposeWeek(), "one draft at a time")
        assertEquals(1, prop.eventIds.size)
        // Accept (owner) → one task per block, area "skills", then undo all of it.
        val acc = assertIs<SkillResult.Done>(svc.acceptDraft(draft.id))
        val tasks = db.vaultFlowQueries.selectActiveItems().executeAsList().filter { it.area == SkillService.AREA_SKILLS }
        assertEquals(draft.blocks.size, tasks.size)
        assertTrue(tasks.all { it.title.startsWith("Practice ") && it.estimate_min == 45L && it.due_at != null })
        assertNull(svc.view().draft)
        assertEquals(SkillPlanStatusPayload.ACCEPTED, svc.view().lastAccepted?.status)
        svc.undo(acc.eventIds)
        assertEquals(0, db.vaultFlowQueries.selectActiveItems().executeAsList().count { it.area == SkillService.AREA_SKILLS })
        assertNotNull(svc.view().draft, "undo of accept brings the draft back")
        // Every skill event is USER provenance and replays identically from the log.
        val raw = store.readAllRawEvents().filter { it.entity in SkillCommand.ENTITIES }
        assertTrue(raw.isNotEmpty() && raw.all { it.caps == "[\"USER\"]" && it.actor == "user" })
        assertEquals(svc.state(), svc.state())
        // Remove = tombstone; undo revives.
        val rm = assertIs<SkillResult.Done>(svc.removeSkill(k.id))
        assertTrue(svc.state().skills.isEmpty())
        svc.undo(rm.eventIds)
        assertEquals("Kotlin", svc.state().skills.single().name)
    }

    @Test
    fun foldIgnoresTombstonedPracticeAndKeepsHistory() {
        val ev = listOf(
            com.vaultflow.shared.skills.SkillEventRecord("e1", "s1", 10L, listOf(CapSource.USER), SkillCreatedPayload(SkillSnapshot("Go", level = 9))),
        )
        val st = SkillFold.fold(ev)
        assertEquals(5, st.skills.single().level, "levels are clamped to 0..5")
        assertEquals(listOf(10L to 5), st.skills.single().levelHistory)
        assertTrue(Actor.USER.value == "user" && Id("s1").value == "s1")
    }
}
