package com.vaultflow.desk

import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.health.HealthScreen
import com.vaultflow.shared.health.healthDestination
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.vaultflow.shared.brain.llm.BrainStatus
import com.vaultflow.shared.brain.llm.ModelStatus
import com.vaultflow.shared.brain.llm.ServerStatus
import com.vaultflow.shared.jobs.JobStatus
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.guide.GuideAction
import com.vaultflow.shared.guide.GuideButton
import com.vaultflow.shared.guide.GuideKind
import com.vaultflow.shared.guide.GuideService
import com.vaultflow.shared.guide.GuideTask
import com.vaultflow.shared.guide.GuideUiState
import com.vaultflow.shared.guide.OverloadIssue
import com.vaultflow.shared.guide.OverloadReport
import com.vaultflow.shared.guide.WorkLifeScoreView
import com.vaultflow.shared.night.NightRunView
import com.vaultflow.shared.night.NightStepView
import com.vaultflow.shared.night.PackEntry
import com.vaultflow.shared.night.PackEntryKind
import com.vaultflow.shared.ui.ApprovalCardUi
import com.vaultflow.shared.ui.AskResultUi
import com.vaultflow.shared.ui.AskRunUi
import com.vaultflow.shared.ui.AskStepUi
import com.vaultflow.shared.ui.AskUiState
import com.vaultflow.shared.ui.BackupUiModel
import com.vaultflow.shared.ui.ClarifyUiModel
import com.vaultflow.shared.ui.EpisodeUiModel
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.PHONE_DASH_ID
import com.vaultflow.shared.ui.PHONE_HUB_MORE_ID
import com.vaultflow.shared.ui.PHONE_LIFE_ID
import com.vaultflow.shared.ui.PhoneNav
import com.vaultflow.shared.ui.SKILLS_DESTINATION_ID
import com.vaultflow.desk.mcp.DESK_MCP_ID
import com.vaultflow.shared.ui.onboarding.OnboardingScreen
import com.vaultflow.shared.ui.onboarding.OnboardingStep
import com.vaultflow.shared.ui.onboarding.OnboardingUiState
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.kit.EmptyState
import kotlinx.coroutines.cancel
import com.vaultflow.shared.ui.FactUiModel
import com.vaultflow.shared.ui.FixedEventUiModel
import com.vaultflow.shared.ui.GoalUiModel
import com.vaultflow.shared.ui.GoalsUiState
import com.vaultflow.shared.ui.HabitUiModel
import com.vaultflow.shared.ui.ItemUiModel
import com.vaultflow.shared.ui.MorningPackUiModel
import com.vaultflow.shared.ui.NightUiState
import com.vaultflow.shared.ui.NotTodayUiModel
import com.vaultflow.shared.ui.PlanBlockUiModel
import com.vaultflow.shared.ui.PlanUiState
import com.vaultflow.shared.ui.ProjectUiModel
import com.vaultflow.shared.ui.VaultFlowApp
import com.vaultflow.shared.ui.VaultFlowTab
import com.vaultflow.shared.ui.VaultFlowUiState
import com.vaultflow.shared.ui.VaultResultUiModel
import com.vaultflow.shared.ui.VaultUiState
import com.vaultflow.shared.ui.theme.ThemeMode
import com.vaultflow.shared.ui.theme.VfTheme
import com.vaultflow.shared.ui.PlanDraftUi
import com.vaultflow.shared.ui.PlanDraftBlockUi
import com.vaultflow.shared.engines.DeskScript
import com.vaultflow.desk.sync.DESK_SYNC_ID
import com.vaultflow.desk.sync.DeskSyncSettings
import com.vaultflow.desk.sync.DeskSyncUiState
import com.vaultflow.desk.sync.LanInterface
import com.vaultflow.desk.sync.SyncActions
import com.vaultflow.desk.sync.SyncPeerRow
import com.vaultflow.desk.sync.SyncScreen
import com.vaultflow.desk.sync.syncDestination
import com.vaultflow.shared.sync.HeldSyncEntry
import com.vaultflow.shared.sync.PairedPeer
import com.vaultflow.shared.sync.PeerSyncState
import com.vaultflow.shared.sync.SyncSessionRecord
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import java.io.File
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image

/**
 * `--selftest --phase ui [--out <dir>] [--only <screen>]`: renders every Desk screen off-screen
 * (ImageComposeScene, 1280×800) with SYNTHETIC data in light and dark, asserts no crash and
 * non-empty content (enough distinct colours), and optionally writes PNGs. Opens no DB, no window.
 */
/** Selftest-only synthetic habit week (Mon = 0); day 4 (Friday) is today. */
internal fun synthWeek(scheduled: Set<Int>, done: Set<Int>): List<com.vaultflow.shared.store.HabitWeekDay> =
    (0 until 7).map { com.vaultflow.shared.store.HabitWeekDay(scheduled = it in scheduled, done = it in done, today = it == 4) }

internal object UiSelfTest {
    const val WIDTH = 1280
    const val HEIGHT = 800
    const val CMD_W = 680
    const val CMD_H = 400
    private const val MIN_COLOURS = 24

    /**
     * [guide] = Now with a synthetic GUIDE state (primary + alternatives + overload + close day + cards + message).
     * Phone only: [fontScale] = system font size (1.3 = large text); [banners] = three shell banners (collapse to one).
     */
    data class Shot(
        val name: String,
        val tab: VaultFlowTab,
        val extraId: String? = null,
        val commandBar: Boolean = false,
        val guide: Boolean = false,
        val fontScale: Float = 1f,
        val banners: Boolean = false,
        /** Desk only: render the full-screen setup at this step (synthetic answers, no controller). */
        val onboarding: OnboardingStep? = null,
        /** Window size override (Desk px / phone dp); null = the default 1280×800 or 412×915. */
        val w: Int? = null,
        val h: Int? = null,
        /** Ask with no conversation yet (example prompt chips). */
        val askEmpty: Boolean = false,
        /** Now with no tasks / plan / habits / goals / life data (every card's empty state). */
        val empty: Boolean = false,
        /** P0-1: open the full task editor on this synthetic item (Inbox without the approval / clarify cards above it). */
        val taskEditId: String? = null,
    )

    private fun forTaskEdit(shot: Shot, state: VaultFlowUiState): VaultFlowUiState =
        if (shot.taskEditId == null) state else state.copy(ask = state.ask.copy(approvals = emptyList()), vault = state.vault.copy(clarify = emptyList()))

