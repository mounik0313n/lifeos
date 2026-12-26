package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import com.vaultflow.shared.ui.kit.Period
import com.vaultflow.shared.ui.kit.StatTileData
import com.vaultflow.shared.ui.kit.StatTileRow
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
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LifeTab(model: LifeScreenModel?, message: String?, actions: LifeActions, modifier: Modifier = Modifier, loadError: String? = null) {
    val c = Vf.colors
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        var log by remember { mutableStateOf("") }
        val go = LocalVfNavigate.current
        // Phone Life landing (visual revamp 2026-12-26): the bento first; Desk shows the bento on its Life hub page instead.
        val bento = model?.bento?.takeIf { Vf.compact }
        if (bento != null) {
            LifeBentoView(bento, workId = PHONE_DASH_ID)
            Gap(VfSpace.l)
        }
        VfTextField(
            value = log, onValueChange = { log = it }, placeholder = "took my BP tablet · gym 45 min · Kotlin chadivanu 30 min · lunch 2 roti dal",
            label = "Quick log", onSubmit = { if (log.isNotBlank()) { actions.quickLog(log); log = "" } },
        )
        if (!message.isNullOrBlank()) Text(message, style = Vf.type.caption, color = c.textMuted)
        if (model == null) {
            Text(if (loadError != null) "Couldn't load Life ($loadError). Retrying…" else "Loading…", style = Vf.type.body, color = if (loadError != null) c.warning else c.textMuted)
            return@Column
        }
        if (bento == null) {
            Gap(VfSpace.l)
            AreaGrid(model.rows, Period.DAY) { area -> if (area == com.vaultflow.shared.life.LifeAreas.HEALTH) go(com.vaultflow.shared.health.HEALTH_DESTINATION_ID) }
        }
        Gap(VfSpace.s)
        if (model.dueDoses.isNotEmpty()) {
            SectionHeader("Doses to mark", count = model.dueDoses.size)
            for (d in model.dueDoses) {
                ListRow(
                    title = d.label, subtitle = d.time + if (d.withFood) " · with food" else "", alwaysShowActions = true,
                    actions = {
                        VfButton("Taken", { actions.dose(d.medId, d.slotAt, true) }, kind = ButtonKind.PRIMARY, compact = true, icon = com.vaultflow.shared.ui.theme.VfIcons.Check)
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
        FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (cat in AppCategories.LIMITABLE) {
                LimitField(cat, model.limits[cat], actions.setLimit, Modifier.width(140.dp))
            }
        }
        Text("${com.vaultflow.shared.AppBrand.NAME} records what you tell it. It never gives dosing advice.", style = Vf.type.caption, color = c.textMuted)
    }
}

/** Food today (offline estimates) + targets + water. Meals are logged through Quick log or the main capture box. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FoodSection(f: FoodTodayUi, actions: LifeActions) {
    val c = Vf.colors
    SectionHeader("Food", caption = "Estimates from a built-in table · \"lunch 2 roti dal\", \"biryani\", \"2 glasses water\"") {
        VfButton("+1 water", actions.addWater, compact = true)
    }
    StatTileRow(
        listOf(
            StatTileData("kcal", com.vaultflow.shared.ui.theme.VfIcons.Sun, f.kcal.toString(), f.kcalTarget?.let { "/ $it" } ?: "kcal", "Energy (estimate)"),
            StatTileData("protein", com.vaultflow.shared.ui.theme.VfIcons.Target, f.proteinG.toString(), f.proteinTarget?.let { "/ $it g" } ?: "g", "Protein"),
            StatTileData("water", com.vaultflow.shared.ui.theme.VfIcons.Plus, f.water.toString(), f.waterTarget?.let { "/ $it" } ?: "glasses", "Water · tap +1", onClick = actions.addWater),
        ),
    )
    Gap(VfSpace.s)
    VfCard {
        if (f.items.isEmpty()) Text("No meals logged today. Try \"lunch 2 roti dal\" in Quick log.", style = Vf.type.bodySmall, color = c.textMuted)
        if (f.items.isNotEmpty()) {
            Gap(VfSpace.s)
            for (i in f.items) {
                Text("${i.time} · ${i.meal} · ${if (i.qty == "1") "" else i.qty + " "}${i.name} · ~${i.kcal} kcal, ${i.proteinG} g", style = Vf.type.bodySmall, color = c.textMuted)
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        TargetField("kcal / day", LifeCommand.TARGET_KCAL, f.kcalTarget, actions.setTarget, Modifier.width(140.dp))
        TargetField("protein g / day", LifeCommand.TARGET_PROTEIN, f.proteinTarget, actions.setTarget, Modifier.width(140.dp))
        TargetField("water glasses", LifeCommand.TARGET_WATER, f.waterTarget, actions.setTarget, Modifier.width(140.dp))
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
    SectionHeader("Ideal week", count = templates.size, caption = "Your plan puts matching tasks and habits in these slots and keeps other work out")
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddMedicationForm(onAdd: (MedicationInput) -> Unit) {
    var name by remember { mutableStateOf("") }
    var dose by remember { mutableStateOf("") }
    var times by remember { mutableStateOf("") }
    var pills by remember { mutableStateOf("") }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        VfTextField(name, { name = it }, "Name", Modifier.width(180.dp), label = "Add medication")
        VfTextField(dose, { dose = it }, "Dose (e.g. 5 mg)", Modifier.width(140.dp))
        VfTextField(times, { times = it }, "Times: 8:00, 21:00", Modifier.width(160.dp))
        VfTextField(pills, { pills = it.filter(Char::isDigit).take(5) }, "Doses on hand", Modifier.width(120.dp))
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
