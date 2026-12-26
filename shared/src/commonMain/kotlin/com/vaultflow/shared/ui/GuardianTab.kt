package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfColors
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * H2 Health / Repair screen: component lights, open incidents with what was tried ([Fix] = Repair),
 * sandbox probes, Run checks now / Deep check, dead letters and clock-skew quarantines. In safe mode this
 * is the Repair screen the app opens on.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun GuardianTab(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val g = state.guardian
    val c = Vf.colors
    LazyColumn(
        Modifier.readableWidth().fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.m),
        contentPadding = PaddingValues(bottom = VfSpace.huge),
    ) {
        if (g.safeMode) {
            item(key = "safe") {
                Banner(
                    "The last 2 starts did not finish. The assistant, search by similar words and the work tracker are paused.",
                    tone = Tone.DANGER,
                    icon = VfIcons.Shield,
                    title = "Safe mode: core only (capture, reminders, view)",
                ) {
                    VfButton("Start normally next launch", { onIntent(GuardianIntent.LeaveSafeModeNextStart) }, kind = ButtonKind.PRIMARY, compact = true)
                }
            }
        }
        item(key = "run") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfButton(if (g.running) "Checking…" else "Run checks now", { onIntent(GuardianIntent.RunChecks) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Refresh, enabled = !g.running)
                if (GuardianGates.showsProbes(g)) VfButton("Deep check", { onIntent(GuardianIntent.RunDeepChecks) }, kind = ButtonKind.GHOST, icon = VfIcons.Database, enabled = !g.running)
                Spacer(Modifier.weight(1f))
                val bad = g.incidents.size
                // Device pass 2026-12-26: "All good" before any check ran (fresh start) was a claim with nothing behind it.
                val checked = g.lastRunAtMs != null || g.components.isNotEmpty()
                VfChip(
                    if (!checked) "Not checked yet" else if (bad == 0) "All good" else "$bad problem${if (bad == 1) "" else "s"}",
                    tone = if (!checked) Tone.NEUTRAL else if (bad == 0) Tone.SUCCESS else Tone.DANGER,
                    icon = if (!checked) null else if (bad == 0) VfIcons.Check else VfIcons.Warning,
                )
            }
            val last = g.lastRunAtMs?.let { "Last checked ${IstFormatter.formatShort(it)}" } ?: "Not checked yet"
            val deep = g.lastDeepAtMs?.let { " · last deep check ${IstFormatter.formatShort(it)}" } ?: ""
            Text(last + deep, style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xs))
            g.message?.let { Banner(it, tone = Tone.INFO, modifier = Modifier.padding(top = VfSpace.s)) }
        }
        if (state.deadLetters.isNotEmpty() || state.quarantine.isNotEmpty()) {
            item(key = "h2") { H2Banners(state, onIntent) }
        }
        item(key = "inc-h") { SectionHeader("Problems", count = g.incidents.size) }
        if (g.incidents.isEmpty()) {
            item(key = "inc-none") { Text("None. Saathi fixes what it can on its own.", style = Vf.type.bodySmall, color = c.textMuted) }
        }
        items(g.incidents, key = { "i-${it.id}" }) { inc ->
            // Incident: glass card with a red hairline border and a glowing red light.
            com.vaultflow.shared.ui.kit.VfSurface(Modifier.fillMaxWidth(), color = c.dangerSoft.copy(alpha = c.dangerSoft.alpha * 0.6f), borderColor = c.danger.copy(alpha = 0.5f)) {
                Row(Modifier.fillMaxWidth().padding(VfSpace.l), verticalAlignment = Alignment.CenterVertically) {
                    com.vaultflow.shared.ui.kit.GlowDot(c.danger)
                    Spacer(Modifier.width(VfSpace.s + VfSpace.xxs))
                    Column(Modifier.weight(1f)) {
                        Text(inc.summary, style = Vf.type.bodyStrong, color = c.text)
                        Text("Since ${IstFormatter.formatShort(inc.openedAtMs)}", style = Vf.type.caption, color = c.textMuted)
                    }
                    VfButton("Fix", { onIntent(GuardianIntent.Repair(inc.id)) }, kind = ButtonKind.PRIMARY, compact = true)
                }
            }
        }
        if (g.components.isEmpty()) {
            item(key = "comp-none") {
                SectionHeader("Parts of the app")
                Text("Shown after the first check (it runs on its own every 15 minutes, or tap Run checks now).", style = Vf.type.bodySmall, color = c.textMuted)
            }
        } else item(key = "comp") {
            SectionHeader("Parts of the app", count = g.components.size)
            VfCard {
                g.components.forEachIndexed { i, comp ->
                    if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                        com.vaultflow.shared.ui.kit.GlowDot(lightColor(comp.light, c))
                        Spacer(Modifier.width(VfSpace.xs))
                        // Plain part name + status word; the technical detail sits under "Technical details".
                        Text(plainComponentLabel(comp.id, comp.label), style = Vf.type.body, color = c.text, modifier = Modifier.weight(1f))
                        Text(
                            buildString {
                                append(plainComponentStatus(comp.light))
                                if (comp.suspect && comp.light != "RED") append(" · not responding lately")
                                comp.rootCause?.let { append(" · because of ${plainComponentLabel(it, it).lowercase()}") }
                            },
                            style = Vf.type.bodySmall,
                            color = c.textMuted,
                        )
                    }
                }
            }
        }
        if (GuardianGates.showsProbes(g)) item(key = "probes") {
            // Technical: self-tests on a scratch copy, with timings and the incident fingerprints (screens audit 2026-12-26).
            com.vaultflow.shared.ui.kit.DetailsDisclosure(Modifier.padding(top = VfSpace.s), label = "Technical details", hideLabel = "Hide technical details") {
            Text("Self-tests on a scratch copy (${g.probes.size})", style = Vf.type.label, color = c.textMuted)
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                for (p in g.probes) {
                    VfChip(
                        "${p.name.replace('_', ' ')} · ${p.ms} ms",
                        tone = when (p.status) {
                            "PASS" -> Tone.SUCCESS
                            "FAIL" -> Tone.DANGER
                            else -> Tone.NEUTRAL
                        },
                        icon = if (p.status == "PASS") VfIcons.Check else if (p.status == "FAIL") VfIcons.Warning else VfIcons.Dot,
                    )
                }
            }
            for (comp in g.components) Text("${plainComponentLabel(comp.id, comp.label)}: ${comp.detail}", style = Vf.type.caption, color = c.textFaint)
            Text("Other device check-in: ${g.peerWatchdog}", style = Vf.type.caption, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.s))
            g.lastRunAtMs?.let { Text("Last run ${IstFormatter.formatShort(it)} (${g.lastTrigger}, ${g.lastDurationMs ?: 0} ms)", style = Vf.type.caption, color = c.textFaint) }
            for (inc in g.incidents) Text("${inc.summary}: ${inc.status} · ${inc.fingerprint}", style = Vf.type.mono.copy(fontSize = Vf.type.caption.fontSize), color = c.textFaint)
            }
        }
    }
}

