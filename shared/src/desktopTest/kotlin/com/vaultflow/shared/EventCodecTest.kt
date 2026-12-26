package com.vaultflow.shared

import com.vaultflow.shared.events.ActionDecidedPayload
import com.vaultflow.shared.events.ActionQueuedPayload
import com.vaultflow.shared.events.ActionRejectedPayload
import com.vaultflow.shared.events.AgentRunRecordedPayload
import com.vaultflow.shared.events.CaptureReceivedPayload
import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.EventPayload
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FixedEventCreatedPayload
import com.vaultflow.shared.events.FixedEventDeletedPayload
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.events.GoalCreatedPayload
import com.vaultflow.shared.events.GoalDeletedPayload
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.GoalUpdatedPayload
import com.vaultflow.shared.events.HabitCheckinSetPayload
import com.vaultflow.shared.events.HabitCreatedPayload
import com.vaultflow.shared.events.HabitDeletedPayload
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.HabitUpdatedPayload
import com.vaultflow.shared.events.PlanBlockProgressPayload
import com.vaultflow.shared.events.ProjectCreatedPayload
import com.vaultflow.shared.events.ProjectDeletedPayload
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.events.ProjectUpdatedPayload
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemDeletedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ItemUpdatedPayload
import com.vaultflow.shared.events.NotTodaySnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.PlanBlockUpdatedPayload
import com.vaultflow.shared.events.PlanProposedPayload
import com.vaultflow.shared.events.ReminderCancelledPayload
import com.vaultflow.shared.events.ReminderFiredPayload
import com.vaultflow.shared.events.ReminderScheduledPayload
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.SyncAckedPayload
import com.vaultflow.shared.events.EpisodeRecordedPayload
import com.vaultflow.shared.events.FACT_STATUS_ACTIVE
import com.vaultflow.shared.events.FactAssertedPayload
import com.vaultflow.shared.events.FactReinforcedPayload
import com.vaultflow.shared.events.FactSupersededPayload
import com.vaultflow.shared.events.MEMORY_TARGET_FACT
import com.vaultflow.shared.events.MemoryArchiveSetPayload
import com.vaultflow.shared.events.SUMMARIZER_READER
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

class EventCodecTest {

