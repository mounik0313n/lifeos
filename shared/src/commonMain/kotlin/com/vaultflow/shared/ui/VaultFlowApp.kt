package com.vaultflow.shared.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultflow.shared.ui.theme.LocalVfCompact
import com.vaultflow.shared.ui.theme.VfSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings
import com.vaultflow.shared.ui.kit.AppScaffold
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.CommandEntry
import com.vaultflow.shared.ui.kit.InlineCapture
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfSnackbarHost
import com.vaultflow.shared.ui.kit.VfTopBar
import com.vaultflow.shared.ui.theme.ThemeMode
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfSpace
import com.vaultflow.shared.ui.theme.VfTheme
import kotlinx.coroutines.delay

/**
 * A platform screen added to the shared shell's sidebar (Desk Work / Voice, sync, guardian, ...).
 * Selecting it is UI-local; the shared [VaultFlowTab] state is untouched.
 */
data class ExtraDestination(
    val nav: NavItem,
    val title: String,
    val subtitle: String? = null,
    /** Show the inline capture bar above the content. */
    val showCapture: Boolean = false,
    val content: @Composable () -> Unit,
)

const val SETTINGS_ID = "settings"

/**
 * Platform sidebar layout (Desk): only the [top] ids are drawn, in that order (group labels dropped). Every other
 * destination stays selectable (hub pages, [LocalVfNavigate], Ctrl K, `initialExtraId`); while one is open the
 * sidebar highlights its hub from [parentOf], and a hub's count is the sum of its children's counts.
 */
data class SidebarLayout(val top: List<String>, val parentOf: Map<String, String> = emptyMap())

/**
 * Root UI. Signature-compatible with the pre-redesign version: [state], [onIntent], [onInputFocused]
 * keep their meaning. New optional parameters:
 * - [themeMode]: fixed theme (screenshots); null = follow Settings (default System).
 * - [clockNowMs]: wall clock for the Plan "now" line and dates; null = none drawn.
 * - [extraDestinations]: platform screens appended to the sidebar.
 * - [onCommandEntry]: top-bar search / Ctrl+K; default opens Vault search.
 * - [initialExtraId]: pre-select an extra destination (screenshots / deep links).
 * - [topBarActions]: platform buttons left of the search entry (Desk mic).
 * - [initialTheme] / [onThemeChange]: persisted Settings theme (Desk stores it in desk-settings.json).
 */