    private val shots = listOf(
        Shot("now", VaultFlowTab.NOW),
        Shot("now-guide", VaultFlowTab.NOW, guide = true), // calm Now: one guide card, strip, "More for today"
        Shot("today", VaultFlowTab.TODAY, guide = true), // everything that left Now
        Shot("plan", VaultFlowTab.PLAN),
        Shot("inbox", VaultFlowTab.INBOX),
        Shot("task-edit", VaultFlowTab.INBOX, taskEditId = "i1", h = 940), // P0-1: full task editor (title, notes, date picker)
        Shot("ask", VaultFlowTab.ASK),
        Shot("ask-empty", VaultFlowTab.ASK, askEmpty = true),
        Shot("goals", VaultFlowTab.GOALS),
        Shot("vault", VaultFlowTab.VAULT),
        Shot("night", VaultFlowTab.NIGHT),
        Shot("health", VaultFlowTab.HEALTH),
        Shot("work", VaultFlowTab.NOW, extraId = DESK_WORK_ID),
        Shot("work-1024", VaultFlowTab.NOW, extraId = DESK_WORK_ID, w = 1024, h = 640), // work-plan-sync: narrow Desk
        Shot("work-1920", VaultFlowTab.NOW, extraId = DESK_WORK_ID, w = 1920, h = 1080),
        Shot("settings", VaultFlowTab.NOW, extraId = "settings"),
        Shot("scripts", VaultFlowTab.NOW, extraId = DESK_SCRIPTS_ID),
        Shot("sync", VaultFlowTab.NOW, extraId = DESK_SYNC_ID),
        Shot("dashboard", VaultFlowTab.NOW, extraId = DESK_DASH_ID),
        Shot("my-health", VaultFlowTab.NOW, extraId = HEALTH_DESTINATION_ID), // Health dashboard (Day) + profile
        Shot("my-health-week", VaultFlowTab.NOW, extraId = HEALTH_WEEK_ID), // Health dashboard, Week
        Shot("my-health-1920", VaultFlowTab.NOW, extraId = HEALTH_DESTINATION_ID, w = 1920, h = 1080),
        Shot("my-health-week-1920", VaultFlowTab.NOW, extraId = HEALTH_WEEK_ID, w = 1920, h = 1080),
        Shot("dashboard-1920", VaultFlowTab.NOW, extraId = DESK_DASH_ID, w = 1920, h = 1080),
        Shot("life-1920", VaultFlowTab.NOW, extraId = DESK_LIFE_ID, w = 1920, h = 1080),
        Shot("life-hub", VaultFlowTab.NOW, extraId = DESK_HUB_LIFE_ID), // short sidebar: Life hub
        Shot("more-hub", VaultFlowTab.NOW, extraId = DESK_HUB_MORE_ID), // short sidebar: More hub
        Shot("life", VaultFlowTab.NOW, extraId = DESK_LIFE_ID), // Life hub → Life (areas + coach; no DB here = its empty state)
        Shot("skills", VaultFlowTab.NOW, extraId = SKILLS_DESTINATION_ID), // Life hub → Skills (synthetic inputs, real engine)
        Shot("skills-empty", VaultFlowTab.NOW, extraId = SkillsUiPreview.EMPTY_ID), // fresh profile: how skills appear
        Shot("skills-1920", VaultFlowTab.NOW, extraId = SKILLS_DESTINATION_ID, w = 1920, h = 1080),
        Shot("skills-1024", VaultFlowTab.NOW, extraId = SKILLS_DESTINATION_ID, w = 1024, h = 640),
        Shot("mcp", VaultFlowTab.NOW, extraId = DESK_MCP_ID), // More hub → Local MCP
        // Owner rules + Activity log (2026-12-26): synthetic states, real formatter.
        Shot("rules", VaultFlowTab.NOW, extraId = DESK_RULES_ID),
        Shot("rules-builder", VaultFlowTab.NOW, extraId = RulesActivityPreview.RULES_BUILDER_ID),
        Shot("activity", VaultFlowTab.NOW, extraId = com.vaultflow.shared.ui.ACTIVITY_DESTINATION_ID),
        Shot("activity-1024", VaultFlowTab.NOW, extraId = com.vaultflow.shared.ui.ACTIVITY_DESTINATION_ID, w = 1024, h = 640),
        // P0-6 first-run setup: 4 steps, Desk size + phone size, English + Telugu + Hindi.
        Shot("onboarding-welcome", VaultFlowTab.NOW, onboarding = OnboardingStep.WELCOME),
        Shot("onboarding-day", VaultFlowTab.NOW, onboarding = OnboardingStep.DAY),
        Shot("onboarding-things", VaultFlowTab.NOW, onboarding = OnboardingStep.THINGS),
        Shot("onboarding-done", VaultFlowTab.NOW, onboarding = OnboardingStep.DONE),
        Shot("onboarding-welcome-te", VaultFlowTab.NOW, onboarding = OnboardingStep.WELCOME),
        Shot("onboarding-day-te", VaultFlowTab.NOW, onboarding = OnboardingStep.DAY),
        Shot("onboarding-things-hi", VaultFlowTab.NOW, onboarding = OnboardingStep.THINGS),
        Shot("onboarding-done-hi", VaultFlowTab.NOW, onboarding = OnboardingStep.DONE),
        Shot("onboarding-phone-welcome", VaultFlowTab.NOW, onboarding = OnboardingStep.WELCOME, w = PHONE_W, h = PHONE_H),
        Shot("onboarding-phone-day", VaultFlowTab.NOW, onboarding = OnboardingStep.DAY, w = PHONE_W, h = PHONE_H),
        Shot("onboarding-phone-things", VaultFlowTab.NOW, onboarding = OnboardingStep.THINGS, w = PHONE_W, h = PHONE_H),
        Shot("onboarding-phone-done", VaultFlowTab.NOW, onboarding = OnboardingStep.DONE, w = PHONE_W, h = PHONE_H),
        Shot("onboarding-phone-day-te", VaultFlowTab.NOW, onboarding = OnboardingStep.DAY, w = PHONE_W, h = PHONE_H),
        Shot("onboarding-phone-done-hi", VaultFlowTab.NOW, onboarding = OnboardingStep.DONE, w = PHONE_W, h = PHONE_H),
        Shot("commandbar", VaultFlowTab.NOW, commandBar = true),
        // Fits every screen (owner 2026-12-26): small laptop (icon rail), HD, 4K-class.
        Shot("now-1024", VaultFlowTab.NOW, w = 1024, h = 640),
        Shot("dashboard-1024", VaultFlowTab.NOW, extraId = DESK_DASH_ID, w = 1024, h = 640),
        Shot("now-1920", VaultFlowTab.NOW, w = 1920, h = 1080),
        // Declutter (owner 2026-12-26): the four main screens at HD too.
        Shot("inbox-1920", VaultFlowTab.INBOX, w = 1920, h = 1080),
        Shot("plan-1920", VaultFlowTab.PLAN, w = 1920, h = 1080),
        Shot("ask-1920", VaultFlowTab.ASK, w = 1920, h = 1080),
        Shot("dashboard-1920", VaultFlowTab.NOW, extraId = DESK_DASH_ID, w = 1920, h = 1080),
        Shot("now-2560", VaultFlowTab.NOW, w = 2560, h = 1440),
        // Home bento: the whole grid (tall window) and every card's empty state.
        Shot("now-full", VaultFlowTab.NOW, h = 1400),
        Shot("now-empty", VaultFlowTab.NOW, empty = true),
    )

