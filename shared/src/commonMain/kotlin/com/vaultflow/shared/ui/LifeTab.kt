package com.vaultflow.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.life.AppCategories
import com.vaultflow.shared.life.FoodTodayUi
import com.vaultflow.shared.life.SlotTemplateUi
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.life.LifeScreenModel
import com.vaultflow.shared.life.MedicationInput
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Gap
import com.vaultflow.shared.ui.kit.ListRow
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfSpace

/** UI → life side effects (each ends in an EventStore append inside [com.vaultflow.shared.life.LifeService]). */
data class LifeActions(
    val quickLog: (String) -> Unit,
    val dose: (medId: String, slotAt: Long, taken: Boolean) -> Unit,
    val addMedication: (MedicationInput) -> Unit,
    val stopMedication: (String) -> Unit,
    val dismissCard: (String) -> Unit,
    val setLimit: (String, Int?) -> Unit,
    val addWater: () -> Unit = {},
    val setTarget: (String, Int?) -> Unit = { _, _ -> },
    val addSlot: (String) -> Unit = {},
    val removeSlot: (String) -> Unit = {},
)

/**
 * Life screen (owner decision 2026-12-25): one row per area (today + 7-day sparkline), doses to mark,
 * coach cards, medications and screen-time limits. Minimal; built only from the existing kit.
 */
@Composable
fun LifeTab(model: LifeScreenModel?, message: String?, actions: LifeActions, modifier: Modifier = Modifier, loadError: String? = null) {
    val c = Vf.colors
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        var log by remember { mutableStateOf("") }
        VfTextField(
            value = log, onValueChange = { log = it }, placeholder = "took my BP tablet · gym 45 min · Kotlin chadivanu 30 min · lunch 2 roti dal",
            label = "Quick log", onSubmit = { if (log.isNotBlank()) { actions.quickLog(log); log = "" } },
        )
        if (!message.isNullOrBlank()) Text(message, style = Vf.type.caption, color = c.textMuted)
        if (model == null) {
            Text(if (loadError != null) "Couldn't load Life ($loadError). Retrying every few seconds." else "Loading…", style = Vf.type.body, color = if (loadError != null) c.warning else c.textMuted)
            return@Column
        }
        Gap(VfSpace.s)
        VfCard {
            for (r in model.rows) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(r.label, style = Vf.type.bodyStrong, modifier = Modifier.width(96.dp), color = if (r.attention) c.warning else c.text)
                    Text(r.today, style = Vf.type.bodySmall, modifier = Modifier.weight(1f), color = c.textMuted)
                    Sparkline(r.spark, if (r.attention) c.warning else c.accent, Modifier.width(96.dp).height(22.dp))
                }
                Gap(VfSpace.xs)
            }
        }
        if (model.dueDoses.isNotEmpty()) {
            SectionHeader("Doses to mark", count = model.dueDoses.size)
            for (d in model.dueDoses) {
                ListRow(
                    title = d.label, subtitle = d.time + if (d.withFood) " · with food" else "", alwaysShowActions = true,
                    actions = {
                        VfButton("Taken", { actions.dose(d.medId, d.slotAt, true) }, kind = ButtonKind.PRIMARY, compact = true)
                        VfButton("Skipped", { actions.dose(d.medId, d.slotAt, false) }, compact = true)
                    },
                )
            }
        }
        if (model.cards.isNotEmpty()) {
            SectionHeader("Coach", count = model.cards.size)
            for (card in model.cards) {
                VfCard {
                    Text(card.title, style = Vf.type.bodyStrong, color = if (card.severity == "warn") c.warning else c.text)
                    Text(card.body, style = Vf.type.bodySmall, color = c.textMuted)
                    VfButton("Dismiss", { actions.dismissCard(card.id) }, kind = ButtonKind.GHOST, compact = true)
                }
                Gap(VfSpace.xs)
            }
        }
        FoodSection(model.food, actions)
        IdealWeekSection(model.templates, actions)
        SectionHeader("Medications", count = model.meds.count { it.active })
        for (m in model.meds) {
            ListRow(
                title = m.label, done = !m.active,
                subtitle = m.times + (m.adherence7d?.let { " · $it% this week" } ?: "") + (m.left?.let { " · $it left" } ?: ""),
                meta = if (m.low) ({ VfChip("Refill soon", tone = Tone.WARNING) }) else null,
                actions = if (!m.active) null else ({ VfButton("Stop", { actions.stopMedication(m.id) }, kind = ButtonKind.GHOST, compact = true) }),
            )
        }
        AddMedicationForm(actions.addMedication)
        SectionHeader("Daily screen limits", caption = "Your own limits; the coach nudges once you pass them")
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (cat in AppCategories.LIMITABLE) {
                LimitField(cat, model.limits[cat], actions.setLimit, Modifier.weight(1f))
            }
        }
        Text("VaultFlow records what you tell it. It never gives dosing advice.", style = Vf.type.caption, color = c.textMuted)
    }
}