@Composable
fun VaultFlowApp(
    state: VaultFlowUiState,
    onIntent: (VaultFlowIntent) -> Unit,
    onInputFocused: (() -> Unit)? = null,
    themeMode: ThemeMode? = null,
    clockNowMs: (() -> Long)? = null,
    extraDestinations: List<ExtraDestination> = emptyList(),
    onCommandEntry: (() -> Unit)? = null,
    initialExtraId: String? = null,
    topBarActions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
    initialTheme: ThemeMode = ThemeMode.DARK,
    onThemeChange: (ThemeMode) -> Unit = {},
    /** Onboarding: the 3-minute setup (first run + Settings → Run setup again); null = no setup (screenshots, tests). */
    onboarding: com.vaultflow.shared.ui.onboarding.OnboardingController? = null,
    /** Desk: a short sidebar with hubs; null = every destination in the sidebar (phone bottom nav, tests). */
    sidebar: SidebarLayout? = null,
    /** Fixed UI language (screenshots); null = the owner's profile language ([VaultFlowUiState.language]). */
    uiLang: UiLang? = null,
    /** Platform-only Settings rows (phone: notification access, sync); empty = none (Desk, tests). */
    platformSettings: PlatformSettingsUi = PlatformSettingsUi(),
    /** Destination ids to open from outside the UI (phone setup → My health); null = none. */
    navigationRequests: kotlinx.coroutines.flow.Flow<String>? = null,
    /** Phone: the 5-place bottom bar ([PhoneNav.layout]); null = the plain 4 + More sheet (Desk at compact width, tests). */
    bottomNav: BottomNavLayout? = null,
    /** Phone: system Back presses ([BottomNavLayout.backFrom]); null = none (Desk, tests). */
    backRequests: kotlinx.coroutines.flow.Flow<Unit>? = null,
    /** Phone: Back on Now (or during setup) leaves the app. */
    onBackAtRoot: () -> Unit = {},
    /** Settings → Labs (persisted device-local UI pref, OFF by default): shows the [Labs] extras in navigation. */
    initialLabs: Boolean = false,
    onLabsChange: (Boolean) -> Unit = {},
    /** Desk: the "Today" strip on Now (built by `WidgetSnapshotBuilder`); null = no strip (phone, tests). */
    todaySummary: com.vaultflow.shared.ui.widget.WidgetSnapshot? = null,
) {
    val lang = uiLang ?: UiLang.fromCode(state.language)
    val snackbarHostState = remember { SnackbarHostState() }
    val onboardingState = onboarding?.state?.collectAsState()?.value
    val focusRequester = remember { FocusRequester() }
    var settingsTheme by remember { mutableStateOf(initialTheme) }
    var labsOn by remember { mutableStateOf(initialLabs) }
    var extraId by remember { mutableStateOf(initialExtraId) }
    // Desk: the "+" capture popover on screens without the big capture bar (Plan, Life, Vault, Ask, ...).
    var captureOpen by remember { mutableStateOf(false) }
    var deskShell by remember { mutableStateOf(true) }
    val nowMs by produceState<Long?>(clockNowMs?.invoke(), clockNowMs) {
        val clock = clockNowMs ?: return@produceState
        while (true) {
            value = clock()
            delay(30_000)
        }
    }

    LaunchedEffect(state.focusCaptureNonce) {
        if (state.focusCaptureNonce > 0) {
            if (extraId != null || !showsCapture(state.selectedTab)) {
                if (deskShell) {
                    captureOpen = true // Desk: capture in place (the "+" popover), no screen change
                } else {
                    extraId = null
                    onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.NOW))
                }
                withFrameNanos { }
                withFrameNanos { }
            }
            runCatching { focusRequester.requestFocus() }
            onInputFocused?.invoke()
        }
    }

    LaunchedEffect(state.plan.undo) {
        val prompt = state.plan.undo ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(message = prompt.label, actionLabel = S.C_UNDO.of(lang), duration = SnackbarDuration.Short)
        if (result == SnackbarResult.ActionPerformed) onIntent(VaultFlowIntent.UndoPlanChange(prompt)) else onIntent(VaultFlowIntent.DismissPlanUndo)
    }

    LaunchedEffect(state.undoPrompt) {
        val prompt = state.undoPrompt ?: return@LaunchedEffect
        val canUndo = !prompt.lifeLog || prompt.lifeEventIds.isNotEmpty()
        val result = snackbarHostState.showSnackbar(
            message = if (prompt.lifeLog) prompt.label else VfStrings.get(S.C_CAPTURED, lang, prompt.label),
            actionLabel = if (canUndo) S.C_UNDO.of(lang) else null,
            duration = SnackbarDuration.Short,
        )
        if (result == SnackbarResult.ActionPerformed) onIntent(VaultFlowIntent.UndoLast(prompt)) else onIntent(VaultFlowIntent.DismissUndo)
    }

    val settings = ExtraDestination(
        nav = NavItem(SETTINGS_ID, S.NAV_SETTINGS.of(lang), VfIcons.Settings),
        title = S.NAV_SETTINGS.of(lang),
        subtitle = S.SUB_SETTINGS.of(lang),
    ) { SettingsScreen(state, settingsTheme, { settingsTheme = it; onThemeChange(it) }, onIntent, onRunSetup = onboarding?.let { ob -> fun() { ob.reopen() } }, platform = platformSettings, labs = labsOn, onLabs = { labsOn = it; onLabsChange(it) }) }
    val extras = extraDestinations.map { localizedExtra(it, lang) } + settings
    val openCommand = onCommandEntry ?: {
        extraId = null
        onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.VAULT))
    }

    val lastSegment = remember { androidx.compose.runtime.mutableStateMapOf<String, String>() }
    val navigate: (String) -> Unit = { id ->
        captureOpen = false
        val tab = VaultFlowTab.entries.firstOrNull { it.name == id }
        if (tab != null) {
            extraId = null
            onIntent(VaultFlowIntent.SelectTab(tab))
        } else {
            extraId = id
        }
    }
    LaunchedEffect(navigationRequests) { navigationRequests?.collect { navigate(it) } }
    LaunchedEffect(onboarding) { onboarding?.navigation?.collect { navigate(it) } } // P0-6: setup → Plan / pairing / My health
    val currentId by androidx.compose.runtime.rememberUpdatedState(extraId ?: state.selectedTab.name)
    val setupOpen by androidx.compose.runtime.rememberUpdatedState(onboardingState?.visible == true)
    LaunchedEffect(backRequests, bottomNav) {
        backRequests?.collect {
            val target = if (setupOpen) null else (bottomNav?.backFrom(currentId) ?: VaultFlowTab.NOW.name.takeIf { currentId != it })
            if (target == null) onBackAtRoot() else navigate(target)
        }
    }

    VfTheme(mode = themeMode ?: settingsTheme, nowMs = nowMs) {
     // Telugu / Devanagari: no letter-spacing on overlines (it breaks conjuncts) and a slightly larger size.
     val baseType = com.vaultflow.shared.ui.theme.LocalVfType.current
     val langType = if (lang == UiLang.EN) baseType else baseType.copy(overline = baseType.overline.copy(letterSpacing = 0.sp, fontSize = 12.sp, lineHeight = 16.sp))
     CompositionLocalProvider(LocalUiLang provides lang, com.vaultflow.shared.ui.theme.LocalVfType provides langType, LocalOpenTaskRequest provides OpenTaskRequest(state.openTaskId, state.openTaskNonce)) {
      val gate = vaultGate(state) // laptop-bugfixes: never an empty vault / setup while the data is not open
      if (gate != null) VaultGateScreen(gate) { onIntent(VaultFlowIntent.RetryVaultOpen) } else
      if (onboardingState?.visible == true) com.vaultflow.shared.ui.onboarding.OnboardingScreen(onboardingState, onboarding) else
      BoxWithConstraints(Modifier.fillMaxSize()) {
      val compact = maxWidth < COMPACT_MAX_WIDTH
      androidx.compose.runtime.SideEffect { deskShell = !compact }
      val phoneNav = bottomNav?.takeIf { compact }
      // Day review (night-day-review): Night (review + tomorrow) shows on every device; only the overnight run is Desk-only.
      val baseItems = navItems(state, lang) +
          extras.filter { it.nav.id != SETTINGS_ID && Labs.visible(it.nav.id, labsOn) }.map { it.nav }
      val presentIds = baseItems.map { it.id } + SETTINGS_ID
      val present = presentIds.toSet()
      val placeNavigate: (String) -> Unit = { id -> navigate(phoneNav?.resolve(id, present) ?: id) }
      val moreHub = phoneNav?.moreId?.let { moreId ->
          ExtraDestination(NavItem(moreId, S.NAV_MORE.of(lang), VfIcons.Command), S.NAV_MORE.of(lang), S.SUB_MORE.of(lang)) {
              MorePage(phoneNav, phoneNav.moreIds(presentIds), baseItems + settings.nav, lang, placeNavigate, extras.associate { it.nav.id to it.subtitle })
          }
      }
      val shown = extras + listOfNotNull(moreHub)
      CompositionLocalProvider(LocalVfCompact provides compact, LocalVfNavigate provides placeNavigate, LocalVfInboxQueue provides (phoneNav != null), LocalVfLabs provides labsOn, LocalTodaySummary provides todaySummary) {
        val allItems = baseItems
        val items = when {
            phoneNav != null -> phoneBottomItems(phoneNav, baseItems, state, lang)
            sidebar != null -> layoutSidebar(sidebar, allItems)
            else -> allItems
        }
        val selectedId = extraId ?: state.selectedTab.name
        val place = phoneNav?.highlight(selectedId)
        androidx.compose.runtime.SideEffect { if (place != null && phoneNav.segments.containsKey(place)) lastSegment[place] = selectedId }
        AppScaffold(
            brand = com.vaultflow.shared.AppBrand.NAME,
            brandCaption = "${state.appLabel} · on-device",
            items = items,
            footer = if (phoneNav != null) emptyList() else listOf(settings.nav),
            selectedId = place ?: sidebar?.parentOf?.get(selectedId)?.takeIf { p -> items.any { it.id == p } } ?: selectedId,
            onSelect = { id -> if (phoneNav != null) navigate(phoneNav.resolve(id, present, lastSegment[id])) else navigate(id) },
            statusLine = if (state.dbReady) "Encrypted · on-device" else "Opening vault… (capture queued)",
            statusOk = state.dbReady,
            modifier = Modifier.onPreviewKeyEvent { e ->
                val ctrl = e.type == KeyEventType.KeyDown && (e.isCtrlPressed || e.isMetaPressed)
                // Ctrl 1–9 = the n-th sidebar entry (Settings promises it; audit 2026-12-26: it did nothing).
                val digit = NAV_DIGIT_KEYS.indexOf(e.key)
                when {
                    ctrl && e.key == Key.K -> {
                        openCommand()
                        true
                    }
                    // Ctrl N = capture from any screen (Desk: the "+" popover where there is no capture bar).
                    ctrl && phoneNav == null && e.key == Key.N -> {
                        onIntent(VaultFlowIntent.FocusCapture)
                        true
                    }
                    ctrl && phoneNav == null && digit >= 0 && digit < items.size -> {
                        navigate(items[digit].id)
                        true
                    }
                    else -> false
                }
            },
            overlay = {
                Box(Modifier.fillMaxSize().padding(bottom = if (compact) VfSpace.huge + VfSpace.huge else VfSpace.xxl), contentAlignment = Alignment.BottomCenter) {
                    VfSnackbarHost(snackbarHostState)
                }
            },
            compact = compact,
        ) {
            val extra = shown.firstOrNull { it.nav.id == extraId }
            val segments = phoneNav?.segmentsFor(selectedId, present).orEmpty()
            val title = if (segments.isNotEmpty() && phoneNav != null && place != null) placeLabel(phoneNav, place, baseItems, lang) else extra?.title ?: if (state.selectedTab == VaultFlowTab.NOW) NowHome.greeting(nowMs, state.displayName, lang, compact) else tabTitle(state.selectedTab, lang)
            val subtitle = if (segments.isNotEmpty() && place == PHONE_HUB_LIFE_ID) S.SUB_LIFE.of(lang) else extra?.subtitle ?: tabSubtitle(state, nowMs, lang)
            val capture = extra?.showCapture ?: showsCapture(state.selectedTab)
            Column(Modifier.fillMaxSize().padding(horizontal = if (compact) VfSpace.l else VfSpace.xxxl)) {
                if (compact) {
                    val back = if (phoneNav != null && place == phoneNav.moreId && selectedId != phoneNav.moreId) phoneNav.moreId else null
                    CompactTopBar(title, subtitle, onBack = back?.let { b -> { navigate(b) } }) {
                        com.vaultflow.shared.ui.kit.VfIconButton(VfIcons.Search, S.SEARCH_VAULT.of(lang), openCommand, size = VfSize.touch)
                    }
                    if (segments.isNotEmpty()) {
                        com.vaultflow.shared.ui.kit.SegmentTabs(segments.map { it.id to it.label.of(lang) }, selectedId, navigate, Modifier.padding(top = VfSpace.xs))
                    }
                } else {
                    VfTopBar(title, subtitle) {
                        topBarActions()
                        // No big capture bar here: a small "+" opens the same capture field under the header.
                        if (!capture) com.vaultflow.shared.ui.kit.VfIconButton(
                            if (captureOpen) VfIcons.Close else VfIcons.Plus,
                            S.CAPTURE_OPEN.of(lang) + " (Ctrl N)",
                            { captureOpen = !captureOpen },
                            tint = if (captureOpen) null else com.vaultflow.shared.ui.theme.Vf.colors.accent,
                        )
                        CommandEntry(S.SEARCH_VAULT.of(lang), "Ctrl K", onClick = openCommand)
                    }
                }
                if (!compact && (capture || captureOpen)) {
                    InlineCapture(
                        value = state.captureInput,
                        onValueChange = { onIntent(VaultFlowIntent.CaptureInputChanged(it)) },
                        onSubmit = {
                            if (state.captureInput.isNotBlank()) {
                                onIntent(VaultFlowIntent.SubmitCapture(source = "app"))
                                if (!capture) captureOpen = false
                            }
                        },
                        focusRequester = focusRequester,
                        placeholder = S.CAPTURE_PLACEHOLDER.of(lang),
                    )
                }
                val h2 = state.selectedTab != VaultFlowTab.HEALTH && extra == null && (state.deadLetters.isNotEmpty() || state.quarantine.isNotEmpty())
                val slots = bannerSlots(state, h2)
                // Phone: one banner per screen (the most severe) + "+N more" → System; the System screen shows them all.
                val onSystem = extra == null && state.selectedTab == VaultFlowTab.HEALTH
                val (visible, hidden) = if (phoneNav != null && state.guardian.available && !onSystem) collapseBanners(slots) else slots to 0
                if (visible.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(top = VfSpace.m), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                        for (slot in visible) ShellBanner(slot, state, onIntent) { extraId = null }
                        if (hidden > 0) {
                            VfButton(VfStrings.get(S.BANNER_MORE, lang, hidden), { navigate(VaultFlowTab.HEALTH.name) }, kind = ButtonKind.GHOST, compact = true, icon = VfIcons.ChevronRight, modifier = Modifier.align(Alignment.End))
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth().padding(top = if (compact) VfSpace.s else VfSpace.l)) {
                    AnimatedContent(
                        targetState = extra?.nav?.id ?: state.selectedTab.name,
                        transitionSpec = { fadeIn(VfMotion.base()) togetherWith fadeOut(VfMotion.fast()) },
                    ) { key ->
                        val e = shown.firstOrNull { it.nav.id == key }
                        if (e != null) {
                            e.content()
                        } else {
                            TabContent(state, VaultFlowTab.entries.first { it.name == key }, onIntent)
                        }
                    }
                }
                // Phone: the capture bar is docked at the bottom, in thumb reach (button text stays "Add").
                if (capture && compact) {
                    InlineCapture(
                        value = state.captureInput,
                        onValueChange = { onIntent(VaultFlowIntent.CaptureInputChanged(it)) },
                        onSubmit = { if (state.captureInput.isNotBlank()) onIntent(VaultFlowIntent.SubmitCapture(source = "app")) },
                        focusRequester = focusRequester,
                        modifier = Modifier.padding(vertical = VfSpace.s),
                        hint = null,
                        placeholder = S.CAPTURE_PLACEHOLDER.of(lang),
                    )
                }
            }
        }
      }
      }
     }
    }
}