    fun run(args: Array<String>): Int {
        val outIdx = args.indexOf("--out")
        val out = if (outIdx >= 0 && outIdx + 1 < args.size) File(args[outIdx + 1]).also { it.mkdirs() } else null
        val onlyIdx = args.indexOf("--only")
        val only = if (onlyIdx >= 0 && onlyIdx + 1 < args.size) args[onlyIdx + 1] else null
        val onlySet = only?.split(',')?.map { it.trim() }?.toSet() // "--only now,inbox,phone" = several
        var failures = 0
        val deskScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val mcpDir = java.nio.file.Files.createTempDirectory("vf-ui-mcp").toFile().also { it.deleteOnExit() }
        val deskExtras = previewExtras(deskScope, mcpDir)
        // --only takes one name, a prefix ending in *, or a comma list of those (e.g. "goals,life-hub,vault").
        fun picked(name: String): Boolean = onlySet == null || onlySet.any { o -> name == o || (o.endsWith("*") && name.startsWith(o.dropLast(1))) }
        for (shot in shots.filter { picked(it.name) }) {
            for (mode in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
                val label = "${shot.name}-${mode.name.lowercase()}"
                val result = runCatching {
                    val state = SyntheticUi.state(shot.tab, guide = shot.guide).let { if (shot.empty) SyntheticUi.empty(it) else it }
                        .let { if (shot.askEmpty) it.copy(ask = com.vaultflow.shared.ui.AskUiState(brain = it.ask.brain)) else it }
                        .let { forTaskEdit(shot, it) }
                    if (shot.commandBar) {
                        renderPng(CMD_W, CMD_H) {
                            VfTheme(mode) {
                                CommandBarContent("/pl", {}, "Hold the hotkey to talk", busy = false, focusRequester = null, onPick = {}, onSubmit = {})
                            }
                        }
                    } else if (shot.onboarding != null) {
                        val ob = SyntheticUi.onboarding(shot.onboarding, shot.name)
                        if (ob.isPhone) renderPng(PHONE_W * PHONE_SCALE, PHONE_H * PHONE_SCALE, PHONE_SCALE.toFloat()) { VfTheme(mode) { OnboardingScreen(ob, null) } }
                        else renderPng(WIDTH, HEIGHT) { VfTheme(mode) { OnboardingScreen(ob, null) } }
                    } else renderPng(shot.w ?: WIDTH, shot.h ?: HEIGHT) {
                        androidx.compose.runtime.CompositionLocalProvider(com.vaultflow.shared.ui.LocalTaskEditorOpenId provides shot.taskEditId) {
                        VaultFlowApp(
                            state = state,
                            onIntent = {},
                            themeMode = mode,
                            clockNowMs = { SyntheticUi.NOW_MS },
                            extraDestinations = deskExtras,
                            initialExtraId = shot.extraId,
                            sidebar = DeskNav.layout, // the live Desk sidebar (7 items + Settings)
                            todaySummary = SyntheticUi.todaySummary(state, shot.empty), // Now: home bento life numbers (WidgetSnapshot)
                        )
                        }
                    }
                }
                val png = result.getOrNull()
                val colours = png?.let(::distinctColours) ?: 0
                val ok = png != null && colours >= MIN_COLOURS
                if (!ok) failures++
                if (png != null && out != null) File(out, "$label.png").writeBytes(png)
                val err = result.exceptionOrNull()?.let { " error=${it::class.simpleName}: ${it.message}" } ?: ""
                println("UI_SELFTEST $label=${if (ok) "PASS" else "FAIL"} colours=$colours$err")
            }
        }
        // Phone-size renders of the SAME shared UI with the phone's 5-place layout (PhoneNav), 412×915 dp at 2×.
        val phoneOut = out?.let { File(it.parentFile, "phone").also { d -> d.mkdirs() } }
        failures += vaultGateShots(only, out, phoneOut) // laptop-bugfixes: "Opening your data…" / "Couldn't open your data · Retry"
        failures += phoneLayoutChecks()
        val previewScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val phoneExtras = phoneExtras(previewScope)
        for (shot in phoneShots.filter { onlySet == null || "phone" in onlySet || picked(it.name) }) {
            for (mode in listOf(ThemeMode.DARK, ThemeMode.LIGHT)) {
                if (mode == ThemeMode.LIGHT && shot.name !in PHONE_LIGHT) continue
                val label = "${shot.name}-${mode.name.lowercase()}"
                val result = runCatching {
                    val base = SyntheticUi.state(shot.tab, guide = shot.guide)
                    // The phone runs Guardian (System) but not Night Mind.
                    val phone = base.copy(night = base.night.copy(available = false), guardian = base.guardian.copy(incidents = emptyList(), probesWired = false))
                    val state = forTaskEdit(shot, SyntheticUi.lang(shot.name, if (shot.banners) SyntheticUi.withBanners(phone) else phone)).let { if (shot.empty) SyntheticUi.empty(it) else it }
                    renderPng((shot.w ?: PHONE_W) * PHONE_SCALE, (shot.h ?: PHONE_H) * PHONE_SCALE, PHONE_SCALE.toFloat(), shot.fontScale) {
                        androidx.compose.runtime.CompositionLocalProvider(com.vaultflow.shared.ui.LocalTaskEditorOpenId provides shot.taskEditId) {
                            VaultFlowApp(
                                state = state, onIntent = {}, themeMode = mode, clockNowMs = { SyntheticUi.NOW_MS }, initialExtraId = shot.extraId,
                                extraDestinations = phoneExtras, bottomNav = PhoneNav.layout,
                                todaySummary = SyntheticUi.todaySummary(state, shot.empty, phone = true),
                            )
                        }
                    }
                }
                val png = result.getOrNull()
                val colours = png?.let(::distinctColours) ?: 0
                val ok = png != null && colours >= MIN_COLOURS
                if (!ok) failures++
                if (png != null && phoneOut != null) File(phoneOut, "$label.png").writeBytes(png)
                val err = result.exceptionOrNull()?.let { " error=${it::class.simpleName}: ${it.message}" } ?: ""
                println("UI_SELFTEST phone-$label=${if (ok) "PASS" else "FAIL"} colours=$colours$err")
            }
        }
        previewScope.cancel()
        // Telugu / Devanagari rendering on Desk (system font fallback, e.g. Nirmala UI on Windows).
        for (lang in listOf("lang-te", "lang-hi").filter { picked(it) }) {
            val result = runCatching {
                val state = SyntheticUi.lang(lang, SyntheticUi.state(VaultFlowTab.NOW))
                renderPng(WIDTH, HEIGHT) {
                    VaultFlowApp(state = state, onIntent = {}, themeMode = ThemeMode.DARK, clockNowMs = { SyntheticUi.NOW_MS }, extraDestinations = deskExtras, sidebar = DeskNav.layout, todaySummary = SyntheticUi.todaySummary(state))
                }
            }
            val png = result.getOrNull()
            // The chrome the render used is in the target script (Telugu U+0C00–U+0C7F, Devanagari U+0900–U+097F).
            val script = if (lang == "lang-te") 0x0C00..0x0C7F else 0x0900..0x097F
            val chrome = UiLangCheck.navLabels(UiLang.fromCode(lang.removePrefix("lang-")))
            val scriptOk = chrome.all { label -> label.any { it.code in script } }
            println("UI_SELFTEST $lang-chrome=${if (scriptOk) "PASS" else "FAIL"} labels=${chrome.size}")
            if (!scriptOk) failures++
            val ok = png != null && distinctColours(png) >= MIN_COLOURS
            if (!ok) failures++
            if (png != null && out != null) File(out, "$lang-dark.png").writeBytes(png)
            println("UI_SELFTEST $lang=${if (ok) "PASS" else "FAIL"}")
        }
        deskScope.cancel()
        println("DESK_SELFTEST_UI=${if (failures == 0) "PASS" else "FAIL"} failures=$failures" + (out?.let { " out=${it.absolutePath}" } ?: ""))
        return if (failures == 0) 0 else 1
    }

    /** Desk extras with synthetic content (the live app wires the real controller in [DeskApp]). */
    private fun previewExtras(scope: kotlinx.coroutines.CoroutineScope, mcpDir: File): List<ExtraDestination> = previewScreens(scope, mcpDir).let { it + DeskNav.hubs(it.map { d -> d.nav.id }.toSet() + DeskNav.alwaysPresent) { com.vaultflow.shared.ui.LifeBentoView(LifeUiPreview.bento(), workId = DESK_WORK_ID) } }

    private fun previewScreens(scope: kotlinx.coroutines.CoroutineScope, mcpDir: File): List<ExtraDestination> = listOf(
        workDestination { WorkScreen(SyntheticWork.state(SyntheticUi.NOW_MS), SyntheticUi.NOW_MS, onMute = {}, onUnmute = {}, onReload = {}, initialOpenKey = SyntheticWork.openKey(SyntheticUi.NOW_MS)) },
        scriptsDestination {
            ScriptsScreen(
                scripts = listOf(
                    DeskScript(id = "build_site", kind = DeskScript.KIND_SCRIPT, command = listOf("C:\\tools\\build.cmd", "--release"), workingDir = "C:\\Dev\\site", timeoutSec = 120),
                    DeskScript(id = "lifeos", kind = DeskScript.KIND_WORKSPACE, command = listOf("C:\\Tools\\editor.exe", "."), workingDir = "C:\\Dev\\lifeos", timeoutSec = 30),
                ),
                errors = emptyList(),
                onSave = { true },
            )
        },
        syncDestination { SyncScreen(syntheticSync(), SyntheticUi.NOW_MS, SyncActions()) },
        LifeUiPreview.destination(LifeUiPreview.DESK_DASH_ID, "Desk"),
        healthPreview(),
        healthWeekPreview(),
        // Life renders a synthetic model; Skills = the real engine over synthetic inputs (+ its empty state).
        LifeUiPreview.lifeDestination(DESK_LIFE_ID, "Desk"),
    ) + SkillsUiPreview.destinations(SyntheticUi.NOW_MS) + listOf(
        com.vaultflow.desk.mcp.mcpDestination { com.vaultflow.desk.mcp.McpPanel(mcpDir) },
        RulesActivityPreview.rules(DESK_RULES_ID, DESK_AFFINITY),
        RulesActivityPreview.rules(RulesActivityPreview.RULES_BUILDER_ID, DESK_AFFINITY, builder = true),
        RulesActivityPreview.activity(DESK_AFFINITY),
    )

