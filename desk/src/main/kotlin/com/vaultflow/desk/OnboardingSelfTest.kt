package com.vaultflow.desk

import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.events.GoalCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ProfileSetPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.onboarding.OnboardingAnswers
import com.vaultflow.shared.onboarding.OnboardingResult
import com.vaultflow.shared.onboarding.OnboardingService
import com.vaultflow.shared.onboarding.UserProfileReader
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.ui.onboarding.DeviceFactUi
import com.vaultflow.shared.ui.onboarding.OnboardingScreen
import com.vaultflow.shared.ui.onboarding.OnboardingStep
import com.vaultflow.shared.ui.onboarding.OnboardingUiState
import com.vaultflow.shared.ui.onboarding.PermissionRowUi
import com.vaultflow.shared.ui.theme.ThemeMode
import com.vaultflow.shared.ui.theme.VfTheme
import java.io.File
import kotlinx.coroutines.Dispatchers

/**
 * `--selftest --phase onboarding [--out <dir>]` (id 114, temp profile only): the 3-minute setup on the REAL file DB.
 * Setup answers (wake 07:00, sleep 23:00, evening peak, 2 goals) → one `profile.set` + 2 `goal.created` → today's
 * plan has no block before 07:00 and the deep task in the evening → re-run (wake 08:00) edits only that field →
 * undo both → the historic defaults again. Then renders every setup step (Desk + phone size) off-screen.
 * Prints `DESK_SELFTEST_ONBOARDING=PASS|FAIL` plus content-free numbers.
 */
internal suspend fun onboardingSelfTest(db: VaultFlowDatabase, nodeId: String, args: Array<String>): Int {
    val now = DayPlanService.istMinuteOfDayMs(System.currentTimeMillis(), 5 * 60)
    val clock = { now }
    val store = EventStore(db, node = nodeId, clockNowMs = clock, ioDispatcher = Dispatchers.IO)
    val day = istZoned(now).toLocalDate().toString()
    fun at(min: Int) = DayPlanService.istMinuteOfDayMs(now, min)
    store.append(
        listOf(
            Command.CreateItem(Id.uuidv7(now), ItemSnapshot("task", "onboarding selftest deep", energy = 5, estimateMin = 60), listOf(CapSource.USER)),
            Command.CreateItem(Id.uuidv7(now + 1), ItemSnapshot("task", "onboarding selftest light", energy = 2, estimateMin = 30), listOf(CapSource.USER)),
        ),
        Actor.USER,
    )
    val deepId = db.vaultFlowQueries.selectActiveItems().executeAsList().single { it.title == "onboarding selftest deep" }.id
    val reader = UserProfileReader(db)
    val svc = OnboardingService(db, store, clock)
    val plan = DayPlanService(db, store, clock, profileSource = { reader.dayProfile() })
    val checks = linkedMapOf<String, Boolean>()

    checks["fresh_not_onboarded"] = !svc.profile().onboarded
    val first = svc.complete(
        OnboardingAnswers(
            displayName = "Selftest",
            wakeMin = 7 * 60,
            sleepMin = 23 * 60,
            energyPeak = DayProfile.PEAK_EVENING,
            goals = OnboardingService.STARTER_GOALS.take(2),
        ),
    ) as? OnboardingResult.Saved
    val types = { store.readAllRawEvents().map { it.type } }
    checks["one_profile_event"] = types().count { it == ProfileSetPayload.TYPE_NAME } == 1
    checks["two_goals"] = types().count { it == GoalCreatedPayload.TYPE_NAME } == 2
    plan.planToday(DayPlanService.TRIGGER_MANUAL)
    var blocks = db.vaultFlowQueries.selectActivePlanBlocksForDay(day).executeAsList()
    checks["no_block_before_wake"] = blocks.isNotEmpty() && blocks.all { it.start_at >= at(7 * 60) && it.end_at <= at(23 * 60) }
    val deepHour = blocks.firstOrNull { it.item_id == deepId }?.let { istZoned(it.start_at).hour }
    checks["deep_in_evening"] = deepHour != null && deepHour >= 17

    val second = svc.complete(OnboardingAnswers.from(svc.profile()).copy(wakeMin = 8 * 60)) as? OnboardingResult.Saved
    val secondChanges = store.readAllRawEvents().lastOrNull { it.type == ProfileSetPayload.TYPE_NAME }
        ?.let { (com.vaultflow.shared.events.EventCodec.decodePayload(it.payloadBytes) as ProfileSetPayload).changes.keys }
    checks["rerun_edits_one_field"] = secondChanges == setOf("wake_min")
    plan.planToday(DayPlanService.TRIGGER_MANUAL)
    blocks = db.vaultFlowQueries.selectActivePlanBlocksForDay(day).executeAsList()
    checks["rerun_moves_plan"] = blocks.all { it.start_at >= at(8 * 60) }

    for (id in listOfNotNull(second?.profileEventId, first?.profileEventId)) store.append(listOf(Command.Undo(id)), Actor.USER)
    checks["undo_restores_defaults"] = reader.dayProfile() == DayProfile()

    val outIdx = args.indexOf("--out")
    val out = if (outIdx >= 0 && outIdx + 1 < args.size) File(args[outIdx + 1]).also { it.mkdirs() } else null
    var rendered = 0
    for (phone in listOf(false, true)) {
        for (step in OnboardingStep.entries.filter { it != OnboardingStep.HEALTH }) {
            val state = OnboardingUiState(
                loaded = true,
                visible = true,
                step = step,
                isPhone = phone,
                canPair = phone,
                draft = OnboardingAnswers(displayName = "Asha", goals = OnboardingService.STARTER_GOALS.take(2)),
                permissions = if (phone) listOf(PermissionRowUi("notifications", "Notifications", "Reminders.", true), PermissionRowUi("usage", "Usage access", "Screen time.", false)) else emptyList(),
                facts = if (phone) emptyList() else listOf(DeviceFactUi("Assistant model", "Ready", true), DeviceFactUi("Phone sync", "Off", false)),
            )
            val png = runCatching {
                if (phone) UiSelfTest.renderPng(UiSelfTest.PHONE_W * 2, UiSelfTest.PHONE_H * 2, 2f) { VfTheme(ThemeMode.DARK) { OnboardingScreen(state, null) } }
                else UiSelfTest.renderPng(UiSelfTest.WIDTH, UiSelfTest.HEIGHT) { VfTheme(ThemeMode.DARK) { OnboardingScreen(state, null) } }
            }.getOrNull()
            if (png != null && png.size > 1000) rendered++
            if (png != null && out != null) File(out, "onboarding-${if (phone) "phone" else "desk"}-${step.name.lowercase()}.png").writeBytes(png)
        }
    }
    checks["rendered_all_steps"] = rendered == 8

    val ok = checks.values.all { it }
    println("DESK_SELFTEST_ONBOARDING=${if (ok) "PASS" else "FAIL"} " + checks.entries.joinToString(" ") { "${it.key}=${it.value}" } + " deep_hour=$deepHour blocks=${blocks.size} rendered=$rendered")
    return if (ok) 0 else 1
}

/** Desk is JVM: IST wall time via java.time (kotlinx-datetime is not on the Desk classpath). */
private fun istZoned(epochMs: Long): java.time.ZonedDateTime =
    java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneId.of("Asia/Kolkata"))
