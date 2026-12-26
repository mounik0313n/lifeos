package com.vaultflow.shared.ui.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.onboarding.OnboardingService
import com.vaultflow.shared.onboarding.RescheduleOptions
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * The 3-minute setup, full screen (Desk window and phone). Pure view of [OnboardingUiState]; every action goes to
 * the [OnboardingController]. Step 1 name + language · 2 your day · 3 up to 3 goals · (health basics, when the
 * Health profile exists) · last: phone permissions + "Pair with laptop", or Desk facts.
 */
@Composable
fun OnboardingScreen(state: OnboardingUiState, controller: OnboardingController?) {
    // The language picked on step 1 applies at once to the setup chrome (and to the whole app after Finish).
    CompositionLocalProvider(LocalUiLang provides UiLang.fromCode(state.draft.language)) { OnboardingBody(state, controller) }
}

@Composable
private fun OnboardingBody(state: OnboardingUiState, controller: OnboardingController?) {
    val c = Vf.colors
    Box(Modifier.fillMaxSize().background(c.bg), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxSize().padding(horizontal = VfSpace.l, vertical = VfSpace.xl),
            verticalArrangement = Arrangement.spacedBy(VfSpace.m),
        ) {
            // Screens audit 2026-12-26: a step progress bar and a bigger step title (purpose in 3 seconds).
            com.vaultflow.shared.ui.kit.VfProgressBar(
                (state.stepIndex + 1).toFloat() / state.steps.size.coerceAtLeast(1),
                title = tr(S.OB_STEP, state.stepIndex + 1, state.steps.size),
                height = VfSpace.xs,
            )
            Text(tr(title(state.step)), style = Vf.type.headline, color = c.text)
            Text(subtitle(state.step, state.isPhone), style = Vf.type.body, color = c.textMuted)
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                when (state.step) {
                    OnboardingStep.ABOUT -> AboutStep(state, controller)
                    OnboardingStep.DAY -> DayStep(state, controller)
                    OnboardingStep.GOALS -> GoalsStep(state, controller)
                    OnboardingStep.HEALTH -> HealthStep(controller)
                    OnboardingStep.DEVICE -> if (state.isPhone) PhoneStep(state, controller) else DeskStep(state)
                }
                state.error?.let { Banner(it, tone = Tone.DANGER) }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (state.stepIndex > 0) VfButton(tr(S.OB_BACK), { controller?.back() }, kind = ButtonKind.GHOST, touch = state.isPhone)
                Spacer(Modifier.weight(1f))
                if (!state.isLast) VfButton(if (state.rerun) tr(S.C_CLOSE) else tr(S.OB_SKIP), { controller?.later() }, kind = ButtonKind.GHOST, touch = state.isPhone)
                Spacer(Modifier.width(VfSpace.s))
                if (state.isLast) {
                    VfButton(if (state.saving) tr(S.OB_SAVING) else tr(S.OB_FINISH), { controller?.finish() }, kind = ButtonKind.PRIMARY, enabled = !state.saving, icon = VfIcons.Check, touch = state.isPhone)
                } else {
                    VfButton(tr(S.OB_NEXT), { controller?.next() }, kind = ButtonKind.PRIMARY, touch = state.isPhone)
                }
            }
        }
    }
}

private fun title(step: OnboardingStep): S = when (step) {
    OnboardingStep.ABOUT -> S.OB_ABOUT
    OnboardingStep.DAY -> S.OB_DAY
    OnboardingStep.GOALS -> S.OB_GOALS
    OnboardingStep.HEALTH -> S.OB_HEALTH
    OnboardingStep.DEVICE -> S.OB_DEVICE
}

private fun subtitle(step: OnboardingStep, phone: Boolean): String = when (step) {
    OnboardingStep.ABOUT -> "About 3 minutes. Everything stays on your devices. You can change it later in Settings."
    OnboardingStep.DAY -> "Plans start when you wake and stop before you sleep. Deep work goes where you're sharpest."
    OnboardingStep.GOALS -> "Pick a few to start with, or write your own. You can add more any time."
    OnboardingStep.HEALTH -> "Add your height, weight and conditions so suggestions fit you. Skip if you like."
    OnboardingStep.DEVICE -> if (phone) "Allow what you want ${com.vaultflow.shared.AppBrand.NAME} to use. Each one is optional." else "What this laptop can do right now."
}