internal val COMPACT_MAX_WIDTH = 600.dp

/** Phone header: big title, one-line subtitle, icon actions on the right; [onBack] adds a back arrow (More pages). */
@Composable
private fun CompactTopBar(title: String, subtitle: String?, onBack: (() -> Unit)? = null, actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    val c = com.vaultflow.shared.ui.theme.Vf.colors
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().padding(top = VfSpace.m, bottom = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            com.vaultflow.shared.ui.kit.VfIconButton(VfIcons.ChevronRight, com.vaultflow.shared.ui.i18n.tr(S.NAV_BACK), onBack, size = VfSize.touch, modifier = Modifier.rotate(180f))
        }
        if (onBack == null) {
            // Saathi mark on root pages (owner 2026-12-26: logo in the phone top bar).
            com.vaultflow.shared.ui.theme.SaathiMark(VfSize.avatar + VfSpace.xs, Modifier.padding(end = VfSpace.s))
        }
        Column(Modifier.weight(1f)) {
            androidx.compose.material3.Text(title, style = com.vaultflow.shared.ui.theme.Vf.type.display.copy(fontSize = 26.sp, lineHeight = 32.sp), color = c.text, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) // 2 lines: the home greeting at 320 dp / large text
            if (subtitle != null) androidx.compose.material3.Text(subtitle, style = com.vaultflow.shared.ui.theme.Vf.type.bodySmall, color = c.textMuted, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        actions()
    }
}

@Composable
private fun TabContent(state: VaultFlowUiState, tab: VaultFlowTab, onIntent: (VaultFlowIntent) -> Unit) {
    when (tab) {
        VaultFlowTab.NOW -> NowTab(state, onIntent)
        VaultFlowTab.INBOX -> InboxTab(state, onIntent)
        VaultFlowTab.PLAN -> PlanTab(state.plan, onIntent)
        VaultFlowTab.ASK -> AskTab(state.ask, onIntent) // assistant updates live in Settings → Labs, never in the thread
        VaultFlowTab.GOALS -> GoalsTab(state.goals, onIntent) // Slice 5a
        VaultFlowTab.VAULT -> VaultTab(state.vault, state.goals.projects, onIntent) // Slice 9a
        VaultFlowTab.NIGHT -> NightTab(state.night, onIntent, pack = state.morningPack) // Slice 9b
        VaultFlowTab.HEALTH -> GuardianTab(state, onIntent) // H2
        VaultFlowTab.TODAY -> TodayTab(state, onIntent) // Calm Now: "More for today"
    }
}

/** The [SidebarLayout.top] items in order, without group labels; a hub's count = the sum of its children's counts. */
internal fun layoutSidebar(layout: SidebarLayout, all: List<NavItem>): List<NavItem> = layout.top.mapNotNull { id ->
    val item = all.firstOrNull { it.id == id } ?: return@mapNotNull null
    val childCounts = layout.parentOf.filterValues { it == id }.keys.mapNotNull { child -> all.firstOrNull { it.id == child }?.count }
    item.copy(group = null, count = if (childCounts.isEmpty()) item.count else (childCounts.sum() + (item.count ?: 0)).takeIf { it > 0 })
}

/** The big capture bar shows only on Now and Inbox (owner 2026-12-26); elsewhere Desk has a "+" in the header. */
internal fun showsCapture(tab: VaultFlowTab): Boolean = tab == VaultFlowTab.NOW || tab == VaultFlowTab.INBOX

private fun navItems(state: VaultFlowUiState, lang: UiLang = UiLang.EN): List<NavItem> = listOf(
    NavItem(VaultFlowTab.NOW.name, S.NAV_NOW.of(lang), VfIcons.Now, state.nowItems.count { it.status != "done" }),
    NavItem(VaultFlowTab.PLAN.name, S.NAV_PLAN.of(lang), VfIcons.Plan, state.plan.blocks.size),
    NavItem(VaultFlowTab.INBOX.name, S.NAV_INBOX.of(lang), VfIcons.Inbox, state.inboxItems.size),
    NavItem(VaultFlowTab.ASK.name, S.NAV_ASK.of(lang), VfIcons.Sparkle, state.ask.approvals.size),
    // Calm Now: first row of the phone More sheet; on Desk it sits in the More hub (DeskNav).
    NavItem(VaultFlowTab.TODAY.name, S.NAV_TODAY.of(lang), VfIcons.Sun, group = "Library"),
    NavItem(VaultFlowTab.GOALS.name, S.NAV_GOALS.of(lang), VfIcons.Target, group = "Library"),
    NavItem(VaultFlowTab.VAULT.name, S.NAV_VAULT.of(lang), VfIcons.Vault, group = "Library"),
    NavItem(VaultFlowTab.NIGHT.name, S.NAV_NIGHT.of(lang), VfIcons.Moon, group = "Library"),
) + if (state.guardian.available) {
    // H2: only where Guardian runs (Desk in this build); badge = open incidents.
    // First-week fix: this is the system / Guardian screen, so it is "System" (the user's health lives under Life → Health).
    listOf(NavItem(VaultFlowTab.HEALTH.name, S.NAV_SYSTEM.of(lang), VfIcons.System, state.guardian.incidents.size.takeIf { it > 0 }, group = "Library"))
} else {
    emptyList()
}

private fun tabTitle(tab: VaultFlowTab, lang: UiLang): String = when (tab) {
    VaultFlowTab.NOW -> S.NAV_NOW.of(lang)
    VaultFlowTab.PLAN -> S.NAV_PLAN.of(lang)
    VaultFlowTab.INBOX -> S.NAV_INBOX.of(lang)
    VaultFlowTab.ASK -> S.NAV_ASK.of(lang)
    VaultFlowTab.GOALS -> S.TITLE_GOALS.of(lang)
    VaultFlowTab.VAULT -> S.NAV_VAULT.of(lang)
    VaultFlowTab.NIGHT -> S.NAV_NIGHT.of(lang)
    VaultFlowTab.HEALTH -> S.NAV_SYSTEM.of(lang)
    VaultFlowTab.TODAY -> S.NAV_TODAY.of(lang)
}

private fun tabSubtitle(state: VaultFlowUiState, nowMs: Long?, lang: UiLang): String = when (state.selectedTab) {
    // Home: "Saturday, 26 December · 3 of 7 done · next: Design review 4:00 PM".
    VaultFlowTab.NOW -> listOfNotNull(nowMs?.let { HumanFormat.longDate(it, lang) }, NowHome.daySummary(state.plan, nowMs, lang) ?: VfStrings.get(S.SUB_NOW_OPEN, lang, state.nowItems.count { it.status != "done" })).joinToString(" · ")
    VaultFlowTab.PLAN -> (nowMs?.let { HumanFormat.longDate(it, lang) + " · " } ?: "${state.plan.day} · ") +
        if (state.plan.hasPlan) VfStrings.get(S.SUB_PLAN_BLOCKS, lang, state.plan.blocks.size) else S.SUB_PLAN_NONE.of(lang)
    VaultFlowTab.INBOX -> VfStrings.get(S.SUB_INBOX, lang, state.inboxItems.size)
    VaultFlowTab.ASK -> S.SUB_ASK.of(lang)
    VaultFlowTab.GOALS -> "${state.goals.goals.count { !it.archived }} goals · ${state.goals.habits.count { !it.archived }} habits"
    VaultFlowTab.VAULT -> "Everything you've captured, searchable on this device"
    VaultFlowTab.NIGHT -> S.MORE_NIGHT_CAP.of(lang) // Day review (night-day-review)
    VaultFlowTab.HEALTH -> if (state.guardian.safeMode) "Safe mode · core features only until repaired" else "Checks, problems and repairs"
    VaultFlowTab.TODAY -> (nowMs?.let { HumanFormat.longDate(it, lang) + " · " } ?: "") + S.SUB_TODAY.of(lang)
}

/** "Friday, 25 December" in IST. */
internal fun longDate(epochMs: Long): String = HumanFormat.longDate(epochMs)

/** Shared hub / extra destinations with a core label (Life, More, Settings) get it in [lang]; others stay as given. */
internal fun localizedExtra(e: ExtraDestination, lang: UiLang): ExtraDestination {
    if (lang == UiLang.EN) return e
    val key = when (e.nav.label) {
        "Life" -> S.NAV_LIFE
        "More" -> S.NAV_MORE
        "Settings" -> S.NAV_SETTINGS
        "Rules" -> S.NAV_RULES // owner rules (2026-12-26)
        "Activity" -> S.NAV_ACTIVITY // activity log (2026-12-26)
        else -> return e
    }
    // Owner rules / Activity (2026-12-26): their subtitles are translated too.
    val sub = when (key) {
        S.NAV_RULES -> S.RULE_SUB.of(lang)
        S.NAV_ACTIVITY -> S.ACT_SUB.of(lang)
        else -> e.subtitle
    }
    return e.copy(nav = e.nav.copy(label = key.of(lang)), title = if (e.title == e.nav.label) key.of(lang) else e.title, subtitle = sub)
}

internal fun humanize(code: String): String = code.replace('_', ' ').replace('-', ' ').trim().replaceFirstChar { it.uppercase() }

/** Plain banner titles for known card / warning kinds (screens audit 2026-12-26); unknown codes fall back to [humanize]. */
internal fun plainBannerTitle(code: String): String = when (code) {
    "exact_alarm_fallback" -> "Reminders may be a few minutes late. Allow exact alarms in phone settings."
    "backup_overdue" -> "Backup is overdue"
    "sync_conflict" -> "Changed on both devices"
    "undo_conflict" -> "Couldn't undo: it was changed since"
    "memory_conflict" -> "Two notes disagree"
    "sync_gap", "sync_fork" -> "Some changes couldn't sync"
    "sync_rejected" -> "A change from the other device was refused"
    "sync_disabled" -> "Sync is off"
    "skew_quarantine" -> "Changes on hold"
    "local_clock_jump" -> "This device's clock jumped"
    "guardian" -> "Something needs a look"
    "planner_failed", "ask_failed" -> "Ask couldn't answer"
    "capture_failed", "append_failed" -> "Couldn't save"
    else -> humanize(code)
}

/** Plain banner body for known warning message codes. */
internal fun plainBannerBody(code: String): String = when (code) {
    "same_field_60s" -> "The newest change was kept."
    else -> humanize(code)
}

internal fun severityTone(severity: String): Tone = when (severity.lowercase()) {
    "error", "high", "critical" -> Tone.DANGER
    "warn", "warning", "medium" -> Tone.WARNING
    else -> Tone.INFO
}

/** H2: a warning card with its resolve action (Trust clock / Fix / Accept / Discard) where one exists. */
@Composable
private fun WarningBanner(w: WarningUiModel, incidents: List<IncidentUi>, onIntent: (VaultFlowIntent) -> Unit, onLeaveExtra: () -> Unit) {
    val guardianText = if (w.kind == "guardian") incidents.firstOrNull { it.componentId == w.scope }?.summary else null
    Banner(guardianText ?: plainBannerBody(w.messageCode), tone = Tone.WARNING, title = plainBannerTitle(w.kind)) {
        when (w.kind) {
            "local_clock_jump" -> VfButton("Trust clock", { onIntent(GuardianIntent.TrustClock) }, compact = true)
            // Phone audit 2026-12-26: the DB never opened → the Guardian / Repair screen (safe-mode path).
            com.vaultflow.shared.store.VAULT_OPEN_FAILED -> VfButton("Repair", {
                onLeaveExtra()
                onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.HEALTH))
            }, kind = ButtonKind.PRIMARY, compact = true)
            "guardian" -> VfButton("Fix", {
                onLeaveExtra()
                onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.HEALTH))
            }, kind = ButtonKind.PRIMARY, compact = true)
            "skew_quarantine" -> {
                VfButton("Accept", { onIntent(GuardianIntent.AcceptQuarantine(w.scope)) }, compact = true)
                VfButton("Discard", { onIntent(GuardianIntent.DiscardQuarantine(w.scope)) }, kind = ButtonKind.GHOST, compact = true)
            }
            else -> Unit
        }
    }
}
/** Select a tab ([VaultFlowTab] name) or an extra destination by id from inside a screen (e.g. Dashboard cards). */
val LocalVfNavigate = androidx.compose.runtime.staticCompositionLocalOf<(String) -> Unit> { {} }

