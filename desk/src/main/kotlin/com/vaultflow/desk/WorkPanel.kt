package com.vaultflow.desk

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.engines.AlignTask
import com.vaultflow.shared.engines.AlignmentModel
import com.vaultflow.shared.engines.CurrentBlock
import com.vaultflow.shared.engines.DayAlignment
import com.vaultflow.shared.engines.DayAlignmentCalc
import com.vaultflow.shared.engines.DriftDecision
import com.vaultflow.shared.engines.WorkActivity
import com.vaultflow.shared.engines.WorkBucketing
import com.vaultflow.shared.engines.WorkLabel
import com.vaultflow.shared.engines.WorkLabelData
import com.vaultflow.shared.engines.WorkSession
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.WorkSyncScreen
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSpace

internal const val DESK_WORK_ID = "desk-work"

/** Sidebar entry for the Desk-only Work screen. */
internal fun workDestination(content: @Composable () -> Unit) = ExtraDestination(
    nav = NavItem(DESK_WORK_ID, "Work", VfIcons.Activity, group = "Desk"),
    title = "Work",
    subtitle = "Is your laptop time matching today's plan",
    content = content,
)

/** Desk-only Work tab: live state from [DeskController]. */
@Composable
internal fun WorkPanel(controller: DeskController) {
    val s by controller.state.collectAsState()
    LaunchedEffect(Unit) { controller.refreshWork() }
    WorkScreen(s, System.currentTimeMillis(), controller::muteKey, controller::unmuteKey, controller::reloadSettings, controller::labelWork)
}

/**
 * Work screen (work-plan-sync): the shared [WorkSyncScreen] (bento, plan-vs-laptop lanes, where time went, labelable
 * sessions) plus Desk-only bits: sensor state in the Now card, the last drift nudge with "Stop suggesting", mutes and
 * the settings file.
 */
@Composable
internal fun WorkScreen(
    s: DeskWorkState,
    nowMs: Long,
    onMute: (String) -> Unit,
    onUnmute: (String) -> Unit,
    onReload: () -> Unit,
    onLabel: (WorkSession, String?, Boolean) -> Unit = { _, _, _ -> },
    initialOpenKey: String? = null,
) {
    val c = Vf.colors
    WorkSyncScreen(
        a = s.alignment,
        nowMs = nowMs,
        onLabel = onLabel,
        message = s.labelSaved?.let { if (it) tr(S.WK_SAVED) else tr(S.WK_SAVE_FAILED) },
        initialOpenKey = initialOpenKey,
        nowDetail = {
            // Drifting now: mute this app's drift suggestions (device-local, same as the tray menu).
            val drifting = s.alignment?.now?.takeIf { it.kind == com.vaultflow.shared.engines.NowKind.DRIFTING }?.app
            if (drifting != null && drifting !in s.mutedKeys) {
                VfButton(tr(S.WK_STOP_SUGGEST, drifting), { onMute(drifting) }, kind = ButtonKind.GHOST, compact = true, modifier = Modifier.padding(bottom = VfSpace.xs))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).clip(VfRadius.pill).background(if (s.ready && s.sensorOk) c.success else c.warning))
                Spacer(Modifier.width(VfSpace.xs))
                Text(
                    when {
                        !s.ready -> tr(S.WK_STARTING)
                        !s.sensorOk -> tr(S.WK_PAUSED)
                        else -> tr(S.WK_TRACKING, s.lastSampleAtMs?.let { IstFormatter.formatTime(it) } ?: "–")
                    },
                    style = Vf.type.caption,
                    color = c.textFaint,
                    maxLines = 1,
                )
            }
        },
        bottom = {
            item(key = "wk-settings") {
                VfCard {
                    s.settings?.errors?.forEach { Text(it, style = Vf.type.caption, color = c.danger) }
                    if (s.mutedKeys.isNotEmpty()) {
                        Row(Modifier.padding(bottom = VfSpace.s), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                            Text(tr(S.WK_MUTED), style = Vf.type.label, color = c.textMuted)
                            for (k in s.mutedKeys.sorted()) VfChip(tr(S.WK_ALLOW, k), onClick = { onUnmute(k) }, outlined = true)
                        }
                    }
                    com.vaultflow.shared.ui.kit.DetailsDisclosure(label = "Settings file", hideLabel = "Hide settings file") {
                        Text(s.settingsPath.ifEmpty { "–" }, style = Vf.type.mono, color = c.textMuted)
                        Text("Hotkey ${s.settings?.settings?.hotkey ?: "default"} ${if (s.hotkeyRegistered) "on" else "off"}", style = Vf.type.caption, color = c.textFaint)
                        Row { VfButton("Reload settings", onReload, icon = VfIcons.Refresh, kind = ButtonKind.GHOST, compact = true) }
                    }
                }
            }
        },
    )
}

