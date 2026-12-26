package com.vaultflow.desk

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.rememberTrayState
import com.vaultflow.shared.engines.CurrentBlock
import kotlinx.coroutines.delay

/** Plain drawn tray icon (no bundled image assets). */
private object VaultFlowTrayIcon : Painter() {
    override val intrinsicSize: Size = Size(32f, 32f)
    override fun DrawScope.onDraw() {
        drawCircle(com.vaultflow.shared.ui.theme.VfPalette.Dark.accent)
        drawCircle(com.vaultflow.shared.ui.theme.VfPalette.Dark.onAccent, radius = size.minDimension / 5f)
    }
}

/** "Write report · 23 min left", or a fallback when no block covers now. */
internal fun blockSummary(block: CurrentBlock?, nowMs: Long): String {
    if (block == null) return "No plan block now"
    val leftMin = ((block.endAtMs - nowMs).coerceAtLeast(0) + 59_999) / 60_000
    return "${block.title.ifBlank { "Planned block" }.take(48)} · $leftMin min left"
}

/** Same kind of notice with no title / content: what the tray shows while the app is locked. */
internal fun lockedNotice(n: DeskNotice): DeskNotice = DeskNotice(
    title = when (n.kind) {
        DeskNotice.Kind.REMINDER -> "Reminder"
        DeskNotice.Kind.NUDGE -> "VaultFlow"
        DeskNotice.Kind.WARNING -> "VaultFlow warning"
        DeskNotice.Kind.INFO -> "VaultFlow"
    },
    message = "Unlock VaultFlow to see details",
    kind = n.kind,
)

/**
 * Compose Desktop `Tray` (stable API): tooltip = current plan block + time left; menu = Open,
 * Quick capture, Start focus, Stop suggesting <last nudge>, the last reminder's Done / Snooze 10 min /
 * Reschedule, Quit. Queued [DeskNotices] become tray
 * notifications.
 */
@Composable
internal fun ApplicationScope.DeskTray(
    controller: DeskController,
    notices: DeskNotices,
    voice: DeskVoice?,
    locked: Boolean,
    onOpen: () -> Unit,
    onQuit: () -> Unit,
) {
    val trayState = rememberTrayState()
    val state by controller.state.collectAsState()
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(15_000)
            value = System.currentTimeMillis()
        }
    }
    val lockedNow = rememberUpdatedState(locked)
    LaunchedEffect(Unit) {
        for (n in notices.channel) {
            val type = when (n.kind) {
                DeskNotice.Kind.WARNING -> Notification.Type.Warning
                DeskNotice.Kind.INFO -> Notification.Type.Info
                DeskNotice.Kind.REMINDER, DeskNotice.Kind.NUDGE -> Notification.Type.None
            }
            // H1: while locked a notification never carries an item title.
            val shown = if (lockedNow.value) lockedNotice(n) else n
            trayState.sendNotification(Notification(shown.title, shown.message, type))
        }
    }
    val summary = if (locked) "Locked" else blockSummary(state.currentBlock, now)
    // Slice 10: voice status in the tooltip (recomposes on voice state / file status changes).
    val voiceState = voice?.state?.collectAsState()?.value
    val voiceFiles = voice?.files?.collectAsState()?.value
    val voiceLine = if (voice != null && (voiceState != null || voiceFiles != null)) " · ${voice.trayStatus()}" else ""
    val nudgeKey = state.lastNudge?.nudgeKey?.takeIf { !locked }
    // §7 Done · Snooze 10m · Reschedule for the reminder that just rang (tray notifications have no buttons).
    val fired = controller.firedReminder.collectAsState().value?.takeIf { !locked }
    Tray(
        icon = VaultFlowTrayIcon,
        state = trayState,
        tooltip = "VaultFlow · $summary$voiceLine",
        onAction = onOpen,
        menu = {
            Item(summary, enabled = false, onClick = {})
            Separator()
            Item("Open", onClick = onOpen)
            Item("Quick capture", onClick = { controller.openCommandBar() })
            if (!locked) Item("Start focus", onClick = { controller.startFocusOnCurrent() })
            if (nudgeKey != null) {
                Item("Stop suggesting $nudgeKey", onClick = { controller.muteKey(nudgeKey) })
            }
            if (fired != null) {
                Separator()
                Item("Reminder: ${fired.title.take(40)}", enabled = false, onClick = {})
                Item("Done", onClick = { controller.reminderDone(fired.reminderId) })
                Item("Snooze 10 min", onClick = { controller.reminderSnooze(fired.reminderId) })
                Menu("Reschedule") {
                    for (o in controller.reminderRescheduleOptions()) {
                        Item(o.label, onClick = { controller.reminderReschedule(fired.reminderId, o.atMs) })
                    }
                }
            }
            Separator()
            Item("Quit", onClick = onQuit)
        },
    )
}