    private val healthState by lazy { SyntheticHealth.state(SyntheticUi.NOW_MS) }

    private fun healthPreview(): ExtraDestination = healthDestination { HealthScreen(healthState, onAction = {}) }

    private const val HEALTH_SLEEP_ALLOW_ID = "my-health-sleep-allow"

    /** Health screen on a phone without usage access yet (sleep card asks for it). */
    private fun healthSleepAllowPreview(): ExtraDestination = healthDestination { HealthScreen(SyntheticHealth.needsAccess(healthState), onAction = {}) }
        .let { it.copy(nav = it.nav.copy(id = HEALTH_SLEEP_ALLOW_ID)) }

    private const val HEALTH_WEEK_ID = "my-health-week"

    /** Same screen opened on Week (selftest-only destination id). */
    private fun healthWeekPreview(): ExtraDestination = healthDestination { HealthScreen(healthState, onAction = {}, initialPeriod = com.vaultflow.shared.ui.kit.Period.WEEK) }
        .let { it.copy(nav = it.nav.copy(id = HEALTH_WEEK_ID)) }

    private fun syntheticSync(): DeskSyncUiState {
        val now = SyntheticUi.NOW_MS
        val last = SyncSessionRecord(peer = "node-phone-01", reason = "debounce", startedAtMs = now - 6 * 60_000L, durationMs = 840, rounds = 2, sent = 14, received = 9, heldByUs = 0, heldByPeer = 0, ok = true, error = null)
        return DeskSyncUiState(
            ready = true,
            nodeId = "node-desk-7f3a",
            settings = DeskSyncSettings(enabled = true, bindAddress = "192.168.1.20", port = DeskSyncSettings.DEFAULT_PORT),
            interfaces = listOf(LanInterface("wlan0", "Wi-Fi", "192.168.1.20"), LanInterface("eth0", "Ethernet", "192.168.1.31")),
            listening = "192.168.1.20:${DeskSyncSettings.DEFAULT_PORT}",
            tailnet = "100.101.102.103:${DeskSyncSettings.DEFAULT_PORT}",
            listenerStatus = "listening on 192.168.1.20:${DeskSyncSettings.DEFAULT_PORT} and Tailscale 100.101.102.103:${DeskSyncSettings.DEFAULT_PORT}",
            peers = listOf(
                SyncPeerRow(
                    PairedPeer(node = "node-phone-01", pubkeyHex = "00", lanHint = "", lastAckSeq = 1284, lastAckHlc = null, lastSeenMs = now - 6 * 60_000L, pairedAtMs = now - 3 * 86_400_000L),
                    PeerSyncState(node = "node-phone-01", lastOkAtMs = now - 6 * 60_000L, last = last),
                ),
            ),
            held = listOf(HeldSyncEntry(kind = "sync_conflict", scope = "item 01J…a4", messageCode = "same_field_60s", createdAtMs = now - 40 * 60_000L)),
        )
    }

    const val PHONE_W = 412
    const val PHONE_H = 915
    const val PHONE_SCALE = 2
    private val PHONE_LIGHT = setOf("now", "now-360", "now-full", "plan", "inbox", "task-edit", "ask", "life-week", "more", "life-skills", "life-skills-empty", "work", "goals", "life-areas", "vault", "settings", "my-health", "night", "rules", "rules-builder", "activity")
    private val phoneShots = listOf(
        Shot("now", VaultFlowTab.NOW),
        Shot("now-guide", VaultFlowTab.NOW, guide = true), // Guide card: Start + 2 secondary + "⋯"
        Shot("plan", VaultFlowTab.PLAN), // Plan · Day plan
        Shot("goals", VaultFlowTab.GOALS), // Plan · Goals & habits
        Shot("inbox", VaultFlowTab.INBOX), // one queue: approval + clarify question + captures
        Shot("task-edit", VaultFlowTab.INBOX, taskEditId = "i1"), // P0-1: the same editor, stacked for a phone
        Shot("life-areas", VaultFlowTab.NOW, extraId = PHONE_LIFE_ID), // Life · Areas
        Shot("life-week", VaultFlowTab.NOW, extraId = PHONE_DASH_ID), // Life · 7 days (Dashboard)
        Shot("my-health", VaultFlowTab.NOW, extraId = HEALTH_DESTINATION_ID), // Life · Health
        Shot("life-skills", VaultFlowTab.NOW, extraId = SKILLS_DESTINATION_ID), // Life · Skills (real engine, synthetic inputs)
        Shot("life-skills-empty", VaultFlowTab.NOW, extraId = SkillsUiPreview.EMPTY_ID), // Life · Skills on a fresh profile
        Shot("life-skills-320-font13", VaultFlowTab.NOW, extraId = SKILLS_DESTINATION_ID, fontScale = 1.3f, w = 320, h = 720),
        Shot("my-health-sleep-allow", VaultFlowTab.NOW, extraId = HEALTH_SLEEP_ALLOW_ID), // Life · Health, sleep card asks for usage access
        Shot("my-health-320-font13", VaultFlowTab.NOW, extraId = HEALTH_DESTINATION_ID, fontScale = 1.3f, w = 320, h = 720), // sleep card at its smallest
        Shot("more", VaultFlowTab.NOW, extraId = PHONE_HUB_MORE_ID), // More: Today · Search vault · Ask · Settings · System
        Shot("work", VaultFlowTab.NOW, extraId = com.vaultflow.shared.ui.WORK_SYNC_PHONE_ID), // More → Work (laptop vs plan, via sync)
        Shot("today", VaultFlowTab.TODAY, guide = true), // More → Today
        Shot("vault", VaultFlowTab.VAULT), // More → Search vault (clarify questions moved to Inbox)
        Shot("ask", VaultFlowTab.ASK), // More → Ask (approvals link to Inbox)
        Shot("settings", VaultFlowTab.NOW, extraId = "settings"), // More → Settings
        Shot("system", VaultFlowTab.HEALTH, banners = true), // More → System (shows every banner)
        Shot("night", VaultFlowTab.NIGHT), // More → Night: day review + today's draft (night-day-review)
        Shot("night-320-font13", VaultFlowTab.NIGHT, fontScale = 1.3f, w = 320, h = 720),
        Shot("banners", VaultFlowTab.NOW, banners = true), // one banner (most severe) + "+2 more"
        Shot("now-font13", VaultFlowTab.NOW, guide = true, fontScale = 1.3f),
        Shot("inbox-font13", VaultFlowTab.INBOX, fontScale = 1.3f),
        Shot("life-font13", VaultFlowTab.NOW, extraId = PHONE_DASH_ID, fontScale = 1.3f),
        Shot("plan-font13", VaultFlowTab.PLAN, fontScale = 1.3f),
        Shot("lang-te", VaultFlowTab.NOW),
        Shot("lang-hi", VaultFlowTab.NOW),
        Shot("lang-te-settings", VaultFlowTab.NOW, extraId = "settings"), // Settings → Language row in Telugu
        // Phone widths 320 / 360 / 480 dp (412 is the default) and 320 dp at font scale 1.3.
        Shot("now-320", VaultFlowTab.NOW, guide = true, w = 320, h = 720),
        Shot("now-360", VaultFlowTab.NOW, guide = true, w = 360, h = 800),
        Shot("now-480", VaultFlowTab.NOW, guide = true, w = 480, h = 960),
        Shot("life-week-320", VaultFlowTab.NOW, extraId = PHONE_DASH_ID, w = 320, h = 720),
        Shot("plan-320-font13", VaultFlowTab.PLAN, fontScale = 1.3f, w = 320, h = 720),
        Shot("inbox-320-font13", VaultFlowTab.INBOX, fontScale = 1.3f, w = 320, h = 720),
        // Home bento: the whole grid, 320 dp at font 1.3, and every card's empty state.
        Shot("now-full", VaultFlowTab.NOW, h = 2200),
        Shot("now-320-font13-full", VaultFlowTab.NOW, fontScale = 1.3f, w = 320, h = 2600),
        Shot("now-empty", VaultFlowTab.NOW, empty = true, h = 1600),
        // Owner rules + Activity log (2026-12-26): More → Rules / Activity.
        Shot("rules", VaultFlowTab.NOW, extraId = com.vaultflow.shared.ui.RULES_DESTINATION_ID),
        Shot("rules-builder", VaultFlowTab.NOW, extraId = RulesActivityPreview.RULES_BUILDER_ID),
        Shot("activity", VaultFlowTab.NOW, extraId = com.vaultflow.shared.ui.ACTIVITY_DESTINATION_ID),
        Shot("activity-320-font13", VaultFlowTab.NOW, extraId = com.vaultflow.shared.ui.ACTIVITY_DESTINATION_ID, fontScale = 1.3f, w = 320, h = 720),
        Shot("lang-te-rules", VaultFlowTab.NOW, extraId = com.vaultflow.shared.ui.RULES_DESTINATION_ID),
    )

