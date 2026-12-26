package com.vaultflow.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.vaultflow.shared.jobs.JobStatus
import com.vaultflow.shared.night.PackEntryKind
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfIconButton
import com.vaultflow.shared.ui.kit.tone
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/**
 * Night tab (Slice 9b): the Morning Pack as a briefing, the last Night Mind run per step (done / unavailable /
 * not implemented / failed), Goodnight, backups + restore drill, recovery key, and a memory browser with
 * provenance badges. [pack] is optional so callers that only have [NightUiState] keep working.
 */
@Composable
fun NightTab(night: NightUiState, onIntent: (VaultFlowIntent) -> Unit, pack: MorningPackUiModel? = null) {
    var showArchived by remember { mutableStateOf(false) }
    val c = Vf.colors
    val compact = Vf.compact
    var runTab by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
    if (compact) com.vaultflow.shared.ui.kit.Segmented(listOf(false to "Briefing", true to "Run & backup"), runTab, { runTab = it }, Modifier.padding(bottom = VfSpace.s), "Night view")
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xxl)) {
        if (!compact || !runTab) Column(
            Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge),
            verticalArrangement = Arrangement.spacedBy(VfSpace.m),
        ) {
            night.message?.let { msg ->
                Banner(msg, tone = Tone.INFO) { VfButton("OK", { onIntent(NightIntent.DismissMessage) }, kind = ButtonKind.GHOST, compact = true) }
            }
            night.undo?.let { u ->
                Banner(u.label, tone = Tone.SUCCESS) { VfButton("Undo", { onIntent(NightIntent.Undo(u)) }, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true) }
            }
            if (pack != null) MorningPackCard(pack, onIntent, maxPerSection = 8)
            else EmptyState(EmptyArt.MOON, "No morning briefing yet", "Saathi prepares one overnight: top tasks, a draft plan, habits and yesterday.")

            SectionHeader("What Saathi remembers", caption = "Only things marked \u201Cyou\u201D are used when you ask.") {
                VfButton(if (showArchived) "Hide archived" else "Show archived", { showArchived = !showArchived }, kind = ButtonKind.GHOST, compact = true)
            }
            val facts = night.facts.filter { showArchived || !it.archived }
            VfCard {
                Text("Things about you", style = Vf.type.overline, color = c.textMuted)
                if (facts.isEmpty()) Text("Nothing yet.", style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
                facts.forEachIndexed { i, f ->
                    if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                    MemoryRow(
                        title = "${f.subject} \u00B7 ${f.predicate} \u00B7 ${f.obj}",
                        chips = {
                            if (f.status != "active") VfChip(f.status.replaceFirstChar { it.uppercase() })
                            if (f.superseded) VfChip("Replaced", tone = Tone.WARNING)
                            if (f.archived) VfChip("archived")
                            ProvenanceChip(f.caps)
                        },
                        archived = f.archived,
                        onArchive = { onIntent(NightIntent.SetFactArchived(f.id, !f.archived)) },
                    )
                }
            }
            val episodes = night.episodes.filter { showArchived || !it.archived }
            VfCard {
                Text("Days", style = Vf.type.overline, color = c.textMuted)
                if (episodes.isEmpty()) Text("Nothing yet.", style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
                episodes.take(60).forEachIndexed { i, e ->
                    if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                    MemoryRow(
                        title = e.summary,
                        chips = {
                            VfChip(HumanFormat.friendlyDay(e.day, null), icon = VfIcons.Plan)
                            if (e.sensitivity != "normal") VfChip(e.sensitivity.replaceFirstChar { it.uppercase() }, tone = Tone.WARNING, icon = VfIcons.Shield)
                            if (e.archived) VfChip("Archived")
                            ProvenanceChip(e.caps)
                        },
                        archived = e.archived,
                        onArchive = { onIntent(NightIntent.SetEpisodeArchived(e.id, !e.archived)) },
                    )
                }
            }
        }

        if (!compact || runTab) Column(
            Modifier.then(if (compact) Modifier.weight(1f) else Modifier.width(VfSize.inspector)).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge),
            verticalArrangement = Arrangement.spacedBy(VfSpace.l),
        ) {
            NightRunCard(night, onIntent)
            BackupCard(night, onIntent)
        }
    }
    }
}