/** Phone 5-place layout: Inbox is the one queue (captures + clarify questions + approvals); Ask and Vault link to it. */
val LocalVfInboxQueue = androidx.compose.runtime.compositionLocalOf { false }

/** The 5 bottom-bar items; Inbox's badge counts everything waiting there (captures, approvals, questions). */
internal fun phoneBottomItems(layout: BottomNavLayout, all: List<NavItem>, state: VaultFlowUiState, lang: UiLang): List<NavItem> = layout.bottom.mapNotNull { id ->
    val item = all.firstOrNull { it.id == id }
    when {
        item != null && id == VaultFlowTab.INBOX.name -> item.copy(group = null, count = ((item.count ?: 0) + state.ask.approvals.size + state.vault.clarify.size).takeIf { it > 0 })
        item != null -> item.copy(group = null)
        else -> layout.labels[id]?.let { label -> NavItem(id, label.of(lang), if (id == layout.moreId) VfIcons.Command else VfIcons.Activity) }
    }
}

/** Title of a place with segments: its bottom-bar label (Plan, Life). */
private fun placeLabel(layout: BottomNavLayout, place: String, all: List<NavItem>, lang: UiLang): String =
    layout.labels[place]?.of(lang) ?: all.firstOrNull { it.id == place }?.label ?: place