    /** Pure phone layout checks: 5 places, every old destination reachable within 2 taps, nothing in two places. */
    private fun phoneLayoutChecks(): Int {
        val l = PhoneNav.layout
        val ids = listOf(PHONE_LIFE_ID, PHONE_DASH_ID, HEALTH_DESTINATION_ID, SKILLS_DESTINATION_ID, "settings") + VaultFlowTab.entries.map { it.name }
        val reachable = ids.all { id -> id in l.bottom || l.parentOf[id] in l.bottom }
        val ok = l.bottom.size == 5 && reachable
        println("UI_SELFTEST phone-nav=${if (ok) "PASS" else "FAIL"} places=${l.bottom.joinToString(",")} reachable=$reachable")
        return if (ok) 0 else 1
    }

    /** Phone extras: the Life tabs (synthetic Dashboard + Health; Areas / Skills with no DB). */
    private fun phoneExtras(scope: kotlinx.coroutines.CoroutineScope): List<ExtraDestination> {
        return listOf(
            LifeUiPreview.destination(PHONE_DASH_ID, null),
            LifeUiPreview.lifeDestination(PHONE_LIFE_ID, null),
            healthPreview(),
            // work-plan-sync: More → Work with synthetic synced laptop data.
            ExtraDestination(NavItem(com.vaultflow.shared.ui.WORK_SYNC_PHONE_ID, "Work", com.vaultflow.shared.ui.theme.VfIcons.Activity), "Work", "Laptop time next to today's plan") {
                com.vaultflow.shared.ui.WorkSyncScreen(SyntheticWork.alignment(SyntheticUi.NOW_MS), SyntheticUi.NOW_MS, onLabel = { _, _, _ -> })
            },
            healthSleepAllowPreview(),
            RulesActivityPreview.rules(com.vaultflow.shared.ui.RULES_DESTINATION_ID, com.vaultflow.shared.rules.RuleDevices.PHONE, group = null),
            RulesActivityPreview.rules(RulesActivityPreview.RULES_BUILDER_ID, com.vaultflow.shared.rules.RuleDevices.PHONE, builder = true, group = null),
            RulesActivityPreview.activity(com.vaultflow.shared.rules.RuleDevices.PHONE, group = null),
        ) + SkillsUiPreview.destinations(SyntheticUi.NOW_MS, group = null)
    }

    /** Renders [content] for ~1 s of frames (animations settle) and returns PNG bytes. */
    /** The vault gate through the real VaultFlowApp (Desk + phone, dark + light): `--only vault-*`. */
    private fun vaultGateShots(only: String?, out: File?, phoneOut: File?): Int {
        var failures = 0
        val base = SyntheticUi.state(VaultFlowTab.NOW)
        val gates = listOf(
            "vault-failed" to base.copy(dbReady = false, vaultError = "IllegalStateException"),
            "vault-opening" to base.copy(dbReady = false, vaultOpening = true),
        )
        for ((name, state) in gates) for (phone in listOf(false, true)) for (mode in listOf(ThemeMode.DARK, ThemeMode.LIGHT)) {
            val shotName = if (phone) "phone-$name" else name
            if (only != null && only != shotName && !(only.endsWith("*") && (shotName.startsWith(only.dropLast(1)) || name.startsWith(only.dropLast(1))))) continue
            val label = "$shotName-${mode.name.lowercase()}"
            val result = runCatching {
                if (phone) renderPng(PHONE_W * PHONE_SCALE, PHONE_H * PHONE_SCALE, PHONE_SCALE.toFloat()) {
                    VaultFlowApp(state = state, onIntent = {}, themeMode = mode, clockNowMs = { SyntheticUi.NOW_MS }, bottomNav = PhoneNav.layout)
                } else renderPng(WIDTH, HEIGHT) {
                    VaultFlowApp(state = state, onIntent = {}, themeMode = mode, clockNowMs = { SyntheticUi.NOW_MS }, sidebar = DeskNav.layout)
                }
            }
            val png = result.getOrNull()
            val ok = png != null && distinctColours(png) >= 2
            if (!ok) failures++
            val dir = if (phone) phoneOut else out
            if (png != null && dir != null) File(dir, "$label.png").writeBytes(png)
            println("UI_SELFTEST $label=${if (ok) "PASS" else "FAIL"}${result.exceptionOrNull()?.let { " error=${it::class.simpleName}" } ?: ""}")
        }
        return failures
    }

    fun renderPng(width: Int, height: Int, density: Float = 1f, fontScale: Float = 1f, content: @Composable () -> Unit): ByteArray {
        val scene = ImageComposeScene(width, height, Density(density, fontScale), content = content)
        try {
            var image: Image = scene.render(0L)
            for (frame in 1..30) image = scene.render(frame * 33_000_000L)
            return checkNotNull(image.encodeToData(EncodedImageFormat.PNG)).bytes
        } finally {
            scene.close()
        }
    }

    private fun distinctColours(png: ByteArray): Int {
        val img = javax.imageio.ImageIO.read(png.inputStream()) ?: return 0
        val seen = HashSet<Int>()
        for (y in 0 until img.height step 7) for (x in 0 until img.width step 7) seen += img.getRGB(x, y)
        return seen.size
    }
}