@Composable
private fun NightRunCard(night: NightUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    VfCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Overnight prep", style = Vf.type.title, color = c.text, modifier = Modifier.weight(1f))
            if (!night.available) VfChip("Not on this device")
        }
        Text(
            "Runs between 23:30 and 05:00 while the laptop app is open, or when you tap Goodnight.",
            style = Vf.type.caption,
            color = c.textFaint,
            modifier = Modifier.padding(top = VfSpace.xxs),
        )
        if (night.available) {
            Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfButton(
                    if (night.running) "Running\u2026" else "Goodnight",
                    { onIntent(NightIntent.Goodnight(force = false)) },
                    kind = ButtonKind.PRIMARY,
                    icon = VfIcons.Moon,
                    enabled = !night.running,
                    compact = true,
                )
                VfButton(
                    "Run again",
                    { onIntent(NightIntent.Goodnight(force = true)) },
                    icon = VfIcons.Refresh,
                    enabled = !night.running && night.lastRun != null,
                    compact = true,
                )
            }
        }
        val run = night.lastRun
        VfDivider(Modifier.padding(vertical = VfSpace.m))
        if (run == null) {
            Text("Not run yet.", style = Vf.type.bodySmall, color = c.textMuted)
        } else {
            val doneSteps = run.steps.count { it.status == JobStatus.DONE }
            Text("Last run \u00B7 ${statusLabel(run.status)}", style = Vf.type.bodyStrong, color = c.text)
            Text("$doneSteps of ${run.steps.size} steps done", style = Vf.type.caption, color = c.textMuted)
            // Screens audit 2026-12-26: the step list is technical, so it sits behind "Details".
            com.vaultflow.shared.ui.kit.DetailsDisclosure(label = "Steps", hideLabel = "Hide steps", initiallyOpen = run.steps.any { it.status == JobStatus.FAILED }) {
            Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                for (s in run.steps) {
                    val t = c.tone(stepTone(s.status))
                    Row(verticalAlignment = Alignment.Top) {
                        Box(Modifier.padding(top = VfSpace.xs + VfSpace.xxs).size(VfSpace.s).clip(CircleShape).background(t.fg))
                        Spacer(Modifier.width(VfSpace.s))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(s.label, style = Vf.type.bodySmall, color = c.text, modifier = Modifier.weight(1f))
                            }
                            // The dot carries the status colour; the word stays neutral (audit: no green dot + green "DONE").
                            Text(statusLabel(s.status), style = Vf.type.caption, color = c.textMuted)
                            val detail = s.error ?: s.summary
                            if (detail.isNotBlank()) Text(detail, style = Vf.type.caption, color = c.textFaint)
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun BackupCard(night: NightUiState, onIntent: (VaultFlowIntent) -> Unit) {
    val c = Vf.colors
    VfCard {
        Text("Backups", style = Vf.type.title, color = c.text)
        if (!night.backupAvailable) {
            Text("Encrypted backup is not available on this device.", style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
            return@VfCard
        }
        Row(Modifier.padding(top = VfSpace.m), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton("Back up now", { onIntent(NightIntent.BackupNow) }, icon = VfIcons.Database, compact = true)
            VfButton("Test a restore", { onIntent(NightIntent.RunRestoreDrill(null)) }, kind = ButtonKind.GHOST, icon = VfIcons.Shield, enabled = night.backups.isNotEmpty(), compact = true)
        }
        Text("Recovery key", style = Vf.type.overline, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.m))
        Text(night.recoveryRecipient ?: "\u2014", style = Vf.type.mono, color = c.text, maxLines = 2)
        Text(
            "Export your recovery key and keep a copy off this device: without it a backup cannot be restored.",
            style = Vf.type.caption,
            color = c.danger,
            modifier = Modifier.padding(top = VfSpace.xs),
        )
        night.identityPath?.let { Text("Key file: $it", style = Vf.type.caption, color = c.textFaint) }
        if (night.revealedIdentity == null) {
            VfButton("Reveal recovery key", { onIntent(NightIntent.RevealRecoveryKey) }, kind = ButtonKind.GHOST, icon = VfIcons.Unlock, compact = true)
        } else {
            Box(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs).clip(VfRadius.m).background(c.sunken).padding(VfSpace.s)) {
                Text(night.revealedIdentity, style = Vf.type.mono, color = c.text)
            }
            VfButton("Hide recovery key", { onIntent(NightIntent.HideRecoveryKey) }, kind = ButtonKind.GHOST, icon = VfIcons.Lock, compact = true)
        }
        VfDivider(Modifier.padding(vertical = VfSpace.s))
        if (night.backups.isEmpty()) Text("No backups yet.", style = Vf.type.bodySmall, color = c.textMuted)
        for (b in night.backups.take(12)) {
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${b.day} \u00B7 ${IstFormatter.formatTime(b.createdAt)}", style = Vf.type.bodySmall, color = c.text)
                    Text(if (b.size >= 1024L * 1024L) "${b.size / (1024L * 1024L)} MB" else "${(b.size / 1024L).coerceAtLeast(1L)} KB", style = Vf.type.caption, color = c.textFaint)
                }
                VfChip(
                    when (b.drillStatus) {
                        null -> "Not tested"
                        "pass", "PASS", "ok", "OK" -> "Restore tested"
                        else -> "Restore failed"
                    },
                    tone = when (b.drillStatus) {
                        null -> Tone.NEUTRAL
                        "pass", "PASS", "ok", "OK" -> Tone.SUCCESS
                        else -> Tone.WARNING
                    },
                )
                VfIconButton(VfIcons.Play, "Test a restore of ${b.day}", { onIntent(NightIntent.RunRestoreDrill(b.id)) }, size = VfSize.controlS)
            }
        }
    }
}