/** Shell banners in Desk order (warnings · H2 capture failures · H2 clock-skew holds · cards) with their severity. */
internal fun bannerSlots(state: VaultFlowUiState, h2: Boolean): List<BannerSlot> = buildList {
    state.warnings.forEachIndexed { i, w -> add(BannerSlot("w$i", if (w.messageCode == com.vaultflow.shared.store.VAULT_OPEN_FAILED) 4 else bannerRank(Tone.WARNING))) }
    if (h2 && state.deadLetters.isNotEmpty()) add(BannerSlot("dead", bannerRank(Tone.DANGER)))
    if (h2) state.quarantine.forEachIndexed { i, _ -> add(BannerSlot("q$i", bannerRank(Tone.WARNING))) }
    state.cards.forEachIndexed { i, card -> add(BannerSlot("c$i", bannerRank(severityTone(card.severity)))) }
}

@Composable
private fun ShellBanner(slot: BannerSlot, state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit, onLeaveExtra: () -> Unit) {
    val k = slot.key
    when {
        k == "dead" -> DeadLettersBanner(state.deadLetters, onIntent)
        k.startsWith("w") -> state.warnings.getOrNull(k.drop(1).toInt())?.let { WarningBanner(it, state.guardian.incidents, onIntent, onLeaveExtra) }
        k.startsWith("q") -> state.quarantine.getOrNull(k.drop(1).toInt())?.let { QuarantineBanner(it, onIntent) }
        k.startsWith("c") -> state.cards.getOrNull(k.drop(1).toInt())?.let { card ->
            Banner(plainBannerTitle(card.kind) + (card.ref?.let { " · $it" } ?: ""), tone = severityTone(card.severity)) {
                VfButton("Dismiss", { onIntent(VaultFlowIntent.DismissCard(card.id)) }, kind = ButtonKind.GHOST, compact = true)
            }
        }
    }
}

/** Phone More page (visual revamp 2026-12-26): a 2-column grid of tiles, each with a one-line description. */
@Composable
private fun MorePage(layout: BottomNavLayout, ids: List<String>, items: List<NavItem>, lang: UiLang, navigate: (String) -> Unit, captions: Map<String, String?> = emptyMap()) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(bottom = VfSpace.xxl),
    ) {
        com.vaultflow.shared.ui.kit.TileGrid(ids, columns = 2) { id, m ->
            val row = layout.moreRows.firstOrNull { it.id == id }
            val item = items.firstOrNull { it.id == id }
            com.vaultflow.shared.ui.kit.HubTile(
                title = row?.label?.of(lang) ?: item?.label ?: id,
                // Every tile gets a one-line description (screens audit 2026-12-26): configured caption, else the screen's subtitle.
                caption = row?.caption?.of(lang) ?: captions[id],
                icon = item?.icon ?: VfIcons.Command,
                onClick = { navigate(id) },
                modifier = m,
                badge = item?.count,
            )
        }
    }
}

/** Ctrl 1–9 → sidebar entries in order. */
private val NAV_DIGIT_KEYS = listOf(Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine)