@Composable
private fun AboutStep(state: OnboardingUiState, controller: OnboardingController?) {
    VfCard {
        VfTextField(state.draft.displayName, { v -> controller?.edit { it.copy(displayName = v.take(OnboardingService.MAX_NAME)) } }, "Your first name", label = "What should I call you?")
        Spacer(Modifier.size(VfSpace.m))
        Label(tr(S.SET_LANGUAGE))
        Segmented(
            UiLang.entries.map { it.code to it.nativeName },
            state.draft.language,
            { v -> controller?.edit { it.copy(language = v) } },
            description = tr(S.SET_LANGUAGE),
        )
        Text(tr(S.SET_LANGUAGE_BODY), style = Vf.type.caption, color = Vf.colors.textFaint, modifier = Modifier.padding(top = VfSpace.xs))
    }
}

@Composable
private fun DayStep(state: OnboardingUiState, controller: OnboardingController?) {
    val d = state.draft
    VfCard {
        Label("I usually wake up at")
        TimeChips(WAKE_OPTIONS, d.wakeMin) { v -> controller?.edit { it.copy(wakeMin = v) } }
        Gap()
        Label("I go to sleep at")
        TimeChips(SLEEP_OPTIONS, d.sleepMin) { v -> controller?.edit { it.copy(sleepMin = v) } }
    }
    VfCard {
        Label("Work starts")
        TimeChips(WORK_START_OPTIONS, d.workStartMin) { v -> controller?.edit { it.copy(workStartMin = v) } }
        Gap()
        Label("Work ends")
        TimeChips(WORK_END_OPTIONS, d.workEndMin) { v -> controller?.edit { it.copy(workEndMin = v) } }
        Gap()
        Label("Work days")
        ChipRow {
            for ((i, name) in DAY_NAMES.withIndex()) {
                val day = i + 1
                VfChip(name, selected = day in d.workDays, tone = if (day in d.workDays) Tone.ACCENT else Tone.NEUTRAL, outlined = true, onClick = {
                    controller?.edit { a -> a.copy(workDays = if (day in a.workDays) a.workDays - day else a.workDays + day) }
                })
            }
        }
    }
    VfCard {
        Label("I'm sharpest in the")
        Segmented(
            listOf(DayProfile.PEAK_MORNING to "Morning", DayProfile.PEAK_AFTERNOON to "Afternoon", DayProfile.PEAK_EVENING to "Evening"),
            d.energyPeak,
            { v -> controller?.edit { it.copy(energyPeak = v) } },
            description = "Energy peak",
        )
    }
}

@Composable
private fun GoalsStep(state: OnboardingUiState, controller: OnboardingController?) {
    val picked = state.draft.goals
    VfCard {
        Label("Starter ideas")
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
            for (g in OnboardingService.STARTER_GOALS) {
                val on = picked.any { it.title.equals(g.title, true) }
                VfChip(g.title, selected = on, tone = if (on) Tone.ACCENT else Tone.NEUTRAL, outlined = true, icon = if (on) VfIcons.Check else VfIcons.Target, onClick = { controller?.toggleGoal(g) })
            }
        }
        Gap()
        Row(verticalAlignment = Alignment.CenterVertically) {
            VfTextField(state.goalInput, { controller?.setGoalInput(it) }, "Or write your own", Modifier.weight(1f), onSubmit = { controller?.addOwnGoal() })
            Spacer(Modifier.width(VfSpace.s))
            VfButton("Add", { controller?.addOwnGoal() }, enabled = picked.size < OnboardingService.MAX_GOALS, icon = VfIcons.Plus)
        }
    }
    if (picked.isNotEmpty()) {
        VfCard {
            Label("Your goals (${picked.size} of ${OnboardingService.MAX_GOALS})")
            for (g in picked) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(g.title, style = Vf.type.body, color = Vf.colors.text, modifier = Modifier.weight(1f))
                    VfButton("Remove", { controller?.toggleGoal(g) }, kind = ButtonKind.GHOST, compact = true)
                }
            }
        }
    }
}