    private val allSamples: List<EventPayload> = listOf(
        // Life areas + Coach (2026-12-25, synthetic)
        com.vaultflow.shared.events.MedicationAddedPayload(com.vaultflow.shared.events.MedicationSnapshot("Demo med", "5 mg", listOf("08:00", "21:00"), startDay = "2027-01-04", pillsOnHand = 30, pillsSetAt = 1L)),
        com.vaultflow.shared.events.MedicationRemovedPayload(com.vaultflow.shared.events.MedicationSnapshot("Demo med", times = listOf("08:00"), startDay = "2027-01-04")),
        com.vaultflow.shared.events.MedicationUpdatedPayload(mapOf("dose" to com.vaultflow.shared.events.FieldChange(JsonPrimitive("5 mg"), JsonPrimitive("10 mg")))),
        com.vaultflow.shared.events.MedicationStoppedPayload(mapOf("status" to com.vaultflow.shared.events.FieldChange(JsonPrimitive("active"), JsonPrimitive("stopped")))),
        com.vaultflow.shared.events.DoseTakenPayload("m-1", 1_798_000_000_000L, 1_798_000_100_000L),
        com.vaultflow.shared.events.DoseSkippedPayload("m-1", 1_798_000_000_000L, 1_798_000_100_000L),
        com.vaultflow.shared.events.WellbeingLimitSetPayload("social", null, 30),
        com.vaultflow.shared.events.CoachCardIssuedPayload("evening_review", "2027-01-04", "Today", "Fitness: 45 min", "info", null),
        com.vaultflow.shared.events.CoachCardDismissedPayload("coach:evening_review:2027-01-04"),
        com.vaultflow.shared.events.LifeLogAddedPayload(com.vaultflow.shared.events.LifeLogSnapshot("fitness", "gym", 45, 1_798_000_000_000L)),
        com.vaultflow.shared.events.LifeLogRemovedPayload(com.vaultflow.shared.events.LifeLogSnapshot("skill", "kotlin", 30, 1_798_000_000_000L)),
        // Skill map (2026-12-26, synthetic)
        com.vaultflow.shared.events.SkillCreatedPayload(com.vaultflow.shared.events.SkillSnapshot("Synthetic Kotlin", "work", 2, listOf("kotlin"))),
        com.vaultflow.shared.events.SkillDeletedPayload(com.vaultflow.shared.events.SkillSnapshot("Synthetic Kotlin", "work", 2, listOf("kotlin"))),
        com.vaultflow.shared.events.SkillUpdatedPayload(mapOf("level" to com.vaultflow.shared.events.FieldChange(JsonPrimitive(2), JsonPrimitive(3)))),
        com.vaultflow.shared.events.SkillPracticeLoggedPayload("s-1", 30, 1_798_000_000_000L),
        com.vaultflow.shared.events.SkillPracticeRemovedPayload("s-1", 30, 1_798_000_000_000L),
        com.vaultflow.shared.events.SkillTargetSetPayload(null, com.vaultflow.shared.events.SkillTargetProfile("Synthetic target", listOf(com.vaultflow.shared.events.SkillTargetEntry("Synthetic Kotlin", 4)))),
        com.vaultflow.shared.events.SkillPlanProposedPayload("2027-01-04", listOf(com.vaultflow.shared.events.SkillPlanBlock("Synthetic Kotlin", "2027-01-04", 1260, 30, "practice"))),
        com.vaultflow.shared.events.SkillPlanWithdrawnPayload("2027-01-04", listOf(com.vaultflow.shared.events.SkillPlanBlock("Synthetic Kotlin", "2027-01-04", 1260, 30, "practice"))),
        com.vaultflow.shared.events.SkillPlanStatusPayload("draft", "accepted"),
        com.vaultflow.shared.events.SkillSuggestionHiddenPayload("synthetic-skill", "Synthetic skill"),
        com.vaultflow.shared.events.SkillSuggestionRestoredPayload("synthetic-skill", "Synthetic skill"),
        // Owner rules (2026-12-26, synthetic)
        com.vaultflow.shared.events.RuleCreatedPayload(com.vaultflow.shared.events.RuleSpec("Synthetic walk", "time", atMin = 1110, action = "remind", text = "Walk")),
        com.vaultflow.shared.events.RuleDeletedPayload(com.vaultflow.shared.events.RuleSpec("Synthetic walk", "time", action = "remind", text = "Walk")),
        com.vaultflow.shared.events.RuleUpdatedPayload(
            com.vaultflow.shared.events.RuleSpec("Synthetic walk", "time", action = "remind", text = "Walk"),
            com.vaultflow.shared.events.RuleSpec("Synthetic walk", "task_overdue", threshold = 2, days = listOf(1, 2), fromMin = 540, toMin = 1080, action = "nudge", text = "Sweep", cooldownMin = 60, runsOn = "desk"),
        ),
        com.vaultflow.shared.events.RuleEnabledSetPayload(true, false),
        // Day review (night-day-review, synthetic numbers only)
        com.vaultflow.shared.events.DayReviewedPayload("2026-12-25", tasksPlanned = 8, tasksDone = 5, completionPct = 62, carried = listOf("synthetic-task")),
        // Wave 2: food + ideal-week templates
        com.vaultflow.shared.events.FoodLoggedPayload(com.vaultflow.shared.events.FoodLogSnapshot("lunch", "roti", 2.0, 200, 6.0, 1_798_000_000_000L)),
        com.vaultflow.shared.events.FoodRemovedPayload(com.vaultflow.shared.events.FoodLogSnapshot("", "water", 2.0, 0, 0.0, 1_798_000_000_000L)),
        com.vaultflow.shared.events.SlotTemplateAddedPayload(com.vaultflow.shared.events.SlotTemplateSnapshot("fitness", "Gym", listOf("MO", "WE", "FR"), 420, 480)),
        com.vaultflow.shared.events.SlotTemplateRemovedPayload(com.vaultflow.shared.events.SlotTemplateSnapshot("work", "Deep work", listOf("MO"), 570, 720)),
        // Takeout bridge (people)
        com.vaultflow.shared.events.PersonCreatedPayload(com.vaultflow.shared.events.PersonSnapshot("Synthetic Person", "family")),
        com.vaultflow.shared.events.PersonDeletedPayload(com.vaultflow.shared.events.PersonSnapshot("Synthetic Person")),
        // Health profile + companion
        com.vaultflow.shared.events.HealthProfileUpdatedPayload(mapOf("heightCm" to FieldChange(null, kotlinx.serialization.json.JsonPrimitive(172.0)))),
        com.vaultflow.shared.events.HealthRecordAddedPayload(com.vaultflow.shared.events.HealthRecordSnapshot("vital", "bp", 1_798_000_000_000L, 130.0, 85.0, 72.0)),
        com.vaultflow.shared.events.HealthRecordRemovedPayload(com.vaultflow.shared.events.HealthRecordSnapshot("condition", "diabetes", 1_798_000_000_000L, label = "Diabetes")),
        com.vaultflow.shared.events.HealthRecordUpdatedPayload(mapOf("label" to FieldChange(kotlinx.serialization.json.JsonPrimitive("a"), kotlinx.serialization.json.JsonPrimitive("b")))),
        // Slice 10
        com.vaultflow.shared.events.LedgerEntryRecordedPayload(1_798_000_000_000L, 25_000L, "debit", "Demo Shop", source = "upi.gpay", rawRef = "sig-1"),
        com.vaultflow.shared.events.LedgerCategorizedPayload(before = null, after = "Food"), // Money view
        com.vaultflow.shared.events.MoneySettingSetPayload(key = "budget:Food", before = null, after = "500000"), // Money view
        com.vaultflow.shared.events.AskRequestedPayload("ask-1", "what should I do now", 1_798_000_000_000L), // Ask relay
        com.vaultflow.shared.events.AskAnsweredPayload("ask-1", "Start the report.", "run-1", "completed", 1_798_000_001_000L), // Ask relay
        // Slice 9a
        com.vaultflow.shared.events.ClarifyRequestedPayload("item-1", "area", "Which area is this?", listOf("work", "home", "money")),
        com.vaultflow.shared.events.ClarifyResolvedPayload("item-1", "area", "work"),
        com.vaultflow.shared.events.ClarifyResolvedPayload("item-1", "kind", null),
        // Slice 9c
        com.vaultflow.shared.events.BrainVersionProposedPayload(
            component = "planner_prompt", key = "planner", scope = "*", parent = null, artifactHash = "ab12",
            artifact = """{"kind":"planner_prompt","instructions":"Be brief."}""", reason = "owner_edit", approval = "pending", stage = "candidate",
        ),
        com.vaultflow.shared.events.BrainVersionProposedPayload(
            component = "reflex_head", key = "kind", scope = "desk01", parent = "v-0", artifactHash = "cd34",
            artifact = "{}", reason = "baseline", approval = "not_required", stage = "active",
        ),
        com.vaultflow.shared.events.BrainStageChangedPayload("v-1", "candidate", "shadow", "gates_pass", """{"pass":true,"code":"gates_pass"}"""),
        com.vaultflow.shared.events.BrainStageChangedPayload("v-1", "canary", "rolled_back", "canary_degraded:rejection_rate", null),
        com.vaultflow.shared.events.BrainApprovalDecidedPayload("v-1", "approved"),
        // Slice 8d
        com.vaultflow.shared.events.PlanDraftProposedPayload(
            com.vaultflow.shared.events.PlanDraftSnapshot(
                "2026-12-25", "afternoon",
                listOf(PlanBlockSnapshot("plan:2026-12-25:it-1", "2026-12-25", 1_798_000_000_000L, 1_798_001_800_000L, "it-1", "task", reason = "score=0.4")),
                listOf("plan:2026-12-25:it-2"),
                listOf(NotTodaySnapshot("it-3", reason = "no_capacity")),
            ),
        ),
        com.vaultflow.shared.events.PlanDraftWithdrawnPayload(com.vaultflow.shared.events.PlanDraftSnapshot("2026-12-25", "day", emptyList())),
        com.vaultflow.shared.events.PlanDraftStatusPayload("draft", "accepted"),
        com.vaultflow.shared.events.ExternalRunRecordedPayload("run_script", "run_tests", 0, false, 1234L),
        ItemCreatedPayload(ItemSnapshot(kind = "task", title = "Alpha", body = "Body", priority = 2)),
        ItemDeletedPayload(ItemSnapshot(kind = "task", title = "Alpha", body = "Body", priority = 2)),
        ItemUpdatedPayload(mapOf("title" to FieldChange(JsonPrimitive("Old"), JsonPrimitive("New")))),
        ReminderScheduledPayload(ReminderSnapshot(itemId = "it-1", fireAt = 1_798_000_000_000L, rrule = "DAILY")),
        ReminderCancelledPayload(ReminderSnapshot(itemId = "it-1", fireAt = 1_798_000_000_000L)),
        CaptureReceivedPayload(raw = "buy milk kal 5 baje", source = "widget"),
        ReminderFiredPayload(reminderId = "rem-1", firedAt = 1_798_000_000_500L),
        ActionRejectedPayload(actionId = "act-1", reason = "policy_denied"),
        SyncAckedPayload(peerNode = "desk01", maxHlc = "001798000000000-00000-desk01", maxSeq = 7L),
        ActionQueuedPayload(runId = "run-1", planStep = "s2", tool = "archive_item", argsJson = "{}", diff = "archive", risk = "HIGH", expiresAt = 1_798_172_800_000L),
        ActionDecidedPayload(actionId = "act-1", status = "expired"),
        AgentRunRecordedPayload(skill = "general", skillVer = "1", model = "fake", inputHash = "abc", planJson = "{}", traceJson = "[]", outcome = "queued", latencyMs = 12L),
        PlanProposedPayload(
            day = "2026-12-25",
            trigger = "manual",
            blocks = listOf(PlanBlockSnapshot("plan:2026-12-25:it-1", "2026-12-25", 1_798_000_000_000L, 1_798_001_800_000L, "it-1", "task", "Alpha", "score=0.4")),
            supersededBlockIds = listOf("plan:2026-12-25:it-2"),
            notToday = listOf(NotTodaySnapshot("it-3", "Gamma", "no_capacity")),
        ),
        PlanBlockUpdatedPayload(mapOf("locked" to FieldChange(JsonPrimitive(false), JsonPrimitive(true)))),
        FixedEventCreatedPayload(FixedEventSnapshot("Standup", 1_798_000_000_000L, 1_798_000_900_000L)),
        FixedEventDeletedPayload(FixedEventSnapshot("Standup", 1_798_000_000_000L, 1_798_000_900_000L)),
        CheckinRecordedPayload(kind = "energy", value = 4, at = 1_798_000_000_000L),
        SignalRecordedPayload(
            source = SignalRecordedPayload.SOURCE_DESK_WORK_SENSOR,
            kind = SignalRecordedPayload.KIND_WORK_ACTIVITY,
            at = 1_798_000_200_000L,
            data = JsonObject(mapOf("app" to JsonPrimitive("code"), "titleHash" to JsonPrimitive("ab12"), "seconds" to JsonPrimitive(150))),
            ttlUntil = 1_799_209_800_000L,
        ),
        // Slice 5a
        GoalCreatedPayload(GoalSnapshot("Ship v1", area = "work", metric = "slices", target = "10", period = "Q1")),
        GoalDeletedPayload(GoalSnapshot("Ship v1")),
        GoalUpdatedPayload(mapOf("status" to FieldChange(JsonPrimitive("active"), JsonPrimitive("archived")))),
        com.vaultflow.shared.events.ProfileSetPayload(mapOf("wake_min" to FieldChange(null, JsonPrimitive(420)))), // Onboarding
        ProjectCreatedPayload(ProjectSnapshot("Planner", goalId = "g-1", area = "work", deadline = 1_798_000_000_000L)),
        ProjectDeletedPayload(ProjectSnapshot("Planner")),
        ProjectUpdatedPayload(mapOf("goalId" to FieldChange(null, JsonPrimitive("g-1")))),
        HabitCreatedPayload(HabitSnapshot("Read", schedule = "mon,wed,fri", target = "20 pages", durationMin = 20)),
        HabitDeletedPayload(HabitSnapshot("Read")),
        HabitUpdatedPayload(mapOf("durationMin" to FieldChange(JsonPrimitive(20L), JsonPrimitive(30L)))),
        HabitCheckinSetPayload(habitId = "h-1", day = "2026-12-25", before = false, after = true),
        PlanBlockProgressPayload(mapOf("status" to FieldChange(JsonPrimitive("planned"), JsonPrimitive("started")))),
        // Slice 9b memory
        EpisodeRecordedPayload("2026-12-25", "Planned the release", listOf("p-1", "t-1"), listOf("e-1", "e-2"), 0.6, "normal", SUMMARIZER_READER),
        FactAssertedPayload("user", "works_on", "VaultFlow", 0.7, listOf("ep:2026-12-25:a"), "normal", FACT_STATUS_ACTIVE, 1_798_000_000_000L),
        FactReinforcedPayload(0.5, 0.75, listOf("ep:2026-12-26:b"), 1_798_086_400_000L),
        FactSupersededPayload("fact:2"),
        MemoryArchiveSetPayload(MEMORY_TARGET_FACT, before = false, after = true, reason = MemoryArchiveSetPayload.REASON_USER),
    )