/** "1 capture failed · Retry" and clock-skew quarantine Accept / Discard (also shown above every tab). */
@Composable
fun H2Banners(state: VaultFlowUiState, onIntent: (VaultFlowIntent) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        if (state.deadLetters.isNotEmpty()) DeadLettersBanner(state.deadLetters, onIntent)
        for (qn in state.quarantine) QuarantineBanner(qn, onIntent)
    }
}

/** H2: captures that failed to save, with Retry. */
@Composable
internal fun DeadLettersBanner(deadLetters: List<DeadLetterUi>, onIntent: (VaultFlowIntent) -> Unit) {
    val n = deadLetters.size
    Banner(
        deadLetters.joinToString(" · ") { "\"${it.preview}\"" },
        tone = Tone.DANGER,
        title = "$n capture${if (n == 1) "" else "s"} failed to save",
    ) {
        VfButton("Retry", { onIntent(GuardianIntent.RetryDeadLetters) }, kind = ButtonKind.PRIMARY, icon = VfIcons.Refresh, compact = true)
    }
}

/** H2: a device whose clock ran ahead; its changes are held until Accept / Discard. */
@Composable
internal fun QuarantineBanner(qn: QuarantineUi, onIntent: (VaultFlowIntent) -> Unit) {
    Banner(
        "Accept applies them now (they win edits until real time catches up). Discard drops them; the device must resend.",
        tone = Tone.WARNING,
        title = "Another device's clock is ${qn.aheadMin / 60} h ahead. ${qn.held} change${if (qn.held == 1) "" else "s"} on hold.",
    ) {
        VfButton("Accept", { onIntent(GuardianIntent.AcceptQuarantine(qn.node)) }, compact = true)
        VfButton("Discard", { onIntent(GuardianIntent.DiscardQuarantine(qn.node)) }, kind = ButtonKind.GHOST, compact = true)
    }
}

private fun lightColor(light: String, c: VfColors): Color = when (light) {
    "GREEN" -> c.success
    "YELLOW" -> c.warning
    "RED" -> c.danger
    else -> c.borderStrong
}

/** Plain names for the app's parts (screens audit 2026-12-26: no "event store", "projections", "model"). */
internal fun plainComponentLabel(id: String, fallback: String): String = when (id) {
    "EVENT_STORE" -> "Your saved data"
    "PROJECTIONS" -> "Lists and search"
    "CAPTURE_QUEUE" -> "Quick capture"
    "APPROVALS" -> "Approvals"
    "REMINDERS" -> "Reminders"
    "DESK_SCHEDULER" -> "Laptop reminders"
    "WORK_SENSOR" -> "Work tracking"
    "CHAT_MODEL" -> "Ask"
    "EMBEDDER" -> "Similar-word search"
    "SYNC" -> "Sync"
    "PROBES" -> "Self-tests"
    else -> fallback
}

internal fun plainComponentStatus(light: String): String = when (light) {
    "GREEN" -> "Working"
    "YELLOW" -> "Slow"
    "RED" -> "Not working"
    else -> "Not checked yet"
}
