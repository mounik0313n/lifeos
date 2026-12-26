package com.vaultflow.shared.health

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.kit.BarSeries
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.ChartMath
import com.vaultflow.shared.ui.kit.DashCardBox
import com.vaultflow.shared.ui.kit.DashCardTitle
import com.vaultflow.shared.ui.kit.Gap
import com.vaultflow.shared.ui.kit.Period
import com.vaultflow.shared.ui.kit.PeriodToggle
import com.vaultflow.shared.ui.kit.PillToggle
import com.vaultflow.shared.ui.kit.ProgressRing
import com.vaultflow.shared.ui.kit.StatTileData
import com.vaultflow.shared.ui.kit.StatTileRow
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.datetime.LocalDate

private enum class Metric(val label: String) { STEPS("Steps"), SLEEP("Sleep"), ACTIVE("Active") }

private fun sleepText(min: Double?): String = min?.let { "${(it / 60).toInt()}h ${(it % 60).toInt().toString().padStart(2, '0')}m" } ?: "—"

private fun dayLabel(iso: String, period: Period): String = runCatching {
    val d = LocalDate.parse(iso)
    if (period == Period.MONTH) d.day.toString() else d.dayOfWeek.name.take(2).lowercase().replaceFirstChar { it.uppercase() }
}.getOrDefault(iso)