@Composable
private fun MemoryRow(title: String, chips: @Composable () -> Unit, archived: Boolean, onArchive: () -> Unit) {
    val c = Vf.colors
    Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Vf.type.body, color = if (archived) c.textMuted else c.text)
            Row(Modifier.padding(top = VfSpace.xs), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) { chips() }
        }
        VfIconButton(VfIcons.Archive, if (archived) "Restore" else "Archive", onArchive, size = VfSize.controlS)
    }
}

@Composable
private fun ProvenanceChip(caps: List<String>) {
    val badge = provenanceBadge(caps)
    VfChip(badge, tone = if (badge == "you") Tone.SUCCESS else Tone.WARNING, outlined = true, icon = if (badge == "you") VfIcons.Check else VfIcons.Shield)
}

private fun stepTone(status: String): Tone = when (status) {
    JobStatus.DONE -> Tone.SUCCESS
    JobStatus.FAILED -> Tone.DANGER
    JobStatus.UNAVAILABLE, JobStatus.NOT_IMPLEMENTED -> Tone.WARNING
    JobStatus.RUNNING -> Tone.ACCENT
    else -> Tone.NEUTRAL
}

private fun statusLabel(status: String): String = when (status) {
    JobStatus.DONE -> "Done"
    JobStatus.UNAVAILABLE -> "Unavailable"
    JobStatus.NOT_IMPLEMENTED -> "Coming later"
    JobStatus.FAILED -> "Failed"
    JobStatus.SKIPPED -> "Skipped"
    JobStatus.RUNNING -> "Running"
    JobStatus.READY, JobStatus.PENDING -> "Waiting"
    else -> status.lowercase().replaceFirstChar { it.uppercase() }
}

internal fun sectionTitle(kind: String): String = when (kind) {
    PackEntryKind.TOP_TASKS -> "Top tasks"
    PackEntryKind.PLAN_PREVIEW -> "Draft plan (open Plan to use it)"
    PackEntryKind.PLAN_TODAY -> "Today's plan"
    PackEntryKind.HABITS_DUE -> "Habits due"
    PackEntryKind.REMINDERS_TODAY -> "Reminders today"
    PackEntryKind.YESTERDAY_STATS -> "Yesterday"
    PackEntryKind.YESTERDAY_EPISODES -> "Yesterday in short"
    PackEntryKind.WARNINGS -> "Warnings"
    PackEntryKind.MEETINGS_TODAY -> "Meetings today"
    PackEntryKind.HEALTH -> "Health"
    PackEntryKind.SCREEN_TIME -> "Screen time"
    else -> kind
}
