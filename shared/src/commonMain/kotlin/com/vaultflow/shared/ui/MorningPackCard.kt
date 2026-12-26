package com.vaultflow.shared.ui

import androidx.compose.foundation.clickable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import com.vaultflow.shared.night.PackEntryKind
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfSurface
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Morning Pack as a briefing (Slice 9b): shown on Now until dismissed for the day, and in full on Night.
 * [maxPerSection] limits lines per section (rail = 3, Night = 8).
 */
@Composable
fun MorningPackCard(pack: MorningPackUiModel, onIntent: (VaultFlowIntent) -> Unit, maxPerSection: Int = 3, collapsible: Boolean = false) {
    val c = Vf.colors
    // Now shows the briefing collapsed (minimal); Night shows it open.
    var expanded by remember(pack.day) { mutableStateOf(!collapsible) }
    VfSurface(Modifier.fillMaxWidth(), shape = VfRadius.xl) {
        Column(Modifier.fillMaxWidth().padding(VfSpace.l)) {
            Row(
                Modifier.then(if (collapsible) Modifier.clickable(role = androidx.compose.ui.semantics.Role.Button) { expanded = !expanded } else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(VfIcons.Sun, null, tint = c.accent, modifier = Modifier.size(VfSize.iconM))
                Spacer(Modifier.width(VfSpace.s))
                Column(Modifier.weight(1f)) {
                    Text("Morning briefing", style = Vf.type.title, color = c.text)
                    Text(
                        // Device pass 2026-12-26: plain words, no ISO date / "lite (no night run)".
                        (if (!expanded) "${pack.entries.size} items · " else "") + HumanFormat.friendlyDay(pack.day, null, com.vaultflow.shared.ui.i18n.LocalUiLang.current) +
                            if (pack.kind == "lite") " · made without the overnight run" else " · prepared overnight",
                        style = Vf.type.caption,
                        color = c.textMuted,
                    )
                }
                if (collapsible) {
                    Icon(if (expanded) VfIcons.ChevronDown else VfIcons.ChevronRight, if (expanded) "Collapse briefing" else "Expand briefing", tint = c.textMuted, modifier = Modifier.size(VfSize.iconM))
                } else {
                    VfButton("Dismiss", { onIntent(NightIntent.DismissMorningPack) }, kind = ButtonKind.GHOST, compact = true)
                }
            }
            if (expanded) for ((kind, entries) in pack.entries.groupBy { it.kind }) {
                Row(Modifier.padding(top = VfSpace.m, bottom = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                    Icon(sectionIcon(kind), null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconXs))
                    Spacer(Modifier.width(VfSpace.xs + VfSpace.xxs))
                    Text(briefTitle(kind).uppercase(), style = Vf.type.overline, color = c.textMuted)
                }
                for (e in entries.take(maxPerSection)) {
                    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.Top) {
                        Box(Modifier.padding(top = VfSpace.s - VfSpace.xxs).size(VfSpace.xs).clip(VfRadius.pill).background(if (kind == PackEntryKind.WARNINGS) c.warning else c.borderStrong))
                        Spacer(Modifier.width(VfSpace.s))
                        Column(Modifier.weight(1f)) {
                            Text(e.title, style = Vf.type.bodySmall, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (e.detail.isNotBlank()) Text(e.detail, style = Vf.type.caption, color = c.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        val badge = provenanceBadge(e.caps)
                        if (badge != "you" && badge != "system") {
                            Spacer(Modifier.width(VfSpace.xs))
                            VfChip(badge, tone = Tone.WARNING, icon = VfIcons.Shield)
                        }
                    }
                }
                if (entries.size > maxPerSection) {
                    Text("+${entries.size - maxPerSection} more", style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(start = VfSpace.m))
                }
            }
        }
    }
}

private fun sectionIcon(kind: String): ImageVector = when (kind) {
    PackEntryKind.TOP_TASKS -> VfIcons.Flag
    PackEntryKind.PLAN_PREVIEW -> VfIcons.Plan
    PackEntryKind.PLAN_TODAY -> VfIcons.Plan
    PackEntryKind.HABITS_DUE -> VfIcons.Target
    PackEntryKind.REMINDERS_TODAY -> VfIcons.Bell
    PackEntryKind.YESTERDAY_STATS -> VfIcons.Activity
    PackEntryKind.YESTERDAY_EPISODES -> VfIcons.Moon
    PackEntryKind.WARNINGS -> VfIcons.Warning
    PackEntryKind.MEETINGS_TODAY -> VfIcons.Plan
    PackEntryKind.HEALTH, PackEntryKind.SCREEN_TIME -> VfIcons.Activity
    else -> VfIcons.Dot
}

private fun briefTitle(kind: String): String = when (kind) {
    PackEntryKind.PLAN_PREVIEW -> "Draft plan"
    PackEntryKind.PLAN_TODAY -> "Today's plan"
    else -> sectionTitle(kind)
}