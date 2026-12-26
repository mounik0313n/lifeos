package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.goals.GoalPer
import com.vaultflow.shared.goals.GoalProgress
import com.vaultflow.shared.goals.GoalSource
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.DeltaPill
import com.vaultflow.shared.ui.kit.MiniBars
import com.vaultflow.shared.ui.kit.PercentRing
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/** Plain text for a goal's progress line in [lang] ("6h 40m a night · goal 7h"); pure, unit-testable. */
object GoalProgressText {
    fun line(p: GoalProgress?, lang: UiLang): String {
        if (p == null || p.per == GoalPer.NONE || p.source == GoalSource.NONE) return VfStrings.get(S.GP_NOT_TRACKED, lang)
        if (p.value.isEmpty() && p.goal != null) return VfStrings.get(S.GP_NO_DATA, lang, p.goal)
        return when (p.per) {
            GoalPer.NIGHT_AVG -> VfStrings.get(S.GP_NIGHT, lang, p.value, p.goal ?: "")
            GoalPer.DAY_AVG -> VfStrings.get(S.GP_DAY, lang, p.value, p.goal ?: "")
            GoalPer.WEEK_SUM -> VfStrings.get(S.GP_WEEK, lang, p.value, p.goal ?: "")
            GoalPer.TASKS -> VfStrings.get(S.GP_TASKS, lang, p.value)
            GoalPer.HABIT_DAYS -> VfStrings.get(S.GP_HABITS, lang, p.value)
            GoalPer.NONE -> VfStrings.get(S.GP_NOT_TRACKED, lang)
        }
    }

    fun source(s: GoalSource): S? = when (s) {
        GoalSource.SLEEP -> S.GP_SRC_SLEEP
        GoalSource.FOCUS -> S.GP_SRC_FOCUS
        GoalSource.SKILL -> S.GP_SRC_SKILL
        GoalSource.FITNESS -> S.GP_SRC_FITNESS
        GoalSource.STEPS -> S.GP_SRC_STEPS
        GoalSource.WATER -> S.GP_SRC_WATER
        GoalSource.TASKS -> S.GP_SRC_TASKS
        GoalSource.HABITS -> S.GP_SRC_HABITS
        GoalSource.NONE -> null
    }

    /** True when the goal counts as "on track" for the summary strip (≥ 70% this week). */
    fun onTrack(p: GoalProgress?): Boolean = (p?.fraction ?: 0f) >= 0.7f
}

/**
 * One dense goal row (Goals & habits + Life bento): progress ring with %, title, area chip, the real progress line,
 * the week-over-week delta and (wide) the 7-day mini bars. [trailing] holds the row menu on the Goals screen.
 */
@Composable
fun GoalRowView(
    title: String,
    area: String,
    progress: GoalProgress?,
    modifier: Modifier = Modifier,
    dense: Boolean = false,
    archived: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    val c = Vf.colors
    val lang = com.vaultflow.shared.ui.i18n.LocalUiLang.current
    val line = GoalProgressText.line(progress, lang)
    Row(
        modifier.fillMaxWidth().then(if (onClick != null) Modifier.clip(VfRadius.m).clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(vertical = if (dense) VfSpace.xs else VfSpace.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PercentRing(progress?.fraction, size = if (dense) 38.dp else 46.dp, stroke = if (dense) 4.dp else 5.dp, description = "$title: $line")
        Spacer(Modifier.width(VfSpace.m))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                Text(
                    title, style = Vf.type.bodyStrong, color = if (archived) c.textFaint else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (area.isNotBlank() && !dense && !Vf.compact) VfChip(area.lowercase(), outlined = true)
            }
            Text(line, style = Vf.type.caption.copy(fontSize = Vf.type.bodySmall.fontSize, lineHeight = Vf.type.bodySmall.lineHeight), color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val week = progress?.week.orEmpty()
        if (!Vf.compact && !dense && week.size == 7 && week.any { it != null }) {
            Spacer(Modifier.width(VfSpace.m))
            MiniBars(week, description = "$title: last 7 days")
        }
        if (progress?.deltaPts != null) {
            Spacer(Modifier.width(VfSpace.s))
            DeltaPill(progress.deltaPts)
        }
        if (trailing != null) {
            Spacer(Modifier.width(VfSpace.xs))
            trailing()
        }
    }
}

/**
 * Compact habit week row: tap-to-check circle (today), title + streak, then 7 day cells (Mon first; today outlined).
 * [week] values: 0 = not scheduled, 1 = scheduled, 2 = done.
 */
@Composable
fun HabitWeekRow(
    title: String,
    streak: Int,
    doneToday: Boolean,
    week: List<Int>,
    todayIndex: Int,
    modifier: Modifier = Modifier,
    scheduledToday: Boolean = true,
    onToggleToday: (() -> Unit)? = null,
    cell: androidx.compose.ui.unit.Dp = 20.dp,
    subtitle: String? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    val c = Vf.colors
    Row(modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        if (onToggleToday != null) {
            val shape = VfRadius.pill
            Box(
                Modifier.size(26.dp).clip(shape)
                    .then(if (doneToday) Modifier.background(c.accent) else Modifier.border(1.5.dp, if (scheduledToday) c.accent else c.borderStrong, shape))
                    .clickable(role = Role.Checkbox, onClick = onToggleToday),
                contentAlignment = Alignment.Center,
            ) { if (doneToday) Icon(VfIcons.Check, null, tint = c.onAccent, modifier = Modifier.size(VfSize.iconXs)) }
            Spacer(Modifier.width(VfSpace.s))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = Vf.type.bodyStrong, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (streak > 0 || subtitle != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (streak > 0) {
                        Icon(VfIcons.Flame, null, tint = c.accent, modifier = Modifier.size(12.dp))
                        Spacer(Modifier.width(VfSpace.xxs))
                        Text(tr(S.LB_STREAK, streak), style = Vf.type.caption, color = c.textMuted)
                    }
                    if (subtitle != null) {
                        if (streak > 0) Text(" \u00b7 ", style = Vf.type.caption, color = c.textFaint)
                        Text(subtitle, style = Vf.type.caption, color = c.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Spacer(Modifier.width(VfSpace.s))
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            week.forEachIndexed { i, v ->
                val shape = RoundedCornerShape(6.dp)
                val base = Modifier.size(cell).clip(shape)
                Box(
                    when (v) {
                        2 -> base.background(c.accent)
                        1 -> base.background(c.sunken).border(VfSize.hairline, if (i == todayIndex) c.accent else c.borderStrong, shape)
                        else -> base.background(c.sunken.copy(alpha = 0.45f))
                    },
                )
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(VfSpace.xs))
            trailing()
        }
    }
}

/** Mon..Sun initials in [lang] for a [HabitWeekRow] header. */
@Composable
fun WeekLetters(todayIndex: Int, modifier: Modifier = Modifier, cell: androidx.compose.ui.unit.Dp = 20.dp) {
    val c = Vf.colors
    val days = VfStrings.weekdaysShort(com.vaultflow.shared.ui.i18n.LocalUiLang.current)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        days.forEachIndexed { i, d ->
            Box(Modifier.width(cell), contentAlignment = Alignment.Center) {
                Text(d.take(1), style = Vf.type.caption, color = if (i == todayIndex) c.text else c.textFaint, maxLines = 1)
            }
        }
    }
}
