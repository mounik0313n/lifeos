package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.life.LifeBentoModel
import com.vaultflow.shared.goals.GoalProgressEngine
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.BentoTile
import com.vaultflow.shared.ui.kit.BigNumber
import com.vaultflow.shared.ui.kit.ChartMath
import com.vaultflow.shared.ui.kit.ConcentricRings
import com.vaultflow.shared.ui.kit.EmptyLine
import com.vaultflow.shared.ui.kit.MiniBars
import com.vaultflow.shared.ui.kit.RingPart
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Life hub bento (owner decision 2026-12-26, "Life OS" reference): Goals (rings + this-week delta), Habits week
 * grid with streaks, Health ring (steps / water / meds), Sleep, Skills and Work. Every tile opens its screen
 * through [LocalVfNavigate]; [workId] is the platform's work screen (Desk Work, phone 7-day dashboard).
 * Wide (≥ 760 dp): 3 columns; narrow: Goals and Habits full width, the small tiles two per row.
 */
@Composable
fun LifeBentoView(model: LifeBentoModel, modifier: Modifier = Modifier, workId: String? = null) {
    val go = LocalVfNavigate.current
    val gap = VfSpace.m
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val wide = maxWidth >= 760.dp
        if (wide) {
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    GoalsTile(model, Modifier.weight(2f).fillMaxHeight().heightIn(min = TALL)) { go(VaultFlowTab.GOALS.name) }
                    HealthTile(model, Modifier.weight(1f).fillMaxHeight().heightIn(min = TALL)) { go(HEALTH_DESTINATION_ID) }
                }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    HabitsTile(model, Modifier.weight(2f).fillMaxHeight().heightIn(min = SHORT)) { go(VaultFlowTab.GOALS.name) }
                    SleepTile(model, Modifier.weight(1f).fillMaxHeight().heightIn(min = SHORT)) { go(HEALTH_DESTINATION_ID) }
                }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    SkillsTile(model, Modifier.weight(1f).fillMaxHeight().heightIn(min = SHORT)) { go(SKILLS_DESTINATION_ID) }
                    WorkTile(model, Modifier.weight(1f).fillMaxHeight().heightIn(min = SHORT), workId?.let { id -> { go(id) } })
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                GoalsTile(model, Modifier.fillMaxWidth()) { go(VaultFlowTab.GOALS.name) }
                HabitsTile(model, Modifier.fillMaxWidth()) { go(VaultFlowTab.GOALS.name) }
                HealthTile(model, Modifier.fillMaxWidth()) { go(HEALTH_DESTINATION_ID) }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    SleepTile(model, Modifier.weight(1f).fillMaxHeight().heightIn(min = SHORT)) { go(HEALTH_DESTINATION_ID) }
                    SkillsTile(model, Modifier.weight(1f).fillMaxHeight().heightIn(min = SHORT)) { go(SKILLS_DESTINATION_ID) }
                }
                WorkTile(model, Modifier.fillMaxWidth(), workId?.let { id -> { go(id) } })
            }
        }
    }
}

private val TALL = 236.dp
private val SHORT = 150.dp

@Composable
private fun GoalsTile(m: LifeBentoModel, modifier: Modifier, open: () -> Unit) {
    val c = Vf.colors
    BentoTile(tr(S.LB_GOALS), VfIcons.Target, modifier, onClick = open, trailing = {
        if (m.goalCount > m.goals.size) Text(tr(S.LB_MORE_GOALS, m.goalCount - m.goals.size), style = Vf.type.caption, color = c.textMuted, modifier = Modifier.padding(end = VfSpace.xs))
    }) {
        if (m.goals.isEmpty()) {
            EmptyLine(tr(S.LB_NO_GOALS), icon = VfIcons.Target, actionLabel = tr(S.LB_ADD_GOAL), onAction = open)
        } else {
            for (g in m.goals) GoalRowView(g.title, g.area, g.progress, dense = true)
        }
    }
}

@Composable
private fun HabitsTile(m: LifeBentoModel, modifier: Modifier, open: () -> Unit) {
    val c = Vf.colors
    BentoTile(tr(S.LB_HABITS), VfIcons.Check, modifier, onClick = open, trailing = {
        if (m.habitsDueToday > 0) Text(tr(S.LB_HABITS_TODAY, m.habitsDoneToday, m.habitsDueToday), style = Vf.type.label, color = c.textMuted, modifier = Modifier.padding(end = VfSpace.xs))
    }) {
        if (m.habits.isEmpty()) {
            EmptyLine(tr(S.LB_NO_HABITS), icon = VfIcons.Check, actionLabel = tr(S.LB_ADD_HABIT), onAction = open)
        } else {
            val today = m.habits.first().todayIndex
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                WeekLetters(today)
            }
            for (h in m.habits) HabitWeekRow(h.title, h.streak, h.doneToday, h.week, h.todayIndex)
        }
    }
}