/** Synthetic Work data for screenshots / the UI self-test: real [DayAlignmentCalc] over synthetic buckets. */
internal object SyntheticWork {
    private const val BUCKET = 300_000L

    fun alignment(nowMs: Long): DayAlignment {
        fun at(h: Int, m: Int) = SyntheticUi.at(h, m)
        val tasks = listOf(
            AlignTask("i1", "Write onboarding copy", "p1", "Saathi beta", planned = true),
            AlignTask("t2", "Fix sync retry bug", "p2", "Core engine", planned = true),
            AlignTask("t3", "Review beta feedback", "p1", "Saathi beta", planned = true),
            AlignTask("t4", "Plan next sprint", "p2", "Core engine"),
        )
        val blocks = listOf(
            CurrentBlock("b1", "i1", "Write onboarding copy", at(9, 30), at(11, 0), "p1"),
            CurrentBlock("b2", "t2", "Fix sync retry bug", at(11, 15), at(12, 30), "p2"),
            CurrentBlock("b3", "t3", "Review beta feedback", at(13, 30), at(15, 0), "p1"),
        )
        val acts = mutableListOf<WorkActivity>()
        fun run(fromH: Int, fromM: Int, toH: Int, toM: Int, app: String, title: String, repo: String? = null, private: Boolean = false) {
            var t = at(fromH, fromM)
            while (t < at(toH, toM)) {
                acts += if (private) WorkActivity(t, app, null, WorkBucketing.sha256Hex(title), null, null, 270)
                else WorkActivity(t, app, title, null, repo, null, 285)
                t += BUCKET
            }
        }
        run(9, 30, 10, 20, "code", "onboarding.md - site - Visual Studio Code", repo = "site")
        run(10, 20, 10, 40, "brave", "Live cricket score")
        run(10, 40, 11, 0, "notion", "Welcome screen draft")
        run(11, 15, 12, 20, "code", "SyncRetry.kt - lifeos - Visual Studio Code", repo = "lifeos")
        run(12, 20, 12, 30, "whatsapp", "WhatsApp")
        run(13, 0, 13, 15, "bankapp", "synthetic private title", private = true)
        run(13, 30, 13, 50, "claude", "Claude - Beta feedback themes")
        run(13, 50, 14, 10, "brave", "r/kotlin - Reddit")
        val labels = listOf(
            WorkLabel("l1", at(11, 5), WorkLabelData("notion", null, "Welcome screen draft", null, at(10, 40), at(11, 0), WorkLabelData.ITEM, "i1", "p1")),
        )
        return DayAlignmentCalc.compute(
            "2026-12-25", nowMs, BUCKET, blocks, setOf("b1", "b2"), tasks, acts,
            AlignmentModel.train(emptyList(), labelCount = 3), labels,
        )
    }

    /** Key of the session the selftest opens (the off-plan browser run now). */
    fun openKey(nowMs: Long): String? = alignment(nowMs).sessions.firstOrNull { it.app == "brave" }?.key

    fun state(nowMs: Long): DeskWorkState {
        val a = alignment(nowMs)
        val b3 = CurrentBlock("b3", "t3", "Review beta feedback", SyntheticUi.at(13, 30), SyntheticUi.at(15, 0), "p1")
        return DeskWorkState(
            ready = true,
            alignment = a,
            currentBlock = b3,
            lastNudge = DriftDecision(true, "distraction:brave", "brave", 20 * 60, 1, b3),
            nudgesToday = 1,
            sensorOk = true,
            lastSampleAtMs = nowMs - 20_000,
            hotkeyRegistered = true,
            settingsPath = "%APPDATA%\\Saathi\\desk-settings.json",
        )
    }
}