/** Food today (offline estimates) + targets + water. Meals are logged through Quick log or the main capture box. */
@Composable
private fun FoodSection(f: FoodTodayUi, actions: LifeActions) {
    val c = Vf.colors
    SectionHeader("Food", caption = "Estimates from a built-in table · \"lunch 2 roti dal\", \"biryani\", \"2 glasses water\"") {
        VfButton("+1 water", actions.addWater, compact = true)
    }
    VfCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.l)) {
            FoodStat("kcal", f.kcal, f.kcalTarget, Modifier.weight(1f))
            FoodStat("protein g", f.proteinG, f.proteinTarget, Modifier.weight(1f))
            FoodStat("water", f.water, f.waterTarget, Modifier.weight(1f))
        }
        if (f.items.isNotEmpty()) {
            Gap(VfSpace.s)
            for (i in f.items) {
                Text("${i.time} · ${i.meal} · ${if (i.qty == "1") "" else i.qty + " "}${i.name} · ~${i.kcal} kcal, ${i.proteinG} g", style = Vf.type.bodySmall, color = c.textMuted)
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        TargetField("kcal / day", LifeCommand.TARGET_KCAL, f.kcalTarget, actions.setTarget, Modifier.weight(1f))
        TargetField("protein g / day", LifeCommand.TARGET_PROTEIN, f.proteinTarget, actions.setTarget, Modifier.weight(1f))
        TargetField("water glasses", LifeCommand.TARGET_WATER, f.waterTarget, actions.setTarget, Modifier.weight(1f))
    }
}

@Composable
private fun FoodStat(label: String, value: Int, target: Int?, modifier: Modifier) {
    val c = Vf.colors
    Column(modifier) {
        Text(value.toString() + (target?.let { " / $it" } ?: ""), style = Vf.type.title, color = if (target != null && value >= target) c.success else c.text)
        Text(label, style = Vf.type.caption, color = c.textMuted)
    }
}

@Composable
private fun TargetField(label: String, key: String, current: Int?, onSet: (String, Int?) -> Unit, modifier: Modifier) {
    var text by remember(current) { mutableStateOf(current?.toString() ?: "") }
    VfTextField(text, { text = it.filter(Char::isDigit).take(4) }, "optional", modifier, label = label, onSubmit = { onSet(key, text.toIntOrNull()) })
}

/** Ideal-week templates: soft reservations the planner keeps for matching work. */
@Composable
private fun IdealWeekSection(templates: List<SlotTemplateUi>, actions: LifeActions) {
    SectionHeader("Ideal week", count = templates.size, caption = "The planner places matching tasks and habits in these slots and keeps other work out")
    for (t in templates) {
        ListRow(
            title = t.label, subtitle = "${t.days} · ${t.time} · ${t.area}",
            actions = { VfButton("Remove", { actions.removeSlot(t.id) }, kind = ButtonKind.GHOST, compact = true) },
        )
    }
    var text by remember { mutableStateOf("") }
    VfTextField(
        text, { text = it.take(80) }, "gym mon wed fri 07:00-08:00 · deep work weekdays 09:30-12:00 · learning daily 21:00-21:30",
        label = "Add slot", onSubmit = { if (text.isNotBlank()) { actions.addSlot(text); text = "" } },
    )
}

@Composable
private fun AddMedicationForm(onAdd: (MedicationInput) -> Unit) {
    var name by remember { mutableStateOf("") }
    var dose by remember { mutableStateOf("") }
    var times by remember { mutableStateOf("") }
    var pills by remember { mutableStateOf("") }
    Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalAlignment = Alignment.Bottom) {
        VfTextField(name, { name = it }, "Name", Modifier.weight(1.4f), label = "Add medication")
        VfTextField(dose, { dose = it }, "Dose (e.g. 5 mg)", Modifier.weight(1f))
        VfTextField(times, { times = it }, "Times: 8:00, 21:00", Modifier.weight(1.2f))
        VfTextField(pills, { pills = it.filter(Char::isDigit).take(5) }, "Doses on hand", Modifier.weight(0.8f))
        VfButton("Add", {
            if (name.isNotBlank() && times.isNotBlank()) {
                onAdd(MedicationInput(name = name, dose = dose, times = times, pillsOnHand = pills.toIntOrNull()))
                name = ""
                dose = ""
                times = ""
                pills = ""
            }
        }, kind = ButtonKind.PRIMARY)
    }
}

@Composable
private fun LimitField(category: String, current: Int?, onSet: (String, Int?) -> Unit, modifier: Modifier) {
    var text by remember(current) { mutableStateOf(current?.toString() ?: "") }
    VfTextField(text, { text = it.filter(Char::isDigit).take(4) }, "min", modifier, label = category, onSubmit = { onSet(category, text.toIntOrNull()) })
}

@Composable
private fun Sparkline(values: List<Int>, color: Color, modifier: Modifier) {
    Canvas(modifier) {
        if (values.isEmpty()) return@Canvas
        val max = (values.maxOrNull() ?: 0).coerceAtLeast(1)
        val step = if (values.size > 1) size.width / (values.size - 1) else 0f
        val pts = values.mapIndexed { i, v -> Offset(i * step, size.height - (v.toFloat() / max) * (size.height - 2f) - 1f) }
        for (i in 0 until pts.size - 1) drawLine(color, pts[i], pts[i + 1], strokeWidth = 2f)
        drawCircle(color, radius = 2.5f, center = pts.last())
    }
}