/**
 * Top of My health: steps (or activity) ring, stat tiles, Day / Week / Month bars, today's check-in, meds due
 * and recent logs. Every number comes from [HealthView.dash] (read models); every tap is a [HealthAction].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HealthDashboardSection(v: HealthView, onAction: (HealthAction) -> Unit, initialPeriod: Period = Period.DAY) {
    val c = Vf.colors
    val dash = v.dash
    var period by remember { mutableStateOf(initialPeriod) }
    var detail by remember { mutableStateOf<String?>(null) }
    val sum = HealthDashMath.summarize(dash.days, period)
    val stepGoal = dash.stepGoal ?: v.suggestions.firstOrNull { it.key == HealthFields.TARGET_STEPS }?.value?.toInt()
    val periodWord = when (period) { Period.DAY -> "today"; Period.WEEK -> "a day · 7-day avg"; Period.MONTH -> "a day · 30-day avg" }

    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Your activity", style = Vf.type.headline, color = c.text)
                Text(if (dash.hasSensor) "Health Connect + your logs" else "From your logs · connect Health Connect on the phone for steps and sleep", style = Vf.type.caption, color = c.textMuted, maxLines = 2)
            }
            PeriodToggle(period, { period = it })
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth >= 720.dp
            val ring: @Composable (Modifier) -> Unit = { m -> RingCard(v, sum, stepGoal, periodWord, onAction, m) }
            val tiles: @Composable (Modifier) -> Unit = { m ->
                Column(m) {
                    StatTileRow(tiles(v, sum, period) { k -> detail = if (detail == k) null else k }, selectedKey = detail, minTile = if (wide) 140.dp else 150.dp)
                }
            }
            if (wide) {
                Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                    ring(Modifier.weight(0.9f))
                    tiles(Modifier.weight(1.1f))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                    ring(Modifier.fillMaxWidth())
                    tiles(Modifier.fillMaxWidth())
                }
            }
        }
        detail?.let { DetailCard(it, v) { detail = null } }
        BarsCard(dash, period)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cols = ChartMath.gridColumns(maxWidth.value, 300f, 3)
            val cards: List<@Composable (Modifier) -> Unit> = listOf(
                { m -> CheckinMini(v, onAction, m) },
                { m -> MedsDue(dash, onAction, m) },
                { m -> RecentLogs(dash, m) },
            )
            Column(verticalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                for (row in cards.chunked(cols)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.l)) {
                        for (card in row) card(Modifier.weight(1f))
                        repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RingCard(v: HealthView, sum: HealthPeriodSummary, stepGoal: Int?, periodWord: String, onAction: (HealthAction) -> Unit, modifier: Modifier) {
    val c = Vf.colors
    DashCardBox(modifier) {
        DashCardTitle(if (sum.steps != null) "Steps" else "Active minutes")
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            when {
                sum.steps != null -> ProgressRing(sum.steps, stepGoal?.toDouble(), "steps $periodWord", stepGoal?.let { "goal ${ChartMath.group(it.toLong())}" } ?: "no goal set")
                sum.activeMin != null -> ProgressRing(sum.activeMin, HealthDash.DEFAULT_ACTIVE_GOAL_MIN.toDouble(), "min $periodWord", "goal ${HealthDash.DEFAULT_ACTIVE_GOAL_MIN} min")
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(vertical = VfSpace.l)) {
                    ProgressRing(null, null, "nothing yet", "log a walk or connect", centerText = "0")
                    Gap(VfSpace.s)
                    Text("Connect Health Connect on the phone (Settings → Connectors), or log a walk below.", style = Vf.type.caption, color = c.textMuted)
                }
            }
        }
        Gap(VfSpace.m)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfChip("+ Walk 10 min", onClick = { onAction(HealthAction.LogActivity("walk", 10)) }, outlined = true)
            VfChip("+ Walk 20 min", onClick = { onAction(HealthAction.LogActivity("walk", 20)) }, outlined = true)
            VfChip("+ 1 water", onClick = { onAction(HealthAction.AddWater) }, outlined = true)
        }
    }
}

private fun tiles(v: HealthView, sum: HealthPeriodSummary, period: Period, open: (String) -> Unit): List<StatTileData> {
    val dash = v.dash
    val sleepGoal = dash.sleepGoalH?.let { it * 60 }
    return listOfNotNull(
        StatTileData("sleep", VfIcons.Moon, sum.sleepMin?.let { HealthMath.fmt(kotlin.math.round(it / 6.0) / 10.0) } ?: "—", "h", if (period == Period.DAY) "Sleep last night" else "Sleep avg",
            attention = sleepGoal != null && sum.sleepMin != null && sum.sleepMin < sleepGoal - 60) { open("sleep") },
        if (sum.restingHr != null) StatTileData("hr", VfIcons.Activity, sum.restingHr.toInt().toString(), "bpm", "Resting heart rate") { open("hr") }
        else StatTileData("active", VfIcons.Activity, sum.activeMin?.toInt()?.toString() ?: "0", "min", if (period == Period.DAY) "Active today" else "Active avg") { open("active") },
        StatTileData("water", VfIcons.Plus, sum.water?.let { HealthMath.fmt(kotlin.math.round(it * 10) / 10.0) } ?: "0", dash.waterGoal?.let { "/ $it" } ?: "glasses",
            if (period == Period.DAY) "Water today" else "Water avg") { open("water") },
        v.bmi?.let { b -> StatTileData("bmi", VfIcons.Target, HealthMath.fmt(b.bmi), null, "BMI · ${b.category.label}", attention = b.bmi > b.healthyMax || b.bmi < b.healthyMin) { open("bmi") } },
    )
}

private fun series(dash: HealthDash, metric: Metric, period: Period): Pair<List<Double?>, List<String>> {
    if (period == Period.DAY) return dash.hourlyMin.map { it.toDouble().takeIf { m -> m > 0 } } to (0 until 24).map { it.toString().padStart(2, '0') }
    val w = HealthDashMath.window(dash.days, period)
    val values = w.map {
        when (metric) {
            Metric.STEPS -> it.steps?.toDouble()
            Metric.SLEEP -> it.sleepMin?.let { m -> m / 60.0 }
            Metric.ACTIVE -> (it.activeMin ?: it.loggedMin.toLong().takeIf { m -> m > 0 })?.toDouble()
        }
    }
    return values to w.map { dayLabel(it.day, period) }
}

@Composable
private fun BarsCard(dash: HealthDash, period: Period) {
    val c = Vf.colors
    var metric by remember { mutableStateOf(if (dash.hasSensor) Metric.STEPS else Metric.ACTIVE) }
    DashCardBox(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (period == Period.DAY) "Activity by hour" else "${metric.label} · ${period.days} days", style = Vf.type.title, color = c.text, modifier = Modifier.weight(1f))
            if (period != Period.DAY) PillToggle(Metric.entries.map { it to it.label }, metric, { metric = it }, description = "Metric")
        }
        Gap(VfSpace.m)
        val (values, labels) = series(dash, metric, period)
        if (values.all { it == null }) {
            Text(
                when {
                    period == Period.DAY -> "No activity logged today yet. Hourly bars fill from logs like \"walk 20 min\"; Health Connect gives daily totals only."
                    metric == Metric.ACTIVE -> "No activity in this period. Log one with the chips above or \"gym 45 min\" in capture."
                    else -> "No ${metric.label.lowercase()} data. Connect Health Connect on the phone: Settings → Connectors."
                },
                style = Vf.type.bodySmall, color = c.textMuted,
            )
        } else {
            val fmt: (Double) -> String = when {
                period == Period.DAY || metric == Metric.ACTIVE -> { x -> "${x.toInt()} min" }
                metric == Metric.SLEEP -> { x -> sleepText(x * 60) }
                else -> { x -> "${ChartMath.group(x.toLong())} steps" }
            }
            val goal = when {
                period == Period.DAY -> null
                metric == Metric.STEPS -> dash.stepGoal?.toDouble()
                metric == Metric.SLEEP -> dash.sleepGoalH
                else -> HealthDash.DEFAULT_ACTIVE_GOAL_MIN.toDouble()
            }
            BarSeries(values, labels, goal = goal, format = fmt, description = metric.label)
        }
    }
}

@Composable
private fun DetailCard(key: String, v: HealthView, onClose: () -> Unit) {
    val c = Vf.colors
    val dash = v.dash
    val (title, values, fmt) = when (key) {
        "sleep" -> Triple("Sleep · 30 days", dash.days.map { it.sleepMin?.let { m -> m / 60.0 } }, { x: Double -> sleepText(x * 60) })
        "hr" -> Triple("Resting heart rate · 30 days", dash.days.map { it.restingHr?.toDouble() }, { x: Double -> "${x.toInt()} bpm" })
        "water" -> Triple("Water · 30 days", dash.days.map { it.water.toDouble().takeIf { n -> n > 0 } }, { x: Double -> "${x.toInt()} glasses" })
        "active" -> Triple("Active minutes · 30 days", dash.days.map { (it.activeMin ?: it.loggedMin.toLong().takeIf { m -> m > 0 })?.toDouble() }, { x: Double -> "${x.toInt()} min" })
        else -> Triple("Body", emptyList<Double?>(), { x: Double -> HealthMath.fmt(x) })
    }
    DashCardBox(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = Vf.type.title, color = c.text, modifier = Modifier.weight(1f))
            VfButton("Close", onClose, compact = true, kind = ButtonKind.GHOST, icon = VfIcons.Close)
        }
        Gap(VfSpace.m)
        if (key == "bmi") {
            val b = v.bmi
            Text(b?.let { "BMI ${HealthMath.fmt(it.bmi)} · ${it.category.label}" } ?: "Add height and a weight below to see your BMI.", style = Vf.type.bodyStrong, color = c.text)
            v.healthyWeightKg?.let { (a, z) -> Text("Healthy weight for your height: ${HealthMath.fmt(a)}–${HealthMath.fmt(z)} kg", style = Vf.type.bodySmall, color = c.textMuted) }
            v.latestWeightKg?.let { Text("Latest weight: ${HealthMath.fmt(it)} kg · update it in Body below", style = Vf.type.bodySmall, color = c.textMuted) }
            return@DashCardBox
        }
        val have = values.filterNotNull()
        if (have.isEmpty()) {
            Text("No data in the last 30 days.", style = Vf.type.bodySmall, color = c.textMuted)
            return@DashCardBox
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xxl)) {
            for ((l, x) in listOf("Low" to have.min(), "Average" to have.average(), "High" to have.max())) {
                Column {
                    Text(fmt(x), style = Vf.type.title, color = c.text)
                    Text(l, style = Vf.type.caption, color = c.textMuted)
                }
            }
        }
        Gap(VfSpace.m)
        BarSeries(values, dash.days.map { dayLabel(it.day, Period.MONTH) }, format = fmt, height = 110.dp, description = title)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CheckinMini(v: HealthView, onAction: (HealthAction) -> Unit, modifier: Modifier) {
    val c = Vf.colors
    val energy = v.morningToday?.v2?.toInt()
    val sleepQ = v.morningToday?.v1?.toInt()
    val mood = v.eveningToday?.v3?.toInt()
    DashCardBox(modifier) {
        DashCardTitle("Today's check-in")
        for ((label, cur, pick) in listOf(
            Triple("Energy", energy) { n: Int -> onAction(HealthAction.CheckIn(HealthRoutines.CHECKIN_MORNING, a = sleepQ, b = n)) },
            Triple("Mood", mood) { n: Int -> onAction(HealthAction.CheckIn(HealthRoutines.CHECKIN_EVENING, c = n, journal = v.eveningToday?.note ?: "")) },
        )) {
            Text(label, style = Vf.type.label, color = c.textMuted)
            Gap(VfSpace.xs)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                for (i in 1..5) VfChip(i.toString(), selected = cur == i, onClick = { pick(i) })
            }
            Gap(VfSpace.m)
        }
        Text(if (energy != null || mood != null) "Saved for today · tap again to change" else "One tap saves it", style = Vf.type.caption, color = c.textFaint)
    }
}

@Composable
private fun MedsDue(dash: HealthDash, onAction: (HealthAction) -> Unit, modifier: Modifier) {
    val c = Vf.colors
    DashCardBox(modifier) {
        DashCardTitle("Meds due" + if (dash.dueDoses.isNotEmpty()) " · ${dash.dueDoses.size}" else "")
        if (dash.dueDoses.isEmpty()) {
            CheckLine("Nothing due right now", "Add medications on the Life screen")
            return@DashCardBox
        }
        for (d in dash.dueDoses.take(4)) {
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(d.label, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(d.time + if (d.withFood) " · with food" else "", style = Vf.type.caption, color = c.textMuted)
                }
                VfButton("Taken", { onAction(HealthAction.Dose(d.medId, d.slotAt, true)) }, compact = true, kind = ButtonKind.PRIMARY, icon = VfIcons.Check)
                Spacer(Modifier.width(VfSpace.xs))
                VfButton("Skip", { onAction(HealthAction.Dose(d.medId, d.slotAt, false)) }, compact = true, kind = ButtonKind.GHOST)
            }
        }
    }
}

@Composable
private fun RecentLogs(dash: HealthDash, modifier: Modifier) {
    DashCardBox(modifier) {
        DashCardTitle("Recent logs")
        if (dash.recent.isEmpty()) {
            Text("Nothing logged today. Try \"bp 130/85\", \"walk 20 min\" or \"2 glasses water\".", style = Vf.type.bodySmall, color = Vf.colors.textMuted)
            return@DashCardBox
        }
        for (r in dash.recent.take(5)) CheckLine("${r.title} · ${r.detail}", r.time)
    }
}

@Composable
private fun CheckLine(title: String, sub: String) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp).clip(RoundedCornerShape(percent = 50)).background(c.accent), contentAlignment = Alignment.Center) {
            Icon(VfIcons.Check, null, tint = c.onAccent, modifier = Modifier.size(VfSize.iconXs))
        }
        Spacer(Modifier.width(VfSpace.m))
        Column(Modifier.weight(1f)) {
            Text(title, style = Vf.type.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = Vf.type.caption, color = c.textMuted, maxLines = 1)
        }
    }
}
