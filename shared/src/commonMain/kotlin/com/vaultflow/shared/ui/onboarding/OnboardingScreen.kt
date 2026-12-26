package com.vaultflow.shared.ui.onboarding

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.onboarding.OnboardingAnswers
import com.vaultflow.shared.onboarding.OnboardingService
import com.vaultflow.shared.onboarding.RescheduleOptions
import com.vaultflow.shared.onboarding.UserProfile
import com.vaultflow.shared.ui.i18n.LocalUiLang
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfIconButton
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.theme.SaathiMark
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * First-run setup, full screen (Desk window and phone): four calm steps on near-black, one lime accent.
 * 1 Welcome (name, language, privacy promise) · 2 Your day (four times) · 3 three things for today ·
 * 4 Done ("Plan my day", then quiet links to pairing and Life → My health). Pure view of [OnboardingUiState];
 * every action goes to the [OnboardingController]. All text comes from `S.OB_*` (EN / TE / HI).
 */
@Composable
fun OnboardingScreen(state: OnboardingUiState, controller: OnboardingController?) {
    // The language picked on step 1 applies at once to the setup (and to the whole app once it is saved).
    CompositionLocalProvider(LocalUiLang provides UiLang.fromCode(state.draft.language)) { OnboardingBody(state, controller) }
}

@Composable
private fun OnboardingBody(state: OnboardingUiState, controller: OnboardingController?) {
    val c = Vf.colors
    val touch = state.isPhone
    Box(Modifier.fillMaxSize().background(c.bg), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxSize().padding(horizontal = VfSpace.xxl, vertical = VfSpace.xxl),
        ) {
            // Top: the mark, the four step dots, Skip (every step).
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SaathiMark(VfSpace.xxl)
                Spacer(Modifier.width(VfSpace.m))
                StepDots(state)
                Spacer(Modifier.weight(1f))
                VfButton(if (state.rerun) tr(S.C_CLOSE) else tr(S.OB_SKIP), { controller?.later() }, kind = ButtonKind.GHOST, compact = true, touch = touch)
            }
            Spacer(Modifier.height(VfSpace.huge))
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(VfSpace.l),
            ) {
                when (state.step) {
                    OnboardingStep.WELCOME -> WelcomeStep(state, controller)
                    OnboardingStep.DAY -> DayStep(state, controller)
                    OnboardingStep.THINGS -> ThingsStep(state, controller)
                    OnboardingStep.DONE -> DoneStep(state, controller)
                }
                state.error?.let { Banner(tr(it), tone = Tone.DANGER) }
                Spacer(Modifier.height(VfSpace.s))
            }
            if (state.step != OnboardingStep.DONE) {
                Spacer(Modifier.height(VfSpace.l))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (state.stepIndex > 0) VfButton(tr(S.OB_BACK), { controller?.back() }, kind = ButtonKind.GHOST, touch = touch)
                    Spacer(Modifier.weight(1f))
                    VfButton(
                        if (state.saving) tr(S.OB_SAVING) else tr(S.OB_NEXT),
                        { controller?.next() },
                        kind = ButtonKind.PRIMARY,
                        enabled = !state.saving,
                        touch = touch,
                    )
                }
            }
        }
    }
}

/** Four dots; the current step is a short lime bar, done steps are lime dots, the rest faint. */
@Composable
private fun StepDots(state: OnboardingUiState) {
    val c = Vf.colors
    val label = tr(S.OB_STEP, state.stepIndex + 1, state.steps.size)
    Row(Modifier.semantics { contentDescription = label }, horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        for (i in state.steps.indices) {
            val current = i == state.stepIndex
            Box(
                Modifier.height(VfSize.dot).width(if (current) VfSpace.xl else VfSize.dot).clip(CircleShape)
                    .background(if (i <= state.stepIndex) c.accent else c.borderStrong),
            )
        }
    }
}

@Composable
private fun Heading(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        Text(title, style = Vf.type.display, color = Vf.colors.text)
        Text(body, style = Vf.type.body.copy(fontSize = Vf.type.title.fontSize, lineHeight = Vf.type.title.lineHeight), color = Vf.colors.textMuted)
    }
}

@Composable
private fun BigCard(content: @Composable ColumnScope.() -> Unit) = VfCard(padding = VfSpace.xl, content = content)

@Composable
private fun FieldLabel(text: String) {
    Text(text, style = Vf.type.label, color = Vf.colors.textMuted, modifier = Modifier.padding(bottom = VfSpace.s))
}

// --- 1 Welcome ---------------------------------------------------------------------------------------------------

