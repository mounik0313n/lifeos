package com.vaultflow.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.SkeletonRows
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfProgressBar
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Desk More → Rules (Slice 10, ARCHITECTURE §10; kit styling 2026-12-26): today's suggestion budget as a bar,
 * today's suggestions (Stop suggesting this · Dismiss), and every rule with an On / Off switch.
 */
@Composable
internal fun RulesPanel(controller: DeskController) {
    val s by controller.state.collectAsState()
    val c = Vf.colors
    LazyColumn(
        Modifier.readableWidth().fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
        contentPadding = PaddingValues(bottom = VfSpace.huge),
    ) {
        item(key = "budget") {
            VfCard {
                val max = s.maxNudgesPerDay.coerceAtLeast(1)
                VfProgressBar(
                    (s.ruleNudgesToday.toFloat() / max).coerceIn(0f, 1f),
                    title = "Suggestions today",
                    value = "${s.ruleNudgesToday} of ${s.maxNudgesPerDay}",
                )
                val quiet = s.settings?.settings?.let { "${it.quietHoursStart}–${it.quietHoursEnd}" } ?: "22:30–06:30"
                Text(
                    "At most ${s.maxNudgesPerDay} a day, none during quiet hours ($quiet). A rule can only suggest; changes still ask you first.",
                    style = Vf.type.caption,
                    color = c.textFaint,
                    modifier = Modifier.padding(top = VfSpace.s),
                )
            }
        }
        if (s.ruleCards.isNotEmpty()) {
            item(key = "cards-h") { SectionHeader("Today's suggestions", count = s.ruleCards.size) }
            items(s.ruleCards, key = { "n:" + it.nudgeId }) { n ->
                VfCard {
                    Text(n.title, style = Vf.type.bodyStrong, color = c.text)
                    Text(n.text, style = Vf.type.bodySmall, color = c.textMuted)
                    Row(Modifier.padding(top = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                        VfButton("Dismiss", { controller.dismissRuleCard(n.nudgeId) }, kind = ButtonKind.SECONDARY, compact = true)
                        VfButton("Stop suggesting this", { controller.setRuleSuggesting(n.ruleId, false) }, kind = ButtonKind.GHOST, compact = true)
                    }
                }
            }
        }
        item(key = "rules-h") { SectionHeader("Rules", count = s.rules.size) }
        if (!s.ready) item(key = "loading") { SkeletonRows(3) }
        else if (s.rules.isEmpty()) item(key = "none") { EmptyState(EmptyArt.CHECK, "No rules yet", "Rules suggest something when it happens, like a reminder to drink water.") }
        else item(key = "rules") {
            VfCard {
                s.rules.forEachIndexed { i, r ->
                    if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.s))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.title, style = Vf.type.bodyStrong, color = c.text)
                            Text(
                                r.lastFiredAt?.let { "Last suggested ${IstFormatter.formatTime(it)} · ${r.fires} time${if (r.fires == 1L) "" else "s"}" } ?: "Not suggested yet",
                                style = Vf.type.caption,
                                color = c.textFaint,
                            )
                        }
                        Segmented(listOf(true to "On", false to "Off"), !r.muted, { controller.setRuleSuggesting(r.id, it) }, description = "Suggest ${r.title}")
                    }
                }
            }
        }
    }
}