@Composable
private fun HealthStep(controller: OnboardingController?) {
    VfCard {
        Text("Your health details stay encrypted on your devices and are never sent anywhere.", style = Vf.type.body, color = Vf.colors.textMuted)
        Gap()
        VfButton("Open health profile", { controller?.openHealthProfile?.invoke() }, icon = VfIcons.Activity)
    }
}

@Composable
private fun PhoneStep(state: OnboardingUiState, controller: OnboardingController?) {
    VfCard {
        for ((i, p) in state.permissions.withIndex()) {
            if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.s))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (p.granted) VfIcons.Check else VfIcons.Dot, null, tint = if (p.granted) Vf.colors.success else Vf.colors.textFaint, modifier = Modifier.size(VfSize.iconM))
                Spacer(Modifier.width(VfSpace.m))
                Column(Modifier.weight(1f)) {
                    Text(p.title, style = Vf.type.bodyStrong, color = Vf.colors.text)
                    Text(p.why, style = Vf.type.bodySmall, color = Vf.colors.textMuted)
                }
                if (p.granted) VfChip("On", tone = Tone.SUCCESS) else VfButton("Allow", { controller?.requestPermission(p.id) }, compact = true)
            }
        }
        if (state.permissions.isEmpty()) Text("Checking permissions…", style = Vf.type.bodySmall, color = Vf.colors.textMuted)
        Gap()
        VfButton("Check again", { controller?.refreshDevice() }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
    }
    if (state.canPair) {
        VfCard {
            Text("Pair with your laptop", style = Vf.type.bodyStrong, color = Vf.colors.text)
            Text("Scan the QR code from ${com.vaultflow.shared.AppBrand.NAME} on your laptop (Sync). Your phone and laptop then sync over your Wi-Fi only.", style = Vf.type.bodySmall, color = Vf.colors.textMuted)
            Gap()
            VfButton("Pair with laptop", { controller?.pairWithLaptop() }, icon = VfIcons.Link, touch = true)
        }
    }
}

@Composable
private fun DeskStep(state: OnboardingUiState) {
    VfCard {
        for ((i, f) in state.facts.withIndex()) {
            if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.s))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(f.label, style = Vf.type.bodyStrong, color = Vf.colors.text, modifier = Modifier.weight(1f))
                VfChip(f.value, tone = if (f.ok) Tone.NEUTRAL else Tone.WARNING)
            }
        }
        if (state.facts.isEmpty()) Text("Everything runs on this laptop. Open Settings any time to change your setup.", style = Vf.type.bodySmall, color = Vf.colors.textMuted)
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = Vf.type.label, color = Vf.colors.textMuted, modifier = Modifier.padding(bottom = VfSpace.xs))
}

@Composable
private fun Gap() = Spacer(Modifier.size(VfSpace.m))

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    // Wraps instead of scrolling sideways, so no option is cut off at the card edge.
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) { content() }
}

@Composable
private fun TimeChips(options: List<Int>, selected: Int, onSelect: (Int) -> Unit) {
    ChipRow {
        val all = if (selected in options) options else (options + selected).sorted()
        for (m in all) VfChip(RescheduleOptions.clock12(m), selected = m == selected, tone = if (m == selected) Tone.ACCENT else Tone.NEUTRAL, outlined = true, onClick = { onSelect(m) })
    }
}

private val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
private val WAKE_OPTIONS = listOf(5 * 60, 5 * 60 + 30, 6 * 60, 6 * 60 + 30, 7 * 60, 7 * 60 + 30, 8 * 60, 9 * 60, 10 * 60)
private val SLEEP_OPTIONS = listOf(21 * 60, 21 * 60 + 30, 22 * 60, 22 * 60 + 30, 23 * 60, 23 * 60 + 30, 0, 60)
private val WORK_START_OPTIONS = listOf(7 * 60, 8 * 60, 9 * 60, 10 * 60, 11 * 60, 12 * 60)
private val WORK_END_OPTIONS = listOf(15 * 60, 16 * 60, 17 * 60, 18 * 60, 19 * 60, 20 * 60, 21 * 60)