@Composable
private fun HealthTile(m: LifeBentoModel, modifier: Modifier, open: () -> Unit) {
    val h = m.health
    BentoTile(tr(S.LB_HEALTH), VfIcons.Heart, modifier, onClick = open) {
        ConcentricRings(
            listOf(
                RingPart(
                    if (h.steps == null) tr(S.LB_NO_STEPS) else tr(S.LB_STEPS, ChartMath.group(h.stepsTarget.toLong())),
                    h.steps?.let { ChartMath.group(it.toLong()) } ?: "\u2014",
                    h.steps?.let { it.toFloat() / h.stepsTarget },
                ),
                RingPart(tr(S.LB_WATER, h.waterTarget), h.water.toString(), h.water.toFloat() / h.waterTarget.coerceAtLeast(1)),
                RingPart(
                    if (h.dosesScheduled == 0) tr(S.LB_NO_DOSES) else tr(S.LB_DOSES),
                    if (h.dosesScheduled == 0) "\u2014" else "${h.dosesTaken}/${h.dosesScheduled}",
                    if (h.dosesScheduled == 0) null else h.dosesTaken.toFloat() / h.dosesScheduled,
                ),
            ),
            size = 112.dp,
        )
    }
}

@Composable
private fun SleepTile(m: LifeBentoModel, modifier: Modifier, open: () -> Unit) {
    val c = Vf.colors
    val s = m.sleep
    BentoTile(tr(S.LB_SLEEP), VfIcons.Moon, modifier, onClick = open) {
        if (s.lastMin == null && s.avgMin == null) {
            Text(tr(S.LB_SLEEP_NONE), style = Vf.type.bodySmall, color = c.textMuted, maxLines = 3, overflow = TextOverflow.Ellipsis)
        } else {
            Row(verticalAlignment = Alignment.Bottom) {
                BigNumber(s.lastMin?.let { GoalProgressEngine.hm(it.toDouble()) } ?: "\u2014", tr(S.LB_SLEEP_LAST), Modifier.weight(1f))
                MiniBars(s.week.map { v -> v?.let { (it / 480f) } }, height = 34.dp, barWidth = 6.dp, description = tr(S.LB_SLEEP))
            }
            s.avgMin?.let {
                Spacer(Modifier.height(VfSpace.xs))
                Text(tr(S.LB_SLEEP_AVG, GoalProgressEngine.hm(it.toDouble())), style = Vf.type.caption, color = c.textMuted, maxLines = 1)
            }
        }
    }
}

@Composable
private fun SkillsTile(m: LifeBentoModel, modifier: Modifier, open: () -> Unit) {
    val c = Vf.colors
    val s = m.skills
    BentoTile(tr(S.LB_SKILLS), VfIcons.Book, modifier, onClick = open) {
        if (s.weekMin == 0 && s.suggested.isNotEmpty()) {
            // Seen in the owner's own laptop work / tasks, not added yet: one tap opens Skills to Add or Hide.
            Text(tr(S.LB_SKILLS_SEEN), style = Vf.type.caption, color = c.textMuted, maxLines = 1)
            Text(s.suggested.joinToString(" \u00b7 "), style = Vf.type.title, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(VfSpace.xs))
            Text(tr(S.LB_SKILLS_ADD), style = Vf.type.caption, color = c.accent, maxLines = 1)
        } else if (s.weekMin == 0) {
            Text(tr(S.LB_SKILLS_NONE), style = Vf.type.bodySmall, color = c.textMuted, maxLines = 3)
        } else {
            Row(verticalAlignment = Alignment.Bottom) {
                BigNumber(GoalProgressEngine.hm(s.weekMin.toDouble()), tr(S.LB_SKILLS_WEEK), Modifier.weight(1f))
                MiniBars(s.week.map { (it / 60f) }, height = 34.dp, barWidth = 6.dp, description = tr(S.LB_SKILLS))
            }
            if (s.top.isNotEmpty()) {
                Spacer(Modifier.height(VfSpace.xs))
                Text(s.top.joinToString(" \u00b7 ") { "${it.first} ${GoalProgressEngine.hm(it.second.toDouble())}" }, style = Vf.type.caption, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun WorkTile(m: LifeBentoModel, modifier: Modifier, open: (() -> Unit)?) {
    val c = Vf.colors
    val w = m.work
    BentoTile(tr(S.LB_WORK), VfIcons.Briefcase, modifier, onClick = open) {
        Row(verticalAlignment = Alignment.Bottom) {
            BigNumber(GoalProgressEngine.hm(w.focusMin.toDouble()), tr(S.LB_WORK_FOCUS), Modifier.weight(1f))
            if (w.week.any { it > 0 }) MiniBars(w.week.map { (it / 240f) }, height = 34.dp, barWidth = 6.dp, description = tr(S.LB_WORK))
        }
        Spacer(Modifier.height(VfSpace.xs))
        val lines = listOfNotNull(
            if (w.tasksPlanned > 0) tr(S.LB_WORK_TASKS, w.tasksDone, w.tasksPlanned) else null,
            w.planPct?.let { tr(S.LB_WORK_PLAN, it) },
        )
        if (lines.isNotEmpty()) Text(lines.joinToString(" \u00b7 "), style = Vf.type.caption, color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(0.dp))
    }
}