@Composable
private fun WelcomeStep(state: OnboardingUiState, controller: OnboardingController?) {
    val c = Vf.colors
    Heading(tr(S.OB_WELCOME), tr(S.OB_WELCOME_BODY))
    Row(
        Modifier.clip(VfRadius.pill).background(c.accentSoft).padding(horizontal = VfSpace.m, vertical = VfSpace.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(VfIcons.Lock, null, tint = c.accent, modifier = Modifier.size(VfSize.iconS))
        Spacer(Modifier.width(VfSpace.s))
        Text(tr(S.OB_PRIVACY), style = Vf.type.bodyStrong, color = c.text)
    }
    BigCard {
        FieldLabel(tr(S.OB_NAME))
        VfTextField(
            state.draft.displayName,
            { v -> controller?.edit { it.copy(displayName = v.take(OnboardingService.MAX_NAME)) } },
            tr(S.OB_NAME_HINT),
            large = true,
            onSubmit = { controller?.next() },
        )
        Spacer(Modifier.height(VfSpace.xl))
        FieldLabel(tr(S.SET_LANGUAGE))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (l in UiLang.entries) {
                LanguageTile(l.nativeName, selected = l.code == state.draft.language, modifier = Modifier.weight(1f)) {
                    controller?.edit { it.copy(language = l.code) }
                }
            }
        }
    }
}

/** One big language choice (native name); the picked one is lime-tinted with a lime hairline. */
@Composable
private fun LanguageTile(name: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = Vf.colors
    Box(
        modifier.height(VfSize.touch).clip(VfRadius.m)
            .background(if (selected) c.accentSoft else c.sunken)
            .border(VfSize.hairline, if (selected) c.accent else c.border, VfRadius.m)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = name },
        contentAlignment = Alignment.Center,
    ) {
        Text(name, style = if (selected) Vf.type.bodyStrong else Vf.type.body, color = if (selected) c.text else c.textMuted, maxLines = 1)
    }
}

// --- 2 Your day --------------------------------------------------------------------------------------------------

@Composable
private fun DayStep(state: OnboardingUiState, controller: OnboardingController?) {
    val d = state.draft
    Heading(tr(S.OB_DAY), tr(S.OB_DAY_BODY))
    BigCard {
        DayBar(d)
        Spacer(Modifier.height(VfSpace.l))
        val rows = listOf(
            Triple(UserProfile.F_WAKE, S.OB_WAKE, VfIcons.Sun) to d.wakeMin,
            Triple(UserProfile.F_WORK_START, S.OB_WORK_START, VfIcons.Play) to d.workStartMin,
            Triple(UserProfile.F_WORK_END, S.OB_WORK_END, VfIcons.Check) to d.workEndMin,
            Triple(UserProfile.F_SLEEP, S.OB_SLEEP, VfIcons.Moon) to d.sleepMin,
        )
        for ((i, row) in rows.withIndex()) {
            val (meta, minute) = row
            if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.s))
            TimeRow(meta.third, tr(meta.second), minute, touch = state.isPhone) { delta -> controller?.shiftTime(meta.first, delta) }
        }
    }
}

/** A 24-hour strip: the awake window (soft lime) with the work hours (solid lime) inside it. */
@Composable
private fun DayBar(d: OnboardingAnswers) {
    val c = Vf.colors
    Canvas(Modifier.fillMaxWidth().height(VfSpace.s)) {
        val w = size.width
        val h = size.height
        val r = CornerRadius(h / 2, h / 2)
        fun x(min: Int) = w * (min.coerceIn(0, DAY) / DAY.toFloat())
        drawRoundRect(c.sunken, size = Size(w, h), cornerRadius = r)
        val awakeEnd = if (d.sleepMin <= d.wakeMin) DAY else d.sleepMin
        drawRoundRect(c.accentSoft, topLeft = Offset(x(d.wakeMin), 0f), size = Size(x(awakeEnd) - x(d.wakeMin), h), cornerRadius = r)
        if (d.workEndMin > d.workStartMin) {
            drawRoundRect(c.accent, topLeft = Offset(x(d.workStartMin), 0f), size = Size(x(d.workEndMin) - x(d.workStartMin), h), cornerRadius = r)
        }
    }
}

@Composable
private fun TimeRow(icon: ImageVector, label: String, minute: Int, touch: Boolean, onShift: (Int) -> Unit) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(VfSize.ring - VfSpace.s).clip(CircleShape).background(c.accentSoft), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = c.accent, modifier = Modifier.size(VfSize.iconM))
        }
        Spacer(Modifier.width(VfSpace.m))
        Text(label, style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        val earlier = tr(S.OB_EARLIER)
        val later = tr(S.OB_LATER)
        VfIconButton(VfIcons.ChevronRight, "$earlier · $label", { onShift(-STEP_MIN) }, modifier = Modifier.rotate(180f), size = if (touch) VfSize.touch else VfSize.control)
        Text(
            RescheduleOptions.clock12(minute),
            style = Vf.type.title.copy(fontFeatureSettings = "tnum"),
            color = c.text,
            modifier = Modifier.widthIn(min = 84.dp).padding(horizontal = VfSpace.xs),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        VfIconButton(VfIcons.ChevronRight, "$later · $label", { onShift(STEP_MIN) }, size = if (touch) VfSize.touch else VfSize.control)
    }
}

// --- 3 Three things ----------------------------------------------------------------------------------------------

