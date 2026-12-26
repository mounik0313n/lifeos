package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import com.vaultflow.shared.ui.kit.glassBorder
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
import com.vaultflow.shared.ui.widget.WidgetSnapshot

/** The Desk "Today" strip's data (the same [WidgetSnapshot] the phone widgets render); null = no strip. */
val LocalTodaySummary = staticCompositionLocalOf<WidgetSnapshot?> { null }

/** The four strip cards as plain text (pure; also what the selftest checks). */
data class TodayCard(val label: String, val value: String, val caption: String?, val alert: Boolean = false)

internal fun todayCards(s: WidgetSnapshot): List<TodayCard> = listOf(
    TodayCard("Plan", if (s.totalToday == 0) "Nothing yet" else "${s.doneToday}/${s.totalToday} done", s.freeMinutesLeft.takeIf { it > 0 }?.let { WidgetSnapshot.hm(it) + " free" }),
    TodayCard("Next", s.headline, s.headlineDetail),
    TodayCard(
        "Meds · water",
        s.meds?.label ?: "No meds",
        s.water?.let { "Water ${it.label} " + if (it.target == null && it.glasses == 1) "glass" else "glasses" },
        alert = s.meds?.late == true,
    ),
    TodayCard("Focus", s.focusMin?.let { WidgetSnapshot.hm(it) } ?: "–", "on this laptop today"),
)

/**
 * Desk Now: one calm row of 4 small cards (Plan progress · Next block · Meds/water · Focus minutes), replacing the
 * block pills and the hero's "N/M done" (no duplicate summary). Next opens Plan.
 */
@Composable
internal fun TodaySummaryStrip(s: WidgetSnapshot, onIntent: (VaultFlowIntent) -> Unit) {
    val cards = todayCards(s)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) { // equal-height cards
        StripCard(cards[0], progress = s.progress)
        StripCard(cards[1], onClick = { onIntent(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN)) })
        StripCard(cards[2])
        StripCard(cards[3])
    }
}

@Composable
private fun RowScope.StripCard(card: TodayCard, progress: Float? = null, onClick: (() -> Unit)? = null) {
    val c = Vf.colors
    val shape = VfRadius.l
    Column(
        Modifier.weight(1f).fillMaxHeight().clip(shape).background(c.surface).glassBorder(shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = VfSpace.m, vertical = VfSpace.s),
        verticalArrangement = Arrangement.spacedBy(VfSpace.xxs),
    ) {
        Text(card.label, style = Vf.type.overline, color = c.textMuted, maxLines = 1)
        Text(card.value, style = Vf.type.bodyStrong, color = if (card.alert) c.danger else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (progress != null) {
            Box(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs).height(VfSize.hairline * 3).clip(VfRadius.pill).background(c.border)) {
                Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).height(VfSize.hairline * 3).clip(VfRadius.pill).background(c.accent))
            }
        }
        card.caption?.let { Text(it, style = Vf.type.caption, color = c.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}