/** Synthetic, obviously fake data for screenshots and the UI self-test. */
internal object SyntheticUi {
    fun at(h: Int, m: Int, day: Int = 25): Long = java.time.ZonedDateTime.of(2026, 12, day, h, m, 0, 0, java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
    val NOW_MS: Long = at(14, 10)

    /** Synthetic life read models for the Desk Today strip (one dose due, water 5/8, 2h 05m focus). */
    private val life = com.vaultflow.shared.ui.widget.WidgetLife(
        waterGlasses = 5, waterTarget = 8, steps = 6_400, focusMin = 125, stepGoal = 8_000,
        doses = listOf(
            com.vaultflow.shared.ui.widget.WidgetDose("med1", at(8, 0), marked = true),
            com.vaultflow.shared.ui.widget.WidgetDose("med1", at(14, 30), marked = false),
            com.vaultflow.shared.ui.widget.WidgetDose("med1", at(21, 0), marked = false),
        ),
    )

    fun todaySummary(state: VaultFlowUiState, empty: Boolean = false, phone: Boolean = false) =
        com.vaultflow.shared.ui.widget.WidgetSnapshotBuilder.build(state, if (empty) null else if (phone) life.copy(focusMin = 0) else life, NOW_MS)

    /** Home empty states: nothing captured, planned, tracked or set up yet. */
    fun empty(s: VaultFlowUiState): VaultFlowUiState = s.copy(
        nowItems = emptyList(), inboxItems = emptyList(), nowMoreCount = 0, morningPack = null,
        plan = PlanUiState(day = "2026-12-25", dayStartMs = at(6, 30), dayEndMs = at(22, 30)),
        goals = GoalsUiState(),
    )
    private val user = listOf(CapSource.USER)

    private val projects = listOf(
        ProjectUiModel("p1", "Beta launch", "g1", "work", false, at(23, 59, 31), 4, doneTasks = 6),
        ProjectUiModel("p2", "Kitchen renovation", "g2", "home", false, null, 2),
        ProjectUiModel("p3", "Half marathon block", "g3", "health", false, null, 0, doneTasks = 9),
    )

    private fun item(
        id: String,
        title: String,
        due: Long? = null,
        kind: String = "task",
        priority: Int = 0,
        est: Int? = null,
        energy: Int? = null,
        project: String? = null,
        area: String? = null,
        done: Boolean = false,
        reminder: Boolean = false,
        body: String = "",
        caps: List<CapSource> = user,
    ) = ItemUiModel(
        id, kind, title, body, due, NOW_MS, caps,
        hasReminder = reminder, status = if (done) "done" else "open", priority = priority, energy = energy,
        estimateMin = est, projectId = project, area = area,
    )

    private val nowItems = listOf(
        item("i1", "Write onboarding copy for the Saathi beta", at(17, 0), priority = 3, est = 90, energy = 4, project = "p1", area = "work", body = "Three screens: welcome, privacy promise, first capture."),
        item("i2", "Send invoice to Studio North", at(16, 0), priority = 2, est = 15, project = "p1", area = "work", reminder = true),
        item("i3", "Pay electricity bill", at(11, 0), priority = 2, est = 10, area = "home"),
        item("i4", "Book physio appointment", at(10, 0, 26), area = "health", est = 10),
        item("i5", "Buy groceries for the week", area = "home", est = 40),
        item("i6", "Morning run 5 km", done = true, area = "health"),
    )

    private val inboxItems = nowItems + listOf(
        item("i7", "Idea: weekly review template", kind = "note", body = "Wins, misses, next week's top three."),
        item("i8", "Renew passport", at(23, 59, 30), est = 60, area = "personal"),
        item("i9", "Courier pickup window 3–5 pm", kind = "reminder", caps = listOf(CapSource("NOTIF:courier"))),
    )

    private val plan = PlanUiState(
        day = "2026-12-25",
        dayStartMs = at(6, 30),
        dayEndMs = at(22, 30),
        hasPlan = true,
        latestEnergy = 3,
        blocks = listOf(
            PlanBlockUiModel("b1", null, "Morning run", at(7, 0), at(7, 45), false, kind = "habit", status = "done"),
            PlanBlockUiModel("b2", "i10", "Inbox triage", at(9, 0), at(9, 30), false, status = "done"),
            PlanBlockUiModel("b3", "i11", "Refactor sync tests", at(11, 0), at(12, 30), false, status = "done"),
            PlanBlockUiModel("b4", "i1", "Write onboarding copy for the Saathi beta", at(13, 45), at(15, 15), true, status = "started"),
            PlanBlockUiModel("b5", "i3", "Pay electricity bill", at(15, 30), at(15, 45), false, overdue = true),
            PlanBlockUiModel("b6", "i2", "Send invoice to Studio North", at(16, 0), at(16, 30), false, skips = 1),
            PlanBlockUiModel("b7", null, "Read 20 pages", at(18, 0), at(18, 30), false, kind = "habit"),
            PlanBlockUiModel("b8", "i5", "Buy groceries for the week", at(19, 0), at(19, 45), false),
        ),
        fixedEvents = listOf(
            FixedEventUiModel("f1", "Design review", at(10, 0), at(11, 0)),
            FixedEventUiModel("f2", "Lunch with Asha", at(13, 0), at(13, 45)),
        ),
        notToday = listOf(
            NotTodayUiModel("i8", "Renew passport", "no_capacity"),
            NotTodayUiModel("i12", "Plan Goa trip", "energy_mismatch"),
        ),
        drafts = listOf(
            PlanDraftUi(
                id = "d1", day = "2026-12-26", scope = "tomorrow",
                blocks = listOf(
                    PlanDraftBlockUi("Deep work: beta launch checklist", "task", at(9, 30, 26), at(11, 0, 26)),
                    PlanDraftBlockUi("Read 20 pages", "habit", at(18, 0, 26), at(18, 30, 26)),
                ),
                supersededCount = 1, notTodayCount = 0,
            ),
        ),
    )

    private val ask = AskUiState(
        last = AskResultUi(
            runId = "r3",
            outcome = "committed",
            reply = "Done. I added \"Call the bank about the card limit\" for tomorrow at 17:00 with a reminder 15 minutes before. Moving Friday's review needs your OK below.",
            failure = null,
            latencyMs = 1840,
            steps = listOf(
                AskStepUi("s1", "create_item", "auto-committed", "LOW", listOf("USER"), "", "title=text(31), due=time"),
                AskStepUi("s2", "create_reminder", "auto-committed", "LOW", listOf("USER"), "", "item=ref(s1.id), at=time"),
                AskStepUi("s3", "reschedule", "queued for approval", "MEDIUM", listOf("USER"), "mutate needs approval", "item=ref, at=time"),
            ),
            canUndo = true,
            question = "Remind me tomorrow 5pm to call the bank about the card limit, and move Friday's review to Monday",
        ),
        approvals = listOf(
            ApprovalCardUi(
                actionId = "a1", runId = "r3", planStep = "s3", tool = "reschedule", risk = "MEDIUM", sources = listOf("USER"),
                why = "you asked to move the review",
                before = listOf("scheduled_at: Fri 26 Dec 10:00"),
                after = listOf("scheduled_at: Mon 29 Dec 11:30"),
                args = mapOf("at" to "2026-12-29 11:30"), previewError = null, expiresAt = at(14, 10, 27),
            ),
        ),
        history = listOf(
            AskRunUi(
                "r2", at(11, 20), "committed", "qwen3-8b-q4", 2210, listOf(AskStepUi("s1", "create_item", "auto-committed", "LOW", listOf("USER"), "")), canUndo = true,
                question = "Add buy milk on the way home", reply = "Added \"Buy milk\" for this evening.",
            ),
            AskRunUi(
                "r1", at(9, 5), "read", "qwen3-8b-q4", 960, listOf(AskStepUi("s1", "list_day", "read", "READ", listOf("USER"), "")), canUndo = false,
                question = "What's left today?", reply = "Three things: the beta checklist, a 30-minute run and the weekly review.",
            ),
            // A self-update / MCP run without the owner's words never shows in the thread.
            AskRunUi("r0", at(8, 0), "committed", "qwen3-8b-q4", 500, emptyList(), canUndo = false),
        ),
        brain = BrainStatus(modelId = "qwen3-8b-q4_k_m", model = ModelStatus.VERIFIED, server = ServerStatus.READY, lastLatencyMs = 1840, lastTokensPerSecond = 41.7),
    )

    private val goals = GoalsUiState(
        // Progress comes from the REAL engine over 14 synthetic days (sleep / focus / tasks), as the live app does.
        goals = listOf(
            synthGoal("g4", "Sleep 7 hours", "health", "", "", "", 0, 0),
            synthGoal("g1", "Ship the Saathi beta", "work", "beta users", "25", "Q1 2027", 6, 10),
            synthGoal("g5", "Deep work 2h a day", "work", "", "", "", 0, 0),
            synthGoal("g2", "Finish the kitchen", "home", "", "", "Q1 2027", 0, 2),
            synthGoal("g3", "Run a half marathon", "health", "km per week", "30", "2027", 9, 9),
        ),
        projects = projects + ProjectUiModel("p4", "Learn Kannada basics", null, "learning", false, null, 3, doneTasks = 1),
        habits = listOf(
            // Synthetic week (selftest only): Friday is "today"; Mon..Sun.
            HabitUiModel("h1", "Morning run", "mon,wed,fri", "5 km", 45, false, true, true, 12, week = synthWeek(setOf(0, 2, 4), setOf(0, 2, 4))),
            HabitUiModel("h2", "Read 20 pages", "daily", "20 pages", 30, false, true, false, 4, week = synthWeek((0..6).toSet(), setOf(0, 1, 2, 3))),
            HabitUiModel("h3", "Weekly review", "sun", "", 30, false, false, false, 7, week = synthWeek(setOf(6), emptySet())),
        ),
    )

    private fun synthGoal(id: String, title: String, area: String, metric: String, target: String, period: String, done: Int, total: Int) =
        GoalUiModel(id, title, area, metric, target, period, false, com.vaultflow.shared.goals.GoalProgressEngine.compute(
            com.vaultflow.shared.goals.GoalInput(title, area, metric, target, period, done, total), LifeUiPreview.goalDays()))

    private fun vaultRow(i: ItemUiModel, reasons: List<String>, project: String? = null, trusted: Boolean = true, via: String? = null) =
        VaultResultUiModel(i, i.area, project, reasons, via, trusted)

    private val vault = VaultUiState(
        query = "invoice",
        semanticOn = true,
        semanticStatus = "Semantic search on · 42/42 indexed",
        reflexStatus = "Reflex: trained on 186 labels",
        results = listOf(
            vaultRow(nowItems[1], listOf("keyword", "semantic"), "Beta launch"),
            vaultRow(item("v2", "Studio North payment terms", kind = "note", body = "Invoice net-30, send the PDF to their accounts inbox."), listOf("semantic", "linked"), "Beta launch", via = "Studio North"),
            vaultRow(item("v3", "Courier invoice photo", kind = "note", body = "Scanned receipt, 2 pages.", caps = listOf(CapSource("OCR"))), listOf("keyword"), trusted = false),
        ),
        clarify = listOf(ClarifyUiModel("c1", "i5", "Buy groceries for the week", "area", "Which area is this?", listOf("home", "money", "personal"))),
    )

    private val pack = MorningPackUiModel(
        day = "2026-12-25", kind = "full", builtAt = at(5, 10),
        entries = listOf(
            PackEntry(PackEntryKind.TOP_TASKS, "Write onboarding copy for the Saathi beta", "P3 · 90 min", listOf("USER")),
            PackEntry(PackEntryKind.TOP_TASKS, "Send invoice to Studio North", "due 16:00", listOf("USER")),
            PackEntry(PackEntryKind.PLAN_PREVIEW, "Deep work 13:45–15:15", "task", listOf("USER")),
            PackEntry(PackEntryKind.HABITS_DUE, "Read 20 pages", "streak 4", listOf("USER")),
            PackEntry(PackEntryKind.REMINDERS_TODAY, "Courier pickup 15:00", "", listOf("NOTIF:courier")),
            PackEntry(PackEntryKind.YESTERDAY_STATS, "6 h 10 m focused · 3 tasks done", "", listOf("system")),
        ),
    )

    private val night = NightUiState(
        // Day review (night-day-review): yesterday's numbers, 7-day bars, what slipped, today's draft.
        review = com.vaultflow.shared.ui.DayReviewUiModel(
            day = "2026-12-24", completionPct = 62, tasksPlanned = 8, tasksDone = 5, unplannedDone = 1,
            focusMin = 127, workMin = 310, habitsDue = 4, habitsDone = 3, sleepMin = 430, alignmentPct = 71,
            energyAvg10 = 34, blocksSkipped = 1, blocksMoved = 2, carried = 2, capacityNext = 6,
            slipped = listOf(
                com.vaultflow.shared.ui.SlippedUiModel("s1", "Book train tickets", "skipped", listOf("USER")),
                com.vaultflow.shared.ui.SlippedUiModel("s2", "Draft the quarterly review", "started", listOf("USER")),
                com.vaultflow.shared.ui.SlippedUiModel("s3", "Renew library card", "overdue", listOf("USER")),
            ),
        ),
        reviewWeek = listOf(
            com.vaultflow.shared.ui.ReviewDayBar("2026-12-18", 80), com.vaultflow.shared.ui.ReviewDayBar("2026-12-19", 57),
            com.vaultflow.shared.ui.ReviewDayBar("2026-12-20", null), com.vaultflow.shared.ui.ReviewDayBar("2026-12-21", 75),
            com.vaultflow.shared.ui.ReviewDayBar("2026-12-22", 100), com.vaultflow.shared.ui.ReviewDayBar("2026-12-23", 44),
            com.vaultflow.shared.ui.ReviewDayBar("2026-12-24", 62),
        ),
        tomorrow = com.vaultflow.shared.ui.TomorrowDraftUiModel(
            draftId = "nightdraft:2026-12-25", day = "2026-12-25", status = "draft", tasks = 6, carriedIn = 2, leftForLater = 3,
            blocks = listOf(
                com.vaultflow.shared.ui.TomorrowBlockUiModel("Book train tickets", at(9, 30, 25), at(10, 0, 25), "task", carried = true),
                com.vaultflow.shared.ui.TomorrowBlockUiModel("Draft the quarterly review", at(10, 0, 25), at(11, 30, 25), "task", carried = true),
                com.vaultflow.shared.ui.TomorrowBlockUiModel("Fix flaky sync test", at(11, 45, 25), at(12, 45, 25), "task", carried = false),
                com.vaultflow.shared.ui.TomorrowBlockUiModel("Walk", at(13, 15, 25), at(13, 35, 25), "habit", carried = false),
                com.vaultflow.shared.ui.TomorrowBlockUiModel("Reply to design notes", at(15, 0, 25), at(15, 30, 25), "task", carried = false),
                com.vaultflow.shared.ui.TomorrowBlockUiModel("Plan next sprint", at(16, 0, 25), at(17, 0, 25), "task", carried = false),
            ),
        ),
        available = true,
        lastRun = NightRunView(
            "n42", "2026-12-25", "auto", "done", at(1, 2), at(1, 14),
            listOf(
                NightStepView("A", "Gather today's data", JobStatus.DONE, "128 signals", 820, 1, null),
                NightStepView("B", "Stats", JobStatus.DONE, "health, usage", 410, 1, null),
                NightStepView("C", "Index new items for search", JobStatus.DONE, "14 items", 2300, 1, null),
                NightStepView("D", "Sum up the day", JobStatus.DONE, "5 episodes · 3 facts", 6100, 1, null),
                NightStepView("F", "Review yesterday's answers", JobStatus.NOT_IMPLEMENTED, "", null, 0, null),
                NightStepView("I", "Backup and restore test", JobStatus.DONE, "age · 2.1 MiB", 950, 1, null),
                NightStepView("J", "Morning briefing", JobStatus.DONE, "6 entries", 120, 1, null),
            ),
        ),
        backupAvailable = true,
        recoveryRecipient = "age1examplexxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx",
        backups = listOf(
            BackupUiModel("bk1", "vf-2026-12-25.age", "2026-12-25", at(1, 13), 2_202_000, "pass", at(1, 14), "rows + chain head match"),
            BackupUiModel("bk2", "vf-2026-12-24.age", "2026-12-24", at(1, 11, 24), 2_150_000, null, null, null),
        ),
        episodes = listOf(
            EpisodeUiModel("e1", "2026-12-24", "Deep work on sync tests, then a long call about the beta launch.", "reader", 0.72, "normal", listOf("USER"), false, null),
            EpisodeUiModel("e2", "2026-12-24", "Paid two bills via UPI.", "deterministic", 0.41, "money", listOf("NOTIF:upi"), false, null),
        ),
        facts = listOf(
            FactUiModel("x1", "Asha", "works_at", "Studio North", 0.86, "active", false, listOf("USER"), false),
            FactUiModel("x2", "Owner", "prefers", "deep work before lunch", 0.74, "active", false, listOf("USER"), false),
        ),
    )

    /** Swap synthetic item titles for Telugu / Hindi samples (font-fallback check). Other shots unchanged. */
    fun lang(shot: String, s: VaultFlowUiState): VaultFlowUiState {
        val code = when {
            shot.startsWith("lang-te") -> "te"
            shot.startsWith("lang-hi") -> "hi"
            else -> return s
        }
        val titles = when (code) {
            "te" -> listOf("రేపు 5 గంటలకు ప్లంబర్ కి కాల్", "అమ్మకు మందులు కొనాలి", "కరెంట్ బిల్లు కట్టాలి", "సాయంత్రం 6కి జిమ్", "ప్రాజెక్ట్ రిపోర్ట్ పంపాలి")
            "hi" -> listOf("कल 5 बजे प्लंबर को कॉल", "माँ के लिए दवाई लेनी है", "बिजली का बिल भरना", "शाम 6 बजे जिम", "Kal subah report bhejna")
            else -> return s
        }
        return s.copy(
            nowItems = s.nowItems.mapIndexed { i, it -> it.copy(title = titles[i % titles.size], body = if (i == 0) titles[(i + 1) % titles.size] else it.body) },
            captureInput = titles.first(),
            language = code, // UI chrome in the same language (docs/plans/ui-language.md)
        )
    }

    /** Synthetic GUIDE state: primary + 2 alternatives, work-life, overload, close day, a routine card, a message with Undo. */
    private val guideState by lazy {
        fun act(key: String, kind: GuideKind, label: String, why: String, vararg b: GuideButton) =
            GuideAction(key, kind, label, why, 50, itemId = key.substringAfter(':'), buttons = b.toList())
        GuideUiState(
            primary = act("task:i1", GuideKind.TASK, "Finish sync tests", "Due today at 5 PM · 45 min fits before your call", GuideButton.START, GuideButton.DONE, GuideButton.SNOOZE, GuideButton.MOVE_TOMORROW),
            alternatives = listOf(
                act("task:i2", GuideKind.TASK, "Draft beta launch email", "Small, 20 min", GuideButton.START),
                act("break", GuideKind.BREAK, "Take a 10-minute walk", "90 min at the desk", GuideButton.BREAK),
            ),
            overload = OverloadReport(plannedMin = 540, freeMin = 380, issues = listOf(OverloadIssue("over", "2h 40m more planned than free")), moveToTomorrow = emptyList()),
            closeDay = GuideService.CloseDay(
                leftovers = listOf(GuideTask("i3", "Call the plumber", null), GuideTask("i4", "Pay electricity bill", null)),
                tomorrowTop = listOf(GuideTask("i2", "Draft beta launch email", null)),
                pinned = emptySet(),
                doneToday = 3,
            ),
            tomorrowDay = "2026-12-26",
            cards = listOf(GuideService.RoutineCardRow("rc1", "midday", "Midday check", "Two of five done. Lunch away from the screen?")),
            workLife = WorkLifeScoreView("2026-12-25", 72, emptyList(), emptyList()),
            message = "Moved \"Call the plumber\" to tomorrow",
            undoSagaId = "saga-synthetic",
        )
    }

    /**
     * The first-run setup at [step] with synthetic answers. [name] picks the variant: `-te` / `-hi` = that language,
     * `phone` = phone size (pairs the laptop). Steps 3 and 4 show one thing already saved.
     */
    fun onboarding(step: OnboardingStep, name: String = ""): OnboardingUiState {
        val lang = when {
            name.endsWith("-te") -> "te"
            name.endsWith("-hi") -> "hi"
            else -> "en"
        }
        val phone = "phone" in name
        val saved = when (lang) {
            "te" -> listOf("సాయంత్రం 4కి బ్యాంకుకి ఫోన్", "కూరగాయలు కొనాలి")
            "hi" -> listOf("शाम 4 बजे बैंक को फ़ोन", "सब्ज़ी लानी है")
            else -> listOf("Call the bank at 4pm", "Buy vegetables")
        }
        return OnboardingUiState(
            loaded = true,
            visible = true,
            step = step,
            isPhone = phone,
            canPair = true,
            draft = com.vaultflow.shared.onboarding.OnboardingAnswers(displayName = "Asha", language = lang, workStartMin = 9 * 60 + 30, workEndMin = 18 * 60 + 30),
            saved = if (step == OnboardingStep.THINGS) saved.take(1) else if (step == OnboardingStep.DONE) saved else emptyList(),
            things = if (step == OnboardingStep.THINGS) listOf(if (lang == "en") "Book the dentist" else "", "") else List(3) { "" },
        )
    }

    /** Three shell banners: an info card, a warning and a danger card (phone shows only the danger one + "+2 more"). */
    fun withBanners(s: VaultFlowUiState): VaultFlowUiState = s.copy(
        cards = listOf(
            com.vaultflow.shared.ui.CardUiModel("k1", "exact_alarm_fallback", null, "info", NOW_MS),
            com.vaultflow.shared.ui.CardUiModel("k2", "backup_overdue", "3 days", "error", NOW_MS),
        ),
        warnings = listOf(com.vaultflow.shared.ui.WarningUiModel("w1", "sync_conflict", "item", "warn", "same_field_60s", NOW_MS)),
    )

    fun state(tab: VaultFlowTab, guide: Boolean = false): VaultFlowUiState = state(tab).let { if (guide) it.copy(guide = guideState) else it }

    fun state(tab: VaultFlowTab): VaultFlowUiState = VaultFlowUiState(
        appLabel = "DESK",
        selectedTab = tab,
        dbReady = true,
        nowItems = nowItems,
        inboxItems = inboxItems,
        plan = plan,
        ask = ask,
        goals = goals,
        vault = vault,
        night = night,
        morningPack = pack,
        nowMoreCount = 3,
        guardian = guardian,
    )

    private val guardian = com.vaultflow.shared.ui.GuardianUiState(
        available = true,
        probesWired = true, // Desk wires the sandbox ProbeRunner
        lastRunAtMs = NOW_MS - 2 * 60_000L,
        lastDurationMs = 41,
        lastDeepAtMs = NOW_MS - 3 * 3_600_000L,
        lastTrigger = "loop",
        components = listOf(
            com.vaultflow.shared.ui.ComponentHealthUi("EVENT_STORE", "Event store", "GREEN", "hash chain ok · 1 284 events"),
            com.vaultflow.shared.ui.ComponentHealthUi("REMINDERS", "Reminders", "GREEN", "6 armed = 6 due"),
            com.vaultflow.shared.ui.ComponentHealthUi("PROJECTIONS", "Projections", "GREEN", "search index 212 / 212"),
            com.vaultflow.shared.ui.ComponentHealthUi("CHAT_MODEL", "Chat model", "RED", "not responding on 127.0.0.1", suspect = true),
            com.vaultflow.shared.ui.ComponentHealthUi("EMBEDDER", "Embedder", "YELLOW", "slow: 2.4 s per batch"),
            com.vaultflow.shared.ui.ComponentHealthUi("WORK_SENSOR", "Work sensor", "GREEN", "last sample 20 s ago"),
        ),
        incidents = listOf(
            com.vaultflow.shared.ui.IncidentUi("inc-1", "CHAT_MODEL", "Chat model", "escalated", listOf("retry", "restart", "degrade"), NOW_MS - 25 * 60_000L, "chat_model:timeout"),
        ),
        probes = listOf(
            com.vaultflow.shared.ui.ProbeUi("capture_to_remind", "PASS", "ok", 38),
            com.vaultflow.shared.ui.ProbeUi("approval_undo", "PASS", "ok", 22),
            com.vaultflow.shared.ui.ProbeUi("brain_round_trip", "SKIP", "model_down", 0),
        ),
    )
}

/** The core nav labels (sidebar + bottom bar + hubs) in [lang], as `VaultFlowApp` draws them. */
internal object UiLangCheck {
    fun navLabels(lang: UiLang): List<String> =
        listOf(S.NAV_NOW, S.NAV_PLAN, S.NAV_INBOX, S.NAV_ASK, S.NAV_LIFE, S.NAV_VAULT, S.NAV_MORE, S.NAV_SETTINGS).map { it.of(lang) }
}