@Composable
private fun ThingsStep(state: OnboardingUiState, controller: OnboardingController?) {
    val c = Vf.colors
    Heading(tr(S.OB_THINGS), tr(S.OB_THINGS_BODY))
    BigCard {
        val hints = listOf(S.OB_THING_HINT_1, S.OB_THING_HINT_2, S.OB_THING_HINT_3)
        var n = 0
        for (t in state.saved) {
            if (n > 0) Spacer(Modifier.height(VfSpace.m))
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(VfSize.avatar).clip(CircleShape).background(c.accent), contentAlignment = Alignment.Center) {
                    Icon(VfIcons.Check, null, tint = c.onAccent, modifier = Modifier.size(VfSize.iconS))
                }
                Spacer(Modifier.width(VfSpace.m))
                Text(t, style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(tr(S.OB_SAVED), style = Vf.type.caption, color = c.textMuted)
            }
            n++
        }
        for ((i, text) in state.things.withIndex()) {
            if (n > 0) Spacer(Modifier.height(VfSpace.m))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(VfSize.avatar).clip(CircleShape).border(VfSize.hairline, c.borderStrong, CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Text("${n + 1}", style = Vf.type.label, color = c.textMuted) }
                Spacer(Modifier.width(VfSpace.m))
                VfTextField(text, { controller?.setThing(i, it) }, tr(hints[n.coerceAtMost(hints.lastIndex)]), Modifier.weight(1f), large = true, onSubmit = { controller?.saveThing(i) })
            }
            n++
        }
    }
}

// --- 4 Done ------------------------------------------------------------------------------------------------------

@Composable
private fun DoneStep(state: OnboardingUiState, controller: OnboardingController?) {
    val c = Vf.colors
    val d = state.draft
    Box(Modifier.size(VfSize.ringL).clip(CircleShape).background(c.accent), contentAlignment = Alignment.Center) {
        Icon(VfIcons.Check, null, tint = c.onAccent, modifier = Modifier.size(VfSize.iconL + VfSpace.s))
    }
    val name = d.displayName.trim()
    Heading(if (name.isEmpty()) tr(S.OB_DONE) else tr(S.OB_DONE_NAMED, name), tr(S.OB_DONE_BODY))
    BigCard {
        SummaryRow(tr(S.OB_DONE_DAY), "${RescheduleOptions.clock12(d.wakeMin)} – ${RescheduleOptions.clock12(d.sleepMin)}")
        VfDivider(Modifier.padding(vertical = VfSpace.m))
        SummaryRow(tr(S.OB_DONE_WORK), "${RescheduleOptions.clock12(d.workStartMin)} – ${RescheduleOptions.clock12(d.workEndMin)}")
        VfDivider(Modifier.padding(vertical = VfSpace.m))
        Text(tr(S.OB_DONE_TODAY), style = Vf.type.bodyStrong, color = c.textMuted)
        Spacer(Modifier.height(VfSpace.s))
        if (state.saved.isEmpty()) Text(tr(S.OB_DONE_NONE), style = Vf.type.body, color = c.textFaint)
        for (t in state.saved) {
            Row(Modifier.padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(VfSize.dot).clip(CircleShape).background(c.accent))
                Spacer(Modifier.width(VfSpace.m))
                Text(t, style = Vf.type.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    VfButton(
        if (state.planning) tr(S.OB_PLANNING) else tr(S.OB_PLAN_MY_DAY),
        { controller?.planMyDay() },
        modifier = Modifier.fillMaxWidth(),
        kind = ButtonKind.PRIMARY,
        enabled = !state.planning,
        icon = VfIcons.Plan,
        touch = true,
    )
    Column {
        if (state.canPair) {
            QuietLink(VfIcons.Link, if (state.isPhone) tr(S.OB_CONNECT_LAPTOP) else tr(S.OB_CONNECT_PHONE), tr(S.OB_CONNECT_BODY)) { controller?.connectDevice() }
        }
        QuietLink(VfIcons.Activity, tr(S.OB_HEALTH_LATER), null) { controller?.openHealthLater() }
    }
}

@Composable
private fun SummaryRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Vf.type.bodyStrong, color = Vf.colors.textMuted, modifier = Modifier.weight(1f))
        Text(value, style = Vf.type.title.copy(fontFeatureSettings = "tnum"), color = Vf.colors.text)
    }
}

/** A quiet text row (no card, no fill): icon · title (+ caption) · chevron. */
@Composable
private fun QuietLink(icon: ImageVector, title: String, caption: String?, onClick: () -> Unit) {
    val c = Vf.colors
    Row(
        Modifier.fillMaxWidth().clip(VfRadius.m).clickable(role = Role.Button, onClick = onClick).padding(horizontal = VfSpace.xs, vertical = VfSpace.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconM))
        Spacer(Modifier.width(VfSpace.m))
        Column(Modifier.weight(1f)) {
            Text(title, style = Vf.type.bodyStrong, color = c.text)
            if (caption != null) Text(caption, style = Vf.type.bodySmall, color = c.textMuted)
        }
        Icon(VfIcons.ChevronRight, null, tint = c.textFaint, modifier = Modifier.size(VfSize.iconS))
    }
}

private const val STEP_MIN = 30
private const val DAY = 24 * 60
