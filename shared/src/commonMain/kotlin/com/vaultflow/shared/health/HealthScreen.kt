package com.vaultflow.shared.health

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.companion.CheckinCards
import com.vaultflow.shared.companion.CheckinDue
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Gap
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfCheck
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.serialization.json.JsonPrimitive

const val HEALTH_DESTINATION_ID = "my-health"

/** Sidebar / phone "More" entry for the health profile + companion screen (shared by Desk and phone). */
fun healthDestination(content: @Composable () -> Unit) = ExtraDestination(
    nav = NavItem(HEALTH_DESTINATION_ID, "My health", VfIcons.Activity, group = "Library"),
    title = "My health",
    subtitle = "Profile, vitals and daily check-ins · stays on your devices",
    content = content,
)

/** Live screen bound to a [HealthController]. */
@Composable
fun HealthPanel(controller: HealthController) {
    val s by controller.state.collectAsState()
    LaunchedEffect(controller) { controller.refresh() }
    HealthScreen(s, controller::handle)
}

/** Stateless health screen: everything comes from [state]; every change is a [HealthAction]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HealthScreen(state: HealthUiState, onAction: (HealthAction) -> Unit, initialPeriod: com.vaultflow.shared.ui.kit.Period = com.vaultflow.shared.ui.kit.Period.DAY) {
    val v = state.view
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge)) {
        Column(Modifier.widthIn(max = 1600.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
            state.message?.let { msg ->
                Banner(msg, tone = if (v?.cards?.any { msg == it.flag.message } == true) Tone.WARNING else Tone.INFO) {
                    if (state.undo.isNotEmpty() || state.lifeUndo.isNotEmpty()) VfButton("Undo", { onAction(HealthAction.Undo) }, compact = true, kind = ButtonKind.GHOST, icon = VfIcons.Undo)
                    VfButton("OK", { onAction(HealthAction.DismissMessage) }, compact = true, kind = ButtonKind.GHOST)
                }
            }
            if (v == null) {
                Text("Loading…", style = Vf.type.body, color = Vf.colors.textMuted)
                return@Column
            }
            com.vaultflow.shared.sleep.SleepCard(v.sleep, { onAction(HealthAction.Sleep(it)) }) // tracked sleep (phone screen-off time)
            HealthDashboardSection(v, onAction, initialPeriod)
            Text("Profile & records", style = Vf.type.headline, color = Vf.colors.text, modifier = Modifier.padding(top = VfSpace.m))
            // Two columns on wide windows (Desk, tablet), one on phones.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val cards: List<@Composable () -> Unit> = listOf(
                    { CheckinCard(v, onAction) }, { QuickLogCard(v, onAction) }, { BmiCard(v, onAction) }, { TargetsCard(v, onAction) },
                    { VitalsCard(v) }, { ConditionsCard(v, onAction) }, { RoutinesCard(v, onAction) }, { VisitsCard(v, onAction) },
                    { EmergencyCard(v, onAction) }, { WeeklyCard(v) }, { PrivacyCard(v, onAction) },
                )
                if (maxWidth >= 900.dp) {
                    Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                        for (col in 0..1) Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                            cards.filterIndexed { i, _ -> i % 2 == col }.forEach { it() }
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.m)) { cards.forEach { it() } }
                }
            }
            Text(HealthMath.DISCLAIMER, style = Vf.type.caption, color = Vf.colors.textFaint)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScaleRow(label: String, value: Int?, onPick: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        Text(label, style = Vf.type.bodySmall, color = Vf.colors.textMuted, modifier = Modifier.width(72.dp))
        for (i in 1..5) VfChip(i.toString(), selected = value == i, onClick = { onPick(i) })
    }
}

@Composable
private fun CheckinCard(v: HealthView, onAction: (HealthAction) -> Unit) {
    val due = v.checkinDue
    VfCard(raised = due != null) {
        SectionHeader("Daily check-in", caption = due?.let(CheckinCards::prompt) ?: "Morning: sleep + energy · evening: mood + one line")
        var sleep by remember(v.morningToday) { mutableStateOf(v.morningToday?.v1?.toInt()) }
        var energy by remember(v.morningToday) { mutableStateOf(v.morningToday?.v2?.toInt()) }
        var mood by remember(v.eveningToday) { mutableStateOf(v.eveningToday?.v3?.toInt()) }
        var journal by remember(v.eveningToday) { mutableStateOf(v.eveningToday?.note ?: "") }
        if (due != CheckinDue.EVENING) {
            ScaleRow("Sleep", sleep) { sleep = it }
            ScaleRow("Energy", energy) { energy = it }
            Gap(VfSpace.xs)
            VfButton(if (v.morningToday == null) "Save morning" else "Update morning", { onAction(HealthAction.CheckIn(HealthRoutines.CHECKIN_MORNING, a = sleep, b = energy)) },
                enabled = sleep != null || energy != null, kind = if (due == CheckinDue.MORNING) ButtonKind.PRIMARY else ButtonKind.SECONDARY, compact = true)
            Gap(VfSpace.s)
        }
        ScaleRow("Mood", mood) { mood = it }
        VfTextField(journal, { journal = it.take(HealthService.MAX_JOURNAL) }, placeholder = "One line about today (stays private)", modifier = Modifier.fillMaxWidth())
        Gap(VfSpace.xs)
        VfButton(if (v.eveningToday == null) "Save evening" else "Update evening", { onAction(HealthAction.CheckIn(HealthRoutines.CHECKIN_EVENING, c = mood, journal = journal)) },
            enabled = mood != null, kind = if (due == CheckinDue.EVENING) ButtonKind.PRIMARY else ButtonKind.SECONDARY, compact = true)
    }
}

@Composable
private fun QuickLogCard(v: HealthView, onAction: (HealthAction) -> Unit) {
    VfCard {
        SectionHeader("Log a reading", caption = "bp 130/85 · sugar 110 fasting · weight 72.5 · spo2 97 · mood 4")
        var text by remember { mutableStateOf("") }
        val submit = { if (text.isNotBlank()) { onAction(HealthAction.QuickLog(text)); text = "" } }
        VfTextField(text, { text = it }, placeholder = "e.g. bp 130/85 vachindi", modifier = Modifier.fillMaxWidth(), onSubmit = submit,
            trailing = { VfButton("Log", submit, compact = true, kind = ButtonKind.PRIMARY, enabled = text.isNotBlank()) })
        for (c in v.cards) {
            Gap(VfSpace.s)
            Banner(c.flag.message, tone = Tone.WARNING)
        }
    }
}

@Composable
private fun BmiGauge(bmi: BmiResult) {
    val c = Vf.colors
    val lo = 15.0
    val hi = 35.0
    Canvas(Modifier.fillMaxWidth().height(14.dp)) {
        fun x(b: Double) = (((b - lo) / (hi - lo)).coerceIn(0.0, 1.0) * size.width).toFloat()
        // Solid theme: healthy = accent, under = grey; only the ranges above healthy use status colours.
        val bands = listOf(lo to bmi.healthyMin to c.borderStrong, bmi.healthyMin to bmi.healthyMax to c.accent, bmi.healthyMax to bmi.overweightMax to c.warning, bmi.overweightMax to hi to c.danger)
        for ((range, color) in bands) {
            drawRoundRect(color.copy(alpha = 0.55f), Offset(x(range.first), size.height * 0.3f), Size(x(range.second) - x(range.first), size.height * 0.4f), CornerRadius(4f, 4f))
        }
        val mx = x(bmi.bmi)
        drawCircle(c.text, radius = size.height / 2, center = Offset(mx, size.height / 2))
        drawCircle(c.bg, radius = size.height / 4, center = Offset(mx, size.height / 2))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BmiCard(v: HealthView, onAction: (HealthAction) -> Unit) {
    val p = v.profile
    VfCard {
        SectionHeader("Body", caption = v.bmi?.let { "BMI ${HealthMath.fmt(it.bmi)} · ${it.category.label} (${if (it.standard == BmiStandard.ASIAN) "Asian" else "WHO"} cut-offs)" } ?: "Add height and log a weight to see your BMI")
        v.bmi?.let {
            BmiGauge(it)
            v.healthyWeightKg?.let { (a, b) -> Text("Healthy weight for your height: ${HealthMath.fmt(a)}–${HealthMath.fmt(b)} kg", style = Vf.type.bodySmall, color = Vf.colors.textMuted) }
        }
        v.waistNote?.let { Text(it, style = Vf.type.bodySmall, color = Vf.colors.warning) }
        Gap(VfSpace.s)
        var height by remember(p.heightCm) { mutableStateOf(p.heightCm?.let(HealthMath::fmt) ?: "") }
        var weight by remember(v.latestWeightKg) { mutableStateOf("") }
        var birth by remember(p.birthYear) { mutableStateOf(p.birthYear?.toString() ?: "") }
        var waist by remember(p.waistCm) { mutableStateOf(p.waistCm?.let(HealthMath::fmt) ?: "") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfTextField(height, { height = it }, placeholder = "cm", label = "Height", modifier = Modifier.width(110.dp))
            VfTextField(weight, { weight = it }, placeholder = v.latestWeightKg?.let { "${HealthMath.fmt(it)} kg" } ?: "kg", label = "Weight today", modifier = Modifier.width(120.dp))
            VfTextField(birth, { birth = it }, placeholder = "yyyy", label = "Birth year", modifier = Modifier.width(110.dp))
            VfTextField(waist, { waist = it }, placeholder = "cm (optional)", label = "Waist", modifier = Modifier.width(130.dp))
        }
        Gap(VfSpace.s)
        Segmented(HealthFields.SEXES.map { it to it.replaceFirstChar(Char::uppercase) }, p.sex, { onAction(HealthAction.SaveProfile(mapOf(HealthFields.SEX to JsonPrimitive(it)))) }, description = "Sex")
        Gap(VfSpace.xs)
        Segmented(HealthFields.ACTIVITY_LEVELS.map { it to it.replaceFirstChar(Char::uppercase) }, p.activity, { onAction(HealthAction.SaveProfile(mapOf(HealthFields.ACTIVITY to JsonPrimitive(it)))) }, description = "Activity")
        Gap(VfSpace.xs)
        Segmented(listOf("asian" to "Asian cut-offs", "who" to "WHO cut-offs"), if (p.bmiStandard == BmiStandard.ASIAN) "asian" else "who", { onAction(HealthAction.SaveProfile(mapOf(HealthFields.BMI_STANDARD to JsonPrimitive(it)))) }, description = "BMI standard")
        Gap(VfSpace.s)
        VfButton("Save", {
            val values = buildMap {
                height.toDoubleOrNull()?.takeIf { it in 90.0..250.0 }?.let { put(HealthFields.HEIGHT_CM, JsonPrimitive(it)) }
                birth.toIntOrNull()?.takeIf { it in 1900..2030 }?.let { put(HealthFields.BIRTH_YEAR, JsonPrimitive(it)) }
                waist.toDoubleOrNull()?.takeIf { it in 40.0..200.0 }?.let { put(HealthFields.WAIST_CM, JsonPrimitive(it)) }
            }
            if (values.isNotEmpty()) onAction(HealthAction.SaveProfile(values))
            weight.toDoubleOrNull()?.let { onAction(HealthAction.QuickLog("weight $it")) }
            weight = ""
        }, kind = ButtonKind.PRIMARY, compact = true)
    }
}

@Composable
private fun TargetsCard(v: HealthView, onAction: (HealthAction) -> Unit) {
    val p = v.profile
    VfCard {
        SectionHeader("Daily targets", caption = "Suggestions from your profile — accept the ones you want")
        for (s in v.suggestions) {
            val accepted = when (s.key) {
                HealthFields.TARGET_STEPS -> p.targetSteps?.toDouble()
                HealthFields.TARGET_WATER_ML -> p.targetWaterMl?.toDouble()
                HealthFields.TARGET_PROTEIN_G -> p.targetProteinG?.toDouble()
                HealthFields.TARGET_SLEEP_H -> p.targetSleepH
                else -> null
            }
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    val name = when (s.key) {
                        HealthFields.TARGET_STEPS -> "Steps"
                        HealthFields.TARGET_WATER_ML -> "Water"
                        HealthFields.TARGET_PROTEIN_G -> "Protein"
                        else -> "Sleep"
                    }
                    Text(name + (s.value?.let { " · ${HealthMath.fmt(it)} ${s.unit}" } ?: ""), style = Vf.type.bodyStrong, color = Vf.colors.text)
                    Text(s.caution ?: "Formula: ${s.formula}", style = Vf.type.caption, color = if (s.caution != null) Vf.colors.warning else Vf.colors.textMuted)
                    accepted?.let { Text("Your target: ${HealthMath.fmt(it)} ${s.unit}", style = Vf.type.caption, color = Vf.colors.success) }
                }
                if (s.value != null && accepted != s.value) VfButton("Accept", { onAction(HealthAction.AcceptTarget(s)) }, compact = true)
            }
        }
        Text(HealthMath.DISCLAIMER, style = Vf.type.caption, color = Vf.colors.textFaint)
    }
}

@Composable
private fun VitalsCard(v: HealthView) {
    VfCard {
        SectionHeader("Trends", caption = "Last 30 days")
        if (v.vitals.isEmpty()) Text("No readings yet. Log one above.", style = Vf.type.bodySmall, color = Vf.colors.textMuted)
        for (s in v.vitals) {
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.width(130.dp)) {
                    Text(VitalKind.label(s.kind), style = Vf.type.bodySmall, color = Vf.colors.textMuted)
                    Text(s.latest?.reading()?.display() ?: "—", style = Vf.type.bodyStrong, color = if (s.latestFlag != null) Vf.colors.warning else Vf.colors.text)
                }
                Box(Modifier.weight(1f)) { com.vaultflow.shared.ui.kit.Sparkline(s.points.map { it.second }, Modifier.fillMaxWidth().height(28.dp), description = VitalKind.label(s.kind) + " trend") }
                Text("${s.points.size}×", style = Vf.type.caption, color = Vf.colors.textFaint, modifier = Modifier.padding(start = VfSpace.s))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConditionsCard(v: HealthView, onAction: (HealthAction) -> Unit) {
    VfCard {
        SectionHeader("Conditions & allergies", caption = "Tap × to remove · nothing here is shared")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
            for (c in v.conditions) VfChip("${c.label}  ×", tone = Tone.ACCENT, selected = true, onClick = { onAction(HealthAction.Remove(c.id)) })
            for (a in v.allergies) VfChip("Allergy: ${a.label}  ×", tone = Tone.WARNING, selected = true, onClick = { onAction(HealthAction.Remove(a.id)) })
        }
        Gap(VfSpace.s)
        val have = v.conditions.map { it.subkind }.toSet()
        FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
            for ((key, label) in ConditionPresets.ALL.filter { it.first !in have }) VfChip("+ $label", outlined = true, onClick = { onAction(HealthAction.AddCondition(key, label)) })
        }
        Gap(VfSpace.s)
        var other by remember { mutableStateOf("") }
        var allergy by remember { mutableStateOf("") }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfTextField(other, { other = it }, placeholder = "Other condition", modifier = Modifier.weight(1f), onSubmit = { onAction(HealthAction.AddCondition(null, other)); other = "" })
            VfTextField(allergy, { allergy = it }, placeholder = "Allergy", modifier = Modifier.weight(1f), onSubmit = { onAction(HealthAction.AddAllergy(allergy)); allergy = "" })
        }
    }
}

@Composable
private fun RoutinesCard(v: HealthView, onAction: (HealthAction) -> Unit) {
    VfCard {
        SectionHeader("Reminders", caption = "Off until you turn them on · uses your normal reminders")
        for (r in v.routines.filter { it.suggested || it.enabled }) {
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                VfCheck(r.enabled, { onAction(HealthAction.SetRoutine(r.routine.key, !r.enabled)) }, description = r.routine.title)
                Gap(VfSpace.s)
                Text("  ${r.routine.title}", style = Vf.type.body, color = Vf.colors.text, modifier = Modifier.weight(1f))
                Text(r.routine.time + if (r.routine.rrule.contains("WEEKLY")) " Sun" else " daily", style = Vf.type.caption, color = Vf.colors.textMuted)
            }
        }
    }
}

@Composable
private fun VisitsCard(v: HealthView, onAction: (HealthAction) -> Unit) {
    VfCard {
        SectionHeader("Doctor visits", count = v.visits.size)
        for (visit in v.visits.take(5)) {
            Text(visit.label + (visit.followUpAt?.let { " · follow-up set" } ?: ""), style = Vf.type.bodySmall, color = Vf.colors.text)
        }
        var label by remember { mutableStateOf("") }
        var follow by remember { mutableStateOf<Int?>(null) }
        VfTextField(label, { label = it }, placeholder = "Visit (e.g. Dr. Rao, sugar review)", modifier = Modifier.fillMaxWidth())
        Gap(VfSpace.xs)
        Segmented(listOf(0 to "No follow-up", 7 to "1 week", 30 to "1 month", 90 to "3 months"), follow ?: 0, { follow = it.takeIf { d -> d > 0 } }, description = "Follow-up")
        Gap(VfSpace.xs)
        VfButton("Save visit", { onAction(HealthAction.AddVisit(label, follow)); label = ""; follow = null }, enabled = label.isNotBlank(), compact = true)
    }
}

@Composable
private fun EmergencyCard(v: HealthView, onAction: (HealthAction) -> Unit) {
    val p = v.profile
    VfCard {
        SectionHeader("Emergency card")
        Text(
            listOfNotNull(
                p.bloodGroup?.let { "Blood group $it" },
                v.allergies.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "Allergies: ") { it.label },
                v.conditions.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "Conditions: ") { it.label },
                p.emergencyName?.let { "Contact: $it" + (p.emergencyRelation?.let { r -> " ($r)" } ?: "") + (p.emergencyPhone?.let { ph -> " · $ph" } ?: "") },
            ).joinToString("\n").ifEmpty { "Add a blood group and an emergency contact." },
            style = Vf.type.body, color = Vf.colors.text,
        )
        Gap(VfSpace.s)
        Segmented(HealthFields.BLOOD_GROUPS.map { it to it }, p.bloodGroup, { onAction(HealthAction.SaveProfile(mapOf(HealthFields.BLOOD_GROUP to JsonPrimitive(it)))) }, description = "Blood group")
        Gap(VfSpace.s)
        var name by remember(p.emergencyName) { mutableStateOf(p.emergencyName ?: "") }
        var rel by remember(p.emergencyRelation) { mutableStateOf(p.emergencyRelation ?: "") }
        var phone by remember(p.emergencyPhone) { mutableStateOf(p.emergencyPhone ?: "") }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfTextField(name, { name = it }, placeholder = "Name", modifier = Modifier.weight(1f))
            VfTextField(rel, { rel = it }, placeholder = "Relation", modifier = Modifier.weight(1f))
            VfTextField(phone, { phone = it }, placeholder = "Phone (optional)", modifier = Modifier.weight(1f))
        }
        Gap(VfSpace.xs)
        VfButton("Save contact", {
            onAction(
                HealthAction.SaveProfile(
                    mapOf(
                        HealthFields.EMERGENCY_NAME to name.trim().ifEmpty { null }?.let(::JsonPrimitive),
                        HealthFields.EMERGENCY_RELATION to rel.trim().ifEmpty { null }?.let(::JsonPrimitive),
                        HealthFields.EMERGENCY_PHONE to phone.trim().ifEmpty { null }?.let(::JsonPrimitive),
                    ),
                ),
            )
        }, compact = true)
    }
}

@Composable
private fun WeeklyCard(v: HealthView) {
    VfCard {
        SectionHeader("Your week", caption = v.weekly.headline)
        for (line in v.weekly.lines) Text("· $line", style = Vf.type.bodySmall, color = Vf.colors.text, modifier = Modifier.padding(vertical = VfSpace.xxs))
    }
}

@Composable
private fun PrivacyCard(v: HealthView, onAction: (HealthAction) -> Unit) {
    VfCard {
        SectionHeader("Privacy")
        Row(verticalAlignment = Alignment.CenterVertically) {
            VfCheck(v.profile.plannerConsent, { onAction(HealthAction.SetPlannerConsent(!v.profile.plannerConsent)) }, description = "Let Ask use my health info")
            Column(Modifier.padding(start = VfSpace.s)) {
                Text("Let Ask use my health info", style = Vf.type.body, color = Vf.colors.text)
                Text("Off by default. When on, Ask sees conditions, allergies, targets and latest readings (never your journal). Everything stays on your devices.", style = Vf.type.caption, color = Vf.colors.textMuted)
            }
        }
    }
}