    @Test
    fun roundTripAllEventPayloadSubtypes() {
        for (payload in allSamples) {
            val encoded = EventCodec.encodePayload(payload)
            val decoded = EventCodec.decodePayload(encoded)
            assertEquals(payload, decoded, "Round-trip failed for ${payload::class.simpleName}")
            val jsonObj = EventCodec.decodePayloadObject(encoded)
            assertEquals(payload.typeName, jsonObj["type"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun everyPayloadSubtypeHasSerialNameAnnotationMatchingTypeName() {
        val sampleByClass = allSamples.associateBy { it::class.java }
        // Verify every direct/indirect sealed subtype of EventPayload has @SerialName.
        val concreteSubtypes = collectConcreteSubtypes(EventPayload::class.java)
        assertTrue(concreteSubtypes.isNotEmpty(), "Expected EventPayload subclasses")
        for (cls in concreteSubtypes) {
            val serialName = cls.getAnnotation(SerialName::class.java)
            assertNotNull(serialName, "EventPayload subtype ${cls.name} is missing @SerialName annotation")
            assertTrue(serialName.value.isNotBlank(), "@SerialName on ${cls.name} must not be blank")
            val sample = sampleByClass[cls]
            assertNotNull(sample, "EventCodecTest.allSamples is missing a sample for ${cls.name}")
            assertEquals(serialName.value, sample.typeName)
        }
    }

    private fun collectConcreteSubtypes(root: Class<*>): List<Class<*>> {
        val result = mutableListOf<Class<*>>()
        val queue = ArrayDeque<Class<*>>()
        queue.add(root)
        val visited = mutableSetOf<Class<*>>()
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue
            val permitted = current.permittedSubclasses
            if (permitted != null) {
                for (sub in permitted) {
                    queue.add(sub)
                }
            } else if (!current.isInterface) {
                result.add(current)
            }
        }
        return result
    }
}
